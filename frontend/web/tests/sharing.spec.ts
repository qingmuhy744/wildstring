import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { expect, type Page } from '@playwright/test';
import {
  answerConfirmation,
  inspectOptions,
  chooseOption,
  captureThemes,
  openBookLibrary,
  newTestShelf,
  login,
  manageTab,
  personalSettings,
  section,
  test,
} from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };

async function captureWindows(page: Page, info: Parameters<typeof captureThemes>[2], name: string) {
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    const target = page.locator('dialog:modal,.settings-content:visible').last();
    await captureThemes(page, target, info, name + '-' + width, { viewport: true });
  }
  await page.setViewportSize({ width: 1360, height: 900 });
}

test('按库展示存储限制，创建播客库时默认收起成员，删除只从更多菜单发起', async ({ page }, info) => {
  await login(page);
  const route = '**/api/v1/sharing/storage';
  await page.route(route, async (r) => {
    const response = await r.fetch();
    const storage = await response.json();
    for (const [id, name, storage_mode, storage_backend] of [
      ['local-link', '档案馆', 'hardlink', 'local'],
      ['remote-storage', '远端书库', 'copy', 'gdrive'],
    ]) {
      storage.spaces.push({
        id,
        name,
        kind: 'book',
        storage_mode,
        storage_backend,
        member_count: 1,
        size_bytes: 0,
        role: 'manager',
        require_confirmation: false,
      });
    }
    await r.fulfill({ response, json: storage });
  });
  await manageTab(page, '存储与成员');
  for (const [name, mode] of [
    ['档案馆', '硬链接'],
    ['远端书库', 'Google Drive'],
  ]) {
    const row = page.getByRole('region', { name, exact: true });
    await expect(row.getByRole('checkbox')).toBeDisabled();
    await expect(row).toContainText(mode);
    await expect(row).toContainText('不支持暂存');
  }
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: 900 });
    await captureThemes(
      page,
      page.getByRole('region', { name: '远端书库', exact: true }),
      info,
      'storage-' + width,
      { viewport: true },
    );
  }
  await page.unroute(route);
  const name = '临时播客库 ' + Date.now();
  await page.getByRole('button', { name: '新建播客库' }).click();
  await page.getByLabel('播客库名称').fill(name);
  await page.locator('form').getByRole('button', { name: '新建播客库' }).click();
  const row = page.getByRole('region', { name, exact: true });
  await expect(row.getByRole('button', { name: '库成员' })).toHaveAttribute(
    'aria-expanded',
    'false',
  );
  await expect(row.getByRole('checkbox')).toBeEnabled();
  await expect(page.getByText('删除播客库', { exact: true })).not.toBeVisible();
  await row.getByRole('button', { name: name + '的更多操作' }).click();
  await page.getByRole('menuitem', { name: '删除播客库' }).click();
  await answerConfirmation(page, '确认');
  await expect(row).not.toBeVisible();
});

