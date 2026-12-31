import {
  answerConfirmation,
  chooseOption,
  captureThemes,
  grantRole,
  section,
  podcastCatalog,
  manageTab,
  leaveSettings,
} from './helpers';
import { expect, test, type Page } from '@playwright/test';

test.skip(process.env.WILDSTRING_TEST_LIBRARIES !== '1', 'Run make test-libraries-web.');
const headers = { 'X-Wildstring-Client': 'web' };
type Library = { id: string; name: string; sources: { root: string }[] };

async function owner(page: Page) {
  await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
  await page.goto('/');
  await page.getByLabel('账号', { exact: true }).fill('admin');
  await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
  await page.getByRole('button', { name: '进入曲库' }).click();
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(4);
  return (await (await page.request.get('/api/v1/libraries')).json()) as Library[];
}

async function manage(page: Page) {
  if (await page.getByRole('combobox', { name: '浏览方式', exact: true }).isVisible()) {
    await chooseOption(page.getByRole('combobox', { name: '浏览方式', exact: true }), 'manage');
  } else await page.getByRole('button', { name: '管理中心', exact: true }).click();
  await expect(page.getByRole('heading', { name: '管理中心', exact: true })).toBeVisible();
  await manageTab(page, '存储与曲库');
  return page.getByRole('region', { name: '音乐库配置', exact: true });
}

test('管理中心按媒体记住范围，汇总可浏览，写入须选库', async ({ page }, info) => {
  const music = await owner(page);
  const id = music.find((item) => item.name === '古典测试库')!.id;
  const center = page.locator('.management');
  const selector = (name: string) => center.getByRole('combobox', { name, exact: true });
  const picker = selector('选择音乐库');
  const shelves: string[] = [];
  const display = (displayed: boolean) =>
    page.request.put('/api/v1/sharing/music/' + id + '/display', { headers, data: { displayed } });
  try {
    for (const name of ['散文集', '冬季随笔']) {
      const created = await page.request.post('/api/v1/book-libraries', {
        headers,
        data: { name },
      });
      expect(created.status()).toBe(201);
      const { id: library_id } = await created.json();
      shelves.push(library_id);
      const result = await page.request.post('/api/v1/books', {
        headers,
        multipart: {
          library_id,
          file: {
            name: name + '.txt',
            mimeType: 'text/plain',
            buffer: Buffer.from('第一章\n冬日阳光。'),
          },
        },
      });
      expect(result.ok()).toBeTruthy();
    }
    expect((await display(false)).ok()).toBeTruthy();
    await page.reload();
    await manageTab(page, '概览');
    await expect(picker).toHaveAttribute('data-value', '');
    await expect(picker).toHaveText('全部音乐库');
    await expect(
      center.getByRole('region', { name: '曲库概览' }).locator('strong').first(),
    ).toHaveText('3');
    await expect(center.getByRole('region', { name: '按文件夹批量整理' })).toHaveCount(0);
    await captureThemes(page, picker, info, 'all-music', { viewport: true });
    await manageTab(page, '歌曲信息');
    await expect(center.getByText('跨库测试曲', { exact: true })).toBeVisible();
    await expect(center.getByRole('button', { name: '编辑 跨库测试曲' })).toHaveCount(0);
    await center.getByRole('button', { name: '古典测试库', exact: true }).click();
    await expect(picker).toHaveAttribute('data-value', id);
    await expect(center.getByRole('button', { name: '编辑 跨库测试曲' })).toBeVisible();
    await chooseOption(picker, '');
    await manageTab(page, '导入与整理');
    await expect(center.getByText('请先选择一个音乐库。')).toBeVisible();
    await chooseOption(picker, id);
    await expect(center.getByRole('tab', { name: '导入与整理', exact: true })).toHaveAttribute(
      'aria-selected',
      'true',
    );
    await manageTab(page, '歌曲信息');
    await expect(center.getByRole('button', { name: '编辑 跨库测试曲' })).toBeVisible();
    await expect(center.getByText('晴天测试曲', { exact: true })).toHaveCount(0);
    await manageTab(page, '书目');
    const books = selector('选择书库');
    await expect(books).toHaveAttribute('data-value', '');
    await expect(
      center.locator('.manage-track-list strong').filter({ hasText: '冬季随笔' }),
    ).toBeVisible();
    await captureThemes(page, books, info, 'all-books', { viewport: true });
    await chooseOption(books, shelves[0]);
    await expect(center.locator('.manage-track-list li')).toHaveCount(1);
    await expect(center.locator('.manage-track-list')).toContainText('散文集');
    await manageTab(page, '节目管理');
    await expect(center.getByRole('heading', { name: '节目管理' })).toBeVisible();
    await expect(selector('选择播客库')).toHaveCount(0);
    await manageTab(page, '概览');
    await expect(picker).toHaveAttribute('data-value', id);
    await page.reload();
    await expect(picker).toHaveAttribute('data-value', id);
    await chooseOption(picker, '');
    await manageTab(page, '书目');
    await expect(books).toHaveAttribute('data-value', shelves[0]);
    await leaveSettings(page);
    await expect(page.getByRole('table', { name: '歌曲列表' })).not.toContainText('跨库测试曲');
    await section(page, '书架');
    const filter = page.getByRole('combobox', { name: '筛选书库' });
    await chooseOption(filter, shelves[0]);
    const search = page.getByRole('searchbox', { name: '查找书籍' });
    await search.fill('散文');
    await expect(page.locator('.bookshelf-grid')).toContainText('散文集');
    await section(page, '主页');
    await section(page, '书架');
    await expect(filter).toHaveAttribute('data-value', shelves[0]);
    await expect(search).toHaveValue('散文');
  } finally {
    await display(true);
    for (const shelf of shelves)
      await page.request.delete('/api/v1/book-libraries/' + shelf, { headers });
  }
});

