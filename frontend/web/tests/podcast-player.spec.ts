import { expect, type Page } from '@playwright/test';
import {
  captureExperience,
  captureThemes,
  audio,
  login,
  section,
  podcastCatalog,
  leaveSettings,
  manageTab,
  test,
} from './helpers';

test.describe.configure({ timeout: 90_000 });

test.skip(
  process.env.WILDSTRING_TEST_PODCAST !== '1',
  'Run make test-podcast-web for the local podcast fixture.',
);

async function resetPodcastQueue(page: Page) {
  const current = await (await page.request.get('/api/v1/podcasts/queue')).json();
  const cleared = await page.request.put('/api/v1/podcasts/queue', {
    headers: { 'X-Wildstring-Client': 'web' },
    data: { version: current.version, device_id: 'podcast-player-spec', items: [] },
  });
  expect(cleared.ok()).toBeTruthy();
  const prefs = await (await page.request.get('/api/v1/podcasts/queue/preferences')).json();
  const saved = await page.request.put('/api/v1/podcasts/queue/preferences', {
    headers: { 'X-Wildstring-Client': 'web' },
    data: {
      default_action: prefs.default_action,
      auto_limit: prefs.auto_limit,
      auto_continue: true,
      shows: {
        ...prefs.shows,
        'radio-test': {
          action: prefs.shows?.['radio-test']?.action ?? prefs.default_action ?? 'queue_last',
          auto_limit: prefs.shows?.['radio-test']?.auto_limit ?? prefs.auto_limit ?? 3,
          order: 'follow',
          skip_completed: true,
          auto_continue: true,
        },
      },
    },
  });
  expect(saved.ok()).toBeTruthy();
  await page.evaluate(() => {
    for (const key of Object.keys(localStorage)) {
      if (
        key.startsWith('wildstring:podcast-order:') ||
        key.startsWith('wildstring:podcast-account:')
      ) {
        localStorage.removeItem(key);
      }
    }
  });
}

async function openRadio(page: Page) {
  await page.addInitScript(() => {
    const originalFetch = window.fetch.bind(window);
    window.fetch = async (input, init) => {
      const url = input instanceof Request ? input.url : input.toString();
      if (new URL(url, window.location.href).pathname === '/api/v1/podcasts/discover') {
        return new Response(
          JSON.stringify({
            query: '',
            provider: 'itunes',
            regions: [],
            failed_regions: [],
            cached: true,
            explicit_hidden: 0,
            results: [],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return originalFetch(input, init);
    };
  });
  await login(page);
  for (let i = 1; i <= 6; i++) {
    const current = await (
      await page.request.get(`/api/v1/podcasts/episodes/radio-${i}/progress`)
    ).json();
    const reset = await page.request.put(`/api/v1/podcasts/episodes/radio-${i}/progress`, {
      headers: { 'X-Wildstring-Client': 'web' },
      data: {
        session_id: crypto.randomUUID(),
        device_id: 'test-reset',
        base_version: current.version,
        sequence: 1,
        position_seconds: i === 4 ? 25 : i === 3 ? 2 : 0,
        duration_seconds: 25,
        event: i === 4 ? 'ended' : 'play',
      },
    });
    expect(reset.status()).toBe(200);
  }
  await resetPodcastQueue(page);
  await page.reload();
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.locator('.episode-play-btn').first().click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-6/stream');
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.locator('.programme-track')).toHaveCount(3);
  await page.getByRole('button', { name: '收音机暂停', exact: true }).click();
}

async function audioDuration(page: Page) {
  let duration = NaN;
  await expect
    .poll(async () => {
      duration = (await audio(page)).duration;
      return Number.isFinite(duration) && duration > 0;
    })
    .toBe(true);
  return duration;
}

test('待播列表可从节目列表和详情直接打开', async ({ page }, info) => {
  await login(page);
  await podcastCatalog(page);
  for (const detail of [false, true]) {
    if (detail) await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    const trigger = page.getByRole('button', { name: '待播列表', exact: true });
    await trigger.click();
    const dialog = page.getByRole('dialog', { name: '待播列表' });
    const close = dialog.getByRole('button', { name: '关闭', exact: true });
    await expect(close).toBeFocused();
    await expect(dialog.getByRole('tab').first()).toBeVisible();
    if (!detail) await captureThemes(page, dialog, info, 'podcast-inbox-focus');
    await page.keyboard.press('Shift+Tab');
    await expect(dialog.locator(':focus')).toHaveCount(1);
    await expect(close).not.toBeFocused();
    await page.keyboard.press('Tab');
    await expect(close).toBeFocused();
    await page.keyboard.press('Control+k');
    await expect(page.getByRole('dialog')).toHaveCount(1);
    await expect(close).toBeFocused();
    await page.keyboard.press('Escape');
    await expect(dialog).toBeHidden();
    await expect(trigger).toBeFocused();
  }
});

test('文章保留单集标题与操作，无简介显示空态', async ({ page }) => {
  await page.route('**/api/v1/podcasts/radio-test/episodes?*', async (route) => {
    const response = await route.fetch();
    const detail = await response.json();
    for (const episode of detail.episodes) {
      episode.description = '';
      episode.description_truncated = false;
    }
    await route.fulfill({ response, json: detail });
  });
  await openRadio(page);
  await expect(page.locator('.newspaper-body')).toHaveText('这一集没有简介。');
  await expect(page.locator('.newspaper-reader h1')).toContainText('给午后的一封声音来信');
  await page.setViewportSize({ width: 900, height: 720 });
  const first = page.locator('.programme-track').first();
  await first.scrollIntoViewIfNeeded();
  await expect(first).toBeInViewport({ ratio: 1 });
  await page.locator('.radio-programme').evaluate((el) => (el.scrollTop = 0));
  if (process.env.WILDSTRING_EXPERIENCE_SHOTS)
    await expect(page.locator('[data-sonner-toast]')).toHaveCount(0);
  await captureExperience(page, 'radio-no-description');
});

test('播放缓存设置可保存并在重新打开后保留', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcasts-more-trigger').click();
  await page.getByRole('menuitem', { name: '播放缓存', exact: true }).click();
  const wifi = page.getByRole('radio', { name: /仅 Wi/ });
  const all = page.getByRole('radio', { name: '允许所有网络', exact: true });
  const unknown = page.getByText(/无法识别当前网络/);
  await wifi.check();
  await expect(unknown).toBeVisible();
  await captureExperience(page, 'cache-wifi');
  await all.check();
  await expect(unknown).toHaveCount(0);
  await page.evaluate(() =>
    Object.defineProperty(navigator, 'connection', { configurable: true, value: { type: 'wifi' } }),
  );
  await wifi.check();
  await expect(unknown).toHaveCount(0);
  await all.check();
  const saved = page.waitForResponse(
    (response) =>
      response.url().endsWith('/podcasts/playback-settings') &&
      response.request().method() === 'PUT',
  );
  await page.getByRole('button', { name: '保存设置', exact: true }).click();
  const response = await saved;
  expect(await response.json()).toMatchObject({ network_policy: 'any' });
  expect(response.status()).toBe(200);
  await page.locator('.podcasts-more-trigger').click();
  await page.getByRole('menuitem', { name: '播放缓存', exact: true }).click();
  await expect(page.getByRole('radio', { name: '允许所有网络', exact: true })).toBeChecked();
  await page.getByRole('button', { name: '取消', exact: true }).click();
});

test('服务器下载设置可保存重试选项，个人策略另设入口', async ({ page }, info) => {
  await login(page);
  await podcastCatalog(page);
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.locator('.podcast-card-menu-btn').first().click();
    const item = page.locator('.podcast-context-item').filter({ hasText: '服务器下载与存储设置' });
    await item.hover();
    await expect(item).toHaveCSS(
      'color',
      theme === 'light' ? 'rgb(42, 43, 37)' : 'rgb(232, 227, 217)',
    );
    await expect(item).toHaveCSS(
      'background-color',
      theme === 'light' ? 'rgb(228, 231, 219)' : 'rgb(52, 48, 42)',
    );
    const contrast = await item.evaluate((element) => {
      const style = getComputedStyle(element);
      const luminance = (value: string) => {
        const rgb = value
          .match(/[\d.]+/g)!
          .slice(0, 3)
          .map(Number)
          .map((n) => n / 255)
          .map((n) => (n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4));
        return rgb[0] * 0.2126 + rgb[1] * 0.7152 + rgb[2] * 0.0722;
      };
      const a = luminance(style.color),
        b = luminance(style.backgroundColor);
      return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    });
    expect(contrast).toBeGreaterThanOrEqual(4.5);
    await page.screenshot({
      path: `../../artifacts/podcast-menu-${theme}-${info.project.name}.png`,
      animations: 'disabled',
    });
    await page.keyboard.press('Escape');
  }
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.getByRole('button', { name: '午后广播测试的更多操作', exact: true }).click();
  await page.getByRole('menuitem', { name: '存储与下载设置…', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '下载与存储', exact: true });
  await expect(dialog.getByText('已下载单集', { exact: true })).toBeVisible();
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({
      path: `../../artifacts/podcast-storage-${theme}-${info.project.name}.png`,
    });
  }
  await expect(dialog.getByRole('radio')).toHaveCount(0);
  const explanation = dialog.getByText(/个人自动下载在节目中设置/);
  await expect(explanation).toBeHidden();
  await dialog.getByText('下载和清理范围').click();
  await expect(explanation).toBeVisible();
  await dialog.getByText('下载速度与重试', { exact: true }).click();
  await dialog.getByRole('checkbox', { name: /平缓下载/ }).check();
  await dialog.getByLabel('失败后重试').selectOption('5');
  await dialog.getByLabel('首次重试等待').selectOption('10');
  const saved = page.waitForResponse(
    (response) => response.url().endsWith('/settings') && response.request().method() === 'PUT',
  );
  await dialog.getByRole('button', { name: '保存设置', exact: true }).click();
  const response = await saved;
  expect(response.status()).toBe(200);
  expect((await response.json()).podcast).toMatchObject({
    download_policy: 'none',
    retention_policy: 'keep',
    slow_download: true,
    max_retries: 5,
    retry_backoff_base: 10,
  });
  await expect(dialog).toHaveCount(0);
  await page.getByRole('button', { name: '午后广播测试的更多操作', exact: true }).click();
  await page.getByRole('menuitem', { name: '存储与下载设置…', exact: true }).click();
  await expect(dialog.getByRole('radio')).toHaveCount(0);
  await dialog.getByText('下载速度与重试', { exact: true }).click();
  await expect(dialog.getByRole('checkbox', { name: /平缓下载/ })).toBeChecked();
  await expect(dialog.getByLabel('失败后重试')).toHaveValue('5');
  await expect(dialog.getByLabel('首次重试等待')).toHaveValue('10');
  await dialog.getByRole('button', { name: '关闭下载与存储', exact: true }).click();
});

