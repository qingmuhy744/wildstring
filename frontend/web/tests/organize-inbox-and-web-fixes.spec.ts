import {
  openBookLibrary,
  captureExperience,
  captureThemes,
  leaveSettings,
  login,
  mockAssistantModel,
  personalSettings,
  podcastCatalog,
  section,
  test,
} from './helpers';
import { expect, type Locator, type Page, type TestInfo } from '@playwright/test';

const headers = { 'X-Wildstring-Client': 'web' };
const localBook = {
  id: 'local-books',
  role: 'manager',
  kind: 'book',
  displayed: true,
  require_confirmation: false,
  name: '有待确认的书库',
  storage_mode: 'copy',
  storage_backend: 'local',
  pending_skipped_count: 2,
};
const otherBook = { ...localBook, id: 'other-books', name: '另一座书库', pending_skipped_count: 0 };

async function evidence(page: Page, info: TestInfo, name: string, target = page.locator('body')) {
  if (info.project.name !== 'desktop') return;
  const original = page.viewportSize()!;
  for (const viewport of [original, { width: 1024, height: 720 }, { width: 390, height: 844 }]) {
    await page.setViewportSize(viewport);
    expect(
      await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth),
    ).toBe(true);
    await captureThemes(page, target, info, `${name}-${viewport.width}x${viewport.height}`, {
      viewport: true,
    });
  }
  await page.setViewportSize(original);
}