test('切换音乐库保留获授权的播放，跨库歌单统一显示', async ({ page }, info) => {
  const libraries = await owner(page);
  const classical = libraries.find((item) => item.name === '古典测试库')!;
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  const playlist = await (
    await page.request.post('/api/v1/playlists', {
      headers,
      data: { name: `跨库歌单-${info.project.name}` },
    })
  ).json();
  expect(
    (
      await page.request.post(`/api/v1/playlists/${playlist.id}/tracks`, {
        headers,
        data: {
          version: playlist.version,
          track_ids: tracks.map((track: { id: string }) => track.id),
        },
      })
    ).status(),
  ).toBe(200);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect(page.getByRole('region', { name: '音乐播放器', exact: true })).toContainText(
    '晴天测试曲',
  );
  await chooseOption(page.getByRole('combobox', { name: '筛选音乐库' }), classical.id);
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(2);
  await expect(page.getByRole('table', { name: '歌曲列表' })).toContainText('跨库测试曲');
  await expect(page.getByRole('region', { name: '音乐播放器', exact: true })).toContainText(
    '晴天测试曲',
  );
  await section(page, '管理中心');
  await manageTab(page, '概览');
  const range = page.getByRole('combobox', { name: '选择音乐库' });
  await expect(range).toHaveAttribute('data-value', '');
  await chooseOption(range, libraries.find((l) => l.id !== classical.id)!.id);
  await expect(page.getByRole('region', { name: '按文件夹批量整理' })).toBeVisible();
  await leaveSettings(page);
  await expect(page.getByRole('combobox', { name: '筛选音乐库' })).toHaveAttribute(
    'data-value',
    classical.id,
  );
  await expect(page.getByRole('region', { name: '音乐播放器', exact: true })).toContainText(
    '晴天测试曲',
  );
  await podcastCatalog(page);
  await expect(page.getByRole('tab', { name: '我的关注', exact: true })).toHaveAttribute(
    'aria-selected',
    'true',
  );
  await expect(page.getByRole('heading', { level: 1, name: '播客', exact: true })).toBeVisible();
  await expect(page.getByRole('combobox', { name: '选择音乐库', exact: true })).toBeHidden();
  await expect(page.getByRole('search')).toHaveCount(0);
  await expect(page.getByText('YOUR OWN COLLECTION', { exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '通知中心', exact: true })).toBeVisible();
  await expect(page.locator('.podcast-card')).toHaveCount(1);
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({
      animations: 'disabled',
      path: `../../artifacts/catalog-podcasts-${theme}-${info.project.name}.png`,
    });
  }

  await section(page, '歌曲');
  const filter = page.getByRole('combobox', { name: '筛选音乐库' });
  await expect(filter).toHaveAttribute('data-value', classical.id);
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(2);
  await chooseOption(filter, '');
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(4);
  await section(page, '歌单');
  await page
    .getByRole('button', { name: `打开歌单 跨库歌单-${info.project.name}`, exact: true })
    .click();
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(4);
});

