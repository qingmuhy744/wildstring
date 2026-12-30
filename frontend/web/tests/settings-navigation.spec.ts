import { expect, type Locator } from '@playwright/test';
import packageInfo from '../package.json' with { type: 'json' };
import {
  chooseOption,
  inspectOptions,
  audio,
  captureThemes,
  login,
  section,
  personalCategory,
  leaveSettings,
  manageTab,
  test,
} from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };

async function sampleNavigation(control: Locator) {
  const sampling = await control.evaluateHandle((node) => {
    const back = node.closest('.settings-center')!.querySelector('.settings-back')!;
    const frames: number[][] = [];
    let id: number;
    function sample() {
      frames.push(
        [back, node].flatMap((item) => {
          const { left, top, right, bottom } = item.getBoundingClientRect();
          return [left, top, right, bottom];
        }),
      );
      id = requestAnimationFrame(sample);
    }
    sample();
    return () => {
      cancelAnimationFrame(id);
      return frames;
    };
  });
  return async () => {
    const frames = await sampling.evaluate(async (stop) => {
      await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      return stop();
    });
    for (const frame of frames) expect(frame).toEqual(frames[0]);
  };
}

test('管理中心首次直达概览，跨窗口宽度保留子页并一次返回', async ({ page }, info) => {
  await login(page);
  await section(page, '专辑');
  const current = page.locator('.sidebar [aria-current="page"]');
  await section(page, '管理中心');
  await expect(current).toHaveAccessibleName('管理中心');
  const center = page.getByRole('region', { name: '管理中心', exact: true });
  const categories = center.getByRole('navigation', { name: '设置分类' });
  const picker = center.getByRole('combobox', { name: '设置分类' });
  const back = center.getByRole('button', { name: '返回', exact: true });
  await expect(center.getByRole('region', { name: '曲库概览' })).toBeVisible();
  await expect(categories.getByRole('button')).toHaveText([
    '媒体库',
    'AI 与数据源',
    '算力与任务',
    '成员与权限',
    '服务器',
  ]);
  const media = center.getByRole('combobox', { name: '管理内容' });
  await expect(media).toHaveAttribute('data-value', 'music');
  await inspectOptions(media, async (options) => {
    await expect(options).toHaveText(['音乐库与导入', '书架与回收站', '播客库与下载资源']);
  });
  await expect(categories.getByRole('button', { name: '媒体库' })).toHaveAttribute(
    'aria-current',
    'page',
  );
  await captureThemes(page, center.locator('header').first(), info, '管理概览', { viewport: true });
  const tabs = center.getByRole('tablist', { name: '管理分类' });
  await tabs.getByRole('tab', { name: '概览' }).press('End');
  const last = tabs.getByRole('tab', { name: '当前音乐库设置', selected: true });
  for (const width of [820, 390, 1360]) {
    await page.setViewportSize({ width, height: 900 });
    await expect(last).toBeInViewport({ ratio: 1 });
  }
  const sources = categories.getByRole('button', { name: 'AI 与数据源' });
  const checkDesktop = await sampleNavigation(sources);
  await sources.focus();
  await page.keyboard.press('Enter');
  await expect(sources).toHaveAttribute('aria-current', 'page');
  await expect(sources).toBeFocused();
  await expect(tabs.getByRole('tab')).toHaveText([
    'AI 服务',
    '音乐数据源',
    '书目来源',
    '播客目录搜索',
  ]);
  await center.getByRole('tab', { name: 'AI 服务', exact: true }).click();
  const models = center.getByRole('heading', { name: '模型连接', exact: true });
  await expect(models).toBeVisible();
  await checkDesktop();
  await expect(current).toHaveAccessibleName('管理中心');
  for (const width of [900, 720]) {
    await page.setViewportSize({ width, height: 720 });
    await expect(models).toBeVisible();
    await captureThemes(page, center.locator('header').first(), info, '管理子页-' + width, {
      viewport: true,
    });
  }
  await expect(categories).toBeHidden();
  await expect(picker).toHaveAttribute('data-value', 'sources');
  const checkNarrow = await sampleNavigation(picker);
  await picker.press('Enter');
  await expect(page.getByRole('option', { name: 'AI 与数据源' })).toBeFocused();
  await page.keyboard.press('Home');
  await expect(page.getByRole('option', { name: '媒体库' })).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(picker).toHaveAttribute('data-value', 'media');
  await expect(picker).toBeFocused();
  await expect(center.getByRole('region', { name: '曲库概览' })).toBeVisible();
  await checkNarrow();
  await chooseOption(picker, { label: 'AI 与数据源' });
  await center.getByRole('tab', { name: 'AI 服务', exact: true }).click();
  await back.click();
  await expect(center).toBeHidden();
  await page.setViewportSize({ width: 1360, height: 900 });
  await expect(current).toHaveAccessibleName('音乐');
  await expect(page.getByRole('tab', { name: '专辑', selected: true, exact: true })).toBeVisible();
  await page.reload();
  await section(page, '管理中心');
  await expect(models).toBeVisible();
  await page.goBack();
  await expect(current).toHaveAccessibleName('音乐');
  await expect(page.getByRole('tab', { name: '专辑', selected: true, exact: true })).toBeVisible();
  await page.goForward();
  await expect(models).toBeVisible();
});