test('跨账号投稿明确上传目标，退回、修订及确认入库后可以移入回收站和恢复', async ({
  page,
  browser,
}, info) => {
  test.setTimeout(60_000);
  await login(page);
  const stamp = Date.now();
  const credentials = { username: 'books-' + stamp, password: 'disposable-sharing-test' };
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...credentials, library_ids: [] },
  });
  expect(created.status()).toBe(201);
  const name = '冬日读书会 ' + stamp;
  const library = await page.request.post('/api/v1/book-libraries', { headers, data: { name } });
  expect(library.status()).toBe(201);
  const { id } = await library.json();
  const reader = await browser.newPage({ baseURL: new URL(page.url()).origin, locale: 'zh-CN' });
  const title = '海边的来信 ' + stamp;
  try {
    await manageTab(page, '存储与成员');
    const storage = page.getByRole('region', { name, exact: true });
    await storage.getByRole('button', { name: '库成员' }).click();
    const role = storage.getByRole('combobox', { name: credentials.username + ' 的库角色' });
    await storage
      .locator('.sharing-row')
      .filter({ hasText: credentials.username })
      .getByRole('button', { name: '添加为只读' })
      .click();
    await expect(role).toHaveAttribute('data-value', 'viewer');
    await chooseOption(role, 'contributor');
    await expect(role).toHaveAttribute('data-value', 'contributor');
    const confirmation = storage.getByLabel('他人新增内容需管理员确认');
    await confirmation.click();
    await expect(confirmation).toBeChecked();
    await captureWindows(page, info, 'grants');
    expect(
      (await reader.request.post('/api/v1/auth/login', { headers, data: credentials })).ok(),
    ).toBeTruthy();
    await reader.goto('/');
    await section(reader, '书架');
    await expect(reader.getByRole('combobox', { name: '上传目标' })).toHaveAttribute(
      'data-value',
      '',
    );
    await expect(reader.getByRole('button', { name: '上传电子书', exact: true })).toBeDisabled();
    await chooseOption(reader.getByRole('combobox', { name: '上传目标' }), id);
    const chooser = reader.waitForEvent('filechooser');
    await reader.getByRole('button', { name: '上传电子书', exact: true }).click();
    const uploadMessage = await answerConfirmation(reader, '确认');
    expect(uploadMessage).toContain(name);
    expect(uploadMessage).toContain('确认');
    const upload = reader.waitForResponse(
      (response) =>
        response.request().method() === 'POST' && response.url().endsWith('/api/v1/books'),
    );
    await (
      await chooser
    ).setFiles({
      name: title + '.txt',
      mimeType: 'text/plain',
      buffer: Buffer.from('第一章\n海岸线上的白色灯塔。'),
    });
    const submitted = await upload;
    expect(submitted.status()).toBe(202);
    const { submission_id } = await submitted.json();
    const visibleToOwner = async () =>
      (await (await page.request.get('/api/v1/books?library_id=' + id)).json()).items;
    await personalSettings(reader, 'display');
    await expect(reader.getByRole('switch', { name, exact: true }).locator('..')).toHaveText(name);
    const open = reader.getByRole('button', { name: '查看投稿' });
    await open.click();
    const own = reader.getByRole('dialog', { name: '查看投稿' });
    await expect(own.getByRole('button', { name: '撤回投稿' })).toBeVisible();
    await expect(own.getByRole('button', { name: '确认入库' })).toHaveCount(0);
    await reader.keyboard.press('Escape');
    await expect(open).toBeFocused();
    expect(await visibleToOwner()).toHaveLength(0);

    await section(page, '通知中心');
    await page
      .locator('#notification-popover')
      .getByRole('button', { name: '刷新', exact: true })
      .click();
    await page
      .locator('#notification-popover')
      .getByRole('button', { name: '查看投稿' })
      .first()
      .click();
    const review = page.getByRole('dialog', { name: '查看投稿' });
    await expect(review).toContainText('海岸线上的白色灯塔');
    await expect(review.getByRole('button', { name: '退回', exact: true })).toBeDisabled();
    const approve = review.getByRole('button', { name: '确认入库' });
    await expect(approve).toBeEnabled();
    await captureWindows(page, info, 'review');
    await review.getByLabel('退回原因').fill('请补充卷号');
    await expect(approve).toBeDisabled();
    await review.getByRole('button', { name: '退回', exact: true }).click();
    await expect(review).toHaveCount(0);
    await reader.getByRole('button', { name: '刷新', exact: true }).click();
    await expect(reader.getByText('请补充卷号')).toBeVisible();
    await open.click();
    await own.getByLabel('标题', { exact: true }).fill(title + ' 上卷');
    await own.getByRole('button', { name: '重新提交' }).click();
    await expect(own).toHaveCount(0);
    await page.getByRole('button', { name: '刷新', exact: true }).click();
    const reopen = page
      .locator('.sharing-row')
      .filter({ hasText: name })
      .getByRole('button', { name: '查看投稿' });
    await reopen.click();
    await expect(review).toContainText(title + ' 上卷');
    await review.getByLabel('标题', { exact: true }).fill(title + ' 第一卷');
    await expect(approve).toBeDisabled();
    await review.getByRole('button', { name: '保存修改' }).click();
    await expect(review).toHaveCount(0);
    await page.route('**/sharing/submissions/' + submission_id + '/preview', (route) =>
      route.fulfill({ status: 503 }),
    );
    await reopen.click();
    await expect(review.getByRole('alert')).toContainText('原件加载失败');
    const decision = page.waitForRequest((request) =>
      request.url().endsWith('/' + submission_id + '/approve'),
    );
    await approve.click();
    expect((await decision).postDataJSON()).toEqual({ version: expect.any(Number) });
    await expect(review).toHaveCount(0);
    expect(await visibleToOwner()).toMatchObject([{ title: title + ' 第一卷' }]);
    await openBookLibrary(page, id);
    await page.locator('.bookshelf-grid').getByRole('button', { name: '书目操作' }).click();
    await page.getByRole('button', { name: '移入回收站' }).click();
    await answerConfirmation(page, '确认');
    await expect(page.getByText(title + ' 第一卷')).toHaveCount(0);
    await manageTab(page, '书库回收站');
    await page.getByRole('button', { name: '恢复', exact: true }).click();
    await expect(page.getByRole('button', { name: '恢复', exact: true })).toHaveCount(0);
    expect(await visibleToOwner()).toHaveLength(1);
  } finally {
    await reader.close();
    await page.request.delete('/api/v1/book-libraries/' + id, { headers });
  }
});

const missingTrack = {
  id: 'unavailable',
  title: '海面下的钟声',
  artists: ['高原'],
  album: '晨雾',
  duration_ms: 208000,
  play_count: 8,
  listened_ms: 923000,
};

test('按失效歌名自动搜索一次，手动换词后确认替换所有引用', async ({ page }, info) => {
  await login(page);
  const [target] = (await (await page.request.get('/api/v1/tracks')).json()).items;
  let replaced = false;
  await page.route('**/api/v1/missing-tracks?*', (route) => {
    expect(new URL(route.request().url()).searchParams.get('playlist_id')).toMatch(/^favorites-/);
    return route.fulfill({
      json: { items: replaced ? [] : [missingTrack], total: replaced ? 0 : 1 },
    });
  });
  await page.route('**/api/v1/missing-tracks/unavailable', (route) => {
    expect(route.request().method()).toBe('PUT');
    expect(route.request().postDataJSON()).toEqual({ track_id: target.id });
    replaced = true;
    return route.fulfill({ status: 204 });
  });
  const searches: string[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.pathname === '/api/v1/tracks' && url.searchParams.has('q'))
      searches.push(url.searchParams.get('q')!);
  });
  await section(page, '我喜欢');
  const trigger = page.getByRole('button', { name: '选择替代歌曲' });
  await trigger.click();
  const dialog = page.getByRole('dialog', { name: '选择替代歌曲' });
  const query = dialog.getByRole('searchbox');
  await expect(query).toHaveValue(missingTrack.title);
  await expect(query).toBeFocused();
  await expect(dialog.getByText(/未找到可播放的歌曲/)).toBeVisible();
  expect(searches).toEqual([missingTrack.title]);
  await query.fill(target.title);
  await expect(dialog.getByText(/未找到可播放的歌曲/)).toHaveCount(0);
  await query.press('Enter');
  const confirm = dialog.getByRole('button', { name: '使用这首' }).first();
  await expect(confirm).toBeVisible();
  expect(searches).toEqual([missingTrack.title, target.title]);
  await captureWindows(page, info, 'replace');
  await confirm.click();
  await answerConfirmation(page, '取消');
  expect(replaced).toBeFalsy();
  await confirm.click();
  await answerConfirmation(page, '确认');
  await expect(page.getByRole('region', { name: '失效歌曲' })).toHaveCount(0);
  expect(replaced).toBeTruthy();
});

