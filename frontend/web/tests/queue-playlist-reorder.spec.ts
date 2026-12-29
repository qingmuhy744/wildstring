import { expect, type Locator, type Page } from '@playwright/test';
import { audio, login, test, section, captureExperience } from './helpers';
import type { Track, Playlist } from '../src/api';

const headers = { 'X-Wildstring-Client': 'web' };
async function drag(page: Page, handle: Locator, target: Locator, after: boolean) {
  await handle.hover();
  await page.mouse.down();
  const box = (await target.boundingBox())!;
  await page.mouse.move(box.x + 32, box.y + box.height * (after ? 0.8 : 0.2), { steps: 8 });
  await expect(target).toHaveAttribute('data-insert', after ? 'after' : 'before');
  expect(await target.evaluate((row) => getComputedStyle(row, '::after').backgroundColor)).not.toBe(
    'rgba(0, 0, 0, 0)',
  );
}

async function withPlaylist(page: Page, run: (list: Playlist, tracks: Track[]) => Promise<void>) {
  await login(page);
  const list: Playlist = await (
    await page.request.post('/api/v1/playlists', {
      headers,
      data: { name: '晚间练习 ' + Date.now(), kind: 'manual' },
    })
  ).json();
  const base = '/api/v1/playlists/' + list.id;
  try {
    const { items } = await (await page.request.get('/api/v1/tracks')).json();
    await page.reload();
    await expect(page.locator('.track-row')).toHaveCount(2);
    await run(list, items);
  } finally {
    const current = await (await page.request.get(base)).json();
    await page.request.delete(base + '?version=' + current.version, { headers });
  }
}

async function captureDrag(page: Page, name: string, start: () => Promise<void>) {
  if (process.env.WILDSTRING_EXPERIENCE_SHOTS) {
    for (const width of [1360, 900]) {
      await page.setViewportSize({ width, height: width === 900 ? 720 : 900 });
      await start();
      await captureExperience(page, name, [width]);
      await page.keyboard.press('Escape');
      await page.mouse.up();
    }
  }
  await start();
  await page.mouse.up();
}

test('重复歌曲的队列手柄一次落位、焦点与当前播放身份稳定', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const source = (await audio(page)).source;
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲' }).click();
  await page.getByRole('button', { name: '下一首播放', exact: true }).click();
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  const rows = page.locator('.queue-panel li');
  await expect(rows).toHaveCount(3);
  await expect(page.locator('.queue-heading .panel-close')).toHaveCSS('width', '44px');
  await expect(rows.first().locator('button:disabled').first()).toHaveCSS('opacity', '1');
  await captureExperience(page, 'queue-open');
  const grip = rows.first().locator('.reorder-grip');
  const identity = await grip.elementHandle();
  await captureDrag(page, 'queue-drag', () => drag(page, grip, rows.last(), true));
  await expect(rows.last()).toHaveAttribute('aria-current', 'true');
  await expect(rows.last().locator('.reorder-grip')).toBeFocused();
  expect(await identity!.evaluate((node) => node === document.activeElement)).toBe(true);
  await page.keyboard.press('ArrowUp');
  await expect(rows.nth(1)).toHaveAttribute('aria-current', 'true');
  await page.keyboard.press('ArrowDown');
  await expect(rows.last()).toHaveAttribute('aria-current', 'true');
  await page.getByRole('button', { name: '上移队列第 3 首' }).click();
  await page.getByRole('button', { name: '下移队列第 2 首' }).click();
  await expect(rows.last()).toHaveAttribute('aria-current', 'true');
  expect(await audio(page)).toMatchObject({ source, paused: true });
});