test('音乐库编辑者从歌曲菜单编辑资料，不显示管理中心和节点列表', async ({ page }, info) => {
  const libraries = await owner(page);
  const primary = libraries.find((library) => library.name !== '古典测试库')!;
  const username = `editor-actions-${info.project.name}`;
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { username, password: 'editor-actions-password', profile: 'user', library_ids: [] },
  });
  expect(created.status()).toBe(201);
  await grantRole(page.request, 'music/' + primary.id, (await created.json()).id, 'editor');
  await page.request.post('/api/v1/auth/logout', { headers });
  expect(
    (
      await page.request.post('/api/v1/auth/login', {
        headers,
        data: { username, password: 'editor-actions-password' },
      })
    ).status(),
  ).toBe(200);
  await page.reload();
  const track = page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true });
  await expect(track).toBeVisible();
  await expect(page.getByRole('button', { name: '管理中心', exact: true })).toHaveCount(0);
  await track.click();
  await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
  await dialog.getByRole('button', { name: '歌词', exact: true }).click();
  await dialog.getByLabel('歌词内容', { exact: true }).fill('夕阳照进山谷');
  await dialog.getByRole('button', { name: '生成逐字时间' }).click();
  await expect(dialog.getByRole('button', { name: '开始校准', exact: true })).toBeEnabled();
  await expect(dialog.getByRole('combobox', { name: '执行时机' })).toHaveCount(0);
});

