import { expect } from '@playwright/test';
import { audio, chooseOption, login, section, test } from './helpers';

test('歌曲行非按钮区域也可以直接播放', async ({ page }) => {
  await login(page);
  const row = page.getByRole('table').getByRole('row').filter({ hasText: '晴天测试曲' }).first();
  await expect(row).not.toHaveAttribute('aria-current', 'true');
  await row.locator('.track-number').click();
  await expect(row).toHaveAttribute('aria-current', 'true');
  await expect(
    page.getByRole('region', { name: '音乐播放器', exact: true }).getByRole('button', {
      name: '暂停',
      exact: true,
    }),
  ).toBeVisible();
});

test('歌曲菜单图标与文字对齐，深浅色及窄屏保持控件可达', async ({ page }, info) => {
  await login(page);
  for (const theme of ['light', 'dark']) {
    await page.evaluate(
      (value) =>
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value })),
      theme,
    );
    const actions = page.getByRole('table').getByRole('row').nth(1).locator('.track-actions');
    const centers = await actions.getByRole('button').evaluateAll((buttons) =>
      buttons.map((button) => {
        const box = button.getBoundingClientRect();
        return { y: box.y + box.height / 2, width: box.width, height: box.height };
      }),
    );
    expect(Math.abs(centers[0].y - centers[1].y)).toBeLessThanOrEqual(1);
    expect(centers[0].width).toBe(centers[1].width);
    expect(centers[0].height).toBe(centers[1].height);
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
    const menu = page.getByRole('group', { name: '操作 晴天测试曲', exact: true });
    const menuButtons = menu.locator(':scope > button');
    await expect(menuButtons.first()).toBeVisible();
    const alignment = await menuButtons.evaluateAll((buttons) =>
      buttons.map((button) => {
        const icon = button.querySelector('svg')!.getBoundingClientRect();
        const text = button.querySelector('span')!.getBoundingClientRect();
        return {
          iconX: icon.x,
          textX: text.x,
          centerOffset: Math.abs(icon.y + icon.height / 2 - text.y - text.height / 2),
        };
      }),
    );
    expect(new Set(alignment.map((item) => item.iconX)).size).toBe(1);
    expect(new Set(alignment.map((item) => item.textX)).size).toBe(1);
    expect(alignment.every((item) => item.centerOffset <= 1)).toBe(true);
    const viewport = page.viewportSize()!;
    await expect
      .poll(async () => {
        const bounds = await menu.boundingBox();
        return (
          bounds &&
          bounds.x >= 0 &&
          bounds.y >= 0 &&
          bounds.x + bounds.width <= viewport.width &&
          bounds.y + bounds.height <= viewport.height
        );
      })
      .toBe(true);
    await page.screenshot({
      path: `../../artifacts/song-actions-${theme}-${info.project.name}.png`,
    });
    await page.keyboard.press('Escape');
  }
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('从艺人歌曲打开完整所属专辑，清除艺人与搜索限制', async ({ page }) => {
  await login(page);
  await section(page, '艺人');
  await page.getByRole('button', { name: '查看艺人 客席测试', exact: true }).click();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  const target = (await (await page.request.get('/api/v1/tracks')).json()).items.find(
    (track: { title: string }) => track.title === '晴天测试曲',
  );
  const request = page.waitForRequest((item) => item.url().includes(`/albums/${target.album_id}?`));
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '查看所属专辑', exact: true }).click();
  await request;
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(3);
  await expect(page.getByRole('table')).toContainText('夜晚测试曲');
  await section(page, '主页');
  await page.locator('.sidebar .music-entry').click();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '返回专辑', exact: false })).toBeVisible();
  await page.getByRole('button', { name: '返回专辑', exact: false }).click();
  await expect(page.getByRole('heading', { name: '客席测试', exact: true })).toBeVisible();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
});

test('播放页点击专辑名后继续播放，队列和进度不重置', async ({ page }, info) => {
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.5);
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
  await expect(dialog).toHaveAttribute('data-panel', 'cover');
  const before = await audio(page);
  await dialog.getByRole('button', { name: '查看所属专辑 合成测试专辑', exact: true }).click();
  await expect(dialog).not.toBeVisible();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(before.time);
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).paused).toBe(false);
  await page.screenshot({ path: `../../artifacts/song-album-${info.project.name}.png` });
  await page.getByRole('button', { name: '返回播放', exact: false }).click();
  await expect(dialog).toBeVisible();
  await expect(dialog).toHaveAttribute('data-panel', 'cover');
  expect((await audio(page)).source).toBe(before.source);
  await dialog.getByRole('button', { name: '收起全屏播放', exact: true }).click();
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  await expect(
    page.getByRole('complementary', { name: '播放队列', exact: true }).getByRole('listitem'),
  ).toHaveCount(2);
});