test('歌曲拖入普通歌单、过滤禁用，网络失败和真实版本冲突保留选区', async ({ page }) => {
  await withPlaylist(page, async (list, tracks) => {
    const base = '/api/v1/playlists/' + list.id;
    const post = page.waitForResponse(
      (r) => r.url().endsWith(base + '/tracks') && r.request().method() === 'POST',
    );
    await captureDrag(page, 'sidebar-drop', async () => {
      const row = page.locator('.track-row').first();
      await row.locator('.track-number').hover();
      await page.mouse.down();
      await page.mouse.move(310, 245, { steps: 10 });
      const target = page.locator('.playlist-targets button').filter({ hasText: list.name });
      await target.hover();
      await target.hover({ position: { x: 22, y: 14 } });
      await expect(target).toHaveAttribute('data-drop', 'true');
    });
    const added = await (await post).json();
    expect(added.track_count).toBe(1);
    const current = await (
      await page.request.post(base + '/tracks', {
        headers,
        data: { version: added.version, track_ids: tracks.map((t) => t.id) },
      })
    ).json();
    await section(page, '歌单');
    await page.getByRole('button', { name: '打开歌单 ' + list.name }).click();
    const edit = page.getByRole('button', { name: '整理顺序', exact: true });
    await page.locator('#search').fill('晴天');
    await page.locator('#search').press('Enter');
    const more = page.getByLabel('集合更多操作');
    await more.click();
    await expect(edit).toBeDisabled();
    await more.click();
    await page.locator('#search').fill('');
    await page.locator('#search').press('Enter');
    await more.click();
    await edit.click();
    const editor = page.locator('.order-editor');
    const save = editor.getByRole('button', { name: '保存顺序' });
    const top = editor.getByRole('button', { name: '置顶' });
    const boxes = editor.getByRole('checkbox');
    await boxes.last().check();
    await top.click();
    await page.route('**' + base + '/order', (route) => route.abort(), { times: 1 });
    await save.click();
    await expect(editor.getByRole('alert')).toContainText('已恢复原顺序');
    await expect(boxes.last()).toBeChecked();
    const changed = await page.request.post(base + '/move', {
      headers,
      data: { version: current.version, track_id: tracks[1].id, direction: -1 },
    });
    expect(changed.ok()).toBe(true);
    await top.click();
    await save.click();
    await expect(editor.getByRole('alert')).toContainText('歌单已变化');
    await expect(save).toBeDisabled();
    await editor.getByRole('button', { name: '重试加载' }).click();
    await expect(boxes.first()).toBeChecked();
    await editor.getByRole('button', { name: '置底' }).click();
    await save.click();
    await expect(editor).toHaveCount(0);
    const server = await (await page.request.get(base + '/tracks')).json();
    expect(server.items.map((t: Track) => t.id)).toEqual(tracks.map((t) => t.id));
  });
});

test('分页读取不完整时禁止写入，Shift 连选、批量移动、拖放和全量保存', async ({ page }) => {
  await withPlaylist(page, async (list, tracks) => {
    const base = '/api/v1/playlists/' + list.id;
    const items = Array.from({ length: 205 }, (_, i) => ({
      ...tracks[i % 2],
      title: '夜间练习 · ' + (i + 1),
      id: 'fixture-' + i,
    }));
    await section(page, '歌单');
    await page.getByRole('button', { name: '打开歌单 ' + list.name }).click();
    const edit = page.getByRole('button', { name: '整理顺序', exact: true });
    await page.getByLabel('集合更多操作').click();
    await expect(edit).toBeVisible();
    let fail = true;
    const pages: number[] = [];
    const writes: unknown[] = [];
    await page.route('**' + base, (route) =>
      route.fulfill({ json: { ...list, track_count: items.length } }),
    );
    await page.route('**' + base + '/tracks?limit=200&offset=*', (route) => {
      const offset = Number(new URL(route.request().url()).searchParams.get('offset'));
      pages.push(offset);
      const batch = offset && fail ? [] : items.slice(offset, offset + 200);
      return route.fulfill({ json: { offset, total: items.length, items: batch, limit: 200 } });
    });
    await page.route('**' + base + '/order', (route) => {
      writes.push(route.request().postDataJSON());
      return route.fulfill({ json: { ...list, version: list.version + 1 } });
    });
    await edit.click();
    const editor = page.locator('.order-editor');
    const save = editor.getByRole('button', { name: '保存顺序' });
    await expect(editor.getByRole('alert')).toContainText('未能读取完整歌单');
    await expect(save).toBeDisabled();
    expect(writes).toHaveLength(0);
    fail = false;
    await editor.getByRole('button', { name: '重试加载' }).click();
    const rows = editor.locator('li');
    await expect(rows).toHaveCount(205);
    expect(pages).toEqual([0, 200, 0, 200]);
    const scroll = editor.locator('ol');
    const bounds = (await scroll.boundingBox())!;
    await rows.first().locator('.reorder-grip').hover();
    await page.mouse.down();
    await page.mouse.move(bounds.x + 24, bounds.y + bounds.height - 5, { steps: 6 });
    await expect.poll(() => scroll.evaluate((node) => node.scrollTop)).toBeGreaterThan(30);
    await page.keyboard.press('Escape');
    await page.mouse.up();
    await expect(save).toBeDisabled();
    await rows.nth(199).getByRole('checkbox').click();
    await rows
      .nth(201)
      .getByRole('checkbox')
      .click({ modifiers: ['Shift'] });
    await expect(editor.locator('input:checked')).toHaveCount(3);
    await editor.getByRole('button', { name: '置顶' }).click();
    await expect(rows.first()).toBeInViewport();
    await expect(rows.first()).toContainText('夜间练习 · 200');
    await editor.getByRole('button', { name: '下移' }).click();
    await expect(rows.nth(1)).toContainText('夜间练习 · 200');
    await editor.getByRole('button', { name: '上移' }).click();
    await captureExperience(page, 'playlist-order');
    await drag(page, rows.first().locator('.reorder-grip'), rows.nth(5), false);
    await page.mouse.up();
    await expect(rows.nth(2)).toContainText('夜间练习 · 200');
    await save.click();
    await expect(editor).toHaveCount(0);
    const ids = items.map((item) => item.id);
    ids.splice(2, 0, ...ids.splice(199, 3));
    expect(writes).toEqual([{ version: list.version, track_ids: ids }]);
  });
});
