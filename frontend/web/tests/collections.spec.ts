import { expect, test, type Page } from '@playwright/test';
import {
  answerConfirmation,
  chooseOption,
  audio,
  captureExperience,
  captureThemes,
  login,
  section,
} from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };
async function tracks(page: Page) {
  return (await (await page.request.get('/api/v1/tracks')).json()).items as {
    id: string;
    title: string;
    play_count: number;
    listened_ms: number;
  }[];
}
async function lists(page: Page) {
  return (await (await page.request.get('/api/v1/playlists')).json()).items as {
    id: string;
    name: string;
    version: number;
    kind: string;
  }[];
}
async function clean(page: Page, prefix: string) {
  for (const list of await lists(page))
    if (list.name.startsWith(prefix) && list.kind !== 'favorites')
      await page.request.delete(`/api/v1/playlists/${list.id}?version=${list.version}`, {
        headers,
      });
}
async function create(page: Page, name: string, smart = false) {
  await section(page, '歌单');
  await page.getByRole('button', { name: '新建歌单' }).click();
  const editor = page.getByRole('dialog', { name: '新建歌单', exact: true });
  await editor.getByLabel('歌单名称', { exact: true }).fill(name);
  if (smart) await chooseOption(editor.getByRole('combobox', { name: '歌单类型' }), 'smart');
  return editor;
}

