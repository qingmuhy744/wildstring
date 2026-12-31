import { expect } from '@playwright/test';
import {
  chooseOption,
  expectContrast,
  login,
  mockAssistantModel,
  section,
  personalCategory,
  leaveSettings,
  manageTab,
  test,
} from './helpers';

test('主题表单可读，默认连接参数与折叠导航一致', async ({ page }, info) => {
  await mockAssistantModel(page);
  await login(page);
  if (info.project.name === 'desktop') {
    const sidebar = page.locator('.sidebar');
    await expect(sidebar.getByRole('button', { name: '通知中心', exact: true })).toHaveCount(0);
    await expect(sidebar.getByRole('button', { name: '助手设置', exact: true })).toBeHidden();
    await expect(sidebar.getByRole('button', { name: 'AI 助手', exact: true })).toBeVisible();
  }
  await expect(page.getByRole('button', { name: '通知中心', exact: true })).toBeVisible();
  await manageTab(page, 'AI 服务');
  const advanced = page
    .getByRole('region', { name: '模型连接管理' })
    .getByRole('button', { name: '高级设置' });
  await expect(advanced).toHaveAttribute('aria-expanded', 'false');
  await advanced.click();
  await expect(page.getByLabel('单次输出 Token 上限')).toHaveValue('8192');
  await expect(page.getByRole('combobox', { name: '推理强度', exact: true })).toHaveAttribute(
    'data-value',
    'auto',
  );
  await expect(page.getByLabel('超时（秒）', { exact: true })).toHaveValue('90');
  await leaveSettings(page);
  await section(page, '助手设置');
  await page.getByRole('button', { name: '对话历史', exact: true }).click();
  const input = page.getByLabel('助手历史保留天数');
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    const contrast = await input.evaluate((element) => {
      const style = getComputedStyle(element);
      const luminance = (value: string) => {
        const channels = value
          .match(/[\d.]+/g)!
          .slice(0, 3)
          .map(Number)
          .map((v) => v / 255)
          .map((v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4));
        return channels[0] * 0.2126 + channels[1] * 0.7152 + channels[2] * 0.0722;
      };
      const a = luminance(style.color),
        b = luminance(style.backgroundColor);
      return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    });
    expect(contrast).toBeGreaterThanOrEqual(4.5);
    await input.fill('21');
    await expect(input).toHaveValue('21');
    await page.screenshot({
      path: `../../artifacts/052-verification/settings-${info.project.name}-${theme}.png`,
      fullPage: true,
    });
  }
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('推荐用临时歌单展示，更多菜单支持右键与偏好反馈', async ({ page }, info) => {
  await login(page);
  // Keep this visual interaction from changing the shared fixture's later recommendations.
  let dismissed = false;
  await page.route('**/api/v1/recommendations/feedback', (route) => {
    dismissed = route.request().postDataJSON().action === 'dismiss_track';
    return route.fulfill({ status: 204 });
  });
  await section(page, '主页');
  const panel = page.getByRole('region', { name: '主页', exact: true });
  const row = panel.locator('.daily-track').first();
  await expect(row).toBeVisible();
  await expect(page.getByRole('menuitem')).toHaveCount(0);
  await expect(row.locator('.favorite-button')).toHaveCount(0);
  await row.click({ button: 'right' });
  await expect(page.getByRole('menuitem', { name: '不感兴趣', exact: true })).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('menu')).toHaveCount(0);
  await row.getByRole('button', { name: /的更多操作$/ }).click();
  await expect(page.getByRole('menuitem', { name: '不感兴趣', exact: true })).toBeVisible();
  await page.screenshot({
    path: `../../artifacts/052-verification/daily-menu-${info.project.name}.png`,
    fullPage: false,
  });
  const title = (await row.locator('strong').innerText()).trim();
  await page.getByRole('menuitem', { name: '不感兴趣', exact: true }).click();
  await expect(
    panel.locator('.daily-track').filter({ has: page.getByText(title, { exact: true }) }),
  ).toHaveCount(0);
  expect(dismissed).toBe(true);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('迟到的设置回读不会覆盖已输入的保留天数', async ({ page }) => {
  let release: (() => void) | undefined;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route('**/api/v1/agent/assistant-preferences', async (route) => {
    await gate;
    return route.fulfill({
      json: { retention_days: 30, context_summary: true, long_term_memory: true },
    });
  });
  await login(page);
  await section(page, '助手设置');
  await page.getByRole('button', { name: '对话历史', exact: true }).click();
  const input = page.getByLabel('助手历史保留天数');
  await input.fill('21');
  release!();
  await expect(page.getByRole('button', { name: '保存保留时间', exact: true })).toBeEnabled();
  await expect(input).toHaveValue('21');
});

test('用户可以在账号设置中修改个人资料（登录 ID、昵称和邮箱）', async ({ page }, info) => {
  await login(page);
  if (info.project.name === 'mobile') {
    await chooseOption(page.getByRole('combobox', { name: '浏览方式', exact: true }), {
      label: '个人设置',
    });
  } else {
    await page.getByRole('button', { name: '个人设置', exact: true }).click();
  }
  await personalCategory(page, 'account');
  const dialog = page.getByRole('region', { name: '个人设置', exact: true });
  await expect(dialog).toBeVisible();
  const form = dialog.getByRole('form', { name: '个人资料', exact: true });
  await expect(form).toBeVisible();
  const usernameInput = form.getByLabel('登录 ID');
  const displayNameInput = form.getByLabel('昵称');
  const emailInput = form.getByLabel('邮箱（仅作资料）');
  await expect(usernameInput).toHaveValue('admin');
  await displayNameInput.fill('管理员撒野');
  await emailInput.fill('admin@example.com');
  await form.getByRole('button', { name: '保存个人资料', exact: true }).click();
  await expect(form.getByRole('status')).toHaveText('个人资料已保存。');
  await leaveSettings(page);
  await expect(dialog).toBeHidden();
});

test('点击侧边栏撒野品牌进入主页且不触发整页刷新', async ({ page }, info) => {
  await login(page);
  if (info.project.name === 'desktop') {
    await section(page, '音乐');
    const modes = page.getByRole('tablist', { name: '音乐视图' });
    await expect(modes.getByRole('tab')).toHaveText(['专辑', '艺人', '歌曲', '歌单']);
    await expect(modes.getByRole('tab', { selected: true })).toHaveText('专辑');
    const mainNav = page.getByRole('navigation', { name: '主导航' });
    const music = mainNav.getByRole('button', { name: '音乐', exact: true });
    await expect(music).toHaveAttribute('aria-current', 'page');
    const home = mainNav.getByRole('button', { name: '主页', exact: true });
    for (const colorScheme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme);
      await home.hover();
      const row = await home.boundingBox();
      expect((await music.boundingBox())!.y).toBeGreaterThan(row!.y + row!.height);
      const selected = await music.evaluate((node) => getComputedStyle(node).backgroundColor);
      await expect(home).not.toHaveCSS('background-color', selected);
      await expect(mainNav.locator('[aria-current="page"]')).toHaveCount(1);
      await page.screenshot({ path: info.outputPath('sidebar-hover-' + colorScheme + '.png') });
    }
    await music.focus();
    await page.keyboard.press('Shift+Tab');
    await expect(home).toBeFocused();
    await expect(home).toHaveCSS('outline-style', 'solid');
    await expect(music).toHaveAttribute('aria-current', 'page');

    await page.evaluate(() => {
      (window as unknown as { __spa_retained: boolean }).__spa_retained = true;
    });

    const brand = page.locator('.sidebar a.brand');
    await expect(brand).toBeVisible();
    await brand.click();

    await expect(home).toHaveClass(/nav-current/);

    const isRetained = await page.evaluate(
      () => (window as unknown as { __spa_retained: boolean }).__spa_retained === true,
    );
    expect(isRetained).toBe(true);
  }
});

test('播客下载队列只汇总一次失败并可查看各集原因', async ({ page }) => {
  const failed = ['网络连接超时，源站响应过慢', 'internal_failure'].map((error, i) => ({
    episode_id: 'ep-' + i,
    episode_title: '第 ' + i + ' 集',
    podcast_title: '测试播客',
    status: 'failed',
    error,
  }));
  await page.route('**/podcasts/downloads/queue*', (route) =>
    route.fulfill({
      json: { total_pending: 0, failed_count: failed.length, failed, recent_completed: [] },
    }),
  );
  await login(page);
  await manageTab(page, '下载管理');
  const queue = page.locator('.podcast-download-content');
  await queue.getByRole('button', { name: /进行中/ }).click();
  await expect(queue.getByRole('status').filter({ hasText: '下载失败 (2)' })).toHaveCount(1);
  await queue.getByRole('button', { name: '下载失败 (2)' }).click();
  await expect(queue.locator('.queue-task-error')).toHaveText([
    '网络连接超时，源站响应过慢',
    '源站下载未成功，请检查网络或重试',
  ]);
  await expect(queue.getByRole('alert')).toHaveCount(0);
  await page.route('**/podcasts/episodes/ep-0/download', (route) => {
    expect(route.request().method()).toBe('POST');
    failed.shift();
    return route.fulfill({ json: {} });
  });
  await queue.getByRole('button', { name: '重试', exact: true }).first().click();
  await expect(queue.getByRole('status')).toHaveText('下载失败 (1)');
});

test('管理中心播客下载管理近期已完成配色温润且高对比度', async ({ page }, info) => {
  if (info.project.name !== 'desktop') return;
  await page.route(
    (url) => url.pathname === '/api/v1/podcasts/downloads/queue',
    (route) =>
      route.fulfill({
        json: {
          active_count: 0,
          queued_count: 0,
          failed_count: 0,
          total_pending: 0,
          downloading: [],
          queued: [],
          recent_completed: [
            {
              episode_id: 'ep-1',
              episode_title: '中国社保太“欺负”：大陆该跟中华民国学点什么？【王局拍案播客】',
              podcast_title: "王志安的播客Wang's Podcast",
              status: 'completed',
            },
            {
              episode_id: 'ep-2',
              episode_title: '责任全在美方',
              podcast_title: "王志安的播客Wang's Podcast",
              status: 'completed',
            },
          ],
          failed: [],
        },
      }),
  );
  await login(page);
  await manageTab(page, '下载管理');
  const sectionEl = page.locator('.podcast-download-content');
  await expect(sectionEl).toBeVisible();
  await expect(sectionEl.getByText('近期已完成 (2)')).toBeVisible();

  for (const theme of ['light', 'dark'] as const) {
    await page.evaluate((val) => {
      document.documentElement.setAttribute('data-theme', val);
      localStorage.setItem('wildstring-theme', val);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: val }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    const active = sectionEl.locator(".download-views button[aria-pressed='true']");
    const background = await active.evaluate((el) => getComputedStyle(el).backgroundColor);
    await active.hover();
    await expect(active).toHaveCSS('background-color', background);
    const clear = sectionEl.locator('.queue-clear-btn');
    await clear.hover();
    await expectContrast(clear);

    const card = sectionEl.locator('.queue-task-card').first();
    await expect(card).toBeVisible();

    const styles = await card.evaluate((el) => {
      const computed = getComputedStyle(el);
      return {
        background: computed.backgroundColor,
        color: computed.color,
      };
    });
    if (theme === 'light') {
      const match = styles.background.match(/\d+/g);
      if (match) {
        const [r, g, b] = match.map(Number);
        expect(r).toBeGreaterThan(200);
        expect(g).toBeGreaterThan(200);
        expect(b).toBeGreaterThan(190);
      }
    }

    const badge = sectionEl.locator('.queue-task-status.downloaded').first();
    await expect(badge).toBeVisible();

    if (theme === 'dark') {
      const match = styles.background.match(/\d+/g);
      if (match) {
        const [r, g, b] = match.map(Number);
        expect(r).toBeLessThan(70);
        expect(g).toBeLessThan(70);
        expect(b).toBeLessThan(70);
      }
    }

    await page.screenshot({
      path: `../../artifacts/podcast-completed-downloads-${theme}.png`,
    });
  }
});

test('共享音频管理支持预览并弹出宽框查看待清理清单', async ({ page }, info) => {
  await login(page);

  // First verify real empty/current state
  await manageTab(page, '共享音频管理');
  const region = page.getByRole('region', { name: '共享音频管理', exact: true });
  await expect(region).toBeVisible();

  // Button to view candidate list is present
  const viewBtn = region.getByRole('button', { name: /查看待清理清单/ }).first();
  await expect(viewBtn).toBeVisible();

  // Click to open wide modal in empty state
  await viewBtn.click();
  const dialog = page.locator('.podcast-cleanup-dialog');
  await expect(dialog).toBeVisible();

  // Verify dialog is wide: width >= 700px on desktop
  if (info.project.name === 'desktop') {
    const dialogBox = await dialog.boundingBox();
    expect(dialogBox?.width).toBeGreaterThanOrEqual(700);
  }

  // Header and title
  await expect(dialog.getByRole('heading', { name: '待清理零引用音频' })).toBeVisible();

  // Test both themes and capture screenshots for empty state
  for (const theme of ['dark', 'light'] as const) {
    await page.evaluate((val) => {
      localStorage.setItem('wildstring-theme', val);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: val }));
    }, theme);
    await page.waitForTimeout(100);
    await page.screenshot({
      path: `../../artifacts/podcast-cleanup-empty-${theme}-${info.project.name}.png`,
    });
  }

  // Close dialog using close button
  await dialog.getByRole('button', { name: '关闭待清理清单' }).click();
  await expect(dialog).toBeHidden();

  // Now test with candidates populated
  await page.route('**/api/v1/podcasts/resources/cleanup', async (route) => {
    const request = route.request();
    const data = request.postDataJSON() as { dry_run?: boolean };
    if (data.dry_run) {
      return route.fulfill({
        json: {
          dry_run: true,
          candidate_count: 2,
          candidate_bytes: 52428800,
          deleted_count: 0,
          freed_bytes: 0,
          failed_count: 0,
          candidates: [
            {
              id: 'ep-001',
              podcast_id: 'pod-1',
              podcast_title: '文化有限',
              title: 'Vol.200 聊聊我们为什么喜欢散步',
              size_bytes: 31457280,
              local_path: '/data/podcasts/cultural-limited/vol200.mp3',
            },
            {
              id: 'ep-002',
              podcast_id: 'pod-2',
              podcast_title: '忽左忽右',
              title: '第 150 期：重访老建筑与城市声景',
              size_bytes: 20971520,
              local_path: '/data/podcasts/left-right/ep150.m4a',
            },
          ],
        },
      });
    }
    return route.fulfill({
      json: {
        dry_run: false,
        candidate_count: 2,
        candidate_bytes: 52428800,
        deleted_count: 2,
        freed_bytes: 52428800,
        failed_count: 0,
        candidates: [],
      },
    });
  });

  // Re-trigger preview with candidates
  await region.getByRole('button', { name: '预览零引用清理', exact: true }).click();
  await expect(region).toContainText('当前可清理 2 个文件');

  const openListBtn = region.getByRole('button', { name: /查看待清理清单 \(2\)/ }).first();
  await expect(openListBtn).toBeVisible();
  await openListBtn.click();

  await expect(dialog).toBeVisible();
  await expect(dialog.getByText('Vol.200 聊聊我们为什么喜欢散步')).toBeVisible();
  await expect(dialog.getByText('文化有限')).toBeVisible();
  await expect(dialog.getByText('第 150 期：重访老建筑与城市声景')).toBeVisible();
  await expect(dialog.getByText('忽左忽右')).toBeVisible();
  await expect(dialog.getByText('2 个文件 · 50.0 MB')).toBeVisible();

  // Test both themes and capture screenshots with candidate items
  for (const theme of ['dark', 'light'] as const) {
    await page.evaluate((val) => {
      localStorage.setItem('wildstring-theme', val);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: val }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expectContrast(dialog.locator('.candidate-path').first());
    const danger = dialog.locator('.btn-danger');
    await expectContrast(danger);
    await danger.hover();
    await expectContrast(danger);
    await expect(dialog.locator('.candidate-path').first()).toHaveCSS('opacity', '1');
    await expect(dialog.locator('.candidate-size').first()).toHaveCSS(
      'font-variant-numeric',
      'tabular-nums',
    );
    await expect(dialog.locator('.podcast-cleanup-candidate-item').first()).toHaveCSS(
      'transition-duration',
      '0s',
    );
    // Theme and hover colors still change immediately. Only the press scale animates.
    for (const selector of ['.btn-secondary', '.btn-danger']) {
      const button = dialog.locator(selector).first();
      await expect(button).toHaveCSS('transition-property', 'scale');
      await expect(button).toHaveCSS('transition-duration', '0.12s');
    }
    await page.screenshot({
      path: `../../artifacts/podcast-cleanup-candidates-${theme}-${info.project.name}.png`,
    });
  }

  // Click confirm cleanup inside modal
  const confirmBtn = dialog.getByRole('button', { name: '确认清理 (2)' });
  await expect(confirmBtn).toBeVisible();
  await confirmBtn.click();
  await expect(dialog).toBeHidden();
  await expect(region).toContainText('已清理 2 个文件，释放 50.0 MB');
});
