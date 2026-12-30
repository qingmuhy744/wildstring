import { expect, type Page } from '@playwright/test';
import { chooseOption, audio, test, section } from './helpers';

test.skip(process.env.WILDSTRING_TEST_LARGE_LIBRARY !== '1', '独立的大曲库夹具');

async function savedQueue(page: Page) {
  return page.evaluate(() => {
    const key = Object.keys(localStorage).find((item) => item.startsWith('wildstring:playback:'));
    return key ? JSON.parse(localStorage.getItem(key)!) : null;
  });
}

async function loginLargeLibrary(page: Page) {
  await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
  await page.goto('/');
  await page.getByLabel('账号', { exact: true }).fill('admin');
  await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
  await page.getByRole('button', { name: '进入曲库' }).click();
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(51);
}

test('真实257首专辑：从第201首装入末尾57首，播完使用已有推荐', async ({ page }, info) => {
  await loginLargeLibrary(page);
  const firstWindow = page.waitForRequest((req) => {
    const url = new URL(req.url());
    return (
      url.pathname.endsWith('/tracks') &&
      url.searchParams.get('limit') === '100' &&
      url.searchParams.get('offset') === '0'
    );
  });
  await page.getByRole('button', { name: '从头播放', exact: true }).click();
  await firstWindow;
  await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(100);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: '暂停', exact: true }).click();

  const browse = page.getByRole('combobox', { name: '浏览方式', exact: true });
  if (await browse.isVisible()) await chooseOption(browse, { label: '专辑' });
  else await section(page, '专辑');
  await page.getByRole('button', { name: '打开专辑 跨页连续专辑', exact: true }).click();
  await expect(page.locator('.pagination')).toHaveCount(0);
  const table = page.getByRole('table', { name: '歌曲列表' });
  const lastBlock = table.locator('[data-track-offset]').last();
  for (let attempt = 0; attempt < 6; attempt++) {
    const lastOffset = await lastBlock.getAttribute('data-track-offset');
    if (lastOffset === '250') break;
    await page.locator('.browse-boundary').last().scrollIntoViewIfNeeded();
    await expect(lastBlock).not.toHaveAttribute('data-track-offset', lastOffset!);
  }
  await expect(lastBlock).toHaveAttribute('data-track-offset', '250');
  await expect(table).toHaveAttribute('aria-rowcount', '258');
  await table.locator('[data-track-offset="200"]').scrollIntoViewIfNeeded();
  const endOfBlock = table.getByRole('row').filter({ hasText: '跨页测试曲 225' });
  await endOfBlock.getByRole('button').last().focus();
  await page.keyboard.press('Tab');
  await expect(
    table.getByRole('button', { name: '播放 跨页测试曲 226', exact: true }),
  ).toBeFocused();
  await expect.poll(() => table.locator('.track-row').count()).toBeLessThan(125);
  const requests: number[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (/\/albums\/[^/]+\/tracks$/.test(url.pathname) && url.searchParams.get('limit') === '57')
      requests.push(Number(url.searchParams.get('offset')));
  });
  await page.getByRole('button', { name: '播放 跨页测试曲 201', exact: true }).click();
  await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(57);
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(0);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  expect(requests).toEqual([]); // The entire tail is already in the displayed album.
  const tracks = (await savedQueue(page)).tracks;
  expect(new Set(tracks.map((track: { id: string }) => track.id)).size).toBe(57);
  await page.locator('audio').evaluate((element) => element.dispatchEvent(new Event('ended')));
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(1);
  await expect.poll(async () => (await audio(page)).source).toContain(tracks[1].id);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  const queue = page.getByRole('complementary', { name: '播放队列', exact: true });
  await expect(queue.getByRole('heading')).toContainText('播完进入心动模式');
  const source = await (await page.request.get('/api/v1/tracks?limit=2')).json();
  let cachedReads = 0;
  const generationCalls: string[] = [];
  page.on('request', (req) => {
    if (/\/recommendations\/daily(?:\/refresh)?$/.test(new URL(req.url()).pathname))
      generationCalls.push(req.url());
  });
  await page.route('**/api/v1/recommendations/daily/cached', (route) => {
    cachedReads++;
    return cachedReads === 1
      ? route.fulfill({
          json: {
            date: '2020-01-01',
            items: source.items.map((track: { id: string }) => ({ track })),
          },
        })
      : route.fulfill({ status: 204 });
  });
  await queue.locator('li .track-title').last().click();
  await expect.poll(async () => (await audio(page)).source).toContain(tracks[56].id);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.locator('audio').evaluate((element) => element.dispatchEvent(new Event('ended')));
  await expect(queue.getByRole('heading')).toHaveText(/心动模式\s*2$/);
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    const path = info.outputPath(`heart-queue-${theme}.png`);
    await page.screenshot({ path });
    await info.attach(`heart-queue-${theme}`, { path, contentType: 'image/png' });
  }
  await queue.locator('li .track-title').last().click();
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(1);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  const finalTrack = (await savedQueue(page)).tracks[1];
  await expect.poll(async () => (await audio(page)).source).toContain(finalTrack.id);
  await expect
    .poll(() =>
      page
        .locator('audio')
        .evaluate((a: HTMLAudioElement) => Number.isFinite(a.duration) && a.readyState >= 2),
    )
    .toBe(true);
  // Let the final audio element actually finish so the empty response leaves it stopped.
  await page.locator('audio').evaluate((a: HTMLAudioElement) => {
    a.currentTime = a.duration - 0.1;
  });
  await expect.poll(() => cachedReads).toBe(2);
  await expect.poll(async () => (await audio(page)).paused).toBe(true);
  expect((await savedQueue(page)).tracks.length).toBe(2);
  expect(generationCalls).toEqual([]);
});