test('单集首次显示服务器已有，切换全部后跨页面和刷新保留选择', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const scope = page.getByRole('group', { name: '单集范围' });
  await expect(scope.getByRole('button', { name: '服务器已有 6' })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  await expect(page.locator('.podcast-episode-row')).toHaveCount(6);
  await expect(page.getByRole('button', { name: '在线单集：还没有下载', exact: true })).toHaveCount(
    0,
  );
  await scope.getByRole('button', { name: '全部单集 7' }).click();
  await expect(page.locator('.podcast-episode-row')).toHaveCount(7);
  await section(page, '全部歌曲');
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await expect(scope.getByRole('button', { name: '全部单集 7' })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  await page.reload();
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await expect(page.locator('.podcast-episode-row')).toHaveCount(7);
  await scope.getByRole('button', { name: '服务器已有 6' }).click();
  await expect(page.locator('.podcast-episode-row')).toHaveCount(6);
});

test('单集右键和更多菜单可以立即播放、插入下一集、追加待播', async ({ page }, info) => {
  await openRadio(page);
  await page.getByRole('button', { name: '收起全屏播放' }).click();
  const row = (number: number) =>
    page.locator('.podcast-episode-row').filter({ hasText: `第 ${number} 集` });
  if (info.project.name === 'desktop') await row(2).click({ button: 'right' });
  else
    await row(2)
      .getByRole('button', { name: /更多操作/ })
      .click();
  const menu = page.getByRole('menu');
  await expect(menu.getByRole('menuitem')).toHaveText([
    '播放单集',
    '从头播放',
    '下一集播放',
    '加入待播',
    '标为已听完',
    '单集收藏',
    '保存到服务器',
  ]);
  await menu.getByRole('menuitem', { name: '标为已听完', exact: true }).click();
  await expect(row(2)).toHaveClass(/completed/);
  await expect(row(2)).toContainText('✓ 已听完');
  await page.screenshot({
    path: `../../artifacts/podcast-completed-row-${info.project.name}.png`,
  });
  await row(2)
    .getByRole('button', { name: /更多操作/ })
    .click();
  await menu.getByRole('menuitem', { name: '标为未听', exact: true }).click();
  await expect(row(2)).not.toHaveClass(/completed/);
  await row(2)
    .getByRole('button', { name: /更多操作/ })
    .click();
  const insertedNext = page.waitForResponse(
    (response) =>
      response.url().endsWith('/api/v1/podcasts/queue') && response.request().method() === 'PUT',
  );
  await menu.getByRole('menuitem', { name: '下一集播放', exact: true }).click();
  expect((await insertedNext).ok()).toBeTruthy();
  await expect(menu).toHaveCount(0);
  expect((await audio(page)).paused).toBe(true);
  expect((await audio(page)).source).toContain('/episodes/radio-6/stream');
  await row(3)
    .getByRole('button', { name: /更多操作/ })
    .click();
  const appended = page.waitForResponse(
    (response) =>
      response.url().endsWith('/api/v1/podcasts/queue') && response.request().method() === 'PUT',
  );
  await menu.getByRole('menuitem', { name: '加入待播', exact: true }).click();
  expect((await appended).ok()).toBeTruthy();
  const queued = await (await page.request.get('/api/v1/podcasts/queue')).json();
  expect(queued.items.map((item: { episode_id: string }) => item.episode_id)).toEqual([
    'radio-2',
    'radio-3',
  ]);
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.locator('.programme-track').first()).toContainText('第 5 集');
  await page.getByRole('button', { name: '收起全屏播放' }).click();
  await row(1)
    .getByRole('button', { name: /更多操作/ })
    .click();
  await menu.getByRole('menuitem', { name: '播放单集', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-1/stream');
  const afterPlay = await (await page.request.get('/api/v1/podcasts/queue')).json();
  expect(afterPlay.items.map((item: { episode_id: string }) => item.episode_id)).toEqual([
    'radio-2',
    'radio-3',
  ]);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
});

test('下载管理可切换状态，昼夜配色可读且窄屏不溢出', async ({ page }, info) => {
  await login(page);
  await podcastCatalog(page);
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await manageTab(page, '下载管理');
    const dialog = page.getByRole('region', { name: '下载管理', exact: true });
    await expect(dialog).toBeVisible();
    await expect(dialog.getByText('当前没有下载任务', { exact: true })).toBeVisible();
    await dialog.getByRole('button', { name: '需重试 0', exact: true }).click();
    await expect(dialog.getByText('没有需要重试的单集', { exact: true })).toBeVisible();
    await dialog.getByRole('button', { name: '已完成 0', exact: true }).click();
    await expect(dialog.getByText('暂无已完成记录', { exact: true })).toBeVisible();
    const box = await dialog.boundingBox();
    expect(box!.x).toBeGreaterThanOrEqual(0);
    expect(box!.x + box!.width).toBeLessThanOrEqual(page.viewportSize()!.width);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
    expect(await dialog.evaluate((el) => el.scrollWidth <= el.clientWidth)).toBe(true);
    const contrast = await dialog.evaluate((el) => {
      const luminance = (color: string) => {
        const rgb = color
          .match(/[\d.]+/g)!
          .slice(0, 3)
          .map(Number)
          .map((value) => {
            const channel = value / 255;
            return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4;
          });
        return rgb[0] * 0.2126 + rgb[1] * 0.7152 + rgb[2] * 0.0722;
      };
      const background = luminance(getComputedStyle(document.documentElement).backgroundColor);
      const text = luminance(getComputedStyle(el.querySelector('p')!).color);
      return (Math.max(background, text) + 0.05) / (Math.min(background, text) + 0.05);
    });
    expect(contrast).toBeGreaterThanOrEqual(4.5);
    await page.screenshot({
      path: `../../artifacts/podcast-download-${theme}-${info.project.name}.png`,
    });
    await leaveSettings(page);
    await expect(dialog).toHaveCount(0);
  }
});

test('真实接口：顺序切换、跳过已听完、偏好恢复，收起界面后仍可续播', async ({ page }) => {
  const failures: string[] = [];
  page.on('response', (response) => {
    if (response.status() >= 400 && response.url().includes('/api/'))
      failures.push(`${response.status()} ${response.url()} ${response.request().postData()}`);
  });
  await openRadio(page);
  await expect(page.locator('.programme-track').first()).toContainText('第 5 集');
  await expect(page.locator('.programme-track').nth(1)).toContainText('第 3 集');
  await page.getByLabel('播客续播顺序').selectOption('asc');
  await expect(page.locator('.programme-track')).toHaveCount(0);
  const savedOrder = page.waitForResponse(
    (response) =>
      response.url().includes('/podcasts/queue/preferences') &&
      response.request().method() === 'PUT' &&
      (response.request().postData() || '').includes('"order":"off"'),
  );
  await page.getByLabel('播客续播顺序').selectOption('off');
  await expect(page.getByText('已关闭，播完即停')).toBeVisible();
  expect((await savedOrder).ok()).toBeTruthy();
  await page.reload();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.getByLabel('播客续播顺序')).toHaveValue('off');
  let releaseSave = () => {};
  const holdSave = new Promise<void>((resolve) => {
    releaseSave = resolve;
  });
  await page.route('**/api/v1/podcasts/queue/preferences', async (route) => {
    if (route.request().method() === 'PUT') await holdSave;
    await route.continue();
  });
  const savedDescending = page.waitForResponse(
    (response) =>
      response.url().includes('/podcasts/queue/preferences') &&
      response.request().method() === 'PUT' &&
      (response.request().postData() || '').includes('"order":"desc"'),
  );
  try {
    await page.getByLabel('播客续播顺序').selectOption('desc');
    await expect(page.locator('.programme-track')).toHaveCount(3);
    await page.getByRole('button', { name: '收起全屏播放' }).click();
    await page.getByRole('button', { name: '下一集', exact: true }).click();
    await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-5/stream');
    await page.getByRole('button', { name: '全屏播放', exact: true }).click();
    await expect(page.locator('.programme-track').first()).toContainText('第 3 集');
  } finally {
    releaseSave();
    expect((await savedDescending).ok()).toBeTruthy();
  }
  await page.getByRole('button', { name: '收音机暂停' }).click();
  await expect(page.getByRole('alert')).toHaveCount(0);
  expect(failures).toEqual([]);
});

test('节目分页失败可重试，跨页续播跳过已听完，切集只按需读取当前简介', async ({ page }) => {
  const show = '/api/v1/podcasts/radio-test';
  const requests: string[] = [];
  page.on('request', (request) => requests.push(new URL(request.url()).pathname));
  let failNext = true;
  await page.route(`**${show}/episodes?*`, async (route) => {
    const url = new URL(route.request().url());
    if (url.searchParams.has('after') && failNext) {
      failNext = false;
      await route.fulfill({ status: 503 });
      return;
    }
    // Use the real cursor with two of the six local audio fixtures per page.
    url.searchParams.set('limit', '2');
    await route.continue({ url: url.href });
  });
  await page.route(
    '**/api/v1/podcasts/episodes/radio-6',
    (route) => route.fulfill({ status: 503 }),
    { times: 1 },
  );
  await openRadio(page);
  const article = page.locator('.newspaper-body');
  await article.getByRole('button', { name: '重试' }).click();
  await expect(article.getByText('本期话题')).toHaveCount(12);
  await expect(page.locator('.programme-track').nth(1)).toContainText('第 3 集');
  await page.getByRole('button', { name: '下一集', exact: true }).click();
  await expect(page.locator('.newspaper-episode-title')).toContainText('第 5 集');
  await expect(article.getByText('本期话题')).toHaveCount(12);
  await expect(page.locator('.programme-track').first()).toContainText('第 3 集');
  await page.getByRole('button', { name: '收音机暂停' }).click();
  await page.getByRole('button', { name: '收起全屏播放' }).click();
  await expect(page.locator('.podcast-episode-row')).toHaveCount(2);
  await page.locator('.podcast-episodes-list').getByRole('button', { name: '重试' }).click();
  await expect(page.locator('.podcast-episode-row').nth(3)).toContainText('第 3 集');
  expect(requests.filter((path) => path === show)).toHaveLength(0);
  expect(requests.filter((path) => path === show + '/playback')).toHaveLength(1);
  expect(requests).not.toContain('/api/v1/podcasts/episodes/radio-4');
});

test('播客续播偏好保存失败可以重试，重试只提交偏好', async ({ page }) => {
  await openRadio(page);
  const preferencePath = '/api/v1/podcasts/queue/preferences';
  let queueWrites = 0;
  page.on('request', (request) => {
    if (
      request.method() === 'PUT' &&
      new URL(request.url()).pathname === '/api/v1/podcasts/queue'
    ) {
      queueWrites += 1;
    }
  });
  await page.route(`**${preferencePath}`, async (route) => {
    if (route.request().method() === 'PUT') {
      await route.fulfill({ status: 503, json: { detail: 'temporary_failure' } });
    } else await route.continue();
  });

  await page.getByLabel('播客续播顺序').selectOption('off');
  const sync = page.getByRole('status').filter({ hasText: '暂时无法同步，本机播放不受影响' });
  await expect(sync).toBeVisible();
  await expect(page.getByLabel('播客续播顺序')).toHaveValue('off');
  await page.unroute(`**${preferencePath}`);

  const saved = page.waitForResponse(
    (response) =>
      response.request().method() === 'PUT' && new URL(response.url()).pathname === preferencePath,
  );
  await sync.getByRole('button', { name: '重试' }).click();
  expect((await saved).ok()).toBeTruthy();
  await expect(sync).toHaveCount(0);
  const preferences = await (await page.request.get(preferencePath)).json();
  expect(preferences.shows['radio-test'].order).toBe('off');
  expect(queueWrites).toBe(0);
});

test('播放中的单集收藏在全屏、迷你条、详情和筛选间同步，刷新后仍可取消', async ({ page }, info) => {
  await openRadio(page);
  const full = page.locator('.fullscreen-player');
  const mini = page.locator('.player');
  const heart = full.locator('footer').getByRole('button', { name: /收藏该单集 第 6 集/ });
  const smallHeart = mini.getByRole('button', { name: /收藏该单集 第 6 集/ });
  const path = '/api/v1/podcasts/episodes/radio-6/favorite';
  const ids = async () =>
    (await (await page.request.get('/api/v1/podcasts/favorites/ids')).json()).ids;
  try {
    await expect(heart).toHaveAttribute('aria-pressed', 'false');
    await heart.focus();
    await heart.press('Enter');
    await expect(heart).toHaveAttribute('aria-pressed', 'true');
    await expect(heart).toBeEnabled();
    await expect(page.getByText('已加入单集收藏')).toHaveCount(0);
    expect(await ids()).toContain('radio-6');
    expect((await audio(page)).paused).toBe(true);
    await expect(page.locator('[data-sonner-toast]')).toHaveCount(0);
    await captureThemes(page, full, info, 'podcast-favorite-full');
    await page.setViewportSize({ width: 935, height: 830 });
    await captureThemes(page, full, info, 'podcast-favorite-full-narrow');
    await full.getByRole('button', { name: '收起全屏播放' }).click();
    await expect(smallHeart).toHaveAttribute('aria-pressed', 'true');
    await captureThemes(page, mini, info, 'podcast-favorite-mini-narrow', { viewport: true });
    await page.getByRole('button', { name: '已收藏', exact: true }).click();
    const row = page.locator('.podcast-episode-row').filter({ hasText: '第 6 集' });
    await row.locator('.episode-title').click();
    const detail = page.getByRole('dialog', { name: /第 6 集/ });
    await detail.getByRole('button', { name: '取消收藏' }).click();
    await expect(smallHeart).toHaveAttribute('aria-pressed', 'false');
    await detail.getByRole('button', { name: '关闭详情' }).click();
    await expect(row).toHaveCount(0);
    await page.setViewportSize({ width: 1440, height: 900 });
    await captureThemes(page, mini, info, 'podcast-favorite-mini', { viewport: true });
    await smallHeart.click();
    await expect(row).toHaveCount(1);
    await expect(smallHeart).toBeEnabled();
    await page.reload();
    await expect(smallHeart).toHaveAttribute('aria-pressed', 'true');
    await smallHeart.click();
    await expect(smallHeart).toHaveAttribute('aria-pressed', 'false');
    await expect(smallHeart).toBeEnabled();
    expect(await ids()).not.toContain('radio-6');
  } finally {
    await page.request.put(path, {
      headers: { 'X-Wildstring-Client': 'web' },
      data: { favorite: false },
    });
  }
});

