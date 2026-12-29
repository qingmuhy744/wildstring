import { expect, type Page } from '@playwright/test';
import {
  audio,
  captureThemes,
  grantRole,
  login,
  mockAssistantModel,
  newTestShelf,
  personalSettings,
  podcastCatalog,
  section,
  test,
} from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };
const endpoint = '**/api/v1/recommendations/home';
test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', 'Use make test-podcast-web.');

async function listenAsMember(page: Page, bookLibrary?: string) {
  const credentials = { username: 'home-' + Date.now(), password: 'home-listener-password' };
  const user = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...credentials, library_ids: [] },
  });
  expect(user.status()).toBe(201);
  const { id } = await user.json();
  const access = await page.request.put(`/api/v1/manage/users/${id}/ai-access`, {
    headers,
    data: { enabled: true, daily_limit: 10, background_allowed: false },
  });
  expect(access.ok()).toBeTruthy();
  await grantRole(page.request, 'music/main', id, 'viewer');
  await grantRole(page.request, 'podcast/family', id, 'viewer');
  if (bookLibrary) await grantRole(page.request, 'book/' + bookLibrary, id, 'viewer');
  await page.context().clearCookies();
  const login = await page.request.post('/api/v1/auth/login', { headers, data: credentials });
  expect(login.ok()).toBeTruthy();
  await page.reload();
  await podcastCatalog(page);
}

test('推荐直接续播和阅读，专辑、书籍与助手返回后仍在推荐', async ({ page }, info) => {
  await mockAssistantModel(page);
  await login(page);
  const library = await newTestShelf(page);
  const title = '冬日旅行笔记';
  const upload = await page.request.post('/api/v1/books', {
    headers,
    multipart: {
      library_id: library,
      file: {
        name: title + '.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n山里落了雪。\n第二章\n村口的树。'),
      },
    },
  });
  expect(upload.status()).toBe(201);
  const { id } = await upload.json();
  await listenAsMember(page, library);
  const reading = await page.request.put('/api/v1/books/' + id + '/reading-progress', {
    headers,
    data: {
      device_id: 'reader',
      session_id: 'reader-checkpoint',
      base_version: 0,
      sequence: 1,
      spine_index: 0,
      block_index: 1,
      char_offset: 0,
    },
  });
  expect(reading.ok()).toBeTruthy();
  const path = '/api/v1/podcasts/episodes/radio-5/progress';
  const { version } = await (await page.request.get(path)).json();
  const progress = await page.request.put(path, {
    headers,
    data: {
      device_id: 'radio',
      session_id: crypto.randomUUID(),
      base_version: version,
      sequence: 1,
      position_seconds: 6,
      duration_seconds: 25,
      event: 'play',
    },
  });
  expect(progress.ok()).toBeTruthy();
  await section(page, '全部歌曲');
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const before = await audio(page);
  await section(page, '推荐');
  const home = page.getByRole('region', { name: '推荐', exact: true });
  const resume = home.getByRole('region', { name: '继续体验' });
  await expect(resume.getByRole('button')).toHaveCount(3);
  await expect(home.getByRole('heading', { name: '关注的播客更新' })).toBeVisible();
  await expect(home.getByRole('heading', { name: '最近加入的书籍' })).toBeVisible();
  await expect(home.getByRole('button', { name: '播放推荐' })).toBeEnabled();
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await expect(page.getByText('已准备 2 首歌曲')).toBeHidden();
    await captureThemes(page, resume, info, 'mixed-' + width, { viewport: true });
    await captureThemes(page, home.locator('.home-additions'), info, 'recent-' + width, {
      viewport: true,
    });
  }
  await home.getByRole('button', { name: '继续播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(before.time);
  await resume.getByRole('button', { name: /第 5 集/ }).click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-5/stream');
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(6);
  await home.getByRole('button', { name: /第 6 集/ }).click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-6/stream');
  await resume.getByRole('button', { name: /继续阅读/ }).click();
  await expect(page.getByRole('dialog', { name: title }).getByRole('article')).toContainText(
    '山里落了雪。',
  );
  await page.getByRole('button', { name: /返回 推荐/ }).click();
  await expect(home).toBeVisible();
  await expect(home.getByRole('heading', { name: '最近加入的书籍' })).toBeVisible();
  await home.locator('.home-additions').scrollIntoViewIfNeeded();
  const scroll = await page.evaluate(() => window.scrollY);
  expect(scroll).toBeGreaterThan(0);
  await home
    .locator('.home-additions')
    .getByRole('button', { name: /冬日旅行笔记/ })
    .click();
  await expect(page.getByRole('heading', { name: title })).toBeVisible();
  await page.getByRole('button', { name: /返回 推荐/ }).click();
  await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(scroll);
  await home.getByRole('button', { name: /合成测试专辑/ }).click();
  await expect(page.getByRole('heading', { name: '合成测试专辑' })).toBeVisible();
  await page.getByRole('button', { name: /返回 推荐/ }).click();
  await home.getByRole('button', { name: /问助手/ }).click();
  await expect(page.getByLabel('给助手的消息', { exact: true })).toBeVisible();
  await page.goBack();
  await expect(home).toBeVisible();
});

test('推荐加载失败可独立重试，隐藏音乐库后仍有关注播客和助手', async ({ page }, info) => {
  await mockAssistantModel(page);
  await login(page);
  await listenAsMember(page);
  let release!: () => void;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route(
    endpoint,
    async (route) => {
      await gate;
      await route.fulfill({ status: 503, json: { detail: 'unavailable' } });
    },
    { times: 1 },
  );
  await section(page, '推荐');
  const home = page.getByRole('region', { name: '推荐', exact: true });
  await expect(home.getByRole('button', { name: '播放推荐' })).toBeEnabled();
  await captureThemes(page, home, info, 'loading');
  release();
  await expect(home.getByRole('alert')).toBeVisible();
  await captureThemes(page, home, info, 'error');
  await home.getByRole('button', { name: '重新读取' }).click();
  await expect(home.getByRole('heading', { name: '关注的播客更新' })).toBeVisible();
  await personalSettings(page, 'display');
  await page.getByRole('switch', { name: '默认音乐库' }).click();
  await expect(page.getByRole('switch', { name: '默认音乐库' })).not.toBeChecked();
  await page.route(endpoint, async (route) => {
    const response = await route.fetch();
    const result = await response.json();
    await route.fulfill({
      json: {
        ...result,
        episodes: result.episodes.map((item: { title: string }) => ({
          ...item,
          title: item.title.repeat(5),
        })),
      },
    });
  });

  await section(page, '推荐');
  await expect(home.getByRole('heading', { name: '关注的播客更新' })).toBeVisible();
  await expect(home.getByRole('button', { name: '播放推荐' })).toHaveCount(0);
  await expect(home.getByRole('heading', { name: /最近加入|继续体验/ })).toHaveCount(0);
  await expect(home.getByRole('button', { name: /问助手/ })).toBeVisible();
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await captureThemes(page, home, info, 'podcast-' + width);
  }
});
