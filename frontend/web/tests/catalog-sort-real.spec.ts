import { expect, test } from '@playwright/test';
import {
  chooseOption,
  audio,
  section,
  answerConfirmation,
  assertLayoutInvariants,
  captureThemes,
  grantRole,
  waitForEntrance,
} from './helpers';
import type { Track } from '../src/api';

test.skip(process.env.WILDSTRING_TEST_DISC_LIBRARY !== '1', '独立分碟真实曲库夹具');
test('分碟仅作标题：连续跨碟、完整排序队列和偏好保存', async ({ page }, info) => {
  test.setTimeout(60_000);
  await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
  await page.goto('/');
  await page.getByLabel('账号', { exact: true }).fill('admin');
  await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
  await page.getByRole('button', { name: '进入曲库' }).click();
  await section(page, '专辑');
  await chooseOption(page.getByRole('combobox', { name: '列表排序' }), 'added_at');
  await expect(page.getByRole('navigation', { name: '首字母定位' })).toHaveCount(0);
  await page.getByRole('button', { name: '打开专辑 分碟排序专辑' }).click();
  await expect(page.locator('.disc-heading')).toHaveCount(2);
  await expect(page.locator('.disc-heading').first()).toContainText('DISC 01');
  await expect(page.locator('.disc-heading').first()).toContainText('3 首');
  await expect(page.locator('.track-number')).toHaveText(['01', '02', '03', '01', '02', '03']);
  await page.getByRole('button', { name: '播放 Gamma', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await expect
    .poll(async () => {
      const duration = (await audio(page)).duration;
      return Number.isFinite(duration) && duration > 0;
    })
    .toBe(true);
  await page.evaluate(() => {
    const element = document.querySelector('audio')!;
    element.currentTime = element.duration - 0.15;
  });
  await expect(page.locator('.player')).toContainText('Alpha');
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.screenshot({ path: info.outputPath('disc-titles.png'), fullPage: true });
  await chooseOption(page.getByRole('combobox', { name: '列表排序' }), 'name');
  await expect(page.locator('.disc-heading')).toHaveCount(0);
  await expect(page.locator('.track-title strong')).toHaveText([
    'Alpha',
    'Beta',
    'Delta',
    'Echo',
    'Gamma',
    'Zeta',
  ]);
  await expect(page.locator('.disc-chip')).toHaveCount(6);
  await page.getByRole('button', { name: '切换为降序' }).click();
  await expect(page.locator('.track-title strong')).toHaveText([
    'Zeta',
    'Gamma',
    'Echo',
    'Delta',
    'Beta',
    'Alpha',
  ]);
  await page.getByRole('button', { name: '播放专辑', exact: true }).click();
  await expect
    .poll(async () =>
      page.evaluate(() => {
        const key = Object.keys(localStorage).find((key) => key.startsWith('wildstring:playback:'));
        return key
          ? JSON.parse(localStorage.getItem(key)!).tracks.map((t: { title: string }) => t.title)
          : [];
      }),
    )
    .toEqual(['Zeta', 'Gamma', 'Echo', 'Delta', 'Beta', 'Alpha']);
  await chooseOption(page.getByRole('combobox', { name: '列表排序' }), 'track_number');
  await page.getByRole('button', { name: '切换为降序' }).click();
  await expect(page.locator('.disc-heading').first()).toContainText('DISC 02');
  await page.reload();
  await section(page, '专辑');
  await expect(page.getByRole('combobox', { name: '列表排序' })).toHaveAttribute(
    'data-value',
    'added_at',
  );
  await page.getByRole('button', { name: '打开专辑 分碟排序专辑' }).click();
  await expect(page.getByRole('combobox', { name: '列表排序' })).toHaveAttribute(
    'data-value',
    'track_number',
  );
  await expect(page.locator('.disc-heading').first()).toContainText('DISC 02');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('专辑卡片、详情及队列折叠母带和重复版本，切换后操作当前版本，管理者才能撤销分轨', async ({
  page,
  browser,
  baseURL,
}, info) => {
  test.setTimeout(60_000);
  const headers = { 'X-Wildstring-Client': 'web' };
  const admin = page.request;
  const signedIn = await admin.post('/api/v1/auth/login', {
    headers,
    data: { username: 'admin', password: 'disposable-browser-test-password' },
  });
  expect(signedIn.ok()).toBeTruthy();
  const tracks: Track[] = (await (await admin.get('/api/v1/tracks')).json()).items;
  const find = (title: string) => tracks.find((track) => track.title === title)!;
  const master = find('Zeta');
  const copy = find('Gamma');
  const edit = `/api/v1/manage/tracks/${copy.id}/metadata`;
  const initial = await (await admin.get(edit)).json();
  const updated = await admin.put(edit, {
    headers,
    data: {
      version: initial.version,
      overrides: { title: 'Beta', version: '纯享版', track_number: 2, artists: ['客席歌手'] },
    },
  });
  expect(updated.ok(), await updated.text()).toBeTruthy();
  const split = await admin.post(`/api/v1/manage/tracks/${master.id}/split`, {
    headers,
    data: {
      numbering: 'subtrack',
      segments: [
        { title: '清晨', version: '序曲', start_ms: 0, end_ms: 5500 },
        { title: '远山', start_ms: 5500, end_ms: 11500 },
      ],
    },
  });
  expect(split.ok(), await split.text()).toBeTruthy();
  const [first, second]: Track[] = (await split.json()).items;
  const savedIds = () =>
    page.evaluate(() => {
      const saved = JSON.parse(localStorage.getItem('wildstring:playback:admin') || 'null');
      return saved?.tracks.map(({ id }: { id: string }) => id);
    });
  const albumIds = (edition: Track) =>
    [first, second, edition, find('Alpha'), find('Delta'), find('Echo')].map(({ id }) => id);
  const splitLabel = '已拆分为 2 首';
  const opener = '打开专辑 分碟排序专辑';
  await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await page.goto('/');
  await section(page, '专辑');
  const reads: string[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.pathname.endsWith(`/albums/${master.album_id}/tracks`))
      reads.push(url.searchParams.get('fold_editions') ?? '');
  });
  await page.getByRole('button', { name: opener }).click();
  const rows = page.locator('.album-tracks .track-row');
  await expect(rows).toHaveCount(6);
  await expect(page.locator('.disc-heading small')).toHaveText(['3 首', '3 首']);
  await expect(rows.locator('.track-number')).toHaveText(['01.1', '01.2', '02', '01', '02', '03']);
  await expect(rows.first().getByText('序曲')).toBeVisible();
  const versionRow = rows.nth(2);
  const trigger = versionRow.getByRole('button', { name: /切换版本/ });
  const menu = page.getByRole('menu', { name: '切换版本 (2)' });
  await expect(trigger).toHaveText('纯享版');
  for (const width of [1440, 960]) {
    await page.setViewportSize({ width, height: width === 1440 ? 900 : 850 });
    await trigger.click();
    await waitForEntrance(menu);
    await expect(menu.getByRole('menuitem')).toHaveText([/Beta纯享版0:\d+/, /Beta原版0:\d+/]);
    const button = (await trigger.boundingBox())!;
    const popup = (await menu.boundingBox())!;
    expect(button.height).toBeGreaterThanOrEqual(28);
    expect(Math.abs(button.x - popup.x)).toBeLessThan(2);
    await assertLayoutInvariants(page);
    await captureThemes(page, menu, info, `album-${width}`, { viewport: true });
    await page.keyboard.press('Escape');
    await expect(trigger).toBeFocused();
  }
  await page.getByRole('button', { name: '返回专辑' }).click();
  await page.getByRole('button', { name: '分碟排序专辑 专辑操作' }).press('Enter');
  await page.getByRole('menuitem', { name: '播放全专' }).click();
  await expect.poll(savedIds).toEqual(albumIds(copy));
  await expect.poll(async () => (await audio(page)).source).toContain(first.id);
  expect(reads).toEqual(['1', '1']);
  await page.getByRole('button', { name: opener }).click();
  await trigger.click();
  await menu.getByRole('menuitem', { name: /原版/ }).click();
  const original = find('Beta');
  await expect(trigger).toHaveText('切换版本 (2)');
  await expect(versionRow).toHaveAttribute('data-browse-id', original.id);
  await expect(versionRow).toHaveAttribute('aria-current', 'true');
  await expect.poll(async () => (await audio(page)).source).toContain(original.id);
  await expect.poll(savedIds).toEqual(albumIds(original));
  const favorite = page.waitForResponse(`**/tracks/${original.id}/favorite`);
  await versionRow.getByRole('button', { name: '喜欢 Beta', exact: true }).click();
  expect((await favorite).ok()).toBeTruthy();
  await page.getByRole('button', { name: '播放专辑', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(first.id);
  await expect.poll(savedIds).toEqual(albumIds(original));
  await trigger.click();
  await menu.getByRole('menuitem', { name: /纯享版/ }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(copy.id);
  await expect(versionRow.getByRole('button', { name: '客席歌手' })).toBeVisible();
  await expect.poll(savedIds).toEqual(albumIds(copy));
  await page.getByRole('button', { name: splitLabel }).click();
  await page.getByRole('menuitem', { name: '播放原长母带' }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(master.id);
  await expect.poll(savedIds).toEqual([master.id]);
  const credentials = { username: 'album-viewer', password: 'disposable-album-viewer-password' };
  const user = await admin.post('/api/v1/manage/users', {
    headers,
    data: { ...credentials, library_ids: [] },
  });
  await grantRole(admin, 'music/' + master.library_id, (await user.json()).id, 'viewer');
  const viewer = await browser.newPage({ baseURL, locale: 'zh-CN' });
  await viewer.request.post('/api/v1/auth/login', { headers, data: credentials });
  await viewer.goto('/');
  await section(viewer, '专辑');
  await viewer.getByRole('button', { name: opener }).click();
  await viewer.getByRole('button', { name: splitLabel }).click();
  await expect(viewer.getByRole('menuitem', { name: '播放原长母带' })).toBeVisible();
  await expect(viewer.getByRole('menuitem', { name: '撤销分轨' })).toHaveCount(0);
  await viewer.close();
  await page.getByRole('button', { name: splitLabel }).click();
  await page.getByRole('menuitem', { name: '撤销分轨' }).click();
  expect(await answerConfirmation(page, '确认')).toContain(first.title);
  await expect(rows).toHaveCount(5);
  await expect(rows.first().getByRole('button', { name: '播放 Zeta' })).toBeVisible();
  const latest = await (await admin.get(edit)).json();
  const restored = await admin.put(edit, {
    headers,
    data: { version: latest.version, overrides: initial.overrides },
  });
  await expect(restored).toBeOK();
});