test('播客长标题不挤压收藏入口，切换简介与逐字稿时爱心固定在底部队列键左侧', async ({
  page,
}, info) => {
  const title =
    '第 6 集：从海峡两岸的声音说起，聊聊那些年在电台里遇见的人和事 feat. TheAfternoonRadioBroadcastSpecialEdition';
  await page.route('**/api/v1/podcasts/radio-test/episodes?*', async (route) => {
    const response = await route.fetch();
    const detail = await response.json();
    detail.episodes.find((episode: { id: string }) => episode.id === 'radio-6').title = title;
    await route.fulfill({ response, json: detail });
  });
  await openRadio(page);
  const full = page.locator('.fullscreen-player');
  const article = full.getByRole('article');
  const heading = article.getByRole('heading', { name: title });
  const heart = full.getByRole('button', { name: /收藏该单集 第 6 集/ });
  const queue = full.getByRole('button', { name: '显示接下来播放' });
  await expect(heading).toBeVisible();
  await expect(page.locator('[data-sonner-toast]')).toHaveCount(0);
  for (const width of [1360, 935]) {
    await page.setViewportSize({ width, height: 830 });
    const text = await heading.evaluate((el) => ({
      ...el.getBoundingClientRect().toJSON(),
      line: parseFloat(getComputedStyle(el).lineHeight),
      overflow: el.scrollWidth - el.clientWidth,
    }));
    const button = await heart.evaluate((el) => el.getBoundingClientRect().toJSON());
    expect(text.height).toBeGreaterThan(text.line);
    expect(text.overflow).toBeLessThanOrEqual(1);
    const adjacent = await queue.evaluate((el) => el.getBoundingClientRect().toJSON());
    expect(button.right).toBeLessThanOrEqual(adjacent.left);
    expect(Math.abs(button.y + button.height / 2 - adjacent.y - adjacent.height / 2)).toBeLessThan(
      1,
    );
    await expect(heart).toBeInViewport({ ratio: 1 });
    await captureThemes(page, full, info, `podcast-favorite-long-${width}`);
    await article.getByRole('button', { name: '逐字稿', exact: true }).click();
    await expect(heart).toHaveCount(1);
    expect(await heart.boundingBox()).toMatchObject({ x: button.x, y: button.y });
    await article.getByRole('button', { name: '简介', exact: true }).click();
  }
});

test('播放页收藏失败可重试，切集后不把上一集的结果显示在新单集上', async ({ page }) => {
  await openRadio(page);
  const full = page.locator('.fullscreen-player');
  const heart = full.getByRole('button', { name: /收藏该单集 第 6 集/ });
  const url = '**/api/v1/podcasts/episodes/radio-6/favorite';
  await page.route(url, (route) => route.fulfill({ status: 403 }), { times: 1 });
  await heart.click();
  await expect(page.getByText('暂时无法更新收藏状态，请重试')).toBeVisible();
  await expect(heart).toHaveAttribute('aria-pressed', 'false');
  let release!: () => void;
  const pending = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route(url, async (route) => {
    await pending;
    await route.fulfill({ json: { episode_id: 'radio-6', favorite: true, loved: true } });
  });
  await heart.click();
  await expect(heart).toBeDisabled();
  await expect(heart).toHaveAttribute('aria-pressed', 'true');
  await expect(heart).toHaveAttribute('aria-busy', 'true');
  await full.getByRole('button', { name: '下一集', exact: true }).click();
  const next = full.getByRole('button', { name: /收藏该单集 第 5 集/ });
  await expect(next).toBeEnabled();
  const response = page.waitForResponse(url);
  release();
  await response;
  await expect(next).toHaveAttribute('aria-pressed', 'false');
  await full.getByRole('button', { name: '收起全屏播放' }).click();
  await page
    .locator('.podcast-episode-row')
    .filter({ hasText: '第 6 集' })
    .locator('.episode-play-btn')
    .click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(heart).toHaveAttribute('aria-pressed', 'true');
});

test('全屏播客进度在鼠标移开和失焦后仍显示，键盘可以定位', async ({ page }) => {
  await openRadio(page);
  const bar = page
    .locator('.fullscreen-player .timeline')
    .getByRole('slider', { name: '播放进度' });
  await bar.fill('6');
  await expect.poll(async () => Math.floor((await audio(page)).time)).toBe(6);
  await bar.hover();
  await bar.focus();
  const fill = () => bar.evaluate((node) => getComputedStyle(node).backgroundImage);
  const active = await fill();
  expect(active).toContain('linear-gradient');
  await bar.press('ArrowRight');
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(6);
  await bar.press('ArrowLeft');
  await page.mouse.move(0, 0);
  await bar.blur();
  await expect.poll(fill).toBe(active);
});

test('切换接下来播放面板后左侧收音机仍保留', async ({ page }) => {
  await openRadio(page);
  const radio = page.locator('.retro-radio');
  await expect(radio).toBeVisible();
  await page.getByRole('button', { name: '显示接下来播放', exact: true }).click();
  await expect(radio).toBeVisible();
  await page.getByRole('button', { name: '显示接下来播放', exact: true }).click();
  await expect(radio).toBeVisible();
});

test('收音机旋钮与桌面滑杆、静音和恢复同步', async ({ page }, info) => {
  await openRadio(page);
  const knob = page.getByRole('slider', { name: '收音机音量' });
  const full = page.locator('.fullscreen-controls');
  await knob.fill('0.43');
  await expect(full.getByRole('slider', { name: '音量', exact: true })).toHaveValue('0.43');
  await full.getByRole('button', { name: '静音', exact: true }).click();
  await expect(knob).toHaveValue('0');
  await page.mouse.move(0, 0);
  for (const width of [1360, 935]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await captureThemes(page, full, info, 'radio-full-' + width);
  }
  await page.getByRole('button', { name: '收起全屏播放' }).click();
  const bar = page.locator('.player');
  await bar.getByRole('button', { name: '取消静音' }).click();
  await expect.poll(async () => (await audio(page)).volume).toBeCloseTo(0.43);
  for (const width of [935, 1360]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await captureThemes(page, bar, info, 'radio-bar-' + width);
  }
});