test('所有者创建多来源库、分配权限、停用时保留配置', async ({ page }, info) => {
  const libraries = await owner(page);
  const username = `library-ui-${info.project.name}`;
  const user = await (
    await page.request.post('/api/v1/manage/users', {
      headers,
      data: { username, password: 'library-test-password', library_ids: [] },
    })
  ).json();
  const panel = await manage(page);
  const name = `书房音乐-${info.project.name}`;
  await panel.getByRole('button', { name: '新建音乐库', exact: true }).click();
  await panel.getByLabel('库名称', { exact: true }).fill(name);
  // Instance-wide configuration no longer shares a page with current-library controls.
  await expect(
    page.locator('.management').getByRole('combobox', { name: '选择音乐库', exact: true }),
  ).toHaveCount(0);
  await panel
    .getByLabel('源文件夹，每行一个', { exact: true })
    .fill(
      [...new Set(libraries.flatMap((item) => item.sources.map((source) => source.root)))].join(
        '\n',
      ),
    );
  await panel.getByRole('button', { name: '保存音乐库', exact: true }).click();
  await expect(panel.getByRole('status').filter({ hasText: '音乐库已创建。' })).toHaveText(
    '音乐库已创建。',
  );
  const saved = (await (await page.request.get('/api/v1/libraries')).json()).find(
    (item: Library) => item.name === name,
  );
  await manageTab(page, '存储与成员');
  const storage = page.locator('.storage-space').filter({ hasText: name });
  await storage.getByRole('button', { name: '库成员' }).click();
  const row = storage.locator('.sharing-row').filter({ hasText: username });
  await row.getByRole('button', { name: '添加为只读' }).click();
  const select = storage.getByRole('combobox', { name: username + ' 的库角色' });
  await expect(select).toHaveAttribute('data-value', 'viewer');
  await chooseOption(select, 'contributor');
  await expect(select).toHaveAttribute('data-value', 'contributor');
  const members = await (
    await page.request.get('/api/v1/sharing/music/' + saved.id + '/members')
  ).json();
  expect(members.members).toContainEqual(
    expect.objectContaining({ id: user.id, role: 'contributor' }),
  );
  expect(members.members).toContainEqual(
    expect.objectContaining({ username: 'admin', role: 'manager' }),
  );
  await manageTab(page, '存储与曲库');
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await panel.scrollIntoViewIfNeeded();
    await page.screenshot({
      path: `../../artifacts/music-libraries-${theme}-${info.project.name}.png`,
    });
  }
  await panel.getByRole('button', { name: name, exact: true }).click();
  await panel.getByRole('button', { name: '编辑配置', exact: true }).click();
  expect(
    (
      await page.request.put(`/api/v1/libraries/${saved.id}`, {
        headers,
        data: {
          version: saved.version,
          name: `${name}-其他编辑`,
          source_roots: saved.sources.map((source: { root: string }) => source.root),
        },
      })
    ).status(),
  ).toBe(200);
  await panel.getByLabel('库名称', { exact: true }).fill('本地尚未保存的名称');
  await panel.getByRole('button', { name: '保存音乐库', exact: true }).click();
  await expect(panel.getByRole('alert')).toContainText('音乐库配置已变化');
  await expect(panel.getByLabel('库名称', { exact: true })).toHaveValue('本地尚未保存的名称');
  await expect(panel.locator('.edit-recovery')).toContainText(`${name}-其他编辑`);
  await panel.getByRole('button', { name: '放弃草稿，载入最新配置', exact: true }).click();
  await answerConfirmation(page, '确认');
  await expect(panel.getByLabel('库名称', { exact: true })).toHaveValue(`${name}-其他编辑`);
  await panel.getByRole('button', { name: '取消', exact: true }).click();
  await panel.getByRole('button', { name: '停用并保留音乐', exact: true }).click();
  await expect(panel.getByRole('button', { name: '在音乐中打开', exact: true })).toBeDisabled();
  await panel.getByRole('button', { name: '编辑配置', exact: true }).click();
  await panel.getByLabel('库名称', { exact: true }).fill(`${name}-停用后编辑`);
  await panel.getByRole('button', { name: '保存音乐库', exact: true }).click();
  await expect(
    panel.getByRole('heading', { name: `${name}-停用后编辑`, exact: true }),
  ).toBeFocused();
  await expect(panel.getByRole('button', { name: '在音乐中打开', exact: true })).toBeDisabled();
  await panel.getByRole('button', { name: '返回库列表', exact: true }).click();
  await expect(panel.locator('.music-library-list')).toContainText('已停用');
  expect(
    (await (await page.request.get('/api/v1/libraries?include_disabled=true')).json()).find(
      (item: Library) => item.id === saved.id,
    ).sources,
  ).toHaveLength(2);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(
    true,
  );
});