test('编辑搜索词取消未完成的查询，失效项已被移除时重新读取列表', async ({ page }, info) => {
  await login(page);
  await page.setViewportSize({ width: 900, height: 720 });
  const entry = {
    ...missingTrack,
    id: '8426175',
    title: '海面下的钟声（音乐会现场录音）'.repeat(4),
  };
  await page.route(
    '**/api/v1/missing-tracks?*',
    (route) => route.fulfill({ json: { items: [entry], total: 1 } }),
    { times: 1 },
  );
  await section(page, '我喜欢');
  const list = page.getByRole('region', { name: '失效歌曲' });
  await captureThemes(page, list, info, 'missing-long', { viewport: true });
  const canceled = page.waitForEvent(
    'requestfailed',
    (r) => new URL(r.url()).searchParams.get('q') === entry.title,
  );
  await page.route(
    '**/api/v1/tracks?*',
    async () => {
      await canceled;
    },
    { times: 1 },
  );
  const open = list.getByRole('button', { name: '选择替代歌曲' });
  const initial = page.waitForRequest(
    (r) => new URL(r.url()).searchParams.get('q') === entry.title,
  );
  await open.click();
  await initial;
  const dialog = page.getByRole('dialog', { name: '选择替代歌曲' });
  const query = dialog.getByRole('searchbox');
  await expect(dialog.getByRole('status')).toBeVisible();
  await expect(dialog.getByRole('button', { name: '搜索' })).toBeDisabled();
  await captureThemes(page, dialog, info, 'search-pending');
  await query.fill('晴天测试曲');
  await page.route('**/api/v1/tracks?*', (route) => route.fulfill({ status: 403 }), { times: 1 });
  await query.press('Enter');
  await expect(dialog.getByRole('alert')).toContainText('没有操作权限');
  await captureThemes(page, dialog, info, 'search-denied');
  await query.press('Enter');
  await expect(dialog.getByRole('button', { name: '使用这首' })).toBeVisible();
  await canceled;
  await expect(dialog.getByText('晴天测试曲', { exact: true })).toBeVisible();
  await query.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(open).toBeFocused();
  await list.getByRole('button', { name: '移除' }).click();
  await answerConfirmation(page, '确认');
  await expect(page.getByText(/这条失效记录已不可用/)).toBeVisible();
  await expect(list).toHaveCount(0);
});

test('移除只影响当前歌单或我喜欢，最后一处移除后清理失效记录', async ({ page }, info) => {
  await login(page);
  const name = '海边散步 ' + Date.now();
  const library = await page.request.post('/api/v1/libraries', {
    headers,
    data: { name, source_roots: [] },
  });
  expect(library.status()).toBe(201);
  const { id } = await library.json();
  const playlist = await (
    await page.request.post('/api/v1/playlists', { headers, data: { name } })
  ).json();
  const path = '/api/v1/playlists/' + playlist.id;
  try {
    const uploaded = await page.request.post('/api/v1/manage/library/upload?library_id=' + id, {
      headers: { ...headers, 'X-Wildstring-Library': id },
      multipart: {
        file: {
          name: '海边散步.mp3',
          mimeType: 'audio/mpeg',
          buffer: await readFile(
            new URL('../../../tests/fixtures/audio/silence.mp3', import.meta.url),
          ),
        },
      },
    });
    await expect(uploaded).toBeOK();
    const track = await uploaded.json();
    await expect(
      page.request.post(path + '/tracks', {
        headers,
        data: { version: playlist.version, track_ids: [track.id] },
      }),
    ).resolves.toBeOK();
    await expect(
      page.request.put('/api/v1/tracks/' + track.id + '/favorite', {
        headers,
        data: { loved: true },
      }),
    ).resolves.toBeOK();
    await expect(page.request.delete('/api/v1/libraries/' + id, { headers })).resolves.toBeOK();
    const [entry] = (
      await (await page.request.get('/api/v1/missing-tracks?playlist_id=' + playlist.id)).json()
    ).items;
    expect(entry).toMatchObject({ loved: true });
    await section(page, '歌单');
    await page.getByRole('button', { name: '打开歌单 ' + name }).click();
    const missing = page.getByRole('region', { name: '失效歌曲' });
    const remove = missing.getByRole('button', { name: '移除', exact: true });
    await expect(missing).toContainText(entry.title);
    await captureThemes(page, missing, info, 'missing-playlist', { viewport: true });
    await remove.click();
    await answerConfirmation(page, '取消');
    await expect(remove).toBeEnabled();
    for (const scope of [playlist.id, 'favorites-admin']) {
      if (scope !== playlist.id) {
        await section(page, '我喜欢');
        await expect(missing).toContainText(entry.title);
      }
      const response = page.waitForResponse(
        (r) => r.request().method() === 'DELETE' && r.url().includes('/missing-tracks/'),
      );
      await remove.click();
      {
        const message = await answerConfirmation(page, '确认');

        expect(message).toContain(scope === playlist.id ? '当前歌单' : '「我喜欢」');
        expect(message).toContain(entry.title);
      }
      const deleted = await response;
      expect(deleted.status()).toBe(204);
      const url = new URL(deleted.url());
      expect(url.pathname).toBe('/api/v1/missing-tracks/' + entry.id);
      expect(url.searchParams.get('playlist_id')).toBe(scope);
      await expect(missing).toHaveCount(0);
    }
    const all = await (await page.request.get('/api/v1/missing-tracks')).json();
    expect(all.items).not.toContainEqual(expect.objectContaining({ id: entry.id }));
  } finally {
    const { version } = await (await page.request.get(path)).json();
    await page.request.delete(path + '?version=' + version, { headers });
    await page.request.delete('/api/v1/libraries/' + id, { headers });
  }
});

