import { expect } from '@playwright/test';
import {
  test,
  assertLayoutInvariants,
  expectRenderedTheme,
  expectSelectArrow,
  chooseOption,
  expectSidebarAligned,
  waitForEntrance,
  login,
  section,
  readingModel,
  newTestShelf,
  personalCategory,
  leaveSettings,
  manageTab,
} from './helpers';

test('手机登录时外观选择器显示当前值和箭头', async ({ page }, info) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/');
  const appearance = page.getByRole('combobox', { name: '外观模式' });
  for (const theme of ['dark', 'light'] as const) {
    await expectSelectArrow(appearance);
    await chooseOption(appearance, theme);
    await expectRenderedTheme(page, theme);
    await expect(appearance).toHaveAttribute('data-value', theme);
    await assertLayoutInvariants(page);
    await page.screenshot({
      path: info.outputPath(`login-390-${theme}.png`),
      animations: 'disabled',
    });
  }
});

test('合成库逐页检查可见工具栏与页面边界', async ({ page }, info) => {
  await login(page);
  const library = await newTestShelf(page);
  await newTestShelf(page);
  const uploaded = await page.request.post('/api/v1/books', {
    headers: { 'X-Wildstring-Client': 'web' },
    multipart: {
      library_id: library,
      file: {
        name: '海边来信.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n沿海。\n第二章\n晚风。'),
      },
    },
  });
  expect(uploaded.ok()).toBeTruthy();
  const cleanModel = await readingModel(page);
  async function review(name: string) {
    await test.step(name, async () => {
      await expect(page.locator('.app-shell')).toBeVisible();
      await expect(page.getByRole('main')).toBeVisible();
      const pending = page.locator('main [role=status]:visible').filter({
        hasText: /^(?:正在)?(?:加载|打开|读取|载入|拉取)/,
      });
      await expect(pending).toHaveCount(0);
      await expect(
        page.locator(
          'main [aria-busy=true]:visible,.bookshelf-loading:visible,.podcasts-loading:visible,.home-loading:visible,.album-view-skeleton:visible',
        ),
      ).toHaveCount(0);
      if (name === '书架')
        await expect(page.getByText('海边来信', { exact: true }).first()).toBeVisible();
      if (name === 'AI 助手') await expect(page.locator('.assistant-composer')).toBeVisible();
      for (const width of [1440, 930]) {
        await page.setViewportSize({ width, height: 850 });
        for (const theme of ['light', 'dark'] as const) {
          await page.emulateMedia({ colorScheme: theme });
          await expectRenderedTheme(page, theme);
          await expectSidebarAligned(page);
          await expect(pending).toHaveCount(0);
          await assertLayoutInvariants(page);
          await page.screenshot({
            path: info.outputPath(name + '-' + width + '-' + theme + '.png'),
            animations: 'disabled',
          });
        }
        if (name === '歌曲') {
          const row = page.getByRole('table', { name: '歌曲列表' }).getByRole('row').nth(1);
          const more = row.locator('.track-more');
          const before = await row.boundingBox();
          await more.press('Enter');
          const popup = row.locator('.track-popover');
          const actions = popup.getByRole('button', { disabled: false });
          await expect(actions.first()).toBeFocused();
          await waitForEntrance(popup);
          await assertLayoutInvariants(page);
          await page.keyboard.press('End');
          await expect(actions.last()).toBeFocused();
          await page.keyboard.press('Escape');
          await expect(more).toBeFocused();
          expect(await row.boundingBox()).toEqual(before);
        }
      }
    });
  }
  try {
    for (const name of [
      '书架',
      '播客',
      '主页',
      '歌曲',
      '专辑',
      '艺人',
      '歌单',
      '我喜欢',
      '个人足迹',
      '最近收听',
      '收听统计',
      '离线保存',
      'AI 助手',
      '待核对资料',
      '待审 AI 草案',
      '目录整理与补全',
      '个人设置',
    ]) {
      await section(page, name);
      await review(name);
    }
    for (const id of ['appearance', 'playback', 'downloads', 'assistant', 'display', 'about']) {
      await personalCategory(page, id);
      await review(id);
    }
    await leaveSettings(page);
    for (const name of [
      '概览',
      '歌曲信息',
      '导入与整理',
      '存储与曲库',
      '当前音乐库设置',
      '节目管理',
      '播客目录搜索',
      '下载管理',
      '书目',
      '书目来源',
      'AI 服务',
      '用户',
      '存储与成员',
      '任务记录',
      '转码与缓存',
      '算力节点',
    ]) {
      await manageTab(page, name);
      await review(name);
    }
  } finally {
    await cleanModel();
  }
});

test('手机竖屏与横屏顶栏、下拉栏和紧凑播放栏几何检查', async ({ page }, info) => {
  await login(page);
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await page.setViewportSize({ width: 390, height: 844 });
    await expectRenderedTheme(page, theme);
    const mobileSection = page.locator('.ws-select.mobile-section');
    await expect(mobileSection).toBeVisible();
    const portraitMetrics = await mobileSection.evaluate((el) => ({
      display: getComputedStyle(el).display,
      height: el.getBoundingClientRect().height,
    }));
    expect(['flex', 'inline-flex']).toContain(portraitMetrics.display);
    expect(portraitMetrics.height).toBeLessThanOrEqual(48);
    await expectSelectArrow(mobileSection);
    await expect(page.locator('.player')).toHaveCSS('height', '64px');
    const playStyle = await page
      .locator('.play-button')
      .first()
      .evaluate((el) => ({
        boxShadow: getComputedStyle(el).boxShadow,
        filter: getComputedStyle(el).filter,
      }));
    expect(playStyle).toEqual({ boxShadow: 'none', filter: 'none' });
    await assertLayoutInvariants(page);
    await page.screenshot({
      path: info.outputPath(`mobile-portrait-${theme}.png`),
      animations: 'disabled',
    });

    await page.setViewportSize({ width: 740, height: 360 });
    await expectRenderedTheme(page, theme);
    const landscapeMetrics = await page.evaluate(() => {
      const topbar = document.querySelector('.topbar')!.getBoundingClientRect();
      const player = document.querySelector('.player')!.getBoundingClientRect();
      return { topbarHeight: topbar.height, playerHeight: player.height };
    });
    expect(landscapeMetrics.topbarHeight).toBeLessThanOrEqual(64);
    expect(landscapeMetrics.playerHeight).toBe(64);
    expect(
      360 - landscapeMetrics.topbarHeight - landscapeMetrics.playerHeight,
    ).toBeGreaterThanOrEqual(200);
    await assertLayoutInvariants(page);
    await page.screenshot({
      path: info.outputPath(`mobile-landscape-${theme}.png`),
      animations: 'disabled',
    });
  }
});