test('没有音乐库授权的听众可以关注节目，取关保留个人进度', async ({ page }, info) => {
  await owner(page);
  const username = `follows-ui-${info.project.name}`;
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { username, password: 'follows-test-password', library_ids: [] },
  });
  expect(created.status()).toBe(201);
  await grantRole(page.request, 'podcast/family', (await created.json()).id, 'viewer');
  await page.request.post('/api/v1/auth/logout', { headers });
  expect(
    (
      await page.request.post('/api/v1/auth/login', {
        headers,
        data: { username, password: 'follows-test-password' },
      })
    ).status(),
  ).toBe(200);
  await page.reload();
  await expect(page.getByText('暂无可播放的音乐，可联系管理员分配访问权限。')).toBeVisible();
  await section(page, '播客');
  await expect(page.getByText('暂无可播放的音乐，可联系管理员分配访问权限。')).toBeHidden();
  await page.getByRole('tab', { name: '我的关注', exact: true }).click();
  await expect(page.getByText('还没有关注的节目', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '浏览播客库', exact: true }).click();
  await page
    .locator('.podcast-card')
    .filter({ hasText: '午后广播测试' })
    .getByRole('button', { name: '关注节目' })
    .click();
  const showActions = page.getByRole('button', { name: '午后广播测试的节目操作', exact: true });
  await showActions.click();
  const unfollow = page.getByRole('menuitem', { name: '取消关注', exact: true });
  await expect(unfollow).toBeVisible();
  await page.keyboard.press('Escape');
  await page.getByRole('tab', { name: '我的关注', exact: true }).click();
  await expect(page.locator('.podcast-card')).toHaveCount(1);
  await expect(page.getByRole('button', { name: '+ 添加节目', exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '下载管理', exact: true })).toHaveCount(0);
  await expect(page.getByRole('tab', { name: '探索播客', exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '导入 OPML' })).toHaveCount(0);
  await page.locator('.podcasts-more-trigger').click();
  await expect(page.getByRole('menuitem', { name: '导出 OPML' })).toBeVisible();
  await page.keyboard.press('Escape');
  await page.getByRole('tab', { name: '我的关注', exact: true }).click();
  const detail = await (await page.request.get('/api/v1/podcasts/radio-test')).json();
  const id = detail.episodes[0].id;
  expect(
    (
      await page.request.put(`/api/v1/podcasts/episodes/${id}/progress`, {
        headers,
        data: {
          position_seconds: 3,
          duration_seconds: 10,
          event: 'pause',
          session_id: 'follows-browser-session',
          device_id: 'browser-test',
          base_version: 0,
          sequence: 1,
        },
      })
    ).status(),
  ).toBe(200);
  await showActions.click();
  await unfollow.click();
  await expect(page.getByText('还没有关注的节目', { exact: true })).toBeVisible();
  const after = await (await page.request.get('/api/v1/podcasts/radio-test')).json();
  expect(after.episodes.find((item: { id: string }) => item.id === id).position_seconds).toBe(3);
});

test('网页配置监听、自定义音乐保存位置并提交迁移', async ({ page }, info) => {
  const libraries = await owner(page);
  const primary = libraries.find((item) => item.name !== '古典测试库')! as Library & {
    managed_root: string;
  };
  const base = primary.managed_root.slice(0, primary.managed_root.lastIndexOf('/'));
  const name = `存储设置-${info.project.name}`;
  const panel = await manage(page);
  await panel.getByRole('button', { name: '新建音乐库', exact: true }).click();
  await panel.getByLabel('库名称', { exact: true }).fill(name);
  await panel.getByLabel('源文件夹，每行一个', { exact: true }).fill(primary.sources[0].root);
  await panel
    .getByLabel('音乐保存位置（可选）', { exact: true })
    .fill(`${base}/custom-${info.project.name}`);
  await panel.getByRole('checkbox', { name: primary.sources[0].root, exact: true }).uncheck();
  await panel.getByRole('button', { name: '保存音乐库', exact: true }).click();
  await expect(panel.getByRole('status').filter({ hasText: '音乐库已创建。' })).toHaveText(
    '音乐库已创建。',
  );
  const storage = panel.getByLabel(`${name}的存储设置`, { exact: true });
  await storage.getByRole('button', { name: '检测副本加速' }).click();
  await expect(
    storage.getByRole('status').filter({ hasText: primary.sources[0].root }),
  ).toContainText('暂时无法判断');
  await expect(storage.getByLabel('检查间隔（秒）', { exact: true })).toBeVisible();
  await storage.getByLabel('定期检查监听文件夹', { exact: true }).check();
  await storage.getByLabel('检查间隔（秒）', { exact: true }).fill('300');
  await storage.getByLabel('文件稳定等待（秒）', { exact: true }).fill('15');
  await storage.getByRole('button', { name: '保存自动导入策略', exact: true }).click();
  await expect(storage.getByRole('status').filter({ hasText: '自动导入设置已保存' })).toBeVisible();
  const saved = (await (await page.request.get('/api/v1/libraries')).json()).find(
    (item: Library) => item.name === name,
  );
  expect(saved.sources[0].watch_enabled).toBe(0);
  const settings = await (
    await page.request.get(`/api/v1/manage/intake/settings?library_id=${saved.id}`)
  ).json();
  expect(settings.enabled).toBe(true);
  expect(settings.interval_seconds).toBe(300);
  await storage
    .getByLabel('新的音乐保存位置', { exact: true })
    .fill(`${base}/migrated-${info.project.name}`);
  await storage.getByRole('button', { name: '复制、校验并迁移', exact: true }).click();
  await expect(storage).toContainText('目录已切换，旧文件已保留', { timeout: 15000 });
  const updated = (await (await page.request.get('/api/v1/libraries')).json()).find(
    (item: Library) => item.name === name,
  );
  expect(updated.id).toBe(saved.id);
  expect(updated.managed_root).toBe(`${base}/migrated-${info.project.name}`);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(
    true,
  );
  await page.screenshot({ path: `../../artifacts/storage-settings-${info.project.name}.png` });
  expect(
    (
      await page.request.put(`/api/v1/libraries/${updated.id}`, {
        headers,
        data: {
          version: updated.version,
          name: updated.name,
          source_roots: updated.sources.map((source: { root: string }) => source.root),
          enabled: false,
        },
      })
    ).status(),
  ).toBe(200);
});