test('添加音乐递归配对同目录歌词封面，取消和失败重试不重发成功曲目', async ({ page }, info) => {
  await login(page);
  const folder = info.outputPath('精选');
  for (const dir of ['A', 'B']) {
    await mkdir(folder + '/' + dir, { recursive: true });
    await writeFile(folder + '/' + dir + (dir === 'A' ? '/海边.mp3' : '/海边.MP3'), dir);
  }
  await writeFile(folder + '/A/海边.LRC', '潮水');
  await writeFile(folder + '/A/FOLDER.PNG', '浪花');
  await writeFile(folder + '/B/无关.txt', 'private');
  const calls: string[] = [];
  let unblock!: () => void;
  const waiting = new Promise<void>((resolve) => {
    unblock = resolve;
  });
  await page.route('**/api/v1/manage/library/upload?*', async (route) => {
    const r = route.request();
    expect(new URL(r.url()).searchParams.get('library_id')).toBe('main');
    expect(r.headers()['x-wildstring-library']).toBe('main');
    const body = r.postDataBuffer()!.toString();
    expect(body).not.toMatch(/无关|relative_path|精选/);
    expect(body).toMatch(/name="intent"\r\n\r\nadd/);
    const which = body.includes('filename="海边.mp3"') ? 'A' : 'B';
    expect(body.includes('filename="海边.LRC"')).toBe(which === 'A');
    expect(body.includes('filename="FOLDER.PNG"')).toBe(which === 'A');
    calls.push(which);
    if (calls.length === 2) {
      await waiting;
      return route.abort();
    }
    if (calls.length === 3)
      return route.fulfill({ status: 503, json: { detail: 'upload_failed' } });
    return route.fulfill({ json: { status: calls.length === 1 ? 'imported' : 'duplicate' } });
  });
  await section(page, '歌曲');
  await page.getByRole('button', { name: '添加音乐', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '添加音乐' });
  await chooseOption(dialog.getByRole('combobox', { name: '上传目标' }), 'main');
  const chooser = page.waitForEvent('filechooser');
  await dialog.getByRole('button', { name: '选择文件夹' }).click();
  await (await chooser).setFiles(folder);
  await expect(dialog.getByText(/2 首 ·/)).toBeVisible();
  await expect(dialog.getByText(/歌词 · 封面/)).toHaveCount(1);
  await captureWindows(page, info, 'upload-ready');
  const start = dialog.getByRole('button', { name: '开始上传' });
  await start.click();
  await expect.poll(() => calls.length).toBe(2);
  await dialog.getByRole('button', { name: '取消上传' }).click();
  await expect(dialog.getByText(/已停止上传/)).toBeVisible();
  unblock();
  await start.click();
  const retry = dialog.getByRole('button', { name: /重试失败项/ });
  await expect(retry).toBeEnabled();
  await captureThemes(page, dialog, info, 'upload-retry');
  await retry.click();
  await expect(dialog.getByText('重复跳过', { exact: true })).toBeVisible();
  expect(calls).toEqual([calls[0], calls[1], calls[1], calls[1]]);
  expect(new Set(calls).size).toBe(2);
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
});

test('书架可以从空库清除筛选，浏览器返回后恢复合并范围', async ({ page }, info) => {
  await login(page);
  const bookLibrary = await newTestShelf(page);
  const empty = await newTestShelf(page);
  const title = '湖边散步';
  const upload = await page.request.post('/api/v1/books', {
    headers,
    multipart: {
      library_id: bookLibrary,
      file: { name: title + '.txt', mimeType: 'text/plain', buffer: Buffer.from('第一章\n湖岸。') },
    },
  });
  expect(upload.status()).toBe(201);
  await openBookLibrary(page, bookLibrary);
  const filter = page.getByRole('combobox', { name: '筛选书库' });
  const card = page.locator('.bookshelf-card-body').getByText(title, { exact: true });
  await expect(card).toBeVisible();
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await captureThemes(page, filter, info, 'book-filter-' + width, { viewport: true });
  }
  await chooseOption(filter, empty);
  await expect(card).toHaveCount(0);
  await chooseOption(filter, '');
  await expect(card).toBeVisible();
  await chooseOption(filter, empty);
  await expect(card).toHaveCount(0);
  await page.goBack();
  await expect(filter).toHaveAttribute('data-value', '');
  await expect(card).toBeVisible();
  await page.request.delete('/api/v1/book-libraries/' + empty, { headers });
  await page.request.delete('/api/v1/book-libraries/' + bookLibrary, { headers });
});

test('全部歌曲临时筛选音乐库，浏览器返回后恢复合并；内容显示按账号保存', async ({ page }, info) => {
  await login(page);
  const [primary] = await (await page.request.get('/api/v1/libraries')).json();
  const name = '仅临时浏览的音乐库 ' + Date.now();
  const created = await page.request.post('/api/v1/libraries', {
    headers,
    data: { name, source_roots: [] },
  });
  expect(created.status(), await created.text()).toBe(201);
  const { id } = await created.json();
  try {
    await page.reload();
    await section(page, '歌曲');
    const filter = page.getByRole('combobox', { name: '筛选音乐库' });
    await expect(filter).toHaveAttribute('data-value', '');
    for (const width of [1360, 900]) {
      await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
      await captureThemes(page, filter, info, 'music-filter-' + width, { viewport: true });
    }
    const scoped = page.waitForRequest(
      (r) =>
        new URL(r.url()).pathname === '/api/v1/tracks' &&
        r.headers()['x-wildstring-library'] === id,
    );
    await chooseOption(filter, id);
    await scoped;
    await expect(filter).toHaveAttribute('data-value', id);
    const merged = page.waitForRequest(
      (r) => new URL(r.url()).pathname === '/api/v1/tracks' && !r.headers()['x-wildstring-library'],
    );
    await page.goBack();
    await merged;
    await expect(filter).toHaveAttribute('data-value', '');
    await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(3);
    await personalSettings(page, 'display');
    const toggle = page.getByRole('switch', { name });
    await toggle.click();
    await expect(toggle).not.toBeChecked();
    await expect(toggle.locator('..')).toHaveText(name);
    await captureWindows(page, info, 'display');
    await page.reload();
    await section(page, '歌曲');
    await expect(filter).toHaveCount(0);
    await personalSettings(page, 'display');
    await expect(toggle).not.toBeChecked();
    await expect(page.getByRole('switch', { name: primary.name })).toBeChecked();
  } finally {
    await page.request.delete('/api/v1/libraries/' + id, { headers });
  }
});