test('书架按范围显示提醒并直达书库待确认文件，整理可切换音乐', async ({ page, isMobile }, info) => {
  await mockAssistantModel(page);
  await login(page);
  let pending = [
    { id: 'one', relative_path: '有声书/需要确认的扫描说明.txt' },
    { id: 'two', relative_path: '有声书/另一份需要确认的文本.txt' },
  ].map((item) => ({
    ...item,
    book_id: null,
    status: 'pending',
    preview_text: '扫描说明',
    cleaned_preview: '扫描说明',
  }));
  await page.route('**/api/v1/book-libraries', (route) =>
    route.fulfill({
      json: { items: [otherBook, { ...localBook, pending_skipped_count: pending.length }] },
    }),
  );
  await page.route('**/api/v1/book-libraries/local-books/skipped-files?*', (route) =>
    route.fulfill({
      json: { items: pending, total: pending.length, pending_count: pending.length },
    }),
  );
  await page.route('**/api/v1/book-libraries/local-books/skipped-files/one/resolve', (route) => {
    pending = pending.filter((item) => item.id !== 'one');
    return route.fulfill({ json: { id: 'one', status: 'ignored', book_id: null } });
  });
  const musicPath = '待入库/现场录音/一首需要补充专辑与艺人信息的长文件名.mp3';
  await page.route('**/api/v1/manage/intake/items?*', (route) =>
    route.fulfill({
      json: {
        items: [
          {
            id: 'music-review',
            source_path: musicPath,
            state: 'review',
            metadata: {},
            overrides: {},
            issues: [],
            version: 1,
            can_approve: true,
          },
        ],
        total: 1,
        limit: 20,
        offset: 0,
      },
    }),
  );
  if (!isMobile) {
    const sidebar = page.locator('.sidebar-navigation');
    await expect(sidebar.getByRole('group', { name: '内容' }).getByRole('button')).toHaveText([
      '主页',
      '音乐',
      '播客',
      '书架',
    ]);
    await expect(sidebar.getByRole('group', { name: '工作区' }).getByRole('button')).toHaveText([
      'AI 助手',
      '整理台',
    ]);
  }
  await section(page, '书架');
  await expect(page.getByText('有 2 个扫描跳过的待确认文件')).toBeVisible();
  await evidence(page, info, 'books-banner');
  await page.getByRole('button', { name: '去处理' }).click();
  const box = page.getByRole('region', { name: '待确认文件', exact: true });
  await expect(box.getByRole('combobox', { name: '书库' })).toHaveAttribute(
    'data-value',
    localBook.id,
  );
  const item = box.getByText('有声书/需要确认的扫描说明.txt', { exact: true });
  await expect(item).toBeVisible();
  await item.click();
  await evidence(page, info, 'pending-books');
  await box.getByRole('button', { name: '忽略', exact: true }).first().click();
  await expect(box.getByRole('button', { name: '书库 1' })).toBeVisible();
  await box.getByRole('button', { name: /^音乐/ }).click();
  await expect(box.getByRole('button', { name: /自动入库设置/ })).toBeVisible();
  await expect(box.locator('.intake-settings')).toHaveCount(0);
  await expect(box.getByRole('button', { name: '音乐 1' })).toBeVisible();
  await expect(box.getByText(musicPath)).toBeVisible();
  await evidence(page, info, 'pending-music');
  await page.unroute('**/api/v1/book-libraries');
  await page.route('**/api/v1/book-libraries', (route) => route.fulfill({ json: { items: [] } }));
  await section(page, '主页');
  await section(page, '书架');
  await expect(page.getByRole('button', { name: '去处理' })).toHaveCount(0);
  await section(page, '主页');
  await section(page, '整理台');
  await page
    .getByRole('tablist', { name: '整理台', exact: true })
    .getByRole('tab', { name: '待确认文件' })
    .click();
  await box.getByRole('button', { name: /^书库/ }).click();
  await expect(page.getByRole('button', { name: '前往管理书库' })).toBeVisible();
  await evidence(page, info, 'pending-empty-books');
  await page.route('**/api/v1/libraries', (route) => route.fulfill({ json: [] }));
  await page.evaluate(() => window.dispatchEvent(new Event('wildstring:libraries-updated')));
  await box.getByRole('button', { name: /^音乐/ }).click();
  const musicEmpty = box.getByText(/暂无可用的音乐库/);
  await expect(musicEmpty).toBeVisible();
  await expect(box.locator('.intake-list')).toHaveCount(0);
  await evidence(page, info, 'pending-empty-music', musicEmpty);
  await page.unroute('**/api/v1/libraries');
  await page.route('**/api/v1/libraries', (route) =>
    route.fulfill({
      json: [
        { id: 'drive-music', role: 'manager', name: 'Drive 音乐库', storage_backend: 'gdrive' },
      ],
    }),
  );
  await page.evaluate(() => window.dispatchEvent(new Event('wildstring:libraries-updated')));
  const driveEmpty = box.getByText(/Google Drive 音乐库没有本地自动入库队列/);
  await expect(driveEmpty).toBeVisible();
  await evidence(page, info, 'pending-drive-music', driveEmpty);
});

test('返回待确认文件时恢复定向书库，并兼容旧历史记录', async ({ page }, info) => {
  await login(page);
  await page.route('**/api/v1/books?*', (route) =>
    route.fulfill({ json: { items: [], total: 0, has_more: false } }),
  );
  await page.route('**/api/v1/book-libraries', (route) =>
    route.fulfill({ json: { items: [{ ...otherBook, pending_skipped_count: 1 }, localBook] } }),
  );
  await page.route('**/api/v1/book-libraries/*/skipped-files?*', (route) =>
    route.fulfill({ json: { items: [], total: 0, pending_count: 0 } }),
  );
  await section(page, '书架');
  await page.route('**/api/v1/sharing', (route) =>
    route.fulfill({ json: { spaces: [localBook, otherBook], submissions: [] } }),
  );
  await openBookLibrary(page, localBook.id);
  await expect(page.getByText('有 2 个扫描跳过的待确认文件')).toBeVisible();
  await expect(page.getByRole('searchbox', { name: '查找书籍' })).toBeVisible();
  await captureThemes(page, page.locator('.bookshelf'), info, 'empty-shelf-scope');
  await page.getByRole('button', { name: '去处理' }).click();
  const box = page.getByRole('region', { name: '待确认文件', exact: true });
  const library = box.getByRole('combobox', { name: '书库', exact: true });
  await expect(library).toHaveAttribute('data-value', localBook.id);
  await page
    .getByRole('tablist', { name: '整理台', exact: true })
    .getByRole('tab', { name: '待审 AI 草案', exact: true })
    .click();
  await page.goBack();
  await expect(library).toHaveAttribute('data-value', localBook.id);

  await page.evaluate(() => {
    const state = history.state;
    delete state.catalog.location.intakeLocation;
    history.replaceState(state, '');
  });
  await page.reload();
  await expect(library).toHaveAttribute('data-value', otherBook.id);
});