test('个人保存复用共享音频，管理员预览后清理零引用', async ({ page }, info) => {
  await owner(page);
  const cleanupEpisode = info.project.name === 'desktop' ? 1 : 2;
  const resources = await (await page.request.get('/api/v1/podcasts/resources')).json();
  // Keep one candidate; the other disposable fixture files are explicitly pinned here.
  for (const item of resources.items) {
    const protectedAudio = ![`radio-${cleanupEpisode}`, 'radio-6'].includes(item.id);
    if (item.protected !== protectedAudio) {
      const changed = await page.request.put(`/api/v1/podcasts/resources/${item.id}/protection`, {
        headers,
        data: { version: item.version, protected: protectedAudio },
      });
      expect(changed.status()).toBe(200);
    }
  }
  await podcastCatalog(page);
  await page.request.delete('/api/v1/podcasts/episodes/radio-6/download', { headers });
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const row = page
    .locator('.podcast-episode-row')
    .filter({ hasText: '第 6 集：给午后的一封声音来信' });
  await row.getByRole('button', { name: '保存到服务器', exact: true }).click();
  await expect(page.getByRole('status').filter({ hasText: '已复用服务器已有音频' })).toBeVisible();
  await page.getByRole('button', { name: '我的下载', exact: false }).click();
  await expect(page.locator('.podcast-episode-row')).toHaveCount(1);
  await manageTab(page, '共享音频管理');
  const manager = page.getByRole('region', { name: '共享音频管理', exact: true });
  await expect(manager).toContainText('1 份引用');
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    const contrast = await manager.getByRole('spinbutton').evaluate((input) => {
      const style = getComputedStyle(input);
      const brightness = (value: string) => {
        const components = value
          .match(/[\d.]+/g)!
          .slice(0, 3)
          .map(Number)
          .map((n) => n / 255)
          .map((n) => (n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4));
        return components[0] * 0.2126 + components[1] * 0.7152 + components[2] * 0.0722;
      };
      const a = brightness(style.color),
        b = brightness(style.backgroundColor);
      return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    });
    expect(contrast).toBeGreaterThan(4.5);
    await page.screenshot({
      path: `../../artifacts/podcast-resources-${theme}-${info.project.name}.png`,
    });
  }

  await manager.getByRole('button', { name: '预览零引用清理', exact: true }).click();
  await expect(manager).toContainText('当前可清理 1 个文件');
  await manager.getByRole('button', { name: '确认清理零引用文件', exact: true }).click();
  await expect(manager).toContainText('已清理 1 个文件');
  expect(
    (await (await page.request.get('/api/v1/podcasts/episodes/radio-6')).json()).resource_saved,
  ).toBe(true);
  expect(
    (await (await page.request.get(`/api/v1/podcasts/episodes/radio-${cleanupEpisode}`)).json())
      .download_status,
  ).toBe('none');
  await page.screenshot({ path: `../../artifacts/podcast-resources-${info.project.name}.png` });
  await leaveSettings(page);
});