test('指定首位库管理员不授予所有者内容权限，管理员只能切换已有成员的只读和可添加角色', async ({
  page,
  browser,
}, info) => {
  await login(page);
  const stamp = Date.now();
  const manager = { username: 'manager-' + stamp, password: 'temporary-manager-password' };
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...manager, library_ids: [] },
  });
  expect(created.status()).toBe(201);
  const user = await created.json();
  const name = '河畔唱片室 ' + stamp;
  await manageTab(page, '存储与曲库');
  const form = page.getByRole('region', { name: '音乐库配置' });
  await form.getByRole('button', { name: '新建音乐库', exact: true }).click();
  await form.getByLabel('库名称', { exact: true }).fill(name);
  await chooseOption(form.getByRole('combobox', { name: '首位库管理员' }), user.id);
  const [primary] = await (await page.request.get('/api/v1/libraries')).json();
  await form.getByLabel('源文件夹，每行一个').fill(primary.sources[0].root);
  const create = page.waitForResponse(
    (r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/libraries'),
  );
  await form.getByRole('button', { name: '保存音乐库', exact: true }).click();
  const saved = await create;
  expect(saved.status()).toBe(201);
  const { id } = await saved.json();
  const other = await browser.newPage({ baseURL: new URL(page.url()).origin, locale: 'zh-CN' });
  try {
    const spaces = await (await page.request.get('/api/v1/sharing')).json();
    expect(spaces.spaces).not.toContainEqual(expect.objectContaining({ kind: 'music', id }));
    await manageTab(page, '存储与成员');
    const row = page.getByRole('region', { name, exact: true });
    await expect(row).not.toContainText(manager.username);
    await expect(row).toContainText('本地独立副本');
    await expect(row.getByRole('button', { name: '删除音乐库' })).toHaveCount(0);
    await row.getByRole('button', { name: '库成员' }).click();
    await expect(
      row.getByRole('combobox', { name: manager.username + ' 的库角色' }),
    ).toHaveAttribute('data-value', 'manager');
    await row
      .locator('.sharing-row')
      .filter({ hasText: 'admin' })
      .getByRole('button', { name: '添加为只读' })
      .click();
    await expect(row.getByRole('combobox', { name: 'admin 的库角色' })).toHaveAttribute(
      'data-value',
      'viewer',
    );
    const loginResponse = await other.request.post('/api/v1/auth/login', {
      headers,
      data: manager,
    });
    expect(loginResponse.ok()).toBeTruthy();
    await other.goto('/?manage=1');
    await expect(other.getByRole('heading', { name: '管理中心', exact: true })).toBeVisible();
    await manageTab(other, '库成员');
    const center = other.locator('.management');
    await expect(center.getByRole('button', { name: /^(AI 与数据源|服务器)$/ })).toHaveCount(0);
    await expect(center.getByRole('tablist', { name: '管理分类' }).getByRole('tab')).toHaveText([
      '库成员',
      '入库审核',
    ]);
    await expect(center.getByRole('tab', { name: '入库审核' })).toBeVisible();
    await expect(center.locator('.storage-space')).toHaveCount(1);
    const panel = other.getByRole('region', { name, exact: true });
    await panel.getByRole('button', { name: '库成员' }).click();
    const role = panel.getByRole('combobox', { name: 'admin 的库角色' });
    await inspectOptions(role, async (options) => {
      await expect(options).toHaveText(['只读', '可添加']);
    });
    await chooseOption(role, 'contributor');
    await expect(role).toHaveAttribute('data-value', 'contributor');
    await expect(panel.getByRole('button', { name: '移除' })).toHaveCount(0);
    await expect(panel.getByLabel('他人新增内容需管理员确认')).toHaveCount(0);
    await captureWindows(other, info, 'manager');
    await section(other, '歌曲');
    const add = other.getByRole('button', { name: '添加音乐', exact: true });
    await add.click();
    const dialog = other.getByRole('dialog', { name: '添加音乐' });
    await expect(dialog.getByRole('combobox', { name: '上传目标' })).toHaveAttribute(
      'data-value',
      '',
    );
    const pick = dialog.getByRole('button', { name: '选择音频文件' });
    await expect(pick).toBeDisabled();
    await chooseOption(dialog.getByRole('combobox', { name: '上传目标' }), id);
    await expect(dialog.getByText(/直接加入/)).toContainText(name);
    await captureWindows(other, info, 'add');
    await other.keyboard.press('Escape');
    await expect(add).toBeFocused();
    await personalSettings(other, 'display');
    const toggle = other.getByRole('switch', { name });
    await toggle.click();
    await expect(toggle).not.toBeChecked();
    await section(other, '主页');
    await expect(other.getByRole('button', { name: '播放推荐' })).toHaveCount(0);
    const empty = other.getByRole('region', { name: '主页' }).getByText(/可在「内容显示」中选择/);
    await expect(empty).toBeVisible();
    await captureThemes(other, empty, info, 'nothing-displayed', { viewport: true });
    await other.getByRole('button', { name: '内容显示', exact: true }).click();
    await toggle.click();
    await expect(toggle).toBeChecked();
  } finally {
    await other.close();
    await page.request.delete('/api/v1/libraries/' + id, { headers });
  }
});