test('零音乐库的所有者可以去管理，推荐页不发出每日歌曲请求', async ({ page }, info) => {
  await login(page);
  await page.route('**/api/v1/libraries', (route) => route.fulfill({ json: [] }));
  await page.route('**/api/v1/sharing', (route) =>
    route.fulfill({ json: { spaces: [], submissions: [] } }),
  );
  await page.reload();
  await page.route('**/api/v1/recommendations/home', (route) =>
    route.fulfill({
      json: {
        resume_track: null,
        position_ms: 0,
        resume_book: null,
        resume_episode: null,
        episodes: [],
        books: [],
        albums: [],
      },
    }),
  );
  const requests: string[] = [];
  page.on('request', (request) => {
    if (/\/api\/v1\/recommendations\/(daily|preferences)/.test(request.url()))
      requests.push(request.url());
  });
  await section(page, '主页');
  await expect(page.getByRole('button', { name: '前往管理音乐库' })).toBeVisible();
  await expect(page.locator('.daily-hero, .ai-discover, #recommendation-preferences')).toHaveCount(
    0,
  );
  expect(requests).toEqual([]);
  await evidence(page, info, 'daily-empty');
});

for (const role of ['manager', 'viewer']) {
  test(`${role} 的书架上传与待确认权限，以及零音乐库提示`, async ({ page, context }, info) => {
    await login(page);
    const username = `organize-${role}-${info.project.name}`;
    const password = 'disposable-organize-password';
    const created = await page.request.post('/api/v1/manage/users', {
      headers,
      data: { username, password, profile: 'user', library_ids: [] },
    });
    expect(created.status()).toBe(201);
    await context.clearCookies();
    const signedIn = await page.request.post('/api/v1/auth/login', {
      headers,
      data: { username, password },
    });
    expect(signedIn.ok()).toBeTruthy();
    await page.route('**/api/v1/libraries', (route) => route.fulfill({ json: [] }));
    await page.route('**/api/v1/book-libraries', (route) =>
      route.fulfill({
        json: {
          items: [
            {
              ...otherBook,
              role,
              storage_mode: 'hardlink',
              pending_skipped_count: role === 'manager' ? 0 : undefined,
            },
          ],
        },
      }),
    );
    await page.route('**/api/v1/sharing', (route) =>
      route.fulfill({
        json: {
          spaces: [{ ...otherBook, role, storage_mode: 'hardlink' }],
          submissions: [],
        },
      }),
    );
    await page.reload();
    await section(page, '书架');
    await expect(page.getByRole('button', { name: '去处理' })).toHaveCount(0);
    await expect(page.locator('.bookshelf-upload-btn')).toHaveCount(0);
    await expect(page.getByText(/暂无可上传的书库/)).toBeVisible();
    await evidence(page, info, 'books-upload-unavailable');
    await section(page, '主页');
    await expect(page.getByRole('button', { name: '前往我的播客' })).toHaveCount(0);
    await expect(page.getByRole('button', { name: '前往管理音乐库' })).toHaveCount(0);
    await expect(page.locator('.sidebar').getByRole('button', { name: '整理台' })).toHaveCount(
      role === 'manager' ? 1 : 0,
    );
    if (role === 'manager') await section(page, '整理台');
    await expect(page.getByRole('tab', { name: '待确认文件', exact: true })).toHaveCount(
      role === 'manager' ? 1 : 0,
    );
  });
}