test('选择只读来源，新账号只加入勾选的音乐库，创建后清空授权', async ({ page }, info) => {
  const libraries = await owner(page);
  const panel = await manage(page);
  const primary = libraries.find((library) => library.name !== '古典测试库')!;
  await panel.getByRole('button', { name: '新建音乐库', exact: true }).click();
  await panel.getByRole('button', { name: '浏览添加来源', exact: true }).click();
  const picker = page.getByRole('dialog', { name: '选择音乐来源文件夹', exact: true });
  const defaultSource = picker.getByRole('button', { name: /^默认音乐来源（只读）/ });
  await expect(defaultSource).toBeVisible();
  await defaultSource.click();
  await expect(picker.getByRole('button', { name: '选择此文件夹', exact: true })).toBeEnabled();
  await expect(picker.getByRole('button', { name: '新建文件夹', exact: true })).toBeDisabled();
  await expect(picker).toContainText('导入来源保持只读');
  await expect(picker).not.toHaveCSS('background-color', 'rgba(0, 0, 0, 0)');
  await captureThemes(page, picker, info, 'catalog-folders', { viewport: true });

  await picker.getByRole('button', { name: '选择此文件夹', exact: true }).click();
  await expect(panel.getByLabel('源文件夹，每行一个', { exact: true })).toHaveValue(
    primary.sources[0].root,
  );
  const second = libraries.find((library) => library.name === '古典测试库')!;
  await captureThemes(page, panel.getByLabel('首位库管理员'), info, 'library-create', {
    viewport: true,
  });
  await panel.getByRole('button', { name: '取消', exact: true }).click();
  await panel.getByRole('button', { name: second.name, exact: true }).click();
  const edit = panel.getByRole('button', { name: '编辑配置', exact: true });
  await captureThemes(page, edit, info, 'library-detail', { viewport: true });
  await edit.click();
  const save = panel.getByRole('button', { name: '保存音乐库', exact: true });
  await save.evaluate((node) => node.scrollIntoView({ block: 'center' }));
  await captureThemes(page, save, info, 'library-edit', { viewport: true });
  await save.click();
  await expect(panel.getByRole('status')).toContainText('音乐库已保存');
  await manageTab(page, '用户');
  const newUser = page.getByRole('button', { name: '创建账号', exact: true });
  await newUser.click();
  const form = page.getByRole('dialog', { name: '创建账号' });
  const grant = form.getByRole('checkbox', { name: second.name, exact: true });
  await expect(grant).not.toBeChecked();
  await expect(form.getByRole('checkbox', { name: primary.name, exact: true })).not.toBeChecked();
  const label = grant.locator('..');
  const geometry = await label.evaluate((element) => {
    const checkbox = element.querySelector('input')!.getBoundingClientRect();
    const name = element.querySelector('span')!.getBoundingClientRect();
    return {
      gap: name.left - checkbox.right,
      width: checkbox.width,
      overlap: Math.min(checkbox.bottom, name.bottom) - Math.max(checkbox.top, name.top),
    };
  });
  expect(geometry.width).toBeLessThanOrEqual(20);
  expect(geometry.gap).toBeGreaterThanOrEqual(4);
  expect(geometry.gap).toBeLessThanOrEqual(16);
  expect(geometry.overlap).toBeGreaterThan(0);
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await captureThemes(page, label, info, 'catalog-accounts-' + width, { viewport: true });
  }
  for (const selected of [true, false]) {
    await expect(grant).not.toBeChecked();
    if (selected) await grant.check();
    const username = 'catalog-' + Date.now();
    await form.getByLabel('用户名', { exact: true }).fill(username);
    await form.getByLabel('初始密码', { exact: true }).fill('disposable-catalog-password');
    await form.getByLabel('确认初始密码', { exact: true }).fill('disposable-catalog-password');
    const created = page.waitForResponse(
      (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/manage/users'),
    );
    await form.getByRole('button', { name: '创建账号' }).click();
    const response = await created;
    expect(response.status()).toBe(201);
    expect(response.request().postDataJSON().library_ids).toEqual(selected ? [second.id] : []);
    await expect(form).toHaveCount(0);
    if (selected) {
      await newUser.click();
      await expect(form.getByLabel('用户名', { exact: true })).toHaveValue('');
    }
  }
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(
    true,
  );
});