test('隐藏音乐库保留正在播放的曲目，撤销成员资格后重新检查并清空失权队列', async ({
  page,
  browser,
}) => {
  await login(page);
  const [library] = await (await page.request.get('/api/v1/libraries')).json();
  const account = { username: 'viewer-' + Date.now(), password: 'disposable-playback-password' };
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...account, library_ids: [library.id] },
  });
  expect(created.status()).toBe(201);
  const { id } = await created.json();
  const listener = await browser.newPage({ baseURL: new URL(page.url()).origin, locale: 'zh-CN' });
  try {
    expect(
      (await listener.request.post('/api/v1/auth/login', { headers, data: account })).ok(),
    ).toBe(true);
    await listener.goto('/');
    await listener.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    const player = listener.getByRole('region', { name: '音乐播放器', exact: true });
    await expect(player).toContainText('晴天测试曲');
    await personalSettings(listener, 'display');
    const display = listener.getByRole('switch', { name: library.name });
    await display.click();
    await expect(display).not.toBeChecked();
    await expect(player).toContainText('晴天测试曲');
    const removed = await page.request.delete(
      '/api/v1/sharing/music/' + library.id + '/members/' + id,
      { headers },
    );
    expect(removed.ok()).toBe(true);
    await listener.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(display).toHaveCount(0);
    await expect(player).toContainText('未播放');
  } finally {
    await listener.close();
  }
});

test('管理工作台上传切离页面不中断，侧栏显示迷你进度并可点回', async ({ page }, info) => {
  const folder = info.outputPath('persistent-upload');
  await mkdir(folder, { recursive: true });
  const firstFile = folder + '/第一首.mp3';
  const secondFile = folder + '/第二首.mp3';
  await writeFile(firstFile, Buffer.alloc(64 * 1024, 1));
  await writeFile(secondFile, Buffer.alloc(64 * 1024, 2));
  await login(page);
  let release!: () => void;
  const hold = new Promise<void>((resolve) => {
    release = resolve;
  });
  const started: string[] = [];
  await page.route('**/api/v1/manage/library/upload?*', async (route) => {
    started.push(route.request().url());
    await hold;
    return route.fulfill({ json: { status: 'imported', id: 't-' + started.length } });
  });
  await manageTab(page, '导入与整理');
  const uploader = page.getByRole('region', { name: '上传音乐工作台' });
  const chooser = page.waitForEvent('filechooser');
  await uploader.getByRole('button', { name: '选择音频文件' }).click();
  await (await chooser).setFiles([firstFile, secondFile]);
  await uploader.getByRole('button', { name: '开始上传' }).click();
  await expect(uploader.locator('.upload-item-row .status-tag.uploading')).toHaveCount(2);
  await expect(uploader.getByText('上传中 0 / 2')).toBeVisible();
  const progress = uploader.getByRole('progressbar', { name: '音乐上传进度' });
  await expect(progress).toHaveAttribute('aria-valuemax', '100');
  await expect(progress).toHaveAttribute('aria-valuenow', /^\d+$/);
  await expect(progress).toHaveCSS('height', '4px');
  await expect(uploader.getByText(/可切换站内其他页面继续上传/)).toBeVisible();
  await expect.poll(() => started.length).toBeGreaterThanOrEqual(1);

  await page.getByRole('button', { name: '音乐', exact: true }).click();
  const pill = page.locator('.sidebar-upload-pill:visible');
  await expect(pill).toBeVisible();
  await expect(pill).toContainText(/上传 \d+\/2/);
  await pill.click();
  await expect(uploader).toBeVisible();
  await expect(uploader.getByRole('button', { name: '取消上传' })).toBeVisible();

  release();
  await expect(uploader.getByText(/已导入 2/)).toBeVisible();
  await expect(progress).toHaveCount(0);
  await expect(pill).toHaveCount(0);
});

test('管理工作台上传前预检零字节跳过已导入文件', async ({ page }, info) => {
  await login(page);
  const libName = '预检去重-' + Date.now();
  const created = await page.request.post('/api/v1/libraries', {
    headers,
    data: { name: libName, source_roots: [] },
  });
  expect(created.status()).toBe(201);
  const { id } = await created.json();
  const sampleAudio = await readFile(
    new URL('../../../tests/fixtures/audio/silence.mp3', import.meta.url),
  );
  const folder = info.outputPath('preflight-dedup');
  await mkdir(folder, { recursive: true });
  const existingPath = folder + '/已存在.mp3';
  const freshPath = folder + '/新歌曲.mp3';
  await writeFile(existingPath, sampleAudio);
  const renamedPath = folder + '/改名.mp3';
  await writeFile(renamedPath, sampleAudio);
  await writeFile(
    freshPath,
    await readFile(new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url)),
  );
  try {
    const seeded = await page.request.post('/api/v1/manage/library/upload?library_id=' + id, {
      headers: { ...headers, 'X-Wildstring-Library': id },
      multipart: {
        file: {
          name: '已存在.mp3',
          mimeType: 'audio/mpeg',
          buffer: sampleAudio,
        },
        relative_path: '已存在.mp3',
      },
    });
    await expect(seeded).toBeOK();
    expect((await seeded.json()).status).toBe('imported');
    await expect(
      await page.request.put(`/api/v1/sharing/music/${id}/display`, {
        headers,
        data: { displayed: false },
      }),
    ).toBeOK();

    const checkResponses: string[][] = [];
    const uploadedNames: string[] = [];
    await page.route('**/api/v1/manage/library/upload/check?*', async (route) => {
      const response = await route.fetch();
      const json = await response.json();
      checkResponses.push(json.existing);
      await route.fulfill({ response, json });
    });
    await page.route('**/api/v1/manage/library/upload?*', async (route) => {
      const body = route.request().postDataBuffer()?.toString('utf8') ?? '';
      if (body.includes('已存在.mp3')) uploadedNames.push('已存在.mp3');
      if (body.includes('改名.mp3')) uploadedNames.push('改名.mp3');
      if (body.includes('新歌曲.mp3')) uploadedNames.push('新歌曲.mp3');
      await route.continue();
    });

    await page.reload();
    await manageTab(page, '导入与整理');
    await chooseOption(page.getByRole('combobox', { name: '选择音乐库' }), id);
    const uploader = page.getByRole('region', { name: '上传音乐工作台' });
    await expect(uploader).toBeVisible();
    const chooser = page.waitForEvent('filechooser');
    await uploader.getByRole('button', { name: '选择音频文件' }).click();
    await (await chooser).setFiles([existingPath, renamedPath, freshPath]);
    await uploader.getByRole('button', { name: '开始上传' }).click();

    await expect(uploader.locator('.upload-item-row', { hasText: '已存在.mp3' })).toContainText(
      '重复跳过',
    );
    await expect(uploader.locator('.upload-item-row', { hasText: '新歌曲.mp3' })).toContainText(
      '已导入',
    );
    expect(checkResponses).toEqual([['已存在.mp3']]);
    await expect(uploader.locator('.upload-item-row', { hasText: '改名.mp3' })).toContainText(
      '重复跳过',
    );
    expect(uploadedNames.sort()).toEqual(['改名.mp3', '新歌曲.mp3']);
    const organize = uploader.getByRole('button', { name: '为这 1 首补全资料与封面' });
    await organize.click();
    await expect(uploader.getByText(/这座音乐库已隐藏/)).toBeVisible();
    const scope = page.getByRole('combobox', { name: '选择音乐库' });
    await chooseOption(scope, 'main');
    await expect(uploader).toBeVisible();
    await expect(organize).toHaveCount(0);
    await chooseOption(scope, id);
    await expect(uploader).toBeVisible();
    await expect(uploader.getByText('新歌曲.mp3')).toHaveCount(0);
    await expect(organize).toHaveCount(0);
  } finally {
    await page.request.delete('/api/v1/libraries/' + id, { headers });
  }
});