test('昼夜主题、真实调谐和音量、时间码跳转、断点进度与屏幕边界', async ({ page }, info) => {
  await page.addInitScript(() => {
    AnalyserNode.prototype.getFloatTimeDomainData = function (buffer) {
      const sample = Number(document.documentElement.dataset.meterSample || 0.2);
      const pulse = document.documentElement.dataset.meterPulse === 'true';
      buffer.fill(pulse ? 0.05 : sample);
      if (pulse) buffer[0] = sample;
    };
  });
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  const errors: string[] = [];
  page.on('pageerror', (error) => errors.push(error.message));
  await openRadio(page);
  const tuner = page.getByRole('slider', { name: '收音机调谐进度', exact: true });
  await tuner.fill('6');
  await expect.poll(async () => Math.floor((await audio(page)).time)).toBe(6);
  const volume = page.getByRole('slider', { name: '收音机音量', exact: true });
  await volume.fill('0.35');
  await expect.poll(async () => (await audio(page)).volume).toBeCloseTo(0.35);
  const playbackRate = page.locator('select[aria-label="播放倍速"]:visible').last();
  await playbackRate.selectOption('1.5');
  await expect.poll(async () => (await audio(page)).playbackRate).toBeCloseTo(1.5);
  await page.locator('.newspaper-body .podcast-timecode').first().click();
  await expect.poll(async () => Math.floor((await audio(page)).time)).toBe(5);
  await expect
    .poll(
      async () => {
        const response = await page.request.get('/api/v1/podcasts/radio-test');
        return (await response.json()).episodes.find((e: { id: string }) => e.id === 'radio-6')
          .position_seconds;
      },
      { timeout: 12000 },
    )
    .toBe(5);
  const meter = page.locator('.retro-vu-window');
  const checkScale = async (showMinusTen: boolean) => {
    const { track, ticks, labels } = await meter.evaluate((element) => {
      const track = element.querySelector('.retro-vu-track')!.getBoundingClientRect();
      const marks = [...element.querySelectorAll('.retro-vu-tick')];
      return {
        track: { x: track.x, width: track.width },
        ticks: marks.map((mark) => {
          const box = mark.getBoundingClientRect();
          return { x: box.x + box.width / 2, height: box.height };
        }),
        labels: marks.flatMap((mark) => {
          const label = mark.querySelector('span');
          if (!label || getComputedStyle(label).display === 'none') return [];
          const box = label.getBoundingClientRect();
          return [{ text: label.textContent, x: box.x, right: box.right, y: box.y }];
        }),
      };
    });
    expect(ticks).toHaveLength(5);
    for (const [index, position] of [1 / 3, 2 / 3, 5 / 6, 0.95, 1].entries()) {
      expect(Math.abs(ticks[index].x - track.x - position * track.width)).toBeLessThan(0.5);
      expect(ticks[index].height).toBe(3);
    }
    expect(labels.map((label) => label.text)).toEqual(
      showMinusTen ? ['−40', '−20', '−10', '0'] : ['−40', '−20', '0'],
    );
    for (const [index, label] of labels.entries()) {
      expect(Math.abs(label.y - labels[0].y)).toBeLessThan(0.5);
      if (index) expect(label.x - labels[index - 1].right).toBeGreaterThanOrEqual(3);
    }
  };
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expect(page.locator('.fullscreen-player')).toHaveCSS(
      'background-color',
      theme === 'light' ? 'rgb(230, 225, 214)' : 'rgb(38, 34, 31)',
    );
    const radio = await page.locator('.retro-radio').boundingBox();
    const paper = await page.locator('.radio-newspaper').boundingBox();
    if (info.project.name === 'desktop') expect(Math.abs(radio!.y - paper!.y)).toBeLessThan(1);
    const leftScrew = (await page.locator('.screw-left').boundingBox())!;
    const rightScrew = (await page.locator('.screw-right').boundingBox())!;
    expect(Math.abs(leftScrew.y - rightScrew.y)).toBeLessThan(0.5);
    expect(
      Math.abs(
        leftScrew.x - radio!.x - (radio!.x + radio!.width - rightScrew.x - rightScrew.width),
      ),
    ).toBeLessThan(0.5);
    const footnote = page.locator('.retro-footnote');
    const model = (await footnote.getByText('WS-56 · PORTABLE').boundingBox())!;
    expect(model.x - leftScrew.x - leftScrew.width).toBeGreaterThanOrEqual(8);
    const programme = page.getByRole('complementary', { name: '接下来播放', exact: true });
    const order = programme.getByLabel('播客续播顺序');
    await order.focus();
    const toolbar = (await programme.locator('.programme-heading').boundingBox())!;
    const select = (await order.boundingBox())!;
    expect(select.x - toolbar.x).toBeGreaterThanOrEqual(3);
    expect(toolbar.x + toolbar.width - select.x - select.width).toBeGreaterThanOrEqual(3);
    const list = (await programme.locator('.programme-list').boundingBox())!;
    expect(list.y).toBeGreaterThanOrEqual(toolbar.y + toolbar.height - 1);
    expect(list.height).toBeGreaterThan(60);
    expect(await page.evaluate(() => document.body.scrollWidth <= innerWidth)).toBeTruthy();
    await page.locator('.podcast-stage').evaluate((el) => el.scrollTo(0, 0));
    await checkScale(info.project.name === 'desktop');
    await page.screenshot({ path: `../../artifacts/radio-${theme}-${info.project.name}.png` });
  }
  if (info.project.name === 'desktop') {
    for (const width of [320, 800]) {
      await page.setViewportSize({ width, height: 900 });
      await checkScale(false);
    }
    await page.setViewportSize({ width: 1360, height: 900 });
  }
  await meter.evaluate((element) => {
    new MutationObserver(() => {
      const level = Number(element.style.getPropertyValue('--level-current'));
      const peak = Number(element.style.getPropertyValue('--level-peak'));
      if (peak < level) document.documentElement.dataset.meterViolation = 'true';
    }).observe(element, { attributes: true, attributeFilter: ['style'] });
  });
  await page.getByRole('button', { name: '收音机播放' }).click();
  // A steady sample and a brief peak both move the bar and its held marker together.
  await expect(meter).toHaveCSS('--level-current', '0.767');
  await expect(meter).toHaveCSS('--level-peak', '0.767');
  // The meter samples every frame, so compare the held value and the marker in one pass and
  // accept it once both are stable; a reset or a repaint in between must not read as a bad offset.
  await expect
    .poll(
      async () =>
        meter.evaluate((element) => {
          const track = element.querySelector('.retro-vu-track')!.getBoundingClientRect();
          const marker = element.querySelector('.retro-vu-track b')!.getBoundingClientRect();
          const peak = Number(element.style.getPropertyValue('--level-peak'));
          return peak > 0.7 && Math.abs(marker.x - track.x - peak * track.width) < 1;
        }),
      { message: 'the held marker must sit at the peak value' },
    )
    .toBe(true);
  const marker = meter.locator('.retro-vu-track b');
  const track = meter.locator('.retro-vu-track');
  const trackBox = (await track.boundingBox())!;
  await meter.screenshot({
    path: `../../artifacts/player-audit/radio-meter-${info.project.name}.png`,
  });
  await page.evaluate(() => {
    document.documentElement.dataset.meterSample = '0.8';
    document.documentElement.dataset.meterPulse = 'true';
  });
  await expect(meter).toHaveCSS('--level-current', '0.968');
  await expect(meter).toHaveCSS('--level-peak', '0.968');
  await page.waitForTimeout(200);
  await expect(meter).toHaveCSS('--level-current', '0.968');
  await expect(meter).toHaveCSS('--level-peak', '0.968');
  await page.evaluate(() => {
    document.documentElement.dataset.meterSample = '0.05';
    document.documentElement.dataset.meterPulse = 'false';
  });
  await page.waitForTimeout(200);
  await expect(meter).toHaveCSS('--level-peak', '0.968');
  await expect
    .poll(async () =>
      Number(await meter.evaluate((el) => el.style.getPropertyValue('--level-current'))),
    )
    .toBeLessThan(0.968);
  await expect
    .poll(async () =>
      Number(await meter.evaluate((el) => el.style.getPropertyValue('--level-peak'))),
    )
    .toBeLessThan(0.968);
  await page.evaluate(() => {
    document.documentElement.dataset.meterSample = '0.9';
    document.documentElement.dataset.meterPulse = 'true';
  });
  await expect(meter).toHaveCSS('--level-current', '0.985');
  await expect(meter).toHaveCSS('--level-peak', '0.985');
  await page.getByRole('button', { name: '收音机暂停' }).click();
  await expect(meter).toHaveCSS('--level-current', '0.000');
  await expect(meter).toHaveCSS('--level-peak', '0.000');
  await page.getByRole('button', { name: '收音机播放' }).click();
  await expect(meter).toHaveAttribute('data-clipped', 'false');
  await page.evaluate(() => {
    document.documentElement.dataset.meterSample = '1';
  });
  await expect(meter).toHaveAttribute('data-clipped', 'true');
  await expect(meter).toHaveCSS('--level-peak', '1.000');
  const endX = await marker.evaluate((el) => el.getBoundingClientRect().x);
  expect(Math.abs(endX - trackBox.x - trackBox.width)).toBeLessThan(1);
  expect(await marker.evaluate((el) => getComputedStyle(el, '::before').backgroundColor)).toBe(
    'rgb(255, 73, 59)',
  );
  await page.evaluate(() => {
    document.documentElement.dataset.meterSample = '0.1';
  });
  await page.waitForTimeout(200);
  await expect(meter).toHaveCSS('--level-peak', '1.000');
  await expect
    .poll(async () =>
      Number(await meter.evaluate((el) => el.style.getPropertyValue('--level-peak'))),
    )
    .toBeLessThan(1);
  await expect(meter).toHaveAttribute('data-clipped', 'false', { timeout: 3000 });
  expect(await marker.evaluate((el) => getComputedStyle(el, '::before').backgroundColor)).toBe(
    'rgb(255, 237, 187)',
  );
  await page.evaluate(() => {
    document.documentElement.dataset.meterSample = '1';
  });
  await expect(meter).toHaveAttribute('data-clipped', 'true');
  await page.locator('audio').evaluate((audio) => audio.dispatchEvent(new Event('waiting')));
  await expect(meter).toHaveCSS('--level-current', '0.000');
  await expect(meter).toHaveCSS('--level-peak', '0.000');
  await expect(meter).toHaveAttribute('data-clipped', 'false');
  await page.locator('audio').evaluate((audio) => audio.dispatchEvent(new Event('playing')));
  await expect(meter).toHaveCSS('--level-current', '1.000');
  await expect(meter).toHaveAttribute('data-clipped', 'true');
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await expect(page.locator('.retro-vu-window i').first()).toHaveCSS('animation-name', 'none');
  await expect(page.locator('.retro-vu-window')).toHaveCSS('--level-current', '0.000');
  await expect(page.locator('.retro-vu-window')).toHaveCSS('--level-peak', '0.000');
  await expect(meter).toHaveAttribute('data-clipped', 'false');
  await page.emulateMedia({ reducedMotion: 'no-preference' });
  await expect(meter).toHaveCSS('--level-current', '1.000');
  await expect(meter).toHaveAttribute('data-clipped', 'true');
  await page.locator('audio').evaluate((audio) => audio.dispatchEvent(new Event('error')));
  await expect(meter).toHaveCSS('--level-current', '0.000');
  await expect(meter).toHaveCSS('--level-peak', '0.000');
  await expect(meter).toHaveAttribute('data-clipped', 'false');
  await expect(page.locator('html')).not.toHaveAttribute('data-meter-violation', 'true');
  expect(errors).toEqual([]);
});

test('倍速即时生效、切集刷新保留，音乐正常速度且播客偏好不丢失', async ({ page }) => {
  await openRadio(page);
  const fullscreen = page.getByRole('dialog', { name: '播客全屏播放', exact: true });
  const speed = fullscreen.getByLabel('播放倍速', { exact: true });
  for (const value of ['0.5', '0.75', '1', '1.25', '1.5', '1.75', '2']) {
    await speed.selectOption(value);
    await expect.poll(async () => (await audio(page)).playbackRate).toBe(Number(value));
  }
  await speed.selectOption('1.5');
  await fullscreen.getByRole('button', { name: '下一集', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-5/stream');
  await expect.poll(async () => (await audio(page)).playbackRate).toBe(1.5);
  await fullscreen.getByRole('button', { name: '收音机暂停', exact: true }).click();
  await page.reload();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(speed).toHaveValue('1.5');
  await expect.poll(async () => (await audio(page)).playbackRate).toBe(1.5);
  expect((await audio(page)).paused).toBe(true);
  await page.getByRole('button', { name: '收起全屏播放' }).click();
  await section(page, '全部歌曲');
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).playbackRate).toBe(1);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.locator('.episode-play-btn').first().click();
  await expect.poll(async () => (await audio(page)).playbackRate).toBe(1.5);
});

test('跳转边界、按钮中心对齐和报纸自适应宽度', async ({ page }, info) => {
  await openRadio(page);
  const fullscreen = page.getByRole('dialog', { name: '播客全屏播放', exact: true });
  await fullscreen.getByRole('button', { name: '前进30秒', exact: true }).click();
  await expect
    .poll(async () => {
      const state = await audio(page);
      return Math.abs(state.time - (state.duration - 0.05));
    })
    .toBeLessThan(0.1);
  await fullscreen.getByRole('button', { name: '后退15秒', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBe(0);
  await page.mouse.move(0, 0);
  const sizes =
    info.project.name === 'desktop'
      ? [
          { width: 1440, height: 1000 },
          { width: 1280, height: 720 },
          { width: 1024, height: 768 },
        ]
      : [page.viewportSize()!];
  for (const size of sizes) {
    await page.setViewportSize(size);
    const centers = await fullscreen.locator('.podcast-transport > button').evaluateAll((buttons) =>
      buttons.map((button) => {
        const box = button.getBoundingClientRect();
        return box.y + box.height / 2;
      }),
    );
    expect(Math.max(...centers) - Math.min(...centers)).toBeLessThan(1);
    await expect(fullscreen.locator('.retro-antenna')).toHaveCount(0);
    await expect(fullscreen.getByRole('complementary', { name: '节目档案' })).toHaveCount(0);
    const bodyBox = await fullscreen.locator('.newspaper-body').boundingBox();
    const headerBox = await fullscreen.locator('.newspaper-article-header').boundingBox();
    expect(Math.abs(headerBox!.width - bodyBox!.width)).toBeLessThan(1);
    expect(Math.abs(headerBox!.x - bodyBox!.x)).toBeLessThan(1);
    expect(await page.evaluate(() => document.body.scrollWidth <= innerWidth)).toBe(true);
    const footer = await fullscreen.locator('.fullscreen-controls').boundingBox();
    expect(footer!.y + footer!.height).toBeLessThanOrEqual(size.height + 1);
    await page.screenshot({ path: `../../artifacts/radio-layout-${size.width}.png` });
  }
});

test('自然播完顺着当前节目接续，加入待播只写入列表', async ({ page }) => {
  await openRadio(page);
  await page.getByRole('button', { name: '收起全屏播放' }).click();
  await page.locator('.episode-title-button').filter({ hasText: '第 3 集' }).click();
  const saved = page.waitForResponse(
    (response) =>
      response.url().endsWith('/api/v1/podcasts/queue') && response.request().method() === 'PUT',
  );
  await page.getByRole('button', { name: '加入待播', exact: true }).click();
  expect((await saved).ok()).toBeTruthy();
  const queued = await (await page.request.get('/api/v1/podcasts/queue')).json();
  expect(queued.items.map((item: { episode_id: string }) => item.episode_id)).toEqual(['radio-3']);
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.locator('.programme-track').first()).toContainText('第 5 集');
  const duration = await audioDuration(page);
  await page
    .getByRole('slider', { name: '播放进度', exact: true })
    .last()
    .fill((duration - 0.2).toFixed(1));
  await page.getByRole('button', { name: '收音机播放' }).click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-5/stream');
  await page.getByRole('button', { name: '收音机暂停' }).click();
  await expect
    .poll(async () => {
      const response = await page.request.get('/api/v1/podcasts/radio-test');
      return (await response.json()).episodes.find((e: { id: string }) => e.id === 'radio-6')
        .completed;
    })
    .toBe(true);
  const stillQueued = await (await page.request.get('/api/v1/podcasts/queue')).json();
  expect(stillQueued.items.map((item: { episode_id: string }) => item.episode_id)).toEqual([
    'radio-3',
  ]);
});

test('账号级自动续播关闭且无单节目覆盖时生效，保存节目设置保留全局关闭', async ({ page }) => {
  await openRadio(page);
  // Simulate Android turning off account-level auto_continue with no per-show override for radio-test.
  const disabled = await page.request.put('/api/v1/podcasts/queue/preferences', {
    headers: { 'X-Wildstring-Client': 'android' },
    data: {
      default_action: 'queue_last',
      auto_limit: 3,
      auto_continue: false,
      shows: {},
    },
  });
  expect(disabled.ok()).toBeTruthy();
  await page.evaluate(() => {
    for (const key of Object.keys(localStorage)) {
      if (
        key.startsWith('wildstring:podcast-order:') ||
        key.startsWith('wildstring:podcast-account:')
      ) {
        localStorage.removeItem(key);
      }
    }
  });
  await page.reload();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.getByLabel('播客续播顺序')).toHaveValue('off');
  await expect(page.getByText('已关闭，播完即停')).toBeVisible();
  await expect(page.locator('.programme-track')).toHaveCount(0);

  // Saving show delivery or show playback preference on Web must preserve account auto_continue=false.
  const putPromise = page.waitForResponse(
    (response) =>
      response.url().includes('/podcasts/queue/preferences') &&
      response.request().method() === 'PUT',
  );
  await page.getByLabel('播客续播顺序').selectOption('asc');
  const putResp = await putPromise;
  expect(putResp.ok()).toBeTruthy();
  const savedPrefs = await putResp.json();
  expect(savedPrefs.auto_continue).toBe(false);
  expect(savedPrefs.shows['radio-test']).toMatchObject({
    order: 'asc',
    auto_continue: true,
  });
});