test('普通歌单跨页置顶、整单复制并去重，重新读取全部 257 个真实 ID', async ({ page }) => {
  await loginLargeLibrary(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  async function ids(path: string) {
    const result: string[] = [];
    for (const offset of [0, 200]) {
      const response = await page.request.get(path, { params: { limit: 200, offset } });
      expect(response.ok()).toBeTruthy();
      const { items } = await response.json();
      result.push(...items.map((track: { id: string }) => track.id));
    }
    return result;
  }
  const tracks = await ids('/api/v1/tracks?q=跨页测试曲');
  expect(tracks).toHaveLength(257);
  const created = await page.request.post('/api/v1/playlists', {
    headers,
    data: { name: '跨页整理', kind: 'manual' },
  });
  expect(created.ok()).toBeTruthy();
  const { id, version } = await created.json();
  const base = '/api/v1/playlists/' + id;
  let copyBase = '';
  try {
    const appended = await page.request.post(base + '/tracks', {
      headers,
      data: { version, track_ids: tracks },
    });
    expect(appended.ok()).toBeTruthy();
    await section(page, '歌单');
    await page.getByRole('button', { name: '打开歌单 跨页整理' }).click();
    await page.getByLabel('集合更多操作').click();
    await page.getByRole('button', { name: '整理顺序', exact: true }).click();
    const editor = page.getByRole('dialog', { name: '整理顺序' });
    const boxes = editor.getByRole('checkbox');
    await expect(boxes).toHaveCount(257);
    await boxes.last().check();
    await editor.getByRole('button', { name: '置顶' }).click();
    await expect(boxes.first()).toBeChecked();
    await editor.getByRole('button', { name: '保存顺序' }).click();
    await expect(editor).toHaveCount(0);
    const expected = [tracks.at(-1), ...tracks.slice(0, -1)];
    expect(await ids(base + '/tracks')).toEqual(expected);
    await page.locator('#search').fill('跨页测试曲 001');
    await page.locator('#search').press('Enter');
    await expect(page.locator('.track-row')).toHaveCount(1);
    const copy = async () => {
      await page.getByLabel('集合更多操作').click();
      await page.getByRole('button', { name: '添加到其他歌单' }).click();
      const dialog = page.getByRole('dialog', { name: '添加到其他歌单' });
      await expect(dialog.getByRole('button', { name: '跨页整理', exact: true })).toHaveCount(0);
      return dialog;
    };
    const dialog = await copy();
    await dialog.getByRole('button', { name: /新建歌单/ }).click();
    await dialog.getByLabel('歌单名称').fill('跨页副本');
    const creating = page.waitForResponse(
      (response) =>
        response.url().endsWith('/api/v1/playlists') && response.request().method() === 'POST',
    );
    await dialog.getByRole('button', { name: '创建并添加' }).click();
    const saved = await creating;
    copyBase = '/api/v1/playlists/' + (await saved.json()).id;
    expect(saved.request().postDataJSON()).toMatchObject({ source_playlist_id: id });
    expect(await ids(copyBase + '/tracks')).toEqual(expected);
    const append = page.waitForResponse(
      (response) =>
        new URL(response.url()).pathname === copyBase + '/tracks' &&
        response.request().method() === 'POST',
    );
    await (await copy()).getByRole('button', { name: '跨页副本' }).click();
    const appendedCopy = await append;
    expect(appendedCopy.ok()).toBeTruthy();
    expect(appendedCopy.request().postDataJSON()).toMatchObject({ source_playlist_id: id });
    expect(await ids(copyBase + '/tracks')).toEqual(expected);
  } finally {
    if (copyBase) {
      const current = await (await page.request.get(copyBase)).json();
      await page.request.delete(copyBase + '?version=' + current.version, { headers });
    }
    const current = await (await page.request.get(base)).json();
    await page.request.delete(base + '?version=' + current.version, { headers });
  }
});
