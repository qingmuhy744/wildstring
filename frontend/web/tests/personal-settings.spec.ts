import { expect, test, type Page } from '@playwright/test';
import {
  chooseOption,
  login,
  grantRole,
  manageTab,
  section,
  podcastCatalog,
  leaveSettings,
  personalSettings,
  personalCategory,
} from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };
test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', 'Requires the local podcast fixture.');

async function signIn(page: Page, username: string, password: string) {
  await page.goto('/');
  await page.getByLabel('账号', { exact: true }).fill(username);
  await page.getByLabel('密码', { exact: true }).fill(password);
  await page.getByRole('button', { name: '进入曲库' }).click();
  await expect(page.locator('.app-shell')).toBeVisible();
}
async function signOut(page: Page) {
  await page
    .getByRole('button', { name: /退出登录/ })
    .filter({ visible: true })
    .click();
  await expect(page.getByRole('button', { name: '进入曲库' })).toBeVisible();
}

test('两个账号分别设置同一节目的自动下载，普通用户只有个人入口', async ({
  page,
  browser,
}, info) => {
  await login(page);
  const originalDownload = await (
    await page.request.get('/api/v1/podcasts/radio-test/download-settings')
  ).json();
  const originalFollow = (await (await page.request.get('/api/v1/podcasts/radio-test')).json())
    .podcast.followed;
  const originalOwnerCache = (
    await (await page.request.get('/api/v1/podcasts/episodes/radio-1')).json()
  ).resource_playback_cached;
  const name = `auto-${Date.now()}`;
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { username: name, password: 'personal-test-password', library_ids: [] },
  });
  expect(created.status()).toBe(201);
  await grantRole(page.request, 'podcast/family', (await created.json()).id, 'viewer');
  const otherContext = await browser.newContext({ viewport: page.viewportSize()! });
  const other = await otherContext.newPage();
  try {
    await page.request.put('/api/v1/podcasts/radio-test/follow', {
      headers,
      data: { followed: true },
    });
    await podcastCatalog(page);
    await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    await page.getByRole('button', { name: /^已关注/ }).click();
    await page.getByRole('menuitem', { name: '自动下载', exact: true }).click();
    let dialog = page.getByRole('dialog', { name: '自动下载设置', exact: true });
    const slow = dialog.getByRole('checkbox', { name: /平缓下载/ });
    const saveSettings = async (target: Page) => {
      const saving = target.waitForRequest(
        (request) => request.method() === 'PUT' && request.url().endsWith('/download-settings'),
      );
      await dialog.getByRole('button', { name: '保存设置', exact: true }).click();
      await expect(dialog).toHaveCount(0);
      return (await saving).postDataJSON();
    };
    await slow.click();
    await slow.click();
    await dialog.getByRole('radio', { name: '最新 5 集', exact: true }).check();
    expect(await saveSettings(page)).not.toHaveProperty('slow_download');
    await page.getByRole('button', { name: /^已关注/ }).click();
    await page.getByRole('menuitem', { name: '自动下载', exact: true }).click();
    await slow.click();
    expect(await saveSettings(page)).toMatchObject({
      slow_download: !originalDownload.slow_download,
    });
    await page.getByRole('button', { name: /^我的下载/ }).click();
    await expect(
      page.getByRole('button', { name: '自动保存 · 另作手动保存', exact: true }),
    ).toHaveCount(5);
    await signIn(other, name, 'personal-test-password');
    const added = await other.request.put('/api/v1/podcasts/radio-test/follow', {
      headers,
      data: { followed: true },
    });
    expect(added.status()).toBe(200);
    await section(other, '播客');
    await expect(other.getByRole('button', { name: '+ 添加节目', exact: true })).toHaveCount(0);
    await other.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    await other.getByRole('button', { name: '午后广播测试的更多操作', exact: true }).click();
    await expect(other.getByRole('menuitem', { name: '取消关注' })).toBeVisible();
    await expect(other.getByRole('menuitem', { name: '存储与下载设置…' })).toHaveCount(0);
    await other.keyboard.press('Escape');
    await other.getByRole('button', { name: /^已关注/ }).click();
    await other.getByRole('menuitem', { name: '自动下载', exact: true }).click();
    dialog = other.getByRole('dialog', { name: '自动下载设置', exact: true });
    await expect(dialog.getByRole('radio', { name: '关闭自动下载', exact: true })).toBeChecked();
    await expect(dialog.getByRole('checkbox', { name: /平缓下载/ })).toHaveCount(0);
    await dialog.getByRole('radio', { name: '最新 3 集', exact: true }).check();
    await dialog.getByRole('radio', { name: '释放我的自动保存', exact: true }).check();
    await other.screenshot({
      path: `../../artifacts/podcast-personal-${info.project.name}.png`,
      animations: 'disabled',
    });
    expect(await saveSettings(other)).not.toHaveProperty('slow_download');
    expect(
      await (await page.request.get('/api/v1/podcasts/radio-test/download-settings')).json(),
    ).toMatchObject({ download_policy: 'latest_5', retention_policy: 'keep' });
    expect(
      await (await other.request.get('/api/v1/podcasts/radio-test/download-settings')).json(),
    ).toMatchObject({ download_policy: 'latest_3', retention_policy: 'delete_after_played' });
    await other.getByRole('button', { name: /^已关注/ }).click();
    await other.getByRole('menuitem', { name: '自动下载', exact: true }).click();
    await expect(dialog.getByRole('radio', { name: '最新 3 集', exact: true })).toBeChecked();
    await dialog.getByRole('button', { name: '取消', exact: true }).click();
    await other.getByRole('button', { name: /^我的下载/ }).click();
    await expect(other.locator('.podcast-episode-row')).toHaveCount(3);
    const playback = await (await other.request.get('/api/v1/podcasts/playback-settings')).json();
    await other.request.put('/api/v1/podcasts/playback-settings', {
      headers,
      data: {
        version: playback.version,
        auto_cache_current: true,
        prefetch_next: false,
        network_policy: 'any',
      },
    });
    await other.getByRole('button', { name: '全部单集 7', exact: true }).click();
    const [cached] = await Promise.all([
      other.waitForResponse((response) => response.url().includes('/episodes/radio-1/stream?')),
      other
        .locator('.podcast-episode-row')
        .filter({ hasText: '第 1 集：给午后的一封声音来信' })
        .locator('.episode-play-btn')
        .click(),
    ]);
    expect(cached.status()).toBeLessThan(300);
    await other.getByRole('button', { name: '暂停', exact: true }).click();
    await other.getByRole('button', { name: /^我的下载/ }).click();
    await expect(other.locator('.podcast-episode-row')).toHaveCount(4);
    await expect(
      other.locator('.podcast-episode-row').filter({ hasText: '第 1 集' }),
    ).toContainText('播放缓存');
    expect(
      (await (await other.request.get('/api/v1/podcasts/episodes/radio-1')).json()).resource_saved,
    ).toBe(false);
    expect(
      (await (await page.request.get('/api/v1/podcasts/episodes/radio-1')).json())
        .resource_playback_cached,
    ).toBe(originalOwnerCache);
    await other
      .locator('.podcast-episode-row')
      .filter({ hasText: '第 1 集' })
      .scrollIntoViewIfNeeded();
    await other.mouse.move(0, 0);
    for (const theme of ['light', 'dark']) {
      await other.evaluate((value) => {
        localStorage.setItem('wildstring-theme', value);
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
      }, theme);
      await other.screenshot({
        path: `../../artifacts/podcast-my-downloads-${theme}-${info.project.name}.png`,
        animations: 'disabled',
      });
    }
  } finally {
    const download = await (
      await page.request.get('/api/v1/podcasts/radio-test/download-settings')
    ).json();
    await page.request.put('/api/v1/podcasts/radio-test/download-settings', {
      headers,
      data: {
        version: download.version,
        download_policy: originalDownload.download_policy,
        retention_policy: originalDownload.retention_policy,
        slow_download: originalDownload.slow_download,
      },
    });
    if (!originalFollow)
      await page.request.put('/api/v1/podcasts/radio-test/follow', {
        headers,
        data: { followed: false },
      });
    await otherContext.close();
  }
});