test('节目详情支持返回时取消、失败重试、底栏及全屏跳回，并在尝试共享播客时提示', async ({
  page,
}, info) => {
  test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', 'Use make test-podcast-web.');
  await login(page);
  await podcastCatalog(page);
  const podcast = page.locator('.podcast-card').filter({ hasText: '午后广播测试' });
  const path = '**/api/v1/podcasts/radio-test/episodes?*';
  const detail = await (await page.request.get('/api/v1/podcasts/radio-test/episodes')).json();
  const shows = await (await page.request.get('/api/v1/podcasts')).json();
  const second = {
    ...shows.find((show: { id: string }) => show.id === 'radio-test'),
    id: 'second-show',
    title: '另一个节目',
  };
  await page.route(/\/api\/v1\/podcasts\?followed=true$/, (route) =>
    route.fulfill({ json: [...shows, second] }),
  );
  await page.route('**/api/v1/podcasts/second-show/episodes?*', (route) =>
    route.fulfill({ json: { ...detail, podcast: second } }),
  );
  await page.reload();
  await section(page, '播客');
  let release!: () => void;
  const delay = new Promise<void>((resolve) => {
    release = resolve;
  });
  let intercepted!: () => void;
  const started = new Promise<void>((resolve) => {
    intercepted = resolve;
  });
  let finish!: () => void;
  const finished = new Promise<void>((resolve) => {
    finish = resolve;
  });
  await page.route(
    path,
    async (route) => {
      intercepted();
      await delay;
      await route.fulfill({ json: detail }).catch(() => {});
      finish();
    },
    { times: 1 },
  );
  await podcast.click();
  await started;
  const back = page.getByRole('button', { name: /返回电台列表/ });
  await back.click();
  await expect(podcast).toBeVisible();
  await page.locator('.podcast-card').filter({ hasText: '另一个节目' }).click();
  release();
  await finished;
  await expect(page.getByRole('heading', { name: '另一个节目' })).toBeVisible();
  await back.click();

  await page.route(
    path,
    (route) => route.fulfill({ status: 503, json: { detail: 'test unavailable' } }),
    { times: 1 },
  );
  await podcast.click();
  const error = page.getByRole('alert').filter({ hasText: '单集列表未能加载' });
  await expect(error).toBeVisible();
  await evidence(page, info, 'podcast-error', error);
  await error.getByRole('button', { name: '重试' }).click();
  await expect(page.locator('.episode-play-btn').first()).toBeVisible();
  await page.locator('.episode-play-btn').first().click();
  const showLink = page.getByRole('button', { name: '打开节目：午后广播测试' });
  await expect(showLink).toBeVisible();
  // Keep the short fixture from advancing while capturing all viewport and theme pairs.
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  await back.click();
  await expect(page.locator('[data-sonner-toast]')).toBeHidden();
  await evidence(page, info, 'podcast-player-link', showLink);
  await showLink.click();
  await expect(page.locator('.episode-play-btn').first()).toBeVisible();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const stage = page.locator('.fullscreen-player');
  await expect(stage.getByRole('button', { name: '打开节目：午后广播测试' })).toBeVisible();
  await expect(stage.locator('button button')).toHaveCount(0);
  await evidence(
    page,
    info,
    'podcast-stage-link',
    stage.getByRole('button', { name: '打开节目：午后广播测试' }),
  );
  await stage.getByRole('button', { name: '打开节目：午后广播测试' }).click();
  await expect(stage).toBeHidden();
  await expect(page.locator('.episode-play-btn').first()).toBeVisible();

  await personalSettings(page, 'downloads');
  const share = page.getByRole('button', { name: '共享当前播放进度' });
  await expect(share).toBeEnabled();
  await expect(page.getByText(/队列包含播客单集/)).toHaveCount(0);
  await captureExperience(page, 'settings');
  await share.click();
  await expect(page.getByText(/队列包含播客单集/)).toBeVisible();
  await evidence(page, info, 'podcast-sharing', share);
  await leaveSettings(page);
});
