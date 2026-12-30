import {
  inspectOptions,
  expectSelectArrow,
  chooseOption,
  grantRole,
  captureExperience,
  audio,
  login,
  manageTab,
  section,
  test,
} from './helpers';
import { expect, type APIRequestContext, type Page } from '@playwright/test';
import type { Track } from '../src/api';

const headers = { 'X-Wildstring-Client': 'web' };
const title = '夜晚测试曲';
const other = '晴天测试曲';
const writer = '客席测试';
const rich = {
  tags: ['伤感', '深夜'],
  genres: ['民谣'],
  lyricists: [writer],
  composers: ['周弦'],
  arrangers: ['林声'],
  vocalists: ['撒野测试'],
  release_date: '2024-10-18',
  original_date: '2022',
  label: '北窗唱片',
  catalog_number: 'BW-024',
  description: '在雨夜录制的原声版本。',
};
const table = (page: Page) => page.getByRole('table', { name: '歌曲列表' });
const infoDialog = (page: Page) => page.getByRole('dialog', { name: '曲目资料', exact: true });

async function openInfo(scope: Page | ReturnType<Page['locator']>, song = title) {
  await scope.getByRole('button', { name: `歌曲操作 ${song}`, exact: true }).click();
  await scope.getByRole('button', { name: '曲目资料', exact: true }).click();
}

async function account(
  admin: APIRequestContext,
  page: Page,
  role: 'viewer' | 'editor',
  suffix: string,
) {
  const username = `rich-${role}-${suffix}`;
  const password = 'disposable-rich-metadata-password';
  const [library] = await (await admin.get('/api/v1/libraries')).json();
  const created = await admin.post('/api/v1/manage/users', {
    headers,
    data: { username, password, profile: 'user', library_ids: [] },
  });
  expect(created.ok()).toBeTruthy();
  await grantRole(admin, 'music/' + library.id, (await created.json()).id, role);
  await page.goto('/');
  await page.getByLabel('账号', { exact: true }).fill(username);
  await page.getByLabel('密码', { exact: true }).fill(password);
  await page.getByRole('button', { name: '进入曲库' }).click();
  await expect(table(page).getByRole('row')).toHaveCount(3);
}

async function screenshot(page: Page, name: string) {
  await expect
    .poll(() =>
      page.evaluate(() => {
        const dialog = document.querySelector('dialog[open] .scroll-dialog-body');
        return (
          document.documentElement.scrollWidth <= innerWidth &&
          (!dialog || dialog.scrollWidth <= dialog.clientWidth)
        );
      }),
    )
    .toBe(true);
  const directory = process.env.WILDSTRING_RICH_METADATA_SHOTS;
  if (directory) await page.screenshot({ path: `${directory}/${name}.png`, scale: 'css' });
}

test.beforeEach(async ({ page }, info) => {
  await page.setViewportSize(
    info.project.name === 'mobile' ? { width: 390, height: 844 } : { width: 1440, height: 900 },
  );
  await page.emulateMedia({ colorScheme: 'light', reducedMotion: 'reduce' });
});