test('管理权限收回后从已记住的子页回到可用内容', async ({ page }) => {
  await login(page);
  await manageTab(page, 'AI 服务');
  await expect(page.getByRole('heading', { name: '模型连接', exact: true })).toBeVisible();
  await page.route('**/api/v1/auth/status', async (route) => {
    const response = await route.fetch();
    const status = await response.json();
    status.user.profile = 'user';
    await route.fulfill({ response, json: status });
  });
  await page.reload();
  await expect(page.getByRole('region', { name: '曲库概览' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'AI 与数据源' })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '服务器', exact: true })).toHaveCount(0);
  await manageTab(page, '任务记录');
  await expect(page.getByRole('tablist', { name: '管理分类' }).getByRole('tab')).toHaveText([
    '任务记录',
  ]);
  await page.route('**/api/v1/sharing', async (route) => {
    const response = await route.fetch();
    const sharing = await response.json();
    for (const space of sharing.spaces) space.role = 'viewer';
    await route.fulfill({ response, json: sharing });
  });
  await page.reload();
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  await expect(page.getByRole('heading', { name: '管理中心' })).toHaveCount(0);
});

test('个人设置直达分类、窄屏切换、记忆位置与一次返回', async ({ page }, info) => {
  await login(page);
  await section(page, '歌曲');
  await section(page, '个人设置');
  const current = page.locator('.sidebar [aria-current="page"]');
  await expect(current).toHaveAccessibleName('个人设置');
  const center = page.getByRole('region', { name: '个人设置', exact: true });
  const categories = center.getByRole('navigation', { name: '设置分类' });
  const picker = center.getByRole('combobox', { name: '设置分类' });
  await expect(categories.getByRole('button', { name: '账号与安全' })).toHaveAttribute(
    'aria-current',
    'page',
  );
  const display = categories.getByRole('button', { name: '内容显示' });
  const stable = await sampleNavigation(display);
  await display.click();
  await expect(display).toBeFocused();
  await expect(center.getByRole('switch').first()).toBeVisible();
  await expect(center.getByRole('status')).toHaveCount(0);
  await expect(center.getByRole('heading', { name: '我的投稿' })).toHaveCount(0);
  await expect(center.getByRole('button', { name: '库成员' })).toHaveCount(0);
  await stable();
  for (const width of [1360, 900, 720]) {
    await page.setViewportSize({ width, height: 850 });
    await captureThemes(page, center.locator('header').first(), info, '个人设置-' + width, {
      viewport: true,
    });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
  }
  await expect(categories).toBeHidden();
  await expect(picker).toHaveAttribute('data-value', 'display');
  const narrow = await sampleNavigation(picker);
  await chooseOption(picker, 'appearance');
  await expect(center.getByRole('combobox', { name: '歌曲列表大小' })).toBeVisible();
  await narrow();
  await leaveSettings(page);
  await page.setViewportSize({ width: 1360, height: 900 });
  await expect(current).toHaveAccessibleName('音乐');
  await expect(page.getByRole('tab', { name: '歌曲', selected: true, exact: true })).toBeVisible();
  await section(page, '个人设置');
  await expect(categories.getByRole('button', { name: '外观与语言' })).toHaveAttribute(
    'aria-current',
    'page',
  );
  await page.reload();
  await expect(center.getByRole('combobox', { name: '歌曲列表大小' })).toBeVisible();
  await page.goBack();
  await expect(current).toHaveAccessibleName('音乐');
  await expect(page.getByRole('tab', { name: '歌曲', selected: true, exact: true })).toBeVisible();
  await page.goForward();
  await expect(center.getByRole('combobox', { name: '歌曲列表大小' })).toBeVisible();
});