test('音乐单曲循环不接管播客结束，节目线不改走待播列表', async ({ page }) => {
  await openRadio(page);

  const secondDetail = {
    podcast: {
      id: 'radio-second',
      title: '夜间故事测试',
      author: '撒野测试',
      description: '',
      feed_url: 'https://example.invalid/radio-second.xml',
      cover_url: '',
      auto_update: false,
      download_policy: 'none',
      created_at: '2026-01-01T00:00:00Z',
    },
    episodes: [1, 2, 3].map((n) => ({
      id: `radio-${n}`,
      podcast_id: 'radio-second',
      podcast_title: '夜间故事测试',
      author: '撒野测试',
      cover_url: '',
      guid: `radio-${n}`,
      title: `夜间第 ${n} 集`,
      description: '',
      audio_url: 'https://example.invalid/audio.mp3',
      duration_seconds: 25,
      pub_date: `2026-02-0${n}T00:00:00Z`,
      episode_number: n,
      season_number: null,
      created_at: '2026-02-01T00:00:00Z',
      download_status: 'downloaded',
      position_seconds: 0,
      completed: false,
    })),
  };

  let remoteQueueState = {
    version: 1,
    device_id: 'test-seed',
    items: [
      { episode_id: 'radio-6', origin: 'manual' },
      { episode_id: 'radio-1', origin: 'manual' },
    ],
  };

  await page.route('**/api/v1/podcasts/radio-second/playback', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(secondDetail),
    });
  });
  await page.route(/\/api\/v1\/podcasts\/episodes\/radio-[123]$/, async (route) => {
    const id = route.request().url().split('/').pop()!;
    const episode = secondDetail.episodes.find((ep) => ep.id === id) ?? secondDetail.episodes[0];
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(episode),
    });
  });
  await page.route('**/api/v1/podcasts/queue', async (route) => {
    if (route.request().method() === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(remoteQueueState),
      });
      return;
    }
    const body = route.request().postDataJSON();
    remoteQueueState = {
      version: remoteQueueState.version + 1,
      device_id: body.device_id ?? 'web',
      items: body.items ?? [],
    };
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(remoteQueueState),
    });
  });
  await page.route('**/api/v1/podcasts/queue/preferences', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        default_action: 'queue_last',
        auto_limit: 3,
        auto_continue: true,
        shows: {
          'radio-test': {
            action: 'queue_last',
            auto_limit: 3,
            order: 'follow',
            skip_completed: true,
            auto_continue: true,
          },
          'radio-second': {
            action: 'queue_last',
            auto_limit: 3,
            order: 'asc',
            skip_completed: true,
            auto_continue: true,
          },
        },
      }),
    });
  });

  // Enable music repeat_one first, then start podcast playback.
  await page.evaluate(() => {
    for (const key of Object.keys(localStorage)) {
      if (key.startsWith('wildstring-playback')) {
        try {
          const parsed = JSON.parse(localStorage.getItem(key) || '{}');
          localStorage.setItem(key, JSON.stringify({ ...parsed, mode: 'repeat_one' }));
        } catch {
          // ignore
        }
      }
    }
  });
  await page.reload();
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.locator('.episode-play-btn').first().click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await page.getByRole('button', { name: '收音机暂停', exact: true }).click();
  await expect(page.locator('.programme-track').first()).toContainText('第 5 集');

  // Finishing radio-6 stays on 午后广播. Music repeat-one does not replay it, and the other show in the queue is not next.
  const firstDuration = await audioDuration(page);
  await page
    .getByRole('slider', { name: '播放进度', exact: true })
    .last()
    .fill((firstDuration - 0.2).toFixed(1));
  await page.getByRole('button', { name: '收音机播放' }).click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-5/stream');
  await page.getByRole('button', { name: '收音机暂停' }).click();
  expect(remoteQueueState.items.map((item) => item.episode_id)).toEqual(['radio-1']);

  await page.getByRole('button', { name: '收起全屏播放' }).click();
  // The queue play action lives on the station list, not on a show page.
  await expect(page.getByRole('button', { name: '▶ 播放待播列表 (1)', exact: true })).toHaveCount(
    0,
  );
  await page.getByRole('button', { name: '← 返回电台列表' }).click();
  await page.getByRole('button', { name: '▶ 播放待播列表 (1)', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-1/stream');
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.getByText('顺着待播列表播放')).toBeVisible();
  await expect(page.locator('.programme-settings')).toHaveCount(0);
  const secondDuration = await audioDuration(page);
  await page
    .getByRole('slider', { name: '播放进度', exact: true })
    .last()
    .fill((secondDuration - 0.2).toFixed(1));
  await expect.poll(() => remoteQueueState.items).toEqual([]);
  expect((await audio(page)).source).not.toContain('/episodes/radio-2/stream');
});

for (const lateRead of [false, true]) {
  test(`待播弹窗跟随未完成的快捷保存刷新${lateRead ? '，迟到读取不回滚' : ''}`, async ({
    page,
  }, info) => {
    if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
    await login(page);
    await resetPodcastQueue(page);
    const current = await (await page.request.get('/api/v1/podcasts/queue')).json();
    const seeded = await page.request.put('/api/v1/podcasts/queue', {
      headers: { 'X-Wildstring-Client': 'web' },
      data: {
        version: current.version,
        device_id: 'dialog-sync-test',
        items: [6, 5].map((n) => ({ episode_id: `radio-${n}`, origin: 'manual' })),
      },
    });
    expect(seeded.ok()).toBeTruthy();
    await page.reload();
    await podcastCatalog(page);
    await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    await page.getByRole('button', { name: /全部单集/ }).click();
    const row = (n: number) =>
      page.locator('.podcast-episode-row').filter({ hasText: `第 ${n} 集` });
    await expect(row(5).getByRole('button', { name: '✓ 已待播', exact: true })).toBeVisible();

    let releaseSave = () => {};
    const saveGate = new Promise<void>((resolve) => {
      releaseSave = resolve;
    });
    let saveStarted = () => {};
    const saving = new Promise<void>((resolve) => {
      saveStarted = resolve;
    });
    let releaseRead = () => {};
    const readGate = new Promise<void>((resolve) => {
      releaseRead = resolve;
    });
    let readStarted = () => {};
    const reading = new Promise<void>((resolve) => {
      readStarted = resolve;
    });
    let holdSave = true;
    let holdRead = true;
    const writtenQueues: string[][] = [];
    await page.route('**/api/v1/podcasts/queue', async (route) => {
      if (route.request().method() === 'PUT') {
        const { items } = route.request().postDataJSON();
        writtenQueues.push(items.map((item: { episode_id: string }) => item.episode_id));
        if (holdSave) {
          holdSave = false;
          saveStarted();
          await saveGate;
        }
      } else if (route.request().method() === 'GET' && holdRead) {
        holdRead = false;
        // Capture the real old server snapshot, rather than inventing a mock response.
        const response = await route.fetch();
        readStarted();
        if (lateRead) await readGate;
        await route.fulfill({ response });
        return;
      }
      await route.continue();
    });
    const dialog = page.getByRole('dialog', { name: '待播列表' });
    const titles = dialog
      .getByRole('region', { name: '待播单集' })
      .locator('.podcast-inbox-item strong');
    const expected = [6, 4].map((n) => `第 ${n} 集：给午后的一封声音来信`);
    try {
      await row(5).getByRole('button', { name: '✓ 已待播', exact: true }).click();
      await saving;
      await row(4).getByRole('button', { name: '+ 待播', exact: true }).click();
      await page.getByRole('button', { name: '待播列表', exact: true }).click();
      await reading;
      if (!lateRead) {
        await expect(titles).toHaveText([6, 5].map((n) => `第 ${n} 集：给午后的一封声音来信`));
      }
      releaseSave();
      await expect
        .poll(async () => {
          const queue = await (await page.request.get('/api/v1/podcasts/queue')).json();
          return queue.items.map((item: { episode_id: string }) => item.episode_id);
        })
        .toEqual(['radio-6', 'radio-4']);
      await expect(titles).toHaveText(expected);
      if (lateRead) {
        // Wait for the stale queue snapshot to resolve before checking its generation guard.
        const staleRows = page.waitForResponse(
          (response) =>
            response.url().endsWith('/podcasts/queue/resolve') &&
            response.request().postDataJSON().episode_ids.includes('radio-5'),
        );
        releaseRead();
        await (await staleRows).finished();
        await page.evaluate(
          () =>
            new Promise<void>((resolve) => {
              requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
            }),
        );
        await expect(titles).toHaveText(expected);
      }
      // The refreshed content must carry its matching version into the next edit.
      await dialog.getByRole('button', { name: /上移.*第 4 集/ }).click();
      await expect
        .poll(async () => {
          const queue = await (await page.request.get('/api/v1/podcasts/queue')).json();
          return queue.items.map((item: { episode_id: string }) => item.episode_id);
        })
        .toEqual(['radio-4', 'radio-6']);
      await expect(titles).toHaveText([...expected].reverse());
      if (!lateRead) {
        for (const theme of ['light', 'dark']) {
          await page.evaluate((value) => {
            localStorage.setItem('wildstring-theme', value);
            window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
          }, theme);
          await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
          await dialog.screenshot({
            animations: 'disabled',
            path: `../../artifacts/queue-dialog-sync-${theme}-${info.project.name}.png`,
          });
        }
      }
      await dialog
        .getByRole('listitem')
        .filter({ hasText: expected[0] })
        .getByRole('button', { name: '移除', exact: true })
        .click();
      await expect(titles).toHaveText([expected[1]]);
      expect(writtenQueues).toEqual([
        ['radio-6'],
        ['radio-6', 'radio-4'],
        ['radio-4', 'radio-6'],
        ['radio-4'],
      ]);
      await dialog.getByRole('button', { name: '关闭', exact: true }).click();
      await expect(dialog).toBeHidden();
    } finally {
      releaseSave();
      releaseRead();
      await page.unrouteAll({ behavior: 'wait' });
    }
  });
}

