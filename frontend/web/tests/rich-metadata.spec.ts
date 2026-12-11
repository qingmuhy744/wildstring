import { expect, type APIRequestContext, type Page } from '@playwright/test';
import { audio, section, test } from './helpers';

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
  profile: 'listener' | 'editor',
  suffix: string,
) {
  const username = `rich-${profile}-${suffix}`;
  const password = 'disposable-rich-metadata-password';
  expect(
    (
      await admin.post('/api/v1/manage/users', {
        headers,
        data: { username, password, profile },
      })
    ).ok(),
  ).toBe(true);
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
    await account(admin, page, 'listener', testInfo.project.name);
    await page.getByRole('button', { name: `播放 ${title}`, exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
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

    if (mobile) await screenshot(page, 'track-info-mobile-light');
    else {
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
    await page.getByRole('button', { name: '播放全部', exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
    await expect.poll(async () => (await audio(page)).source).toContain(target.id);

    await openInfo(table(page));
    const works = page.waitForResponse((response) => {
      const url = new URL(response.url());
      return (
        /\/artists\/[^/]+\/tracks$/.test(url.pathname) &&
        url.searchParams.get('role') === 'lyricist'
      );
    });
    await dialog.getByRole('button', { name: writer, exact: true }).click();
    expect((await works).ok()).toBe(true);
    await expect(page.getByRole('combobox', { name: '艺人参与角色' })).toHaveValue('lyricist');
    await expect(table(page)).toContainText(title);
    await expect(table(page)).not.toContainText(other);
    if (!mobile) await screenshot(page, 'lyricist-works-desktop-light');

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
      await page.screenshot({
        path: testInfo.outputPath(`metadata-editor-${theme}.png`),
        scale: 'css',
      });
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
    await playlist.getByLabel('歌单名称').fill('录音室作品');
    await playlist.getByLabel('歌单类型').selectOption('smart');
    const firstField = playlist.getByLabel('条件 1 字段');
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
      await expect(firstField.locator(`option[value="${field}"]`)).toHaveCount(1);
    }
    await firstField.selectOption('tag');
    await playlist.getByLabel('条件 1 运算').selectOption('is');
    await playlist.getByLabel('条件 1 值').fill('录音室');
    await playlist.getByRole('button', { name: /添加条件/ }).click();
    await playlist.getByLabel('条件 2 字段').selectOption('releaseYear');
    await playlist.getByLabel('条件 2 运算').selectOption('is');
    const year = playlist.getByLabel('条件 2 值');
    await expect(year).toHaveAttribute('type', 'number');
    await year.fill('2024');
    for (const theme of testInfo.project.name === 'mobile'
      ? (['light'] as const)
      : (['light', 'dark'] as const)) {
      await page.emulateMedia({ colorScheme: theme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await page.screenshot({
        path: testInfo.outputPath(`playlist-editor-${theme}.png`),
        scale: 'css',
      });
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