test('同一浏览器切换账号时，界面和离线偏好各自恢复，旧偏好只迁移一次', async ({ page }) => {
  await page.addInitScript(() => {
    if (!localStorage.getItem('wildstring:preferences-legacy-owner')) {
      localStorage.setItem('wildstring-theme', 'dark');
      localStorage.setItem('wildstring:track-list-size', 'large');
      localStorage.setItem('wildstring:sidebar', '-podcasts,albums,tracks');
      localStorage.setItem(
        'wildstring:user-preferences:admin:wildstring:sidebar',
        '-books,albums,tracks',
      );
      localStorage.setItem('wildstring:download-bitrate', '192');
    }
  });
  await login(page);
  const name = `prefs-${Date.now()}`;
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { username: name, password: 'personal-test-password', profile: 'user' },
  });
  expect(created.status()).toBe(201);
  const [library] = await (await page.request.get('/api/v1/libraries')).json();
  await grantRole(page.request, 'music/' + library.id, (await created.json()).id, 'manager');
  let settings = await personalSettings(page, 'appearance');
  await expect(settings.getByRole('radio', { name: '深色' })).toBeChecked();
  const sidebar = page.locator('.sidebar-navigation').filter({ visible: true });
  const content = sidebar.getByRole('group', { name: '内容' }).getByRole('button');
  await expect(content).toHaveText(['主页', '音乐', '播客', '书架']);
  expect(
    await page.evaluate(() =>
      Object.keys(localStorage).filter((key) => key.endsWith('wildstring:sidebar')),
    ),
  ).toEqual([]);
  await expect(settings.getByRole('checkbox', { name: '播客', exact: true })).toHaveCount(0);
  await expect(settings.getByRole('combobox', { name: '歌曲列表大小' })).toHaveAttribute(
    'data-value',
    'large',
  );
  await personalCategory(page, 'downloads');
  await expect(page.getByRole('combobox', { name: '默认下载音质', exact: true })).toHaveAttribute(
    'data-value',
    '192',
  );
  await leaveSettings(page);
  await section(page, '管理中心');
  await expect(content).toHaveText(['主页', '音乐', '播客', '书架']);
  await manageTab(page, '节目管理');
  await expect(page.locator('.management .settings-content')).toHaveAccessibleName('媒体库');
  await expect(page.getByRole('tab', { name: '节目管理', selected: true })).toBeVisible();
  await leaveSettings(page);
  await signOut(page);
  await signIn(page, name, 'personal-test-password');
  await section(page, '管理中心');
  await expect(page.locator('.management .settings-content')).toHaveAccessibleName('媒体库');
  await expect(page.getByRole('tab', { name: '概览', selected: true })).toBeVisible();
  await manageTab(page, '任务记录');
  await leaveSettings(page);
  settings = await personalSettings(page, 'appearance');
  await expect(content).toHaveText(['主页', '音乐', '播客', '书架']);
  await expect(settings.getByRole('radio', { name: '跟随系统' })).toBeChecked();
  await expect(settings.getByRole('combobox', { name: '歌曲列表大小' })).toHaveAttribute(
    'data-value',
    'medium',
  );
  await settings.getByRole('radio', { name: '浅色' }).check();
  await personalCategory(page, 'downloads');
  await expect(page.getByRole('combobox', { name: '默认下载音质', exact: true })).toHaveAttribute(
    'data-value',
    '0',
  );
  await chooseOption(page.getByRole('combobox', { name: '默认下载音质', exact: true }), '320');
  await leaveSettings(page);
  await signOut(page);
  await signIn(page, 'admin', 'disposable-browser-test-password');
  await section(page, '管理中心');
  await expect(page.locator('.management .settings-content')).toHaveAccessibleName('媒体库');
  await expect(page.getByRole('tab', { name: '节目管理', selected: true })).toBeVisible();
  await leaveSettings(page);
  settings = await personalSettings(page, 'appearance');
  await expect(content).toHaveText(['主页', '音乐', '播客', '书架']);
  await expect(settings.getByRole('radio', { name: '深色' })).toBeChecked();
  await expect(settings.getByRole('combobox', { name: '歌曲列表大小' })).toHaveAttribute(
    'data-value',
    'large',
  );
  await personalCategory(page, 'downloads');
  await expect(page.getByRole('combobox', { name: '默认下载音质', exact: true })).toHaveAttribute(
    'data-value',
    '192',
  );
});