test('单集行快捷待播切换、统一待播列表一键播放及底栏播放来源', async ({ page }, info) => {
  await login(page);
  await podcastCatalog(page);
  // Clear the remote queue. Episode 4 is added from the row later, in list order.
  const headers = { 'X-Wildstring-Client': 'web' };
  const currentQueue = await (await page.request.get('/api/v1/podcasts/queue')).json();
  const clearResp = await page.request.put('/api/v1/podcasts/queue', {
    headers,
    data: { version: currentQueue.version, device_id: 'test-reset', items: [] },
  });
  expect(clearResp.ok()).toBeTruthy();

  await page.reload();
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.getByRole('button', { name: /^已关注/ }).click();
  await expect(page.getByRole('menuitemradio', { checked: true })).toHaveCount(1);
  await page.keyboard.press('Escape');
  await page.getByRole('button', { name: /全部单集/ }).click();

  const row = (number: number) =>
    page.locator('.podcast-episode-row').filter({ hasText: `第 ${number} 集` });

  // 1. Quick inline "+ 待播" edits the list and does not load a current episode.
  await row(6).getByRole('button', { name: '+ 待播', exact: true }).click();
  await expect(row(6).getByRole('button', { name: '✓ 已待播', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  await expect(
    page.locator('.player').getByRole('button', { name: '播放', exact: true }),
  ).toBeDisabled();
  await row(5).getByRole('button', { name: '+ 待播', exact: true }).click();
  await expect(row(5).getByRole('button', { name: '✓ 已待播', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );

  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await page.screenshot({
      path: `../../artifacts/podcast-inline-queue-${theme}-${info.project.name}.png`,
    });
  }

  // 2. Clicking "✓ 已待播" removes the episode from the queue
  await row(5).getByRole('button', { name: '✓ 已待播', exact: true }).click();
  await expect(row(5).getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();
  await row(4).getByRole('button', { name: '+ 待播', exact: true }).click();

  // 3. The pending dialog is the queue order, including a manually reordered row.
  await page.getByRole('button', { name: '待播列表', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '待播列表' });
  const pendingRegion = dialog.getByRole('region', { name: '待播单集' });
  await expect(pendingRegion.locator('.podcast-inbox-item strong')).toHaveText([
    '第 6 集：给午后的一封声音来信',
    '第 4 集：给午后的一封声音来信',
  ]);
  await expect(dialog.getByRole('button', { name: '▶ 播放全部', exact: true })).toBeVisible();

  // Reorder "第 4 集" above "第 6 集", reopen dialog, and verify manual order does not snap back to added_at
  const reorderSave = page.waitForResponse(
    (response) =>
      response.url().endsWith('/api/v1/podcasts/queue') && response.request().method() === 'PUT',
  );
  await pendingRegion.getByRole('button', { name: /上移.*第 4 集/ }).click();
  await reorderSave;
  await expect(pendingRegion.locator('.podcast-inbox-item strong')).toHaveText([
    '第 4 集：给午后的一封声音来信',
    '第 6 集：给午后的一封声音来信',
  ]);
  await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  await expect(dialog).toBeHidden();
  await page.getByRole('button', { name: '待播列表', exact: true }).click();
  await expect(pendingRegion.locator('.podcast-inbox-item strong')).toHaveText([
    '第 4 集：给午后的一封声音来信',
    '第 6 集：给午后的一封声音来信',
  ]);
  const restoreSave = page.waitForResponse(
    (response) =>
      response.url().endsWith('/api/v1/podcasts/queue') && response.request().method() === 'PUT',
  );
  await pendingRegion.getByRole('button', { name: /上移.*第 6 集/ }).click();
  await restoreSave;
  await expect(pendingRegion.locator('.podcast-inbox-item strong')).toHaveText([
    '第 6 集：给午后的一封声音来信',
    '第 4 集：给午后的一封声音来信',
  ]);

  await dialog.getByRole('tab', { name: /新集自动加入待播/ }).click();
  const deliveryRegion = dialog.getByRole('region', { name: '新集自动加入待播' });
  await expect(deliveryRegion).toBeVisible();
  await expect(deliveryRegion.getByLabel('午后广播测试新集自动待播')).toBeVisible();
  await deliveryRegion.getByLabel('午后广播测试新集自动待播').selectOption('ignore');
  await expect(deliveryRegion.getByLabel('午后广播测试新集自动待播')).toHaveValue('ignore');
  await dialog.getByRole('tab', { name: /待播单集/ }).click();
  await dialog.screenshot({
    path: `../../artifacts/podcast-inbox-dialog-${info.project.name}.png`,
  });

  // Start playing all pending episodes via "▶ 播放全部" (also verify bottom bar hides the lyrics/detail toggle button for podcasts)
  await dialog.getByRole('button', { name: '▶ 播放全部', exact: true }).click();
  await expect(dialog).toBeHidden();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-6/stream');
  await expect(page.locator('.lyrics-toggle')).toHaveCount(0);
  await page.getByRole('button', { name: '暂停', exact: true }).click();

  // 4. The cloud line must not offer the show continuation.
  await page.getByRole('button', { name: '接下来播放', exact: true }).last().click();
  const queuePanel = page.getByRole('complementary', { name: '接下来播放', exact: true });
  await expect(queuePanel).toBeVisible();
  await expect(queuePanel.getByRole('group', { name: '自动续播' })).toHaveCount(0);
  await queuePanel.screenshot({
    path: `../../artifacts/podcast-queue-panel-${info.project.name}.png`,
  });
  await queuePanel.getByRole('button', { name: '关闭队列', exact: true }).click();
});

test('默认待播规则只影响以后新关注的节目，当前规则在重开后保持', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  const endpoint = '/api/v1/podcasts/queue/preferences';
  const original = await (await page.request.get(endpoint)).json();
  const headers = { 'X-Wildstring-Client': 'web' };
  const dialog = page.getByRole('dialog', { name: '待播列表' });
  const open = async () => {
    await page.getByRole('button', { name: '待播列表', exact: true }).click();
    await dialog.getByRole('tab', { name: /新集自动加入待播/ }).click();
  };
  const account = dialog.getByRole('combobox', { name: '新关注节目默认' });
  const existing = dialog.getByRole('combobox', { name: '午后广播测试新集自动待播' });
  try {
    const setup = await page.request.put(endpoint, {
      headers,
      data: {
        default_action: 'queue_next',
        auto_limit: 9,
        auto_continue: false,
        shows: {},
      },
    });
    expect(setup.ok()).toBeTruthy();
    await open();
    await expect(existing).toHaveValue('queue_next');
    await account.selectOption('ignore');
    await expect(account).toHaveValue('ignore');
    await expect(existing).toHaveValue('queue_next');
    await dialog.getByRole('button', { name: '关闭', exact: true }).click();
    await open();
    await expect(account).toHaveValue('ignore');
    await expect(existing).toHaveValue('queue_next');
    await account.selectOption('queue_last');
    await expect(account).toHaveValue('queue_last');
    const saved = await (await page.request.get(endpoint)).json();
    expect(saved.shows['radio-test']).toMatchObject({
      action: 'queue_next',
      auto_continue: false,
      auto_limit: 9,
    });
  } finally {
    expect((await page.request.put(endpoint, { headers, data: original })).ok()).toBeTruthy();
  }
});

test('待播仅把移动的单集转为手动，单节目分发保存失败恢复原值', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  let items = [5, 6, 4].map((n) => ({ episode_id: `radio-${n}`, origin: 'rule' }));
  let written: typeof items = [];
  let version = 1;
  await page.route('**/api/v1/podcasts/queue', (route) => {
    if (route.request().method() === 'PUT') {
      items = written = route.request().postDataJSON().items;
      return route.fulfill({ json: { version: ++version, items, notice: '' } });
    }
    return route.fulfill({ json: { version, items, device_id: '', updated_at: null } });
  });
  await page.route('**/api/v1/podcasts/queue/preferences', (route) =>
    route.request().method() === 'PUT'
      ? route.fulfill({ status: 503, json: { detail: 'temporary_failure' } })
      : route.fulfill({ json: { auto_limit: 3, default_action: 'queue_last', shows: {} } }),
  );
  await podcastCatalog(page);
  await page.getByRole('button', { name: '待播列表', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '待播列表' });
  await dialog.getByRole('button', { name: /上移 .*第 6 集/ }).click();
  await expect
    .poll(() => written.map(({ episode_id, origin }) => [episode_id, origin]))
    .toEqual([
      ['radio-6', 'manual'],
      ['radio-5', 'rule'],
      ['radio-4', 'rule'],
    ]);

  await dialog.getByRole('tab', { name: /新集自动加入待播/ }).click();
  const account = dialog.getByRole('combobox', { name: '新关注节目默认' });
  await account.selectOption('ignore');
  await expect(dialog.getByRole('alert')).toContainText('未能保存新关注节目的默认设置');
  await expect(account).toHaveValue('queue_last');
  const rule = dialog.getByRole('combobox', { name: '午后广播测试新集自动待播', exact: true });
  await expect(rule).toHaveValue('queue_last');
  await rule.selectOption('ignore');
  await expect(dialog.getByRole('alert')).toContainText('暂时无法保存节目新集自动待播');
  await expect(rule).toHaveValue('queue_last');
  await captureThemes(page, dialog, info, 'audit-inbox');
  await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const showRule = page.getByRole('button', { name: '已关注 · 队尾' });
  await showRule.click();
  await expect(page.getByRole('menuitemradio', { name: '自动加到队尾' })).toBeChecked();
  await page.getByRole('menuitemradio', { name: '仅关注' }).click();
  await expect(page.locator('.podcast-meta-card').getByRole('alert')).toBeVisible();
  await expect(showRule).toBeVisible();
});

test('共享音频翻页请求期间锁住按钮，失败后保留原页并允许重试', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  let release = () => {};
  const firstNextPage = new Promise<void>((resolve) => {
    release = resolve;
  });
  let attempts = 0;
  await page.route('**/api/v1/podcasts/resources?*', async (route) => {
    const offset = Number(new URL(route.request().url()).searchParams.get('offset'));
    if (offset === 50 && ++attempts === 1) {
      await firstNextPage;
      return route.fulfill({ status: 503, json: { detail: '暂时无法读取共享音频' } });
    }
    return route.fulfill({
      json: {
        total: 51,
        total_bytes: 1_048_576,
        items: [
          {
            id: `resource-${offset}`,
            title: offset ? '第二页测试单集' : '第一页测试单集',
            podcast_title: '午后广播测试',
            reference_count: 1,
            size_bytes: 524288,
            version: 1,
            active: false,
            protected: false,
          },
        ],
      },
    });
  });
  await manageTab(page, '共享音频管理');
  const panel = page.getByRole('region', { name: '共享音频管理', exact: true });
  await expect(panel.getByText('第一页测试单集')).toBeVisible();
  const next = panel.getByRole('button', { name: '下一页' });
  const previous = panel.getByRole('button', { name: '上一页' });
  await next.click();
  try {
    await expect(panel).toHaveAttribute('aria-busy', 'true');
    await expect(next).toBeDisabled();
    await expect(previous).toBeDisabled();
    await expect(panel.getByText('第一页测试单集')).toBeVisible();
  } finally {
    release();
  }
  await expect(panel.getByRole('alert')).toContainText('暂时无法读取共享音频');
  await next.click();
  await expect(panel.getByText('第二页测试单集')).toBeVisible();
  await expect(previous).toBeEnabled();
  await expect(next).toBeDisabled();
  await captureThemes(
    page,
    panel.locator('.podcast-resource-pagination'),
    info,
    'audit-resources',
    {
      viewport: true,
    },
  );
  await previous.click();
  await expect(panel.getByText('第一页测试单集')).toBeVisible();
});

test('失败单集显示翻译后的下载重试并重新保存', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  await podcastCatalog(page);
  const podcasts = await (await page.request.get('/api/v1/podcasts')).json();
  const { id } = podcasts.find((show: { title: string }) => show.title === '午后广播测试')!;
  let retried = false;
  await page.route(`**/api/v1/podcasts/${id}/episodes?*`, async (route) => {
    const response = await route.fetch();
    const detail = await response.json();
    const episode = detail.episodes.find((item: { id: string }) => item.id === 'radio-6');
    episode.download_status = retried ? 'downloaded' : 'failed';
    episode.resource_saved = retried;
    return route.fulfill({ response, json: detail });
  });
  await page.route('**/api/v1/podcasts/episodes/radio-6/download', (route) => {
    retried = route.request().method() === 'POST';
    return route.fulfill({ json: { saved: true, reused: true } });
  });
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.getByRole('button', { name: /全部单集/ }).click();
  const row = page.locator('.podcast-episode-row').filter({ hasText: '第 6 集' });
  const retry = row.getByRole('button', { name: '重试', exact: true });
  await expect(retry).toBeVisible();
  await captureThemes(page, row, info, 'audit-download-retry');
  await retry.click();
  await expect.poll(() => retried).toBe(true);
  await expect(retry).toHaveCount(0);
});

test('待播列表重排冲突不静默覆盖，规则读取失败支持重试且不重置上限', async ({
  page,
  isMobile,
}, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  let serverVersion = 1;
  let serverItems = [
    { episode_id: 'radio-6', origin: 'manual', added_at: '2026-10-01T00:00:00Z' },
    { episode_id: 'radio-4', origin: 'manual', added_at: '2026-10-01T00:01:00Z' },
  ];
  const queueWrites: { version: number; episodeIds: string[]; status: number }[] = [];
  await page.route('**/api/v1/podcasts/queue', (route) => {
    const method = route.request().method();
    if (method === 'GET') {
      return route.fulfill({
        json: {
          version: serverVersion,
          device_id: 'test-device',
          items: serverItems,
          updated_at: null,
          notice: '',
        },
      });
    }
    if (method === 'PUT') {
      const body = route.request().postDataJSON() as {
        version: number;
        items: { episode_id: string; origin: string; added_at?: string }[];
      };
      if (body.version !== serverVersion) {
        queueWrites.push({
          version: body.version,
          episodeIds: body.items.map((item) => item.episode_id),
          status: 409,
        });
        return route.fulfill({
          status: 409,
          json: {
            detail: {
              code: 'podcast_queue_conflict',
              current: { version: serverVersion, items: serverItems },
            },
          },
        });
      }
      serverVersion += 1;
      serverItems = body.items.map((item, idx) => ({
        episode_id: item.episode_id,
        origin: item.origin,
        added_at: item.added_at ?? `2026-10-01T00:02:0${idx}Z`,
      }));
      queueWrites.push({
        version: body.version,
        episodeIds: serverItems.map((item) => item.episode_id),
        status: 200,
      });
      return route.fulfill({ json: { version: serverVersion, items: serverItems, notice: '' } });
    }
    return route.continue();
  });

  let failPrefsLoad = true;
  let savedPrefsBody: {
    default_action: string;
    auto_limit: number;
    shows: Record<string, { action: string; auto_limit: number }>;
  } | null = null;
  await page.route('**/api/v1/podcasts/queue/preferences', (route) => {
    if (route.request().method() === 'GET') {
      if (failPrefsLoad) {
        return route.fulfill({ status: 500, json: { detail: 'temporary_failure' } });
      }
      return route.fulfill({
        json: {
          default_action: 'queue_last',
          auto_limit: 5,
          auto_continue: true,
          shows: {
            'radio-test': {
              action: 'queue_last',
              auto_limit: 20,
              order: 'follow',
              skip_completed: true,
              auto_continue: true,
            },
          },
        },
      });
    }
    if (route.request().method() === 'PUT') {
      savedPrefsBody = route.request().postDataJSON();
      return route.fulfill({ json: savedPrefsBody });
    }
    return route.continue();
  });

  await podcastCatalog(page);
  await page.getByRole('button', { name: '待播列表', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '待播列表' });
  const pendingRegion = dialog.getByRole('region', { name: '待播单集' });
  await expect(pendingRegion.locator('.podcast-inbox-item strong')).toHaveText([
    '第 6 集：给午后的一封声音来信',
    '第 4 集：给午后的一封声音来信',
  ]);

  // Another device appends radio-5 before Web reorders.
  serverVersion = 2;
  serverItems = [
    ...serverItems,
    { episode_id: 'radio-5', origin: 'rule', added_at: '2026-10-01T00:02:00Z' },
  ];

  await pendingRegion.getByRole('button', { name: /上移.*第 4 集/ }).click();
  const conflictBanner = dialog.locator('.podcast-inbox-conflict');
  await expect(conflictBanner).toBeVisible();
  await expect(conflictBanner.getByRole('button', { name: '使用服务器列表' })).toBeVisible();
  await expect(conflictBanner.getByRole('button', { name: '用本机列表覆盖' })).toBeVisible();
  await expect(conflictBanner.getByRole('button', { name: '仅保留本机' })).toBeVisible();
  await expect
    .poll(() => serverItems.map((item) => item.episode_id))
    .toEqual(['radio-6', 'radio-4', 'radio-5']);
  await captureThemes(page, dialog, info, 'audit-inbox-conflict');

  // Keep local order, then retry move -> must still hit 409 and never erase radio-5!
  await conflictBanner.getByRole('button', { name: '仅保留本机' }).click();
  await expect(conflictBanner).toBeHidden();
  await expect(dialog.getByRole('alert')).toContainText('已保留本机待播顺序');
  await pendingRegion.getByRole('button', { name: /上移.*第 6 集/ }).click();
  await expect(conflictBanner).toBeVisible();
  expect(queueWrites.every((entry) => entry.status === 409)).toBe(true);
  expect(serverItems.map((item) => item.episode_id)).toEqual(['radio-6', 'radio-4', 'radio-5']);

  // Accept server list -> refreshes to full 3 items.
  await conflictBanner.getByRole('button', { name: '使用服务器列表' }).click();
  await expect(conflictBanner).toBeHidden();
  await expect(pendingRegion.locator('.podcast-inbox-item strong')).toHaveText([
    '第 6 集：给午后的一封声音来信',
    '第 4 集：给午后的一封声音来信',
    '第 5 集：给午后的一封声音来信',
  ]);

  // Rules tab shows retryable error when preferences failed to load, and preserves custom limit on save after retry.
  await dialog.getByRole('tab', { name: /新集自动加入待播/ }).click();
  const rulesError = dialog.locator('.podcast-inbox-rules-error');
  await expect(rulesError).toBeVisible();
  await captureThemes(page, dialog, info, 'audit-inbox-rules-error');

  failPrefsLoad = false;
  await rulesError.getByRole('button', { name: '重试', exact: true }).click();
  const deliveryRegion = dialog.getByRole('region', { name: '新集自动加入待播' });
  const showSelect = deliveryRegion.getByRole('combobox', { name: '午后广播测试新集自动待播' });
  await expect(showSelect).toHaveValue('queue_last');
  await showSelect.selectOption('ignore');
  await expect
    .poll(() => savedPrefsBody?.shows?.['radio-test'])
    .toMatchObject({
      action: 'ignore',
      auto_limit: 20,
    });
});

test('761px 播客页头含待播项时保持居中，读取单集失败不提前报成功', async ({ page }) => {
  await page.route('**/api/v1/podcasts/queue', (route) =>
    route.fulfill({
      json: { version: 1, items: [{ episode_id: 'missing-wave', origin: 'manual' }] },
    }),
  );
  let release!: () => void;
  const hold = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route('**/api/v1/podcasts/queue/resolve', async (route) => {
    await hold;
    await route.fulfill({ status: 503, json: { detail: 'fixture_unavailable' } });
  });
  await login(page);
  await section(page, '播客');
  const play = page.getByRole('button', { name: '▶ 播放待播列表 (1)', exact: true });
  await expect(play).toBeVisible();
  for (const reducedMotion of ['no-preference', 'reduce'] as const) {
    await page.emulateMedia({ reducedMotion });
    await page.setViewportSize({ width: 1360, height: 900 });
    await page.evaluate(() => new Promise(requestAnimationFrame));
    await page.setViewportSize({ width: 761, height: 720 });
    const frames = await page
      .locator('.podcasts-header :is(h1,button):visible')
      .evaluateAll(async (items) => {
        const samples = [];
        for (let i = 0; i < 16; i++) {
          await new Promise(requestAnimationFrame);
          samples.push(
            items.map((item) => {
              const { x, y, width, height } = item.getBoundingClientRect();
              return [x, y, width, height];
            }),
          );
        }
        return samples;
      });
    expect(frames[0].length).toBeGreaterThanOrEqual(6);
    for (const frame of frames) expect(frame).toEqual(frames[0]);
  }
  await page.emulateMedia({ reducedMotion: 'no-preference' });
  const bell = (await page.getByRole('button', { name: '通知中心', exact: true }).boundingBox())!;
  const offsets = await page.locator('.podcasts-header :is(h1,button):visible').evaluateAll(
    (items, center) =>
      items.map((item) => {
        const box = item.getBoundingClientRect();
        return {
          label: item.textContent || item.getAttribute('aria-label'),
          dy: box.y + box.height / 2 - center,
        };
      }),
    bell.y + bell.height / 2,
  );
  console.log('761px', JSON.stringify(offsets));
  for (const { dy } of offsets) expect(Math.abs(dy)).toBeLessThanOrEqual(2);
  await captureExperience(page, 'podcast', [1360, 900, 761]);
  try {
    await play.click();
    await expect(page.locator('.podcasts-header [aria-busy=true]')).toBeDisabled();
    await expect(page.locator('[data-sonner-toast]')).toHaveCount(0);
    await captureExperience(page, 'queue-loading');
  } finally {
    release();
  }
  await expect(page.getByText('无法读取待播列表或单集，请重试。')).toBeVisible();
  await captureExperience(page, 'queue-error');
  await expect(play).toBeEnabled();
});

for (const timed of [true, false]) {
  test(`文章${timed ? '按时间码高亮，手动滚动后只由读者决定返回' : '无时间码时不显示返回按钮'}`, async ({
    page,
  }) => {
    await page.route('**/api/v1/podcasts/radio-test/episodes?*', async (route) => {
      const response = await route.fetch();
      const json = await response.json();
      json.episodes[0].description_truncated = false;
      json.episodes[0].description =
        (timed ? '<p>00:02 片头</p><p>0:00:06 正文</p><p>00:22 尾声</p>' : '') +
        '<p>冬日午后的散步</p>'.repeat(40);
      await route.fulfill({ response, json });
    });
    await openRadio(page);
    const duration = await audioDuration(page);
    await expect(page.locator('.newspaper-byline')).toContainText(`0:${Math.floor(duration)}`);
    await expect(page.locator('[data-timecode="22"]')).toHaveCount(0);
    const reader = page.locator('.newspaper-reader');
    const current = reader.locator('[aria-current="time"]');
    const jump = page.getByRole('button', { name: '回到当前段落' });
    const tuner = page.getByRole('slider', { name: '收音机调谐进度' });
    await tuner.fill('3');
    if (timed) await expect(current).toHaveText('00:02 片头');
    await reader.evaluate((el) => (el.scrollTop = 720));
    await tuner.fill('7');
    if (timed) {
      await expect(current).toHaveText('0:00:06 正文');
      await expect(jump).toBeVisible();
      expect(await reader.evaluate((el) => el.scrollTop)).toBe(720);
      await jump.click();
      await expect(current).toBeInViewport();
      await tuner.fill('1');
    }
    await expect(current).toHaveCount(0);
    await expect(jump).toHaveCount(0);
  });
}

test('规则批量加到最前保留列表顺序和失败项', async ({ page }, info) => {
  await login(page);
  await podcastCatalog(page);
  await page.route('**/api/v1/podcasts', (route) =>
    route.fulfill({
      json: [
        { id: 'first', title: '第一档', followed: true },
        { id: 'second', title: '第二档', followed: true },
      ],
    }),
  );
  let preferences = { default_action: 'ignore', auto_limit: 3, shows: {} };
  await page.route('**/api/v1/podcasts/queue/preferences', (route) => {
    if (route.request().method() === 'PUT') {
      const next = route.request().postDataJSON();
      if (next.shows.first?.action === 'queue_next')
        return route.fulfill({ status: 503, json: { detail: 'temporary_failure' } });
      preferences = next;
    }
    return route.fulfill({ json: preferences });
  });
  await page.getByRole('button', { name: '待播列表', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '待播列表' });
  await dialog.getByRole('tab', { name: /新集自动加入待播/ }).click();
  const all = dialog.getByRole('checkbox', { name: '全选' });
  await all.check();
  await dialog.getByRole('button', { name: '自动加到最前', exact: true }).click();
  await expect(dialog.getByRole('alert')).toBeVisible();
  await expect(dialog.getByRole('checkbox', { name: '选择 第一档' })).toBeChecked();
  await expect(dialog.getByRole('checkbox', { name: '选择 第二档' })).not.toBeChecked();
  await expect(all).toHaveJSProperty('indeterminate', true);
  await expect(dialog.getByRole('listitem').locator('strong')).toHaveText(['第一档', '第二档']);
  await expect(dialog.getByRole('combobox', { name: '第二档新集自动待播' })).toHaveValue(
    'queue_next',
  );
  await captureThemes(page, dialog, info, 'rules-partial');
});

test('逐字稿逐句居中，手动浏览暂停跟随，恢复跟读回到当前句', async ({ page }, info) => {
  await openRadio(page);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const paper = page.locator('.radio-newspaper');
  await paper.getByRole('button', { name: '逐字稿', exact: true }).click();
  const segments = Array.from({ length: 32 }, (_, i) => ({
    start: i / 2,
    end: (i + 1) / 2,
    speaker: i % 2 ? 'S02' : 'S01',
    text: `第 ${i + 1} 句`,
  }));
  await paper.locator('input[type=file]').setInputFiles({
    name: 'segments.json',
    mimeType: 'application/json',
    buffer: Buffer.from(JSON.stringify(segments)),
  });
  const reader = paper.locator('.newspaper-reader');
  const tuner = page.getByRole('slider', { name: '收音机调谐进度' });
  const centered = async (second: number) => {
    const line = reader.locator('.transcript-lines li').nth(second * 2);
    await expect(line).toHaveAttribute('aria-current', 'time');
    await expect
      .poll(() =>
        line.evaluate((element) => {
          const parent = element.closest('.newspaper-reader')!;
          const top = parent.querySelector('.transcript-toolbar')!.getBoundingClientRect().bottom;
          const bottom = parent.getBoundingClientRect().bottom;
          const row = element.getBoundingClientRect();
          return Math.abs((row.top + row.bottom - top - bottom) / 2);
        }),
      )
      .toBeLessThan(2);
  };
  await tuner.fill('4');
  await centered(4);
  const timeline = page.getByRole('complementary', { name: '简介时间轴' });
  await expect(timeline).toBeVisible();
  const queueToggle = page.getByRole('button', { name: '显示接下来播放' });
  const scroll = await reader.evaluate((node) => node.scrollTop);
  await queueToggle.click();
  await expect(page.locator('.programme-track').first()).toBeVisible();
  await queueToggle.click();
  await expect(timeline).toBeVisible();
  expect(await reader.evaluate((node) => node.scrollTop)).toBe(scroll);
  await timeline.getByRole('button', { name: /从声音到记忆/ }).click();
  await centered(5);
  await reader.dispatchEvent('wheel', { deltaY: -80 });
  const resume = paper.getByRole('button', { name: '回到当前句' });
  await expect(resume).toBeVisible();
  const before = await reader.evaluate((el) => el.scrollTop);
  await tuner.fill('8');
  await expect(reader.locator('li[aria-current="time"]')).toContainText('第 17 句');
  expect(await reader.evaluate((el) => el.scrollTop)).toBe(before);
  await resume.click();
  await centered(8);
  await paper.getByRole('button', { name: '专注阅读', exact: true }).click();
  await expect(timeline).toBeHidden();
  await paper.getByRole('button', { name: '查找', exact: true }).click();
  const search = paper.getByRole('searchbox', { name: '搜索逐字稿' });
  await search.fill('第 14 句');
  const speaker = paper.getByRole('combobox', { name: '筛选说话人' });
  await speaker.selectOption('S01');
  await expect(paper.getByText(/没有匹配的发言/)).toBeVisible();
  await speaker.selectOption('S02');
  await expect(reader.locator('.transcript-lines li')).toHaveCount(1);
  await reader.getByText('第 14 句', { exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(6.5, 1);
  await search.fill('第 1');
  for (const width of [1360, 935]) {
    await page.setViewportSize({ width, height: 800 });
    await captureThemes(page, page.locator('.fullscreen-player'), info, 'focused-' + width);
  }
  await resume.click();
  await expect(reader.locator('li[aria-current="time"]')).toContainText('第 14 句');
  await paper.getByRole('button', { name: '退出专注' }).click();
  await expect(timeline).toBeVisible();
});

test('逐字稿说明识别状态，简介时间轴仍可定位', async ({ page }, info) => {
  await openRadio(page);
  const paper = page.locator('.radio-newspaper');
  await paper.getByRole('button', { name: '逐字稿', exact: true }).click();
  await expect(paper.getByText(/本集暂无逐字稿/)).toBeVisible();
  await expect(paper.locator('.notes-timeline li')).toHaveText([/从声音到记忆/]);
  await paper.locator('.notes-timeline .podcast-timecode').first().click();
  await expect.poll(async () => Math.floor((await audio(page)).time)).toBe(5);
  expect((await audio(page)).paused).toBe(true);
  for (const width of [1360, 935]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await captureThemes(page, paper, info, 'transcript-' + width);
  }
  const input = paper.locator('input[type=file]');
  const load = (rows: unknown) =>
    input.setInputFiles({
      name: 'segments.json',
      mimeType: 'application/json',
      buffer: Buffer.from(JSON.stringify(rows)),
    });
  await load([{ start: 5, end: 3 }]);
  await expect(paper.getByRole('alert')).toBeVisible();
  await load(
    Array.from({ length: 10 }, (_, index) => ({
      start: index,
      end: index + 1.25,
      speaker: index % 2 ? 'S02' : 'S01',
      text: ['你好，欢迎收听。', '今天聊聊这封来信。', '你还记得最早的那台收音机吗？'][index % 3],
    })),
  );
  await expect(paper.getByRole('alert')).toHaveCount(0);
  const rows = paper.locator('.transcript-lines li');
  await expect(rows).toHaveCount(10);
  await expect(page.locator('.radio-chapters')).toContainText('从声音到记忆');
  await expect(paper.locator('.notes-timeline')).toHaveCount(0);
  await expect(rows.nth(5)).toHaveAttribute('aria-current', 'time');
  await expect(rows.nth(4)).toHaveAttribute('aria-current', 'time');
  await expect(rows.nth(5)).toContainText('S02');
  await captureThemes(page, paper, info, 'moss-narrow');
  await page.setViewportSize({ width: 1360, height: 900 });
  await captureThemes(page, paper, info, 'moss-wide');
  await paper.locator('.newspaper-reader').dispatchEvent('wheel', { deltaY: 100 });
  await expect(paper.getByRole('button', { name: '回到当前句' })).toBeVisible();
  await rows.nth(2).getByRole('button').click();
  await expect.poll(async () => Math.floor((await audio(page)).time)).toBe(2);
  await paper.getByRole('button', { name: '回到当前句' }).click();
  await paper.getByRole('button', { name: '移除', exact: true }).click();
  await expect(paper.locator('.notes-timeline')).toBeVisible();
  await paper.getByRole('button', { name: '简介', exact: true }).click();
  await expect(paper.getByRole('button', { name: '简介', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
});

test('服务端逐字稿任务全链路：配置算力节点、提交任务、回传并展示', async ({ page }, info) => {
  await login(page);
  await manageTab(page, '算力节点');
  const settings = page.getByTestId('transcription-workers-settings');
  await expect(settings).toBeVisible();
  await settings.getByLabel('节点名称').fill('rtx5060-e2e');
  await settings.getByRole('button', { name: '生成节点令牌' }).click();
  const reveal = page.getByTestId('transcription-token-reveal');
  await expect(reveal).toBeVisible();
  const token = (await page.getByTestId('transcription-created-token').innerText()).trim();
  expect(token.startsWith('wstw_')).toBe(true);
  await expect(page.getByTestId('transcription-start-command')).toContainText(
    'wildstring-transcribe worker',
  );
  await captureThemes(page, settings, info, 'transcription-workers');
  await leaveSettings(page);

  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.locator('.episode-play-btn').first().click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await page.getByRole('button', { name: '收音机暂停', exact: true }).click();

  const paper = page.locator('.radio-newspaper');
  await expect(paper).toBeVisible();
  await paper.getByRole('button', { name: '逐字稿', exact: true }).click();
  await paper.getByRole('button', { name: '生成逐字稿' }).click();
  await expect(paper.getByText(/已加入转写队列/)).toBeVisible();

  const workerHeaders = {
    Authorization: `Bearer ${token}`,
    'X-WildString-Worker-Protocol': '1',
  };
  const claimed = await page.request.post('/api/v1/podcasts/transcription-jobs/claim', {
    headers: workerHeaders,
    data: {
      worker_name: 'rtx5060-e2e',
      capabilities: { job_types: ['transcribe'], engines: ['moss-hf'] },
    },
  });
  expect(claimed.status()).toBe(200);
  const job = await claimed.json();

  const progress = await page.request.post(
    `/api/v1/podcasts/transcription-jobs/${job.job_id}/progress`,
    {
      headers: workerHeaders,
      data: { stage: 'transcribing', chunk: 1, total_chunks: 2, elapsed_sec: 4.5 },
    },
  );
  expect(progress.ok()).toBeTruthy();
  await expect(paper.getByRole('progressbar')).toHaveAttribute('value', '1', { timeout: 8000 });
  await expect(paper.getByRole('status').filter({ hasText: '50%' })).toBeVisible();
  await captureThemes(page, paper, info, 'transcript-progress');

  const vecA = Array.from({ length: 192 }, (_, idx) => (idx === 0 ? 1 : 0));
  const vecB = Array.from({ length: 192 }, (_, idx) => (idx === 1 ? 1 : 0));
  const completed = await page.request.post(
    `/api/v1/podcasts/transcription-jobs/${job.job_id}/complete`,
    {
      headers: { ...workerHeaders, 'Idempotency-Key': `${job.job_id}:complete:rtx5060-e2e` },
      data: {
        protocol_version: 1,
        job_type: 'transcribe',
        worker_name: 'rtx5060-e2e',
        transcription_model: 'OpenMOSS-Team/MOSS-Transcribe-Diarize',
        embedding_model: 'campplus-zh-cn-192',
        segments: [
          {
            start: 0.5,
            end: 3.5,
            speaker: 'S03',
            text: '嗨大家好，我是徐涛。',
            chunk: 0,
            cluster_id: '0:S03',
          },
          {
            start: 4.0,
            end: 8.0,
            speaker: 'S01',
            text: '欢迎收听本期服务端转写测试。',
            chunk: 0,
            cluster_id: '0:S01',
          },
        ],
        cluster_embeddings: {
          '0:S03': {
            cluster_id: '0:S03',
            chunk: 0,
            speaker: 'S03',
            n: 2,
            duration: 12.0,
            embedding: vecA,
            embedding_model: 'campplus-zh-cn-192',
          },
          '0:S01': {
            cluster_id: '0:S01',
            chunk: 0,
            speaker: 'S01',
            n: 2,
            duration: 10.0,
            embedding: vecB,
            embedding_model: 'campplus-zh-cn-192',
          },
        },
        cue_seeds: [
          {
            name: '徐涛',
            kind: 'self',
            start: 0.5,
            end: 3.5,
            chunk: 0,
            speaker: 'S03',
            cluster_id: '0:S03',
            text: '嗨大家好，我是徐涛。',
            embedding: vecA,
            embedding_model: 'campplus-zh-cn-192',
          },
        ],
        metrics: {
          audio_duration_sec: 12.0,
          total_chunks: 2,
          elapsed_sec: 6.0,
          embedding_dim: 192,
          audio_source: 'rss_direct',
        },
      },
    },
  );
  expect(completed.ok()).toBeTruthy();

  const lines = paper.locator('.transcript-lines li');
  await expect(lines).toHaveCount(2, { timeout: 10_000 });
  await expect(lines.nth(0)).toContainText('徐涛');
  await expect(lines.nth(1)).toContainText('说话人 1');
  await captureThemes(page, paper, info, 'server-transcript');

  const transcriptPath = `/api/v1/podcasts/episodes/${job.episode_id}/transcript`;
  const readSegments = async () =>
    (await (await page.request.get(transcriptPath)).json()).transcript.segments;
  const original = await readSegments();
  const draft = await page.request.post('/api/v1/agent/drafts', {
    headers: { 'X-Wildstring-Client': 'web' },
    data: {
      kind: 'podcast_transcript_review',
      title: '核对开场介绍',
      payload: {
        episode_id: job.episode_id,
        transcript_version: 1,
        review_scope: 'partial',
        speaker_aliases: [{ cluster_id: '0:S01', speaker: '主持人' }],
        patches: [{ index: 1, text: '欢迎收听本期服务端转写测试！' }],
      },
      evidence: [{ source: '节目简介', summary: '主持人开场自我介绍' }],
    },
  });
  expect(draft.ok()).toBeTruthy();
  expect(await readSegments()).toEqual(original);
  const { id } = await draft.json();
  await page.goto(`/#agent/drafts/${id}`);
  await page.reload();
  const preview = page.getByRole('region', { name: '逐字稿审校' });
  await expect(preview).toContainText('局部审校');
  await expect(preview.getByRole('row').last()).toContainText(original[1].text);
  await expect(preview.getByRole('row').last()).toContainText('主持人');
  await expect(preview.getByRole('row').last()).toContainText('转写测试！');
  await captureThemes(page, preview, info, 'transcript-review');
  await page.getByRole('button', { name: '接受并应用', exact: true }).click();
  await expect
    .poll(readSegments)
    .toEqual([
      original[0],
      { ...original[1], speaker: '主持人', text: '欢迎收听本期服务端转写测试！' },
    ]);
  await page.goto(`/#agent/drafts/${id}`);
  await page.reload();
  await page.getByRole('button', { name: '撤销此变更', exact: true }).click();
  await page.getByRole('button', { name: '确认撤销', exact: true }).click();
  await expect.poll(readSegments).toEqual(original);

  const listResp = await page.request.get('/api/v1/podcasts/transcription-workers');
  const { workers } = (await listResp.json()) as { workers: { id: string; name: string }[] };
  for (const worker of workers.filter((w) => w.name === 'rtx5060-e2e')) {
    await page.request.delete(`/api/v1/podcasts/transcription-workers/${worker.id}`, {
      headers: { 'X-Wildstring-Client': 'web' },
    });
  }
});