test('听众从播放和曲目菜单浏览标签、流派、厂牌和作词作品', async ({
  page,
  playwright,
  baseURL,
}, testInfo) => {
  const mobile = testInfo.project.name === 'mobile';
  const admin = await playwright.request.newContext({ baseURL, extraHTTPHeaders: headers });
  await admin.post('/api/v1/auth/login', {
    data: { username: 'admin', password: 'disposable-browser-test-password' },
  });
  const tracks = (await (await admin.get('/api/v1/tracks')).json()).items as {
    title: string;
    id: string;
    library_id: string;
  }[];
  const target = tracks.find((track) => track.title === title)!;
  const endpoint = `/api/v1/manage/tracks/${target.id}/metadata`;
  const initial = (await (await admin.get(endpoint)).json()) as {
    version: number;
    overrides: Record<string, unknown>;
  };
  expect(
    (await admin.put(endpoint, { data: { version: initial.version, overrides: rich } })).ok(),
  ).toBe(true);
  try {
    await account(admin, page, 'viewer', testInfo.project.name);
    await page.getByRole('button', { name: `播放 ${title}`, exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
    const restore = page.waitForResponse(
      (response) => new URL(response.url()).pathname === `/api/v1/tracks/${target.id}`,
    );
    await page.reload();
    expect((await restore).ok()).toBe(true);
    await page.getByRole('button', { name: '全屏播放', exact: true }).click();
    const player = page.locator('.fullscreen-player');
    await openInfo(player);
    const dialog = infoDialog(page);
    await expect(dialog.getByText('作词', { exact: true })).toBeVisible();
    await expect(dialog.getByText('BW-024', { exact: true })).toBeVisible();
    await expect(dialog.getByText(rich.description)).toBeVisible();
    await expect(dialog.getByRole('button', { name: '编辑歌曲信息' })).toHaveCount(0);
    await page.keyboard.press('Escape');
    await expect(dialog).not.toBeVisible();
    await expect(player).toBeVisible();
    await openInfo(player);

    if (mobile) {
      await screenshot(page, 'track-info-mobile-light');
      await page.emulateMedia({ colorScheme: 'dark' });
      await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
      await screenshot(page, 'track-info-mobile-dark');
      await page.emulateMedia({ colorScheme: 'light' });
    } else {
      await screenshot(page, 'track-info-desktop-light');
      await page.emulateMedia({ colorScheme: 'dark' });
      await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
      await screenshot(page, 'track-info-desktop-dark');
    }
    await dialog.getByRole('button', { name: '伤感', exact: true }).click();
    await expect(player).not.toBeVisible();
    await expect(table(page)).toContainText(title);
    await expect(table(page)).not.toContainText(other);
    await expect(page.getByRole('button', { name: '移除筛选 标签：伤感' })).toBeVisible();
    if (mobile) await screenshot(page, 'tag-filter-mobile-light');
    else {
      await screenshot(page, 'tag-filter-desktop-dark');
      await page.emulateMedia({ colorScheme: 'light' });
      await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
      await screenshot(page, 'tag-filter-desktop-light');
    }
    const search = page.getByRole('searchbox', { name: '搜索曲库' });
    await search.fill('找不到这首歌');
    await search.press('Enter');
    await expect(page.getByRole('heading', { name: '没有找到匹配的歌曲' })).toBeVisible();
    const clear = page.getByRole('button', { name: '清除搜索', exact: true });
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await screenshot(page, `clear-search-${mobile ? 'mobile' : 'desktop'}-${theme}`);
    }
    await clear.click();
    await expect(search).toHaveValue('');
    await expect(page.getByRole('button', { name: '移除筛选 标签：伤感' })).toBeVisible();
    await expect(table(page)).toContainText(title);
    await expect(table(page)).not.toContainText(other);

    await page.getByRole('button', { name: '播放全部', exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
    await expect.poll(async () => (await audio(page)).source).toContain(target.id);

    await openInfo(table(page));
    await page.route('**/api/v1/artists?*', (route) => {
      const request = route.request();
      if (
        new URL(request.url()).searchParams.get('q') !== writer ||
        request.headers()['x-wildstring-library'] === target.library_id
      )
        return route.fallback();
      return route.fulfill({
        json: {
          items: [{ id: 'same-name-other-library', name: writer }],
          total: 1,
          offset: 0,
          limit: 20,
        },
      });
    });
    const works = page.waitForResponse((response) => {
      const url = new URL(response.url());
      return (
        /\/artists\/[^/]+\/tracks$/.test(url.pathname) &&
        url.searchParams.get('role') === 'lyricist'
      );
    });
    const lookup = page.waitForRequest((request) => {
      const url = new URL(request.url());
      return url.pathname === '/api/v1/artists' && url.searchParams.get('q') === writer;
    });
    await dialog.getByRole('button', { name: writer, exact: true }).click();
    const request = await lookup;
    expect(request.headers()['x-wildstring-library']).toBe(target.library_id);
    expect(new URL(request.url()).searchParams.get('exact')).toBe('true');
    expect((await works).ok()).toBe(true);
    await expect(page.getByRole('combobox', { name: '艺人参与角色' })).toHaveAttribute(
      'data-value',
      'lyricist',
    );
    await expect(table(page)).toContainText(title);
    await expect(table(page)).not.toContainText(other);
    if (!mobile) {
      const sidebar = page.locator('.sidebar-navigation');
      const allSongs = sidebar.getByRole('button', { name: '全部歌曲', exact: true });
      const artists = sidebar.getByRole('button', { name: '艺人', exact: true });
      for (const theme of ['light', 'dark'] as const) {
        await page.emulateMedia({ colorScheme: theme });
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
        await expect(artists).toHaveAttribute('aria-current', 'page');
        await expect(allSongs).not.toHaveAttribute('aria-current', 'page');
        await expect(allSongs).toHaveCSS('transition-duration', '0s');
        await expect(allSongs).toHaveCSS('background-color', 'rgba(0, 0, 0, 0)');
        await expect(allSongs).toHaveCSS(
          'color',
          theme === 'light' ? 'rgb(101, 101, 101)' : 'rgb(182, 182, 182)',
        );
        await expect(artists).toHaveCSS(
          'background-color',
          theme === 'light' ? 'rgb(251, 232, 222)' : 'rgb(68, 45, 36)',
        );
        await expect(artists).toHaveCSS(
          'color',
          theme === 'light' ? 'rgb(141, 53, 26)' : 'rgb(255, 200, 174)',
        );
        await screenshot(page, `lyricist-works-desktop-${theme}`);
      }
    }

    await page.goBack();
    await expect(page.getByRole('button', { name: '移除筛选 标签：伤感' })).toBeVisible();
    await expect(table(page)).toContainText(title);
    for (const [kind, value, label] of [
      ['genre', '民谣', '流派'],
      ['label', '北窗唱片', '厂牌'],
    ]) {
      await openInfo(table(page));
      await dialog.getByRole('button', { name: value, exact: true }).click();
      await expect(page.getByRole('button', { name: `移除筛选 ${label}：${value}` })).toBeVisible();
      expect(new URL(page.url()).searchParams.get(kind)).toBe(value);
      await expect(table(page)).toContainText(title);
      await expect(table(page)).not.toContainText(other);
    }
    await page.getByRole('button', { name: '移除筛选 厂牌：北窗唱片' }).click();
    await expect(table(page)).toContainText(other);
    await openInfo(table(page), other);
    await expect(infoDialog(page).getByText('暂无更多曲目资料', { exact: true })).toBeVisible();
    await dialog.getByRole('button', { name: '关闭曲目资料' }).click();
    await openInfo(table(page));
    const latest = (await (await admin.get(endpoint)).json()).version;
    expect(
      (
        await admin.put(endpoint, {
          data: { version: latest, overrides: { ...rich, tags: ['更新后的标签'] } },
        })
      ).ok(),
    ).toBe(true);
    await dialog.getByRole('button', { name: '伤感', exact: true }).click();
    await expect(page.getByRole('heading', { name: '没有找到匹配的歌曲' })).toBeVisible();
    await page.getByRole('button', { name: '移除筛选 标签：伤感' }).click();
    await expect(table(page)).toContainText(title);
  } finally {
    const latest = await (await admin.get(endpoint)).json();
    await admin.put(endpoint, {
      data: { version: latest.version, overrides: initial.overrides },
    });
    await admin.dispose();
  }
});

test('参与者查找拒绝部分匹配，并按服务能力使用 Unicode 字符上限', async ({ page }) => {
  const short = 'ＢÉＬＡ  ＳＴＲＡẞＥ';
  const nelCredit = 'Béla\u0085strasse';
  const legacyLimit = '𠮷'.repeat(256);
  const richLimit = '林𠮷'.repeat(512);
  const tooLong = richLimit + '林';
  let richSupported = false;
  await page.route('**/api/v1/auth/status', async (route) => {
    const response = await route.fetch();
    const status = await response.json();
    await route.fulfill({
      response,
      json: { ...status, capabilities: richSupported ? status.capabilities : [] },
    });
  });
  const libraryByTitle: Record<string, string> = {};
  await page.route('**/api/v1/tracks?*', async (route) => {
    const response = await route.fetch();
    const responsePage = await response.json();
    await route.fulfill({
      response,
      json: {
        ...responsePage,
        items: responsePage.items.map((track: { title: string; library_id: string }) => {
          libraryByTitle[track.title] = track.library_id;
          return track.title === title
            ? { ...track, lyricists: [short, legacyLimit, richLimit, tooLong, nelCredit] }
            : track;
        }),
      },
    });
  });
  type Lookup = { name: string | null; exact: string | null; library: string };
  const lookups: Lookup[] = [];
  let returnMatch = false;
  await page.route('**/api/v1/artists?*', (route) => {
    const request = route.request();
    const params = new URL(request.url()).searchParams;
    if (params.get('role') !== 'lyricist') return route.fallback();
    const name = params.get('q');
    lookups.push({
      name,
      exact: params.get('exact'),
      library: request.headers()['x-wildstring-library'],
    });
    const offset = Number(params.get('offset'));
    const match = { id: 'correct-artist', name: 'Béla strasse' };
    if (params.get('exact') === 'true') {
      const items = returnMatch && name === nelCredit ? [match] : [];
      return route.fulfill({ json: { items, total: items.length, offset, limit: 20 } });
    }
    const items =
      offset === 20
        ? [match]
        : Array.from({ length: 20 }, (_, index) => ({
            id: `wrong-${index}`,
            name: `${name} ${index}`,
          }));
    return route.fulfill({
      json: { items, total: returnMatch && name === short ? 21 : 20, offset, limit: 20 },
    });
  });
  await page.route('**/api/v1/artists/correct-artist/tracks?*', async (route) => {
    const response = await route.fetch({
      url: new URL('/api/v1/tracks', route.request().url()).href,
    });
    await route.fulfill({ response });
  });
  const clickContributor = async (name: string) => {
    await openInfo(table(page));
    await infoDialog(page).getByRole('button', { name, exact: true }).click();
  };

  await login(page);
  const notice = page.locator('[data-sonner-toast][data-front=true]').getByText(/没有找到艺人/);
  await clickContributor(short);
  await expect(notice).toBeVisible();
  expect(new URL(page.url()).searchParams.has('artist')).toBe(false);
  await clickContributor(legacyLimit);
  await expect(notice).toContainText(legacyLimit);
  await clickContributor(richLimit);
  await expect(notice).toContainText(richLimit);
  expect(lookups).toEqual(
    [short, legacyLimit].map((name) => ({ name, exact: null, library: libraryByTitle[title] })),
  );

  returnMatch = true;
  await clickContributor(short);
  await expect(page.getByRole('heading', { name: 'Béla strasse', exact: true })).toBeVisible();
  expect(lookups.slice(-2).map((lookup) => lookup.name)).toEqual([short, short]);
  await section(page, '全部歌曲');
  richSupported = true;
  returnMatch = false;
  await page.reload();
  await expect(table(page)).toContainText(title);
  await clickContributor(richLimit);
  await expect(notice).toContainText(richLimit);
  await clickContributor(tooLong);
  await expect(notice).toContainText(tooLong);
  expect(lookups.at(-1)).toEqual({
    name: richLimit,
    exact: 'true',
    library: libraryByTitle[title],
  });
  expect(lookups).toHaveLength(5);

  returnMatch = true;
  await clickContributor(nelCredit);
  await expect(page.getByRole('heading', { name: 'Béla strasse', exact: true })).toBeVisible();
  await expect(page.getByRole('combobox', { name: '艺人参与角色' })).toHaveAttribute(
    'data-value',
    'lyricist',
  );
  expect(new URL(page.url()).searchParams.get('artist')).toBe('correct-artist');
});

test('队列恢复后切换歌曲，打开曲目资料时补齐详情', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
  const firstStream = (await audio(page)).source;
  await page.reload();
  await expect.poll(async () => (await audio(page)).source).toBe(firstStream);

  await page.getByRole('button', { name: '下一首', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).not.toBe(firstStream);
  const secondStream = (await audio(page)).source;
  const id = new URL(secondStream).pathname.split('/').at(-2);
  expect(id).toBeTruthy();
  const description = '恢复队列中的第二首歌曲详情。';
  await page.route(`**/api/v1/tracks/${id}`, async (route) => {
    const response = await route.fetch();
    await route.fulfill({ response, json: { ...(await response.json()), description } });
  });

  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const fullscreen = page.locator('.fullscreen-player');
  await fullscreen.getByRole('button', { name: /^歌曲操作 / }).click();
  await fullscreen.getByRole('button', { name: '曲目资料', exact: true }).click();
  await expect(infoDialog(page).getByText(description)).toBeVisible();
});

test('编辑员保存丰富资料字段并将标签和年份用于规则歌单', async ({
  page,
  playwright,
  baseURL,
}, testInfo) => {
  const admin = await playwright.request.newContext({ baseURL, extraHTTPHeaders: headers });
  await admin.post('/api/v1/auth/login', {
    data: { username: 'admin', password: 'disposable-browser-test-password' },
  });
  const tracks = (await (await admin.get('/api/v1/tracks')).json()).items as {
    title: string;
    id: string;
  }[];
  const target = tracks.find((track) => track.title === title)!;
  const endpoint = `/api/v1/manage/tracks/${target.id}/metadata`;
  const initial = await (await admin.get(endpoint)).json();
  try {
    await account(admin, page, 'editor', testInfo.project.name);
    await openInfo(table(page));
    await infoDialog(page).getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
    const editor = page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
    await editor.locator('summary').filter({ hasText: '发行与标签' }).click();
    for (const [field, value] of [
      ['标签', '录音室\n深夜'],
      ['厂牌', '北窗唱片'],
      ['目录编号', 'BW-027'],
      ['简介', '录音室版。'],
      ['发行日期', '2024'],
    ]) {
      await editor.getByRole('textbox', { name: field, exact: true }).fill(value);
    }
    for (const theme of testInfo.project.name === 'mobile'
      ? (['light'] as const)
      : (['light', 'dark'] as const)) {
      await page.emulateMedia({ colorScheme: theme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await editor.getByRole('textbox', { name: '简介', exact: true }).scrollIntoViewIfNeeded();
      await screenshot(page, `metadata-editor-${testInfo.project.name}-${theme}`);
    }
    await editor.getByRole('button', { name: '预览修改', exact: true }).click();
    await editor.getByRole('button', { name: '保存修改', exact: true }).click();
    await expect(editor).not.toBeVisible();
    const saved = (await (await admin.get(endpoint)).json()).effective;
    expect(saved).toMatchObject({
      tags: ['录音室', '深夜'],
      label: '北窗唱片',
      catalog_number: 'BW-027',
      description: '录音室版。',
      release_date: '2024',
    });

    await section(page, '歌单');
    await page.getByRole('button', { name: /新建歌单/ }).click();
    const playlist = page.getByRole('dialog', { name: '新建歌单', exact: true });
    await expect(playlist.getByLabel('歌单名称')).toBeFocused();
    await playlist.getByLabel('歌单名称').fill('录音室作品');
    await chooseOption(playlist.getByRole('combobox', { name: '歌单类型' }), 'smart');
    const firstField = playlist.getByRole('combobox', { name: '条件 1 字段' });
    await inspectOptions(firstField, async (options) => {
      for (const field of [
        'tag',
        'genre',
        'lyricist',
        'composer',
        'arranger',
        'vocalist',
        'label',
        'releaseYear',
        'originalYear',
      ]) {
        await expect(options.and(page.locator(`[data-value="${field}"]`))).toHaveCount(1);
      }
    });
    await chooseOption(firstField, 'tag');
    await chooseOption(playlist.getByRole('combobox', { name: '条件 1 运算' }), 'is');
    await playlist.getByLabel('条件 1 值').fill('录音室');
    await playlist.getByRole('button', { name: /添加条件/ }).click();
    await chooseOption(playlist.getByRole('combobox', { name: '条件 2 字段' }), 'releaseYear');
    await chooseOption(playlist.getByRole('combobox', { name: '条件 2 运算' }), 'is');
    const year = playlist.getByLabel('条件 2 值');
    await expect(year).toHaveAttribute('type', 'number');
    await year.fill('2024');
    for (const theme of testInfo.project.name === 'mobile'
      ? (['light'] as const)
      : (['light', 'dark'] as const)) {
      await page.emulateMedia({ colorScheme: theme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await expectSelectArrow(firstField);
      await expectSelectArrow(playlist.getByRole('combobox', { name: '条件 1 运算' }));
      await screenshot(page, `playlist-editor-${testInfo.project.name}-${theme}`);
    }
    await playlist.getByRole('button', { name: '保存歌单', exact: true }).click();
    await expect(playlist).not.toBeVisible();
    await expect(table(page)).toContainText(title);
    await expect(table(page)).not.toContainText(other);
  } finally {
    const latest = await (await admin.get(endpoint)).json();
    await admin.put(endpoint, {
      data: { version: latest.version, overrides: initial.overrides },
    });
    await admin.dispose();
  }
});

test('艺人作品沿用播放曲目的来源库，返回后保留浏览库', async ({ page }, info) => {
  test.skip(info.project.name !== 'desktop', 'Desktop library switcher');
  await login(page);
  const tracks = await (await page.request.get('/api/v1/tracks')).json();
  const track = tracks.items.find((item: { title: string }) => item.title === title);
  const source = track.library_id;
  const browsing = 'synthetic-browsing-library';
  await page.route('**/api/v1/sharing', (route) =>
    route.fulfill({
      json: {
        spaces: [
          { id: source, name: '来源曲库' },
          { id: browsing, name: '浏览曲库' },
        ].map((item) => ({
          ...item,
          kind: 'music',
          role: 'viewer',
          displayed: true,
          require_confirmation: false,
        })),
        submissions: [],
      },
    }),
  );
  await page.route('**/api/v1/tracks?*', (route) => {
    if (route.request().headers()['x-wildstring-library'] !== browsing) return route.fallback();
    return route.fulfill({ json: { items: [], total: 0, limit: 50, offset: 0 } });
  });
  await page.getByRole('button', { name: `播放 ${title}`, exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(track.id);
  await page.evaluate(() => window.dispatchEvent(new Event('wildstring:libraries-updated')));
  const filter = page.getByRole('combobox', { name: '筛选音乐库' });
  await chooseOption(filter, browsing);
  await expect(filter).toHaveAttribute('data-value', browsing);

  const requests: { path: string; offset: number; limit: number; library?: string }[] = [];
  await page.route(/\/api\/v1\/(?:artists|browse-index)(?:[/?]|$)/, (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const library = request.headers()['x-wildstring-library'];
    const path = url.pathname;
    const offset = Number(url.searchParams.get('offset'));
    const limit = Number(url.searchParams.get('limit'));
    const artistId = url.searchParams.get('artist_id');
    if (path === '/api/v1/browse-index' && !artistId) return route.fallback();
    requests.push({ path, offset, limit, library });
    if (library !== source)
      return route.fulfill({ status: 404, json: { detail: 'artist_not_found' } });
    if (path === '/api/v1/artists')
      return route.fulfill({
        json: {
          items: [{ id: 'source-artist', name: track.artists[0], track_count: 52, album_count: 1 }],
          total: 1,
          limit,
          offset,
        },
      });
    if (path.endsWith('/browse-index'))
      return route.fulfill({
        json: { kind: url.searchParams.get('kind'), total: 52, groups: [] },
      });
    if (path.endsWith('/albums'))
      return route.fulfill({
        json: {
          items: [
            {
              id: 'source-album',
              title: '来源专辑',
              artists: [track.artists[0]],
              track_count: 1,
              duration_ms: track.duration_ms,
              cover_track_id: track.id,
            },
          ],
          total: 1,
          limit,
          offset,
        },
      });
    const all = [track, ...Array.from({ length: 51 }, (_, n) => ({ ...track, id: `work-${n}` }))];
    return route.fulfill({
      json: {
        items: all.slice(offset, offset + Math.min(limit, 50)),
        total: all.length,
        limit,
        offset,
      },
    });
  });
  await page
    .locator('.player')
    .getByRole('button', { name: `查看艺人 ${track.artists[0]}`, exact: true })
    .click();
  await expect(table(page)).toContainText(title);
  expect(new URL(page.url()).searchParams.get('space')).toBe(browsing);
  await page
    .getByRole('group', { name: '曲库显示方式' })
    .getByRole('button', { name: '专辑' })
    .click();
  await expect
    .poll(() => requests.some(({ path }) => path === '/api/v1/artists/source-artist/albums'))
    .toBe(true);
  const lookup = page.waitForRequest(
    (request) =>
      new URL(request.url()).pathname === '/api/v1/artists' &&
      new URL(request.url()).searchParams.get('q') === track.artists[0],
  );
  await page
    .locator('.album-card-artists')
    .getByRole('button', { name: track.artists[0], exact: true })
    .click();
  expect((await lookup).headers()['x-wildstring-library']).toBe(source);
  await page
    .getByRole('group', { name: '曲库显示方式' })
    .getByRole('button', { name: '歌曲' })
    .click();
  const playArtist = page.getByRole('button', { name: '播放艺人', exact: true });
  const playBox = (await playArtist.boundingBox())!;
  const playIcon = (await playArtist.locator('svg').boundingBox())!;
  expect(Math.abs(playIcon.y + playIcon.height / 2 - playBox.y - playBox.height / 2)).toBeLessThan(
    1,
  );
  await playArtist.click();
  await expect
    .poll(() => requests.some(({ path, offset }) => path.endsWith('/tracks') && offset === 50))
    .toBe(true);
  expect(requests.some(({ path }) => path.endsWith('/browse-index'))).toBe(true);
  expect(requests.every(({ library }) => library === source)).toBe(true);
  await page.getByRole('button', { name: /返回艺人/ }).click();
  expect(new URL(page.url()).searchParams.get('space')).toBe(browsing);
});

test('浅深主题保留元数据更新与账号角色下拉箭头', async ({ page }, info) => {
  test.skip(info.project.name !== 'desktop', 'Desktop account settings');
  await login(page);
  await page.getByRole('button', { name: `歌曲操作 ${title}`, exact: true }).click();
  await page.getByRole('button', { name: '更新元数据', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '更新元数据', exact: true });
  const update = dialog.getByRole('combobox', { name: '更新方式' });
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expectSelectArrow(update);
    await screenshot(page, `metadata-update-mode-${theme}`);
  }
  await page.keyboard.press('Escape');
  await manageTab(page, '用户');
  await page.getByRole('button', { name: '创建账号', exact: true }).click();
  const role = page
    .getByRole('dialog', { name: '创建账号' })
    .getByRole('combobox', { name: '角色' });
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expectSelectArrow(role);
    await screenshot(page, `account-role-${theme}`);
  }
});

test('全不可用专辑的详情与曲目列表都保留不可用范围', async ({ page }) => {
  await login(page);
  const album = (await (await page.request.get('/api/v1/albums')).json()).items[0];
  const path = '/api/v1/albums/' + album.id;
  const tracks = await (await page.request.get(path + '/tracks')).json();
  await page.route('**' + path + '**', (route) => {
    const url = new URL(route.request().url());
    if (url.searchParams.get('include_unavailable') !== 'true')
      return route.fulfill({ status: 404 });
    if (url.pathname === path)
      return route.fulfill({ json: { ...album, description: '保留的独立简介' } });
    if (url.pathname === path + '/tracks')
      return route.fulfill({
        json: {
          ...tracks,
          items: tracks.items.map((track: Track, i: number) => ({
            ...track,
            title: '不可用曲目' + i,
            status: i ? 'unreadable' : 'missing',
          })),
        },
      });
    return route.fallback();
  });
  await section(page, '专辑');
  await page.getByRole('button', { name: '打开专辑 ' + album.title, exact: true }).click();
  await expect(page.locator('.album-description')).toContainText('保留的独立简介');
  await expect(page.getByText('不可用曲目0', { exact: true }).first()).toBeVisible();
});

test('专辑详情合并曲数，简介按实际溢出折叠', async ({ page, isMobile }) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const album = (await (await page.request.get('/api/v1/albums')).json()).items[0];
  let description = '录音始于一个雨夜。窗外的市声与人声一起被收进磁带，成为这张专辑的开场。'.repeat(
    7,
  );
  await page.route('**/api/v1/albums/' + album.id + '?include_unavailable=true', (route) =>
    route.fulfill({
      json: {
        ...album,
        description,
        metadata_version: 3,
        genres: ['民谣', '原声'],
        tags: ['不展示的标签'],
        label: description ? '北窗唱片' : '',
        release_date: '2024-02-01',
      },
    }),
  );
  const open = async () => {
    await section(page, '专辑');
    await page.getByRole('button', { name: '打开专辑 ' + album.title, exact: true }).click();
    await expect(page.locator('.album-meta')).toHaveText(
      description ? '2024 · 北窗唱片 · 民谣 / 原声' : '2024 · 民谣 / 原声',
    );
  };
  await open();
  const header = page.locator('.album-detail');
  const cover = header.locator('.album-heading-cover');
  await expect(cover).toBeVisible();
  const art = (await cover.boundingBox())!;
  expect(art.width).toBeCloseTo(art.height);
  const tracks = (await page.locator('.album-songs').boundingBox())!;
  if ((await page.locator('.album-layout').boundingBox())!.width >= 840) {
    expect(art.width).toBeGreaterThanOrEqual(244);
    expect(art.x + art.width).toBeLessThan(tracks.x);
  } else {
    expect(art.width).toBe(isMobile ? 80 : 120);
    expect(art.y + art.height).toBeLessThan(tracks.y);
  }
  await expect(header.getByRole('heading')).toHaveCSS('font-size', isMobile ? '24px' : '28px');
  await expect(header.locator('.collection-stat')).toHaveCount(0);
  await expect(header).not.toContainText('不展示的标签');
  const toggle = header.getByRole('button', { name: '展开', exact: true });
  await expect(toggle).toHaveAttribute('aria-expanded', 'false');
  if (!isMobile) await captureExperience(page, 'album');
  await toggle.click();
  await expect(header.getByRole('button', { name: '收起' })).toHaveAttribute(
    'aria-expanded',
    'true',
  );
  await header.getByRole('button', { name: '收起' }).click();
  for (description of ['短简介', '']) {
    await header.locator('.back-button').click();
    await open();
    await expect(toggle).toHaveCount(0);
    await expect(header.locator('.album-description')).toHaveCount(description ? 1 : 0);
  }
});

test('专辑简介草案比较原文、携带摘要应用并撤销', async ({ page, isMobile }) => {
  test.skip(isMobile, '管理工作台使用桌面布局');
  await login(page);
  const album = (await (await page.request.get('/api/v1/albums')).json()).items[0];
  const path = '/api/v1/albums/' + album.id;
  const read = async () => (await page.request.get(path)).json();
  const original = await read();
  async function setDescription(description: string, version: number) {
    const saved = await page.request.put('/api/v1/manage/metadata/albums', {
      headers,
      data: { album_id: album.id, album_description: description, album_metadata_version: version },
    });
    expect(saved.ok()).toBeTruthy();
  }
  const before = '录制于春天。';
  const description = '春日现场录音。\n收录两首原声作品。';
  const title = '补充《另一张唱片》简介';
  await setDescription(before, original.metadata_version);
  try {
    const created = await page.request.post('/api/v1/agent/drafts', {
      headers,
      data: {
        kind: 'album_metadata',
        title,
        payload: {
          album_id: album.id,
          metadata_version: (await read()).metadata_version,
          description,
        },
        evidence: [{ source: '合成曲库', summary: '测试录音说明' }],
      },
    });
    expect(created.ok()).toBeTruthy();
    const draft = await created.json();
    expect(draft.preview_digest).toBeTruthy();
    await section(page, '通知中心');
    const inbox = page.getByRole('region', { name: '通知中心', exact: true });
    await inbox.getByRole('button', { name: '刷新', exact: true }).click();
    await inbox
      .getByRole('article')
      .filter({ hasText: title })
      .getByRole('button', { name: '查看草案' })
      .click();
    const detail = page.getByRole('article', { name: '草案详情' });
    const target = detail.locator('.draft-album-target');
    await expect(target).toContainText(album.title);
    await expect(target).toContainText(album.artists.join(' / '));
    const technical = detail.locator('.draft-technical');
    await expect(technical.locator('code').first()).toBeHidden();
    await technical.getByText('查看技术详情').click();
    await expect(technical).toContainText(album.id);
    await expect(technical.locator('code').first()).toBeVisible();
    await captureExperience(page, 'technical');
    await technical.getByText('查看技术详情').click();
    await expect(detail).toContainText('专辑简介草案');
    await expect(detail).toContainText(before);
    await expect(detail).toContainText('收录两首原声作品。');
    await captureExperience(page, 'draft', [1360, 900]);
    const accepting = page.waitForRequest('**/agent/drafts/' + draft.id + '/accept');
    await detail.getByRole('button', { name: '接受并应用' }).click();
    expect((await accepting).postDataJSON()).toMatchObject({
      version: draft.version,
      preview_digest: draft.preview_digest,
    });
    await expect.poll(read).toMatchObject({ description });
    await detail.getByRole('button', { name: '撤销此变更', exact: true }).click();
    await expect.poll(read).toMatchObject({ description: before });
  } finally {
    await setDescription(original.description, (await read()).metadata_version);
  }
});