test('服务器设置卡片有留白，转码字段在窄屏和明暗主题下保持对齐', async ({ page }, info) => {
  await login(page);
  await manageTab(page, '转码与缓存');
  const card = page.getByRole('form', { name: 'AAC 转码设置', exact: true });
  await expect(card.getByRole('button', { name: '保存转码设置' })).toBeEnabled();
  const widths = info.project.name === 'desktop' ? [1360, 820] : [393, 320];
  for (const width of widths) {
    await page.setViewportSize({ width, height: 900 });
    for (const theme of ['light', 'dark']) {
      await page.evaluate((value) => (document.documentElement.dataset.theme = value), theme);
      const bounds = (await card.boundingBox())!;
      const title = (await card.getByRole('heading', { name: 'AAC 转码与缓存' }).boundingBox())!;
      expect(title.x - bounds.x).toBeGreaterThanOrEqual(16);
      expect(title.y - bounds.y).toBeGreaterThanOrEqual(16);
      for (const input of await card.locator('input').all()) {
        const field = (await input.boundingBox())!;
        expect(field.x - bounds.x).toBeGreaterThanOrEqual(16);
        expect(bounds.x + bounds.width - field.x - field.width).toBeGreaterThanOrEqual(15);
      }
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
        true,
      );
      await page.screenshot({ path: `../../artifacts/server-settings-${width}-${theme}.png` });
    }
  }
});

test('通知进入任务后可以切换管理分类，不重复跳回旧任务', async ({ page }) => {
  await page.route('**/api/v1/agent/notifications?*', (route) =>
    route.fulfill({
      json: {
        items: [
          {
            id: 'settings-navigation',
            event_id: 'settings-navigation',
            event_type: 'metadata.completed',
            title: '资料整理完成',
            summary: '查看本次处理结果',
            severity: 'info',
            task_id: null,
            draft_id: null,
            trace_id: null,
            created_at: new Date().toISOString(),
            read_at: null,
            version: 1,
            detail_route: null,
            actions: [{ id: 'metadata', target: 'metadata-center', label: '查看整理任务' }],
          },
        ],
        total: 1,
        limit: 100,
        offset: 0,
        next_cursor: null,
        unread_count: 1,
        high_watermark: 1,
      },
    }),
  );
  await login(page);
  await manageTab(page, 'AI 服务');
  await section(page, '通知中心');
  await page.getByRole('button', { name: '查看整理任务', exact: true }).click();
  await expect(page.getByRole('region', { name: '歌曲信息补全', exact: true })).toBeVisible();
  await manageTab(page, '共享音频管理');
  await expect(page.getByRole('region', { name: '共享音频管理', exact: true })).toBeVisible();
  await leaveSettings(page);
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  await section(page, '通知中心');
  await expect(page.getByRole('button', { name: '查看整理任务', exact: true })).toBeVisible();
});