test('管理工作台上传只为新入库的歌曲补全资料和扫描歌词，清空后不会带入旧曲目', async ({
  page,
}, info) => {
  await login(page);
  await manageTab(page, '导入与整理');
  const uploader = page.getByRole('region', { name: '上传音乐工作台' });
  const metadata = uploader.getByRole('button', { name: '为这 2 首补全资料与封面' });
  const lyrics = uploader.getByRole('button', { name: '为这 2 首扫描歌词' });
  const files = ['first.mp3', 'second.mp3', 'same.mp3', 'duplicate.mp3', 'failed.mp3', 'old.lrc'];
  await page.route('**/api/v1/manage/library/upload/check?*', (route) =>
    route.fulfill({ json: { existing: [] } }),
  );
  await page.route('**/api/v1/manage/library/upload?*', (route) => {
    const form = route.request().postDataBuffer()!.toString();
    if (form.includes('failed.mp3'))
      return route.fulfill({ status: 503, json: { detail: 'upload_failed' } });
    if (form.includes('duplicate.mp3'))
      return route.fulfill({ json: { status: 'duplicate', id: 'existing' } });
    const id = form.includes('old.lrc') ? 'old' : form.includes('second.mp3') ? 'b' : 'a';
    return route.fulfill({ json: { status: 'imported', id } });
  });
  async function upload(names: string[]) {
    await uploader
      .locator('input[accept]')
      .setInputFiles(
        names.map((name) => ({ name, mimeType: 'audio/mpeg', buffer: Buffer.from(name) })),
      );
    await uploader.getByRole('button', { name: '开始上传' }).click();
  }
  await upload(files);
  await expect(metadata).toBeVisible();
  await expect(lyrics).toBeVisible();
  await page.setViewportSize({ width: 900, height: 720 });
  await captureThemes(page, uploader, info, 'organize-uploaded-tracks');

  const refresh = '**/api/v1/manage/providers/refresh';
  const scans = '**/api/v1/manage/lyric-scans';
  await page.route(refresh, (route) =>
    route.fulfill({ status: 409, json: { detail: 'providers_disabled' } }),
  );
  await metadata.click();
  await expect(uploader.getByText('请先在管理设置中启用联网资料。')).toBeVisible();
  await page.route(scans, (route) =>
    route.fulfill({ status: 409, json: { detail: 'source_plugins_disabled' } }),
  );
  await lyrics.click();
  await expect(uploader.getByText('请先导入并启用提供歌词的数据源插件。')).toBeVisible();

  let ready = false;
  await page.route(refresh, (route) => route.fulfill({ json: { batch_id: 'upload-batch' } }));
  await page.route(refresh + '/upload-batch', (route) =>
    route.fulfill({ json: { running: ready ? 0 : 1, queued: 0, completed: ready ? 1 : 0 } }),
  );
  await page.route('**/api/v1/agent/metadata-review?*', (route) => {
    const items = ready
      ? [
          {
            id: 'a',
            title: '新入库歌曲',
            artists: ['测试艺人'],
            album: '测试专辑',
            library_id: 'main',
            current: {},
            original: {},
            overrides: {},
            suggestions: [
              {
                id: 'new',
                provider: 'fixture',
                match: {},
                fields: { genres: ['Rock'] },
                field_keys: { genres: '["Rock"]' },
                fill_fields: ['genres'],
              },
            ],
          },
        ]
      : [];
    return route.fulfill({
      json: {
        batch_id: 'upload-batch',
        provider_names: {},
        items,
        total: items.length,
        offset: 0,
        limit: 100,
      },
    });
  });
  const post = page.waitForRequest(refresh);
  const review = page.waitForRequest('**/api/v1/agent/metadata-review?*');
  await metadata.click();
  const submitted = await post;
  expect(submitted.headers()['x-wildstring-library']).toBe('main');
  expect(submitted.postDataJSON()).toEqual({
    scope: 'tracks',
    track_ids: expect.arrayContaining(['a', 'b']),
  });
  expect(submitted.postDataJSON().track_ids).toHaveLength(2);
  expect(new URL((await review).url()).searchParams.get('batch_id')).toBe('upload-batch');
  const dialog = page.getByRole('dialog', { name: '批量核对资料' });
  await expect(dialog.getByText('等待 0 首 · 查询中 1 首')).toBeVisible();
  ready = true;
  await expect(dialog.getByRole('heading', { name: '新入库歌曲' })).toBeVisible();
  await dialog.getByRole('button', { name: '关闭批量核对' }).click();
  await expect(dialog).toHaveCount(0);
  await expect(metadata).toBeFocused();

  await page.route(scans, (route) => route.fulfill({ json: { id: 'upload-scan' } }));
  await page.route(scans + '/upload-scan?*', (route) =>
    route.fulfill({
      json: {
        id: 'upload-scan',
        status: 'running',
        total: 2,
        counts: { queued: 2 },
        cooldowns: [],
        options: { scope: 'tracks', interval_seconds: 10 },
        items: ['a', 'b'].map((id) => ({
          id,
          track_id: id,
          title: '扫描曲目 ' + id,
          status: 'queued',
          lyric_lock: { locked: false },
        })),
      },
    }),
  );
  const scan = page.waitForRequest(scans);
  await lyrics.click();
  const started = await scan;
  expect(started.headers()['x-wildstring-library']).toBe('main');
  expect(started.postDataJSON()).toEqual(submitted.postDataJSON());
  const task = page.getByRole('dialog', { name: '歌词补全与洗版' });
  await expect(task.getByText('扫描曲目 a', { exact: true })).toBeVisible();
  await expect(task.getByRole('button', { name: '检查扫描范围' })).toHaveCount(0);
  await page.keyboard.press('Escape');
  await expect(task).toHaveCount(0);
  await expect(lyrics).toBeFocused();
  await uploader.getByRole('button', { name: '清空列表' }).click();
  await upload(['duplicate.mp3']);
  await expect(uploader.getByText('重复跳过 1')).toBeVisible();
  await expect(uploader.getByRole('button', { name: /补全资料与封面|扫描歌词/ })).toHaveCount(0);
});