test('底栏艺人和专辑可从设置跳转及返回，保持当前播放', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
  const bar = page.getByRole('region', { name: '音乐播放器', exact: true });
  const before = await audio(page);
  await section(page, '管理中心');
  const artist = bar.getByRole('button', { name: '查看艺人 撒野测试', exact: true });
  await artist.click();
  await expect(page.getByRole('heading', { name: '撒野测试', exact: true })).toBeVisible();
  await page.getByRole('button', { name: /返回\s*管理中心/ }).click();
  await expect(page.getByRole('heading', { name: '管理中心', exact: true })).toBeVisible();
  const album = bar.getByRole('button', { name: '查看所属专辑 合成测试专辑', exact: true });
  await album.click();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(before.time);
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: /返回\s*管理中心/ }).click();
  await section(page, '个人设置');
  await album.click();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  await page.getByRole('button', { name: /返回\s*个人设置/ }).click();
  await expect(page.getByRole('heading', { name: '个人设置', exact: true })).toBeVisible();
  await album.click();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  for (const theme of ['light', 'dark']) {
    await page.evaluate(
      (value) =>
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value })),
      theme,
    );
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({
      path: `../../artifacts/album-player-${info.project.name}-${theme}.png`,
    });
  }
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await bar.getByRole('button', { name: '播放队列', exact: true }).click();
  await expect(
    page.getByRole('complementary', { name: '播放队列', exact: true }).getByRole('listitem'),
  ).toHaveCount(2);
});

test('专辑不可用时保留当前页面，可重试打开', async ({ page }, info) => {
  await login(page);
  const target = (await (await page.request.get('/api/v1/tracks')).json()).items[0];
  // The app fetches album details with `?include_unavailable=true`; the glob
  // must cover the query string to intercept the request.
  const route = `**/api/v1/albums/${target.album_id}?*`;
  await page.route(route, (request) =>
    request.fulfill({ status: 404, json: { detail: 'album_not_found' } }),
  );
  if (info.project.name === 'desktop') {
    await page
      .getByRole('table')
      .getByRole('button', { name: '查看所属专辑 合成测试专辑', exact: true })
      .first()
      .click();
  } else {
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
    await page.getByRole('button', { name: '查看所属专辑', exact: true }).click();
  }
  await expect(page.locator('[data-sonner-toast][data-front=true]')).toContainText(
    '所属专辑已变化或不可用',
  );
  await expect(page.getByRole('tab', { name: '歌曲', exact: true, selected: true })).toBeVisible();
  await page.unroute(route);
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '查看所属专辑', exact: true }).click();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '播放专辑', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await page.route(route, (request) =>
    request.fulfill({ status: 404, json: { detail: 'album_not_found' } }),
  );
  const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await dialog.getByRole('button', { name: '查看所属专辑 合成测试专辑', exact: true }).click();
  await expect(
    page.getByRole('status').filter({ hasText: '所属专辑已变化或不可用' }).first(),
  ).toBeVisible();
  await expect(dialog).toBeVisible();
});

test('一级入口在权限变动和注销后忘记搜索与选中歌曲', async ({ page }) => {
  await login(page);
  const music = page.locator('.sidebar .music-entry');
  const search = page.getByLabel('搜索曲库');
  await search.fill('晴天');
  await search.press('Enter');
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  await page
    .locator('.track-row')
    .first()
    .click({ modifiers: ['Control'] });
  await section(page, '主页');
  await page.getByRole('button', { name: '收听排行', exact: true }).click();
  await music.click();
  await expect(search).toHaveValue('晴天');
  await expect(page.locator('.track-row input[type=checkbox]')).toBeChecked();
  await section(page, '主页');
  await expect(page.getByRole('button', { name: '收听排行', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  await page.evaluate(() => window.dispatchEvent(new Event('wildstring:library-access-changed')));
  await music.click();
  await expect(page.getByRole('tab', { name: '专辑', exact: true })).toHaveAttribute(
    'aria-selected',
    'true',
  );
  await section(page, '歌曲');
  await expect(search).toHaveValue('');
  await expect(page.locator('.track-row input[type=checkbox]')).toHaveCount(0);
  await search.fill('夜晚');
  await search.press('Enter');
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  await page
    .getByRole('button', { name: '退出登录', exact: true })
    .filter({ visible: true })
    .click();
  await expect(page.getByLabel('账号', { exact: true })).toBeVisible();
  await page.getByLabel('账号', { exact: true }).fill('admin');
  await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
  await page.getByRole('button', { name: '进入曲库' }).click();
  await expect(search).toHaveValue('');
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(3);
  await page.goBack();
  await expect(search).toHaveValue('');
});

test('窄窗下拉重选音乐返回根页', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const picker = page.locator('.ws-select.mobile-section');
  await chooseOption(picker, 'music');
  await expect(page.getByRole('tab', { name: '专辑', exact: true })).toHaveAttribute(
    'aria-selected',
    'true',
  );
});