test('个人设置分层导航、昼夜布局、歌词偏好与播放连续', async ({ page }, info) => {
  const errors: string[] = [];
  page.on('pageerror', (error) => errors.push(error.message));
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const before = await audio(page);
  await section(page, '个人设置');
  await expect(page.locator('.sidebar .account-entry')).toHaveClass(/nav-current/);
  const center = page.getByRole('region', { name: '个人设置', exact: true });
  await expect(
    center.getByRole('navigation', { name: '设置分类' }).getByRole('button'),
  ).toHaveCount(7);
  await expect(page.getByRole('dialog')).toHaveCount(0);
  for (const theme of ['light', 'dark']) {
    await personalCategory(page, 'appearance');
    await center.getByRole('radio', { name: theme === 'light' ? '浅色' : '深色' }).check();
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({
      path: `../../artifacts/settings-appearance-${theme}-${info.project.name}.png`,
    });
    await personalCategory(page, 'account');
    await page.screenshot({
      path: `../../artifacts/settings-home-${theme}-${info.project.name}.png`,
    });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
  }
  await personalCategory(page, 'account');
  await center.getByRole('button', { name: '密码与安全', exact: true }).click();
  await expect(center.getByLabel('当前密码', { exact: true })).toBeVisible();
  await personalCategory(page, 'playback');
  await chooseOption(center.getByRole('combobox', { name: '歌词大小', exact: true }), 'large');
  await center.getByLabel('显示歌词译文').uncheck();
  await center.getByLabel('显示歌词音译').check();
  await personalCategory(page, 'about');
  await expect(center.getByRole('region', { name: '网页端' })).toContainText(
    `v${packageInfo.version}`,
  );
  await personalCategory(page, 'playback');
  await expect(center.getByRole('combobox', { name: '歌词大小', exact: true })).toHaveAttribute(
    'data-value',
    'large',
  );
  await expect(center.getByLabel('显示歌词译文')).not.toBeChecked();
  await expect(center.getByLabel('显示歌词音译')).toBeChecked();
  await leaveSettings(page);
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  expect(await audio(page)).toEqual(before);
  expect(errors).toEqual([]);
});

test('播客管理集中入口、策略持久化与快捷入口保持一致', async ({ page }, info) => {
  await login(page);
  const original = await (await page.request.get('/api/v1/podcasts/resources/settings')).json();
  try {
    await section(page, '管理中心');
    await expect(page.locator('.sidebar .manage-entry')).toHaveClass(/nav-current/);
    await expect(page.getByRole('region', { name: '曲库概览' })).toBeVisible();
    await page.screenshot({ path: `../../artifacts/settings-management-${info.project.name}.png` });
    await manageTab(page, '共享音频管理');
    const resources = page.getByRole('region', { name: '共享音频管理', exact: true });
    await resources.getByLabel('自动清理零引用音频', { exact: true }).check();
    await resources.getByLabel('零引用后保留天数', { exact: true }).fill('3650');
    await resources.getByRole('button', { name: '保存清理策略' }).click();
    await expect(resources.getByRole('status')).toContainText('自动清理策略已保存');
    expect(
      await (await page.request.get('/api/v1/podcasts/resources/settings')).json(),
    ).toMatchObject({ enabled: true, retention_days: 3650 });
    await section(page, '播客');
    await manageTab(page, '共享音频管理');
    await expect(resources.getByLabel('零引用后保留天数')).toHaveValue('3650');
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await page.screenshot({ path: `../../artifacts/settings-cleanup-${info.project.name}.png` });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
    await leaveSettings(page);
    await expect(page.locator('.podcasts-page')).toBeVisible();
    await manageTab(page, '下载管理');
    await expect(page.getByRole('region', { name: '下载管理', exact: true })).toBeVisible();
    await leaveSettings(page);
    await section(page, '个人设置');
    await personalCategory(page, 'downloads');
    await page.getByRole('button', { name: '前往我的播客', exact: true }).click();
    await expect(page.locator('.podcasts-page')).toBeVisible();
  } finally {
    const current = await (await page.request.get('/api/v1/podcasts/resources/settings')).json();
    await page.request.put('/api/v1/podcasts/resources/settings', {
      headers,
      data: { ...original, version: current.version },
    });
  }
});