test('艺人入口、歌曲与专辑交集、播放和手机布局', async ({ page }, info) => {
  await login(page);
  await section(page, '艺人');
  const card = page.getByRole('button', { name: '查看艺人 客席测试', exact: true });
  await expect(card).toContainText('1 张专辑 · 1 首歌曲');
  await card.click();
  await expect(page.getByRole('heading', { name: '客席测试', exact: true })).toBeVisible();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  await expect(page.getByRole('table')).toContainText('晴天测试曲');
  await expect(page.getByRole('table')).not.toContainText('夜晚测试曲');
  await page
    .getByRole('group', { name: '曲库显示方式' })
    .getByRole('button', { name: '专辑', exact: true })
    .click();
  const album = page.getByRole('button', { name: '打开专辑 合成测试专辑', exact: true });
  await expect(album).toContainText('1 首');
  await album.click();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  await page.getByRole('button', { name: '播放专辑', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  await page.screenshot({ path: `../../artifacts/artist-${info.project.name}.png` });
  await page.getByRole('button', { name: '返回 客席测试' }).click();
  await expect(album).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('个人足迹按真实统计显示，读取失败可以重试，窄窗仍能返回足迹和音乐', async ({ page }) => {
  await login(page);
  await page.route(
    '**/api/v1/listening/summary',
    (route) => route.fulfill({ status: 503, json: { detail: 'unavailable' } }),
    { times: 1 },
  );
  const profile = page
    .locator('.sidebar-bottom')
    .getByRole('button', { name: '个人足迹', exact: true });
  await profile.locator('.user-avatar').click();
  await expect(profile).toHaveAttribute('aria-current', 'page');
  const card = page.locator('.ws-footprint');
  const recent = card.getByRole('button', { name: /最近收听/ });
  await expect(card.getByRole('button')).toHaveCount(3);
  await expect(card.locator('button span')).toHaveText(['最近收听', '离线保存', '收听统计']);
  await expect(card.locator('.user-avatar')).toBeVisible();
  await expect(recent.locator('strong')).toHaveText('—');
  const summary = page.waitForResponse('**/api/v1/listening/summary');
  await page.getByRole('alert').getByRole('button', { name: '重试加载' }).click();
  await expect(recent.locator('strong')).toHaveText(
    String((await (await summary).json()).tracks_played),
  );
  await expect(
    page.locator('main').getByRole('button', { name: /歌单|我喜欢|登录设备/ }),
  ).toHaveCount(0);
  await recent.click();
  await expect(page.getByRole('heading', { name: '最近收听' })).toBeVisible();
  await page.goBack();
  await expect(card).toBeVisible();
  await page.setViewportSize({ width: 390, height: 844 });
  await card.getByRole('button', { name: /离线保存/ }).click();
  await expect(page.getByRole('heading', { name: '离线保存' })).toBeVisible();
  await page.getByRole('button', { name: /个人足迹/ }).click();
  await expect(card).toBeVisible();
  await section(page, '歌曲');
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
});

test('我喜欢重连分别恢复歌单目录和歌曲分页', async ({ page }, info) => {
  let lists = 0,
    pages = 0;
  await page.route('**/api/v1/playlists?include_unavailable=true&*', (r) =>
    ++lists === 1 ? r.fulfill({ status: 503, json: { detail: 'unavailable' } }) : r.continue(),
  );
  await page.route('**/api/v1/playlists/*/tracks?*', (r) =>
    ++pages === 1 ? r.fulfill({ status: 503, json: { detail: 'unavailable' } }) : r.continue(),
  );
  await login(page);
  await section(page, '我喜欢');
  const retry = page.getByRole('button', { name: '重新连接', exact: true });
  await expect(retry).toBeVisible();
  expect([lists, pages]).toEqual([1, 0]);
  await captureThemes(page, page.locator('.empty[role="alert"]'), info, 'favorite-error');
  await retry.click();
  await expect.poll(() => [lists, pages]).toEqual([2, 1]);
  await retry.click();
  await expect(page.getByRole('heading', { name: '我喜欢', exact: true })).toBeVisible();
  await expect(retry).toHaveCount(0);
  await expect(
    page.getByText('「我喜欢」暂无可播放的歌曲').or(page.getByRole('table', { name: '歌曲列表' })),
  ).toBeVisible();
  expect([lists, pages]).toEqual([2, 2]);
});

test('默认我喜欢歌单、心形状态与刷新后持久化', async ({ page }) => {
  await login(page);
  const target = (await tracks(page)).find((track) => track.title === '晴天测试曲')!;
  await page.request.put(`/api/v1/tracks/${target.id}/favorite`, {
    headers,
    data: { loved: false },
  });
  await page.getByRole('button', { name: '刷新曲库' }).click();
  await page
    .getByRole('table')
    .getByRole('button', { name: '喜欢 晴天测试曲', exact: true })
    .click();
  await expect(
    page.getByRole('table').getByRole('button', { name: '取消喜欢 晴天测试曲', exact: true }),
  ).toHaveAttribute('aria-pressed', 'true');
  await section(page, '歌单');
  const first = page.locator('.playlist-grid article').first();
  await expect(first.locator('.ws-art-favorite svg')).toBeVisible();
  await first.getByRole('button', { name: '打开歌单 我喜欢', exact: true }).click();
  await expect(page.getByRole('heading', { name: '我喜欢', exact: true })).toBeVisible();
  await expect(page.getByRole('table')).toContainText('晴天测试曲');
  await page.getByLabel('集合更多操作').press('Enter');
  await expect(page.getByRole('button', { name: '删除歌单', exact: true })).toHaveCount(0);
  await page.reload();
  await section(page, '歌曲');
  await expect(page.getByRole('table')).toBeVisible();
  await section(page, '歌单');
  await page.getByRole('button', { name: '打开歌单 我喜欢', exact: true }).click();
  await page
    .getByRole('table')
    .getByRole('button', { name: '取消喜欢 晴天测试曲', exact: true })
    .click();
  await expect(page.getByText('「我喜欢」暂无可播放的歌曲')).toBeVisible();
});

for (const reduced of [false, true]) {
  test(`多选条进退场保留末行和播放控件位置，减少动态效果 ${reduced}`, async ({ page }, info) => {
    await page.emulateMedia({ reducedMotion: reduced ? 'reduce' : 'no-preference' });
    await page.setViewportSize({ width: 900, height: 480 });
    await login(page);
    const frames = await page
      .locator('.track-row')
      .last()
      .evaluate(async (row) => {
        await document.fonts.ready;
        window.scrollTo(0, document.documentElement.scrollHeight);
        await new Promise(requestAnimationFrame);
        const sample = () => {
          const bar = document.querySelector('.track-selection');
          const button = bar?.querySelector('button:last-child');
          const box = bar?.getBoundingClientRect();
          const play = document.querySelector('.player .play-button')!.getBoundingClientRect();
          const player = document.querySelector('.player')!.getBoundingClientRect();
          const last = row.getBoundingClientRect();
          return {
            fixed: [last.x, last.y, last.bottom, play.x, play.y, player.top, scrollY],
            top: box?.top,
            button: button?.getBoundingClientRect().top,
            opacity: bar ? Number(getComputedStyle(bar).opacity) : 0,
            clear: !box || (last.bottom < box.top && box.bottom < player.top),
          };
        };
        const before = sample();
        const record = async () => {
          const values = [];
          const start = performance.now();
          do {
            await new Promise(requestAnimationFrame);
            values.push(sample());
          } while (performance.now() - start < 420);
          return values;
        };
        row.dispatchEvent(new MouseEvent('click', { bubbles: true, ctrlKey: true }));
        const enter = await record();
        document.querySelector<HTMLButtonElement>('.track-selection button:last-child')!.click();
        return { before, enter, exit: await record() };
      });
    await info.attach('selection-frames', {
      body: JSON.stringify(frames),
      contentType: 'application/json',
    });
    expect(frames.before.fixed.at(-1)).toBeGreaterThan(0);
    expect(frames.enter.at(-1)!.opacity).toBe(1);
    expect(frames.exit.at(-1)!.top).toBeUndefined();
    for (const sequence of [frames.enter, frames.exit]) {
      expect(sequence.every((f) => f.clear)).toBeTruthy();
      expect(
        sequence.every((f) => f.fixed.every((v, i) => v === frames.before.fixed[i])),
      ).toBeTruthy();
      const end = sequence.at(-1)!;
      for (const frame of reduced ? sequence : sequence.slice(-3)) expect(frame).toEqual(end);
      if (reduced) continue;
      const shown = sequence.filter((f) => f.top !== undefined);
      if (sequence === frames.exit) shown.reverse();
      for (const edge of ['top', 'button'] as const) {
        const points = shown.map((f) => f[edge]!);
        expect(points[0] - points.at(-1)!).toBeGreaterThan(2);
        expect(points.every((v, i) => !i || v <= points[i - 1])).toBeTruthy();
      }
    }
  });
}

test('普通歌单创建、单曲与多选加入、排序移除和持久化', async ({ page }, info) => {
  await login(page);
  const prefix = `浏览器普通-${info.project.name}`;
  await clean(page, prefix);
  try {
    const editor = await create(page, prefix);
    await editor.getByRole('button', { name: '保存歌单', exact: true }).click();
    await expect(page.getByRole('heading', { name: prefix, exact: true })).toBeVisible();
    const more = page.getByLabel('集合更多操作');
    const remove = page.getByRole('button', { name: '删除歌单', exact: true });
    await expect(remove).toHaveCount(0);
    await more.press('Enter');
    await page.keyboard.press('Tab');
    await expect(page.getByRole('button', { name: '整理顺序' })).toBeFocused();
    await remove.focus();
    await captureThemes(page, page.locator('.collection-menu > div'), info, 'playlist-actions');
    await page.keyboard.press('Enter');
    await answerConfirmation(page, '取消');
    await expect(more).toBeFocused();
    await expect(remove).toHaveCount(0);
    await expect(page.getByRole('heading', { name: prefix, exact: true })).toBeVisible();
    await section(page, '歌曲');
    await expect(page.locator('.track-popover button')).toHaveCount(0);
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).press('Enter');
    const picker = page.getByRole('dialog', { name: '加入歌单', exact: true });
    await page.getByRole('button', { name: '加入歌单', exact: true }).click();
    await picker.getByRole('button', { name: prefix, exact: true }).click();
    await expect(page.locator('[data-sonner-toast][data-front=true]')).toContainText(
      `已加入：${prefix}`,
    );
    await expect(page.locator('.track-popover button')).toHaveCount(0);
    const rows = page.locator('.track-row');
    const before = await rows.first().boundingBox();
    await rows
      .first()
      .locator('.track-title')
      .click({ modifiers: ['Control'] });
    expect(await rows.first().boundingBox()).toEqual(before);
    await rows
      .last()
      .locator('.track-title')
      .click({ modifiers: ['Shift'] });
    const bar = page.getByRole('group', { name: '批量操作' });
    await expect(bar).toContainText('已选 2 首');
    const bounds = (await bar.boundingBox())!;
    expect(bounds.y + bounds.height).toBeLessThan((await page.locator('.player').boundingBox())!.y);
    await captureExperience(page, 'bulk-add');
    await bar.getByRole('button', { name: '加入歌单' }).click();
    await picker.getByRole('button', { name: prefix, exact: true }).click();
    await expect(bar).toHaveCount(0);
    expect(await rows.first().boundingBox()).toEqual(before);
    await section(page, '歌单');
    await page.getByRole('button', { name: `打开歌单 ${prefix}`, exact: true }).click();
    await expect(page.getByRole('table').getByRole('row')).toHaveCount(3);
    await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('晴天测试曲');
    await page.getByRole('button', { name: '歌曲操作 夜晚测试曲', exact: true }).click();
    await page.getByRole('button', { name: '歌单中上移', exact: true }).click();
    await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('夜晚测试曲');
    await expect(page.locator('[data-sonner-toast][data-front=true]')).toContainText(
      '已调整歌单顺序',
    );
    await page.reload();
    await section(page, '歌曲');
    await expect(page.getByRole('table')).toBeVisible();
    await section(page, '歌单');
    await page.getByRole('button', { name: `打开歌单 ${prefix}`, exact: true }).click();
    await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('夜晚测试曲');
    await page.getByRole('button', { name: '歌曲操作 夜晚测试曲', exact: true }).click();
    await page.getByRole('button', { name: '从歌单移除', exact: true }).click();
    await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  } finally {
    await clean(page, prefix);
  }
});

test('歌单搜索跨关键词选歌，右键和更多共用选择范围，批量移除只改当前歌单', async ({
  page,
}, info) => {
  await login(page);
  const prefix = '搜索添加-' + info.project.name;
  await clean(page, prefix);
  try {
    const editor = await create(page, prefix);
    await editor.getByRole('button', { name: '保存歌单' }).click();
    await page.getByRole('button', { name: '添加歌曲', exact: true }).click();
    const search = page.getByRole('dialog', { name: '添加歌曲' });
    await expect(search.getByRole('searchbox')).toBeFocused();
    await search.getByRole('searchbox').fill('晴天');
    await search.getByRole('checkbox', { name: /晴天测试曲/ }).check();
    await search.getByRole('searchbox').fill('夜晚');
    await search.getByRole('checkbox', { name: /夜晚测试曲/ }).check();
    await captureExperience(page, 'playlist-search');
    await search.getByRole('button', { name: '添加 2 首' }).click();
    const rows = page.locator('.track-row');
    await expect(rows).toHaveCount(2);
    await page.getByRole('button', { name: '多选', exact: true }).click();
    await rows.first().getByRole('checkbox').check();
    const bar = page.getByRole('group', { name: '批量操作' });
    await expect(bar).toContainText('已选 1 首');
    await rows.last().locator('.track-title').click({ button: 'right' });
    const menu = page.locator('.track-popover:popover-open');
    await expect(menu).toContainText('夜晚测试曲');
    await expect(menu.getByRole('button', { name: '下一首播放' })).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(bar).toContainText('已选 1 首');
    await rows
      .last()
      .locator('.track-title')
      .click({ modifiers: ['Meta'] });
    await rows.first().locator('.track-title').click({ button: 'right' });
    await expect(menu).toContainText('已选 2 首');
    await expect(menu.getByRole('button', { name: '下一首播放' })).toHaveCount(0);
    const labels = await menu.getByRole('button').allTextContents();
    await page.keyboard.press('Escape');
    await rows
      .last()
      .getByRole('button', { name: /歌曲操作/ })
      .click();
    await expect(menu.getByRole('button')).toHaveText(labels);
    await menu.getByRole('button', { name: '加入歌单' }).click();
    const picker = page.getByRole('dialog', { name: '加入歌单' });
    await expect(picker.getByRole('button', { name: prefix, exact: true })).toHaveCount(0);
    await picker.getByRole('button', { name: /新建歌单/ }).click();
    await picker.getByLabel('歌单名称').fill(prefix + '副本');
    await picker.getByRole('button', { name: '创建并添加' }).click();
    await expect(picker).toHaveCount(0);
    await page.getByRole('button', { name: '多选', exact: true }).click();
    await page.getByRole('checkbox', { name: '全选已加载的歌曲' }).check();
    await captureExperience(page, 'playlist-selection');
    await bar.getByRole('button', { name: '从歌单移除' }).click();
    await expect(rows).toHaveCount(0);
    const copy = (await lists(page)).find((list) => list.name === prefix + '副本')!;
    const saved = await (await page.request.get('/api/v1/playlists/' + copy.id + '/tracks')).json();
    expect(saved.items.map((t: { title: string }) => t.title)).toEqual([
      '晴天测试曲',
      '夜晚测试曲',
    ]);
  } finally {
    await clean(page, prefix);
  }
});

test('可视化规则歌单、实时收藏筛选与编辑任一条件', async ({ page }, info) => {
  await login(page);
  const prefix = `浏览器规则-${info.project.name}`;
  const target = (await tracks(page)).find((track) => track.title === '晴天测试曲')!;
  await page.request.put(`/api/v1/tracks/${target.id}/favorite`, {
    headers,
    data: { loved: true },
  });
  await clean(page, prefix);
  try {
    await page.getByRole('button', { name: '刷新曲库' }).click();
    const editor = await create(page, prefix, true);
    await chooseOption(editor.getByRole('combobox', { name: '条件 1 字段', exact: true }), 'loved');
    await editor.getByRole('button', { name: '添加条件' }).click();
    await chooseOption(
      editor.getByRole('combobox', { name: '条件 2 字段', exact: true }),
      'artist',
    );
    await editor.getByLabel('条件 2 值', { exact: true }).fill('客席');
    await chooseOption(editor.getByRole('combobox', { name: '规则排序' }), 'playCount');
    await chooseOption(editor.getByRole('combobox', { name: '排序方向' }), 'desc');
    await page.screenshot({ path: `../../artifacts/smart-editor-${info.project.name}.png` });
    await editor.getByRole('button', { name: '保存歌单', exact: true }).click();
    await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
    await page
      .getByRole('table')
      .getByRole('button', { name: '取消喜欢 晴天测试曲', exact: true })
      .click();
    await expect(page.getByText('还没有符合规则的歌')).toBeVisible();
    await page.getByLabel('集合更多操作').click();
    await page.getByRole('button', { name: '编辑歌单', exact: true }).click();
    const edit = page.getByRole('dialog', { name: '编辑歌单', exact: true });
    await chooseOption(edit.getByRole('combobox', { name: '条件匹配方式' }), 'any');
    await chooseOption(edit.getByRole('combobox', { name: '条件 2 字段', exact: true }), 'title');
    await edit.getByLabel('条件 2 值', { exact: true }).fill('夜晚');
    await edit.getByRole('button', { name: '保存歌单', exact: true }).click();
    await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
    await expect(page.getByRole('table')).toContainText('夜晚测试曲');
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
  } finally {
    await clean(page, prefix);
    await page.request.put(`/api/v1/tracks/${target.id}/favorite`, {
      headers,
      data: { loved: false },
    });
  }
});

test('下一首插入、队列上移下移保持当前播放', async ({ page }) => {
  await login(page);
  const firstTitle = (await tracks(page))[0].title;
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
  const before = await audio(page);
  await page.getByRole('button', { name: '歌曲操作 夜晚测试曲', exact: true }).click();
  await page.getByRole('button', { name: '下一首播放', exact: true }).click();
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  const queue = page.getByRole('complementary', { name: '播放队列', exact: true });
  await expect(queue.getByRole('listitem')).toHaveCount(3);
  await expect(queue.getByRole('listitem').nth(1)).toContainText('夜晚测试曲');
  await captureExperience(page, 'music-queue');
  await expect(queue.getByRole('button', { name: /上移队列|下移队列/ })).toHaveCount(6);
  await expect(queue.getByRole('button', { name: '上移队列第 1 首', exact: true })).toBeDisabled();
  await expect(queue.getByRole('button', { name: '下移队列第 3 首', exact: true })).toBeDisabled();
  await queue.getByRole('button', { name: '下移队列第 1 首', exact: true }).click();
  await expect(queue.getByRole('listitem').nth(1)).toContainText(firstTitle);
  await queue.getByRole('button', { name: '下移队列第 2 首', exact: true }).click();
  await expect(queue.getByRole('listitem').last()).toContainText(firstTitle);
  await expect(queue.locator('li.selected')).toContainText(firstTitle);
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).time).toBeGreaterThanOrEqual(before.time);
  expect((await audio(page)).paused).toBe(false);
  const up = queue.getByRole('button', { name: '上移队列第 3 首', exact: true });
  await up.focus();
  await page.keyboard.press('Enter');
  await expect(queue.getByRole('listitem').nth(1)).toContainText(firstTitle);
  await queue.getByRole('button', { name: '上移队列第 2 首', exact: true }).click();
  await expect(queue.getByRole('listitem').first()).toContainText(firstTitle);
  await expect(queue.locator('li.selected')).toContainText(firstTitle);
  await expect(queue.getByRole('button', { name: '上移队列第 1 首', exact: true })).toBeDisabled();
  await expect(queue.getByRole('button', { name: '下移队列第 3 首', exact: true })).toBeDisabled();
  await queue.getByRole('button', { name: '关闭队列' }).click();
  await page.getByRole('button', { name: '下一首', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).not.toBe(before.source);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('长队列上移下移、首尾禁用与暂停状态', async ({ page }, info) => {
  await login(page);
  const firstTitle = (await tracks(page))[0].title;
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const before = await audio(page);
  for (let i = 0; i < 16; i++) {
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
    await page.getByRole('button', { name: '将 晴天测试曲 加入队列', exact: true }).click();
  }
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  const queue = page.getByRole('complementary', { name: '播放队列', exact: true });
  await expect(queue.getByRole('listitem')).toHaveCount(18);
  await expect(queue.getByRole('button', { name: '上移队列第 1 首', exact: true })).toBeDisabled();
  await expect(queue.getByRole('button', { name: '下移队列第 18 首', exact: true })).toBeDisabled();
  await queue.getByRole('button', { name: '下移队列第 1 首', exact: true }).click();
  await expect(queue.getByRole('listitem').nth(1)).toContainText(firstTitle);
  await expect(queue.locator('li.selected')).toContainText(firstTitle);
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).time).toBe(before.time);
  expect((await audio(page)).paused).toBe(true);
  await queue.getByRole('button', { name: '上移队列第 2 首', exact: true }).click();
  await expect(queue.getByRole('listitem').first()).toContainText(firstTitle);
  const current = queue.locator('li[aria-current="true"] .track-title');
  await current.press('End');
  await expect(current).not.toBeInViewport();
  const locate = queue.getByRole('button', { name: '定位当前', exact: true });
  await expect(locate).toBeInViewport({ ratio: 1 });
  await locate.click();
  await expect(current).toBeFocused();
  await expect(current).toBeInViewport({ ratio: 1 });
  expect(await audio(page)).toEqual(before);
  await page.screenshot({ path: `../../artifacts/queue-reorder-${info.project.name}.png` });
  if (info.project.name === 'mobile') {
    // The queue fills the phone screen, so its own close button is the way out.
    await queue.getByRole('button', { name: '关闭队列' }).click();
  } else {
    const scrim = page.getByRole('button', { name: '关闭播放队列', exact: true });
    await scrim.click({ position: { x: 24, y: 240 } });
  }
  await expect(queue).toHaveCount(0);
});

test('实际收听累计、一次计数、暂停跳转不增加与收听视图', async ({ page }, info) => {
  await login(page);
  const target = (await tracks(page)).find((track) => track.title === '夜晚测试曲')!;
  await page.getByRole('button', { name: '播放 夜晚测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time, { timeout: 12000 }).toBeGreaterThan(6.3);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  await expect
    .poll(
      async () => (await (await page.request.get(`/api/v1/tracks/${target.id}`)).json()).play_count,
    )
    .toBe(target.play_count + 1);
  const heard = await (await page.request.get(`/api/v1/tracks/${target.id}`)).json();
  expect(heard.listened_ms - target.listened_ms).toBeGreaterThan(5500);
  expect(heard.listened_ms - target.listened_ms).toBeLessThan(9000);
  await page.getByLabel('播放进度').focus();
  await page.getByLabel('播放进度').press('Home');
  for (let step = 0; step < 80; step++) await page.getByLabel('播放进度').press('ArrowRight');
  const after = await (await page.request.get(`/api/v1/tracks/${target.id}`)).json();
  expect(after.listened_ms).toBe(heard.listened_ms);
  expect(after.play_count).toBe(heard.play_count);
  await section(page, '最近收听');
  await expect(page.getByRole('heading', { name: '最近收听', exact: true })).toBeVisible();
  await expect(page.getByRole('table')).toContainText('夜晚测试曲');
  await section(page, '收听统计');
  await expect(page.getByRole('heading', { name: '收听统计' })).toBeVisible();
  await expect(page.getByLabel('收听统计')).toBeVisible();
  await page.screenshot({ path: `../../artifacts/listening-${info.project.name}.png` });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  // Replaying the final queue entry must create a new listening session.
  await section(page, '歌曲');
  const lastRow = page.locator('.track-row').last();
  await expect(lastRow).toBeVisible();
  const finalID = (await lastRow.getAttribute('data-browse-id'))!;
  const sessions = new Set<string>();
  page.on('request', (request) => {
    if (!request.url().endsWith('/api/v1/listening') || request.method() !== 'POST') return;
    const payload = request.postDataJSON();
    if (payload.track_id === finalID && payload.listened_ms === 0) sessions.add(payload.session_id);
  });
  await lastRow.getByRole('button', { name: /^播放 / }).click();
  await expect
    .poll(async () => {
      const state = await audio(page);
      return !state.paused && state.source.includes(finalID) && state.time > 0.2;
    })
    .toBe(true);
  await expect.poll(() => sessions.size).toBe(1);
  await page.getByLabel('播放进度').focus();
  await page.getByLabel('播放进度').press('End');
  await expect.poll(async () => (await audio(page)).ended).toBe(true);
  await page.getByRole('button', { name: '播放', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
  await expect.poll(() => sessions.size).toBe(2);
});

test('浏览器返回和前进保留曲库工作区', async ({ page }) => {
  await login(page);
  await section(page, '专辑');
  const albums = page.getByRole('button', { name: /^打开专辑/ });
  await albums.first().click();
  await expect(page).toHaveURL(/[?&]album=/);
  await page.goBack();
  await expect(albums.first()).toBeVisible();
  await page.goForward();
  await expect(page).toHaveURL(/[?&]album=/);
  await expect(page.locator('.library.is-album')).toBeVisible();
});

test('播客加载失败提供重试，成功空列表才显示空状态', async ({ page }) => {
  await login(page);
  const rawDetail = 'Upstream database at internal-host:5432 gave an unexpected response';
  await page.route('**/api/v1/podcasts?followed=true', (route) =>
    route.fulfill({ status: 500, json: { detail: rawDetail } }),
  );
  await section(page, '播客');
  const station = page.locator('.podcasts-page');
  await expect(station.getByRole('alert')).toContainText('订阅列表未能加载');
  await expect(station.getByRole('alert')).not.toContainText(rawDetail);
  await expect(station.locator('.podcasts-empty-state')).toHaveCount(0);
  await page.unroute('**/api/v1/podcasts?followed=true');
  await station.getByRole('button', { name: '重试', exact: true }).click();
  await expect(station.getByRole('alert')).toHaveCount(0);
  await expect(station.locator('.podcasts-empty-state')).toBeVisible();
});

test('提交搜索和专辑详情加载各写入一条历史', async ({ page }) => {
  await login(page);
  const initialUrl = page.url();
  const historyLength = () => page.evaluate(() => history.length);
  const initialLength = await historyLength();
  await page.getByRole('searchbox', { name: '搜索曲库', exact: true }).fill('晴天');
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await expect(page).toHaveURL(/[?&]q=/);
  await expect(page.getByRole('table')).toContainText('晴天测试曲');
  expect(await historyLength()).toBe(initialLength + 1);
  const searchUrl = page.url();

  let release!: () => void;
  const pending = new Promise<void>((resolve) => {
    release = resolve;
  });
  const albumDetails = /\/api\/v1\/albums\/[^?]+\?include_unavailable=true$/;
  await page.route(
    albumDetails,
    async (route) => {
      const response = await route.fetch();
      await pending;
      await route.fulfill({ response });
    },
    { times: 1 },
  );
  const fetched = page.waitForResponse(albumDetails);
  try {
    await page.getByRole('button', { name: '查看所属专辑 合成测试专辑', exact: true }).click();
    await expect(page).toHaveURL(/[?&]album=/);
    expect(await historyLength()).toBe(initialLength + 2);
  } finally {
    release();
  }
  expect((await fetched).ok()).toBe(true);
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(3);
  expect(await historyLength()).toBe(initialLength + 2);
  await page.goBack();
  await expect(page).toHaveURL(searchUrl);
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  await page.goBack();
  await expect(page).toHaveURL(initialUrl);
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(3);
});