test('目录选择器新建文件夹、拒绝重名并直接选用新目录', async ({ page }, info) => {
  const libraries = await owner(page);
  const primary = libraries.find((library) => library.name !== '古典测试库')! as Library & {
    managed_root: string;
  };
  const parent = primary.managed_root.slice(0, primary.managed_root.lastIndexOf('/'));
  const panel = await manage(page);
  await panel.getByRole('button', { name: '新建音乐库', exact: true }).click();
  await panel.getByRole('button', { name: '浏览保存位置', exact: true }).click();
  const picker = page.getByRole('dialog', { name: '选择音乐保存位置', exact: true });
  await expect(picker.getByRole('button', { name: /^服务器根目录/ })).toBeVisible();
  await expect(picker.getByRole('button', { name: /^默认音乐来源（只读）/ })).toHaveCount(0);
  await expect(picker.getByRole('button', { name: '新建文件夹', exact: true })).toBeDisabled();
  await picker.getByLabel('服务器目录路径', { exact: true }).fill(parent);
  await picker.getByRole('button', { name: '打开路径', exact: true }).click();
  await picker.getByRole('button', { name: '新建文件夹', exact: true }).click();
  const create = picker.getByRole('form', { name: '新建文件夹', exact: true });
  await page.screenshot({ path: `../../artifacts/folder-create-form-${info.project.name}.png` });
  await create
    .getByLabel('文件夹名称', { exact: true })
    .fill(primary.managed_root.slice(parent.length + 1));
  await create.getByRole('button', { name: '创建文件夹', exact: true }).click();
  await expect(create.getByRole('alert')).toContainText('已有同名文件或文件夹');
  const name = `网页新建-${info.project.name}`;
  await create.getByLabel('文件夹名称', { exact: true }).fill(name);
  await create.getByRole('button', { name: '创建文件夹', exact: true }).click();
  await expect(create).not.toBeVisible();
  await expect(picker.getByLabel('服务器目录路径', { exact: true })).toHaveValue(
    `${parent}/${name}`,
  );
  await expect(picker.getByRole('status')).toContainText('文件夹已创建');
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({
      path: `../../artifacts/folder-create-${theme}-${info.project.name}.png`,
    });
  }
  await picker.getByRole('button', { name: '选择此文件夹', exact: true }).click();
  await expect(panel.getByLabel('音乐保存位置（可选）', { exact: true })).toHaveValue(
    `${parent}/${name}`,
  );
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('播客库贡献者可以添加 RSS，不能维护节目或清理缓存', async ({ page }, info) => {
  await owner(page);
  const detail = await (await page.request.get('/api/v1/podcasts/radio-test')).json();
  const username = `rss-ui-${info.project.name}`;
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { username, password: 'rss-ui-test-password', library_ids: [] },
  });
  expect(created.status()).toBe(201);
  await grantRole(page.request, 'podcast/family', (await created.json()).id, 'contributor');
  await page.request.post('/api/v1/auth/logout', { headers });
  await page.request.post('/api/v1/auth/login', {
    headers,
    data: { username, password: 'rss-ui-test-password' },
  });
  await page.reload();
  await section(page, '播客');
  await page.getByRole('button', { name: '+ 添加节目', exact: true }).click();
  const search = page.getByRole('region', { name: '搜索或添加节目', exact: true });
  await search.getByLabel('节目名称或 RSS 地址', { exact: true }).fill(detail.podcast.feed_url);
  await search.getByRole('button', { name: /关注并打开|添加并关注/ }).click();
  await expect(page.getByRole('button', { name: /^已关注/ })).toBeVisible();
  await page
    .getByRole('button', { name: `${detail.podcast.title}的更多操作`, exact: true })
    .click();
  await expect(page.getByRole('menuitem', { name: '取消关注', exact: true })).toBeVisible();
  await expect(page.getByRole('menuitem', { name: '存储与下载设置…' })).toHaveCount(0);
  await page.keyboard.press('Escape');
  await expect(page.getByRole('button', { name: '自动下载设置', exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '共享音频管理', exact: true })).toHaveCount(0);
  await expect(page.getByRole('search')).toHaveCount(0);
  await page.screenshot({ path: `../../artifacts/catalog-podcast-${info.project.name}.png` });
});