test('管理工作台上传在退出或收到 401 后清空，原页重登不再显示旧批次', async ({ page }) => {
  await login(page);
  await page.route('**/api/v1/manage/library/upload?*', (route) =>
    route.fulfill({ json: { status: 'imported', id: 'private' } }),
  );
  await page.route('**/api/v1/manage/lyric-scans', (route) =>
    route.fulfill({ status: 401, json: { detail: 'authentication_required' } }),
  );
  const uploader = page.getByRole('region', { name: '上传音乐工作台' });
  const scan = uploader.getByRole('button', { name: '为这 1 首扫描歌词' });
  await manageTab(page, '导入与整理');
  for (const action of ['logout', '401']) {
    await uploader.locator('input[accept]').setInputFiles({
      name: 'private.mp3',
      mimeType: 'audio/mpeg',
      buffer: Buffer.from('fixture'),
    });
    await uploader.getByRole('button', { name: '开始上传' }).click();
    await expect(scan).toBeVisible();
    if (action === '401') await scan.click();
    else await page.getByRole('button', { name: '退出登录' }).filter({ visible: true }).click();

    // No page navigation. Reloading would clear the in-memory uploader on its own.
    await page.getByLabel('账号', { exact: true }).fill('admin');
    await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
    await page.getByRole('button', { name: '进入曲库' }).click();
    await manageTab(page, '导入与整理');
    await expect(uploader).toBeVisible();
    await expect(uploader.getByText('private.mp3')).toHaveCount(0);
    await expect(scan).toHaveCount(0);
  }
});

test('管理工作台单文件无进度断流自动超时跳过且不阻塞后续队列', async ({ page }, info) => {
  const folder = info.outputPath('stall-watchdog');
  await mkdir(folder, { recursive: true });
  const files = ['卡住.mp3', '第二首.mp3', '第三首.mp3'].map((name) => folder + '/' + name);
  for (let i = 0; i < files.length; i += 1) {
    await writeFile(files[i], Buffer.alloc(32 * 1024, i + 1));
  }
  await login(page);
  await manageTab(page, '导入与整理');
  await page.route('**/api/v1/manage/library/upload/check?*', async (route) => {
    await route.fulfill({ json: { existing: [] } });
  });
  let firstAttempts = 0;
  let releaseStuck!: () => void;
  const stuck = new Promise<void>((resolve) => {
    releaseStuck = resolve;
  });
  await page.route('**/api/v1/manage/library/upload?*', async (route) => {
    const body = route.request().postDataBuffer()?.toString('utf8') ?? '';
    if (body.includes('卡住.mp3')) {
      firstAttempts += 1;
      if (firstAttempts === 1) {
        await stuck;
        await route.abort().catch(() => {});
        return;
      }
      await route.fulfill({ json: { status: 'imported', id: 'stuck-fixed' } });
      return;
    }
    await route.fulfill({
      json: { status: 'imported', id: body.includes('第二首.mp3') ? 'ok-2' : 'ok-3' },
    });
  });

  await page.clock.install();
  try {
    const uploader = page.getByRole('region', { name: '上传音乐工作台' });
    const chooser = page.waitForEvent('filechooser');
    await uploader.getByRole('button', { name: '选择音频文件' }).click();
    await (await chooser).setFiles(files);
    await uploader.getByRole('button', { name: '开始上传' }).click();

    await expect(uploader.locator('.upload-item-row', { hasText: '第二首.mp3' })).toContainText(
      '已导入',
    );
    await expect(uploader.locator('.upload-item-row', { hasText: '第三首.mp3' })).toContainText(
      '已导入',
    );
    await page.clock.fastForward(46_000);

    await expect(uploader.locator('.upload-item-row', { hasText: '卡住.mp3' })).toContainText(
      '上传连接长时间无进度，已自动跳过，可稍后重试',
    );
    const retry = uploader.getByRole('button', { name: '重试失败项（1）' });
    await expect(retry).toBeVisible();
    await retry.click();
    await expect(uploader.getByText(/已导入 3/)).toBeVisible();
  } finally {
    releaseStuck();
  }
});
