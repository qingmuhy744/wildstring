import { grantRole, login, manageTab, test } from './helpers';
import { expect, type Locator, type Page, type TestInfo } from '@playwright/test';
import { copyFile, mkdir, writeFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';

const headers = { 'X-Wildstring-Client': 'web' };
// The next suite uses the default library. Clean up the temporary music libraries by ID.
const createdMusicLibraries: string[] = [];
test.afterEach(async ({ page }) => {
  for (const id of createdMusicLibraries.splice(0)) {
    await expect
      .poll(async () =>
        (await page.request.delete(`/api/v1/libraries/${id}`, { headers })).status(),
      )
      .toBe(204);
  }
});

const bookList = '**/api/v1/book-libraries*';
const musicList = '**/api/v1/libraries?include_disabled=true';
const folders = /\/api\/v1\/libraries\/folders(?:\?|$)/;
const selectedMusic = (page: Page) =>
  page.evaluate(() => new URL(location.href).searchParams.get('space'));

async function capture(page: Page, info: TestInfo, state: string, anchor: Locator) {
  if (process.env.WILDSTRING_LIFECYCLE_EVIDENCE !== '1') return;
  await anchor.evaluate((element) =>
    element.scrollIntoView({ block: 'start', behavior: 'instant' }),
  );
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(
      page.viewportSize()!.width,
    );
    await page.screenshot({
      path: info.outputPath(`${state}-${theme}.png`),
      animations: 'disabled',
      scale: 'css',
    });
  }
}

async function checkStorageLayout(panel: Locator, target: Locator) {
  const exportButton = panel.getByRole('button', { name: '导出便携元数据' });
  const probe = panel.getByRole('button', { name: '检测副本加速' });
  const browse = panel.getByRole('button', { name: '浏览迁移目标目录' });
  for (const [left, right] of [
    [exportButton, probe],
    [target, browse],
  ]) {
    const a = (await left.boundingBox())!;
    const b = (await right.boundingBox())!;
    expect(Math.abs(a.y + a.height / 2 - b.y - b.height / 2)).toBeLessThan(1);
    expect(b.x).toBeGreaterThan(a.x + a.width);
  }
}

async function captureCardHover(page: Page, info: TestInfo, state: string, card: Locator) {
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await card.hover();
    await expect(card).toHaveCSS('background-color', 'rgba(0, 0, 0, 0)');
    const colors = await card.evaluate((button) => {
      const parent = getComputedStyle(button.parentElement!);
      return {
        background: parent.backgroundColor,
        surface: parent.getPropertyValue('--surface-subtle'),
      };
    });
    // Color tokens are declared in hex, while computed backgrounds are rgb.
    const channels = colors.surface
      .trim()
      .slice(1)
      .match(/.{2}/g)!
      .map((part) => parseInt(part, 16));
    expect(colors.background).toBe(`rgb(${channels.join(', ')})`);
    if (process.env.WILDSTRING_LIFECYCLE_EVIDENCE === '1') {
      await page.screenshot({ path: info.outputPath(`${state}-${theme}.png`), scale: 'css' });
    }
  }
}

async function roots(page: Page, info: TestInfo, prefix: string) {
  const libraries = await (await page.request.get('/api/v1/libraries')).json();
  const primary =
    libraries.find((item: { name: string }) => item.name === '默认音乐库') ?? libraries[0];
  const root = dirname(primary.managed_root);
  const source = join(root, `${prefix}-${info.project.name}-${'long-source-'.repeat(8)}`);
  await mkdir(source);
  return { source, root, primary };
}

test('书库从空列表进入创建、详情和编辑，失败可重读并保留目标库', async ({
  page,
  isMobile,
}, info) => {
  test.setTimeout(60_000);
  if (isMobile) await page.setViewportSize({ width: 390, height: 900 });
  await login(page);
  const { source, primary } = await roots(page, info, 'book-lifecycle');
  const name = `北岸档案 ${info.project.name} ${'LongBookshelfName'.repeat(4)}`;
  await page.route(bookList, (route) => route.fulfill({ json: { items: [] } }), { times: 1 });
  await manageTab(page, '书库与存储');
  const panel = page.getByRole('region', { name: '书库与存储配置' });
  const create = panel.getByRole('button', { name: '新建书库', exact: true });
  const back = panel.getByRole('button', { name: '返回库列表', exact: true });
  const edit = panel.getByRole('button', { name: '编辑配置', exact: true });
  const cancel = panel.getByRole('button', { name: '取消', exact: true });
  const draft = panel.getByRole('textbox', { name: '名称', exact: true });
  await expect(panel.getByText('暂无书库。')).toBeVisible();
  await expect(draft).toHaveCount(0);
  await capture(page, info, 'books-empty', panel);

  await create.click();
  await draft.fill('取消后舍弃的草稿');
  await cancel.click();
  await create.click();
  await expect(draft).toHaveValue('');
  await draft.fill(name);
  let releaseFolders!: () => void;
  const pendingFolders = new Promise<void>((resolve) => (releaseFolders = resolve));
  await page.route(
    folders,
    async (route) => {
      await pendingFolders;
      await route.continue();
    },
    { times: 1 },
  );
  const sourcePicker = page.getByRole('dialog', { name: '选择书库来源文件夹', exact: true });
  try {
    await panel.getByRole('button', { name: '浏览添加来源', exact: true }).click();
    await expect(sourcePicker.getByRole('status')).toHaveText('正在读取目录…');
    await capture(page, info, 'books-picker-loading', sourcePicker);
  } finally {
    releaseFolders();
  }
  await expect(sourcePicker.getByRole('button', { name: /^服务器根目录/ })).toBeVisible();
  await expect(sourcePicker.getByRole('button', { name: /^默认音乐来源（只读）/ })).toHaveCount(0);
  await capture(page, info, 'books-picker-source', sourcePicker);
  await sourcePicker.getByRole('button', { name: '取消', exact: true }).click();

  await panel.getByRole('button', { name: '浏览保存位置', exact: true }).click();
  const managedPicker = page.getByRole('dialog', { name: '选择书库托管目录', exact: true });
  await expect(managedPicker.getByRole('button', { name: /^服务器根目录/ })).toBeVisible();
  await expect(managedPicker.getByRole('button', { name: /^默认音乐来源（只读）/ })).toHaveCount(0);
  await capture(page, info, 'books-picker-managed', managedPicker);
  await managedPicker.getByRole('button', { name: '取消', exact: true }).click();

  await panel.getByLabel('扫描来源，每行一个').fill(source);
  await panel.getByRole('checkbox', { name: source, exact: true }).uncheck();
  await capture(page, info, 'books-create', panel);
  await capture(page, info, 'books-create-storage', panel.getByLabel('存储模式', { exact: true }));

  const savedResponse = page.waitForResponse(
    (response) =>
      response.url().endsWith('/book-libraries') && response.request().method() === 'POST',
  );
  await page.route(bookList, async (route) => {
    if (route.request().method() === 'GET') {
      await route.abort('failed');
      await page.unroute(bookList);
    } else {
      await route.continue();
    }
  });
  await panel.getByRole('button', { name: '新建书库', exact: true }).click();
  const saved = await (await savedResponse).json();
  const title = panel.getByRole('heading', { name, exact: true });
  await expect(title).toBeFocused();
  await expect(panel.getByRole('status').filter({ hasText: '书库已创建。' })).toHaveText(
    '书库已创建。',
  );
  const reread = panel.getByRole('button', { name: '重新读取配置' });
  await expect(reread).toBeVisible();
  await expect(panel.getByRole('alert')).toHaveText(/网络连接失败/);
  await expect(draft).toHaveCount(0);
  await capture(page, info, 'books-read-error', panel);
  const reloaded = page.waitForResponse(
    (response) => response.url().endsWith('/book-libraries?include_disabled=true') && response.ok(),
  );
  await reread.click();
  await reloaded;
  await expect(reread).toHaveCount(0);
  await expect(title).toBeVisible();
  expect(
    (await (await page.request.get(`/api/v1/book-libraries/${saved.id}/scans`)).json()).items,
  ).toEqual([]);
  await capture(page, info, 'books-detail', panel);

  const migrate = panel.getByLabel('新托管目录');
  await expect(migrate).toHaveValue('');
  if (!isMobile) await checkStorageLayout(panel, migrate);
  await capture(page, info, 'book-storage', panel.getByRole('button', { name: '导出便携元数据' }));
  await panel.getByRole('button', { name: '浏览迁移目标目录', exact: true }).click();
  const picker = page.getByRole('dialog', { name: '选择迁移目标目录' });
  await expect(picker.getByLabel('服务器目录路径')).toHaveValue(dirname(saved.managed_root));
  await expect(picker.getByRole('button', { name: '选择此文件夹' })).toBeEnabled();
  await capture(page, info, 'books-picker-parent', picker);
  await picker.getByRole('button', { name: '常用位置' }).click();
  await expect(picker.getByRole('button', { name: /^书库托管目录/ })).toBeVisible();
  await capture(page, info, 'books-picker-migrate', picker);
  await picker.getByRole('button', { name: '取消', exact: true }).click();
  await expect(migrate).toHaveValue('');

  await edit.click();
  await expect(draft).toHaveValue(name);
  await capture(page, info, 'books-edit', panel);
  await draft.fill('未保存的书库名称');
  await page.route(
    `**/api/v1/book-libraries/${saved.id}`,
    (route) => route.fulfill({ status: 409, json: { detail: 'library_version_conflict' } }),
    { times: 1 },
  );
  await panel.getByRole('button', { name: '保存书库', exact: true }).click();
  const saveError = panel.getByRole('alert');
  await expect(saveError).toHaveText(/书库配置已变化/);
  await expect(saveError).toBeInViewport();
  await capture(page, info, 'books-edit-error', saveError);
  await expect(draft).toHaveValue('未保存的书库名称');
  await cancel.click();
  await expect(title).toBeFocused();
  await expect(panel.getByRole('alert')).toHaveCount(0);

  const siblingName = `候鸟书库 ${info.project.name}`;
  const siblingResponse = await page.request.post('/api/v1/book-libraries', {
    headers,
    data: { name: siblingName },
  });
  expect(siblingResponse.status()).toBe(201);
  const sibling = await siblingResponse.json();
  const member = {
    username: `shelf-librarian-${info.project.name}`,
    password: 'disposable-library-lifecycle-password',
  };
  const memberResponse = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...member, profile: 'user', library_ids: [primary.id] },
  });
  expect(memberResponse.status()).toBe(201);
  const memberId = (await memberResponse.json()).id;
  await page.reload();
  // Reload restores this tab. Wait for its lazy module instead of toggling management again.
  await expect(panel).toBeVisible();
  const card = panel.getByRole('button', { name, exact: true });
  const trigger = panel.getByRole('button', { name: `${name}的更多操作`, exact: true });
  await expect(card).toBeVisible();
  await expect(title).toHaveCount(0);
  await expect(draft).toHaveCount(0);
  await capture(page, info, 'books-list', panel);
  await trigger.click();
  const menu = page.getByRole('menu', { name: `${name}的操作` });
  await expect(menu.getByRole('menuitem', { name: '管理详情' })).toBeFocused();
  await page.keyboard.press('ArrowDown');
  await expect(menu.getByRole('menuitem', { name: '在书架中打开' })).toBeFocused();
  await capture(page, info, 'books-menu', panel);
  await page.keyboard.press('Escape');
  await expect(menu).toHaveCount(0);
  await expect(trigger).toBeFocused();
  if (!isMobile) {
    await card.click({ button: 'right' });
    await expect(menu.getByRole('menuitem', { name: '立即扫描' })).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(card).toBeFocused();
  }
  await card.press('Enter');
  await expect(title).toBeFocused();
  await grantRole(page.request, 'book/' + saved.id, memberId, 'manager');
  await migrate.fill('/temporary-book-migration-draft');
  await panel.getByRole('button', { name: '立即扫描', exact: true }).click();
  await expect(panel.getByText(/^扫描完成 ·/)).toBeVisible();
  await back.click();

  const second = panel.getByRole('button', { name: siblingName, exact: true });
  await second.click();
  await expect(panel.getByRole('heading', { name: siblingName, exact: true })).toBeFocused();
  await expect(panel.getByText(/^扫描完成 ·/)).toHaveCount(0);
  await expect(migrate).toHaveValue('');
  await expect(panel.getByRole('button', { name: '立即扫描', exact: true })).toHaveCount(0);
  await panel.getByRole('button', { name: '在书架中打开', exact: true }).click();
  await expect(page.locator('.space-back')).toContainText(sibling.name);
  await expect(page.getByText('没有匹配的书籍')).toBeVisible();

  const granted = await page.request.get(`/api/v1/sharing/book/${saved.id}/members`);
  expect((await granted.json()).members).toContainEqual(
    expect.objectContaining({ id: memberId, role: 'manager' }),
  );
  await page.request.post('/api/v1/auth/logout', { headers });
  const signedIn = await page.request.post('/api/v1/auth/login', { headers, data: member });
  expect(signedIn.status()).toBe(200);
  await page.reload();
  await manageTab(page, '书库与存储');
  await expect(second).toHaveCount(0);
  await expect(create).toHaveCount(0);
  await card.click();
  await expect(panel.getByRole('button', { name: '立即扫描', exact: true })).toBeEnabled();
  await expect(edit).toHaveCount(0);
  await expect(migrate).toHaveCount(0);
  await expect(panel.getByText(source, { exact: true })).toHaveCount(0);
  await capture(page, info, 'books-librarian', panel);
  await page.route(bookList, (route) => route.fulfill({ json: { items: [] } }));
  await page.reload();
  await expect(panel.getByText('当前账号没有可访问的书库，请联系所有者授权。')).toBeVisible();
  await capture(page, info, 'books-no-access', panel);
  await page.unroute(bookList);
});

test('音乐库详情保持合并浏览，目录只在初始 404 回退，显式跳转选中目标库', async ({
  page,
  isMobile,
}, info) => {
  test.setTimeout(60_000);
  if (isMobile) await page.setViewportSize({ width: 390, height: 900 });
  await login(page);
  const { source, root, primary } = await roots(page, info, 'music-lifecycle');
  const name = `远山唱片 ${info.project.name} ${'LongMusicLibraryName'.repeat(3)}`;
  const missing = join(root, 'path-that-does-not-exist', 'another-missing-folder');
  const managed = join(root, `collection-${info.project.name}-${'long-destination-'.repeat(7)}`);
  let releaseList!: () => void;
  const pending = new Promise<void>((resolve) => (releaseList = resolve));
  await page.route(
    musicList,
    async (route) => {
      await pending;
      await route.fulfill({ json: [] });
    },
    { times: 1 },
  );
  await manageTab(page, '存储与曲库');
  const panel = page.getByRole('region', { name: '音乐库配置' });
  const create = panel.getByRole('button', { name: '新建音乐库', exact: true });
  try {
    await expect(panel.getByText('正在读取库列表…')).toBeVisible();
    await capture(page, info, 'music-loading', panel);
  } finally {
    releaseList();
  }
  await expect(panel.getByText('暂无音乐库。')).toBeVisible();
  await capture(page, info, 'music-empty', panel);
  const scope = await selectedMusic(page);

  await create.click();
  await panel.getByLabel('库名称', { exact: true }).fill(name);
  const sources = panel.getByLabel('源文件夹，每行一个');
  const sourceDraft = `${primary.sources[0].root}\n\n  ${source}  \n`;
  await sources.fill(sourceDraft);
  await panel.getByRole('checkbox', { name: source, exact: true }).uncheck();
  const browse = panel.getByRole('button', { name: '浏览添加来源' });
  await browse.click();
  const picker = page.getByRole('dialog', { name: '选择音乐来源文件夹' });
  const pickerPath = picker.getByLabel('服务器目录路径');
  const select = picker.getByRole('button', { name: '选择此文件夹' });
  await expect(pickerPath).toHaveValue(source);
  await expect(select).toBeEnabled();
  await capture(page, info, 'music-picker-existing', picker);
  await select.click();
  await expect(sources).toHaveValue(sourceDraft);
  await expect(panel.getByRole('checkbox', { name: source, exact: true })).not.toBeChecked();

  const extraSource = join(root, `extra-music-source-${info.project.name}`);
  await mkdir(extraSource);
  await browse.click();
  await pickerPath.fill(extraSource);
  await pickerPath.press('Enter');
  await expect(picker.getByText(extraSource, { exact: true })).toBeVisible();
  await select.click();
  await expect(sources).toHaveValue(sourceDraft + extraSource);
  await expect(panel.getByRole('checkbox', { name: source, exact: true })).not.toBeChecked();

  const storage = panel.getByLabel('音乐保存位置（可选）');
  const browseManaged = panel.getByRole('button', { name: '浏览保存位置' });
  const managedPicker = page.getByRole('dialog', { name: '选择音乐保存位置' });
  const managedPath = managedPicker.getByLabel('服务器目录路径');
  const cancelPicker = managedPicker.getByRole('button', { name: '取消', exact: true });
  await storage.fill(`  ${missing}  `);
  const requests: string[] = [];
  const observe = (request: { url: () => string }) => {
    if (folders.test(request.url()))
      requests.push(new URL(request.url()).searchParams.get('path') ?? '');
  };
  page.on('request', observe);
  await browseManaged.click();
  await expect(managedPicker.getByRole('status')).toHaveText('未找到原路径，已打开上级目录。');
  await expect(managedPath).toHaveValue(root);
  expect(requests).toEqual([missing, dirname(missing), root]);
  await capture(page, info, 'music-picker-fallback', managedPicker);
  await managedPath.fill(missing);
  await managedPath.press('Enter');
  await expect(managedPicker.getByRole('alert')).toHaveText(/目录不存在/);
  expect(requests).toEqual([missing, dirname(missing), root, missing]);
  await cancelPicker.click();
  await expect(storage).toHaveValue(`  ${missing}  `);

  const invalid = `${root}/../missing`;
  await storage.fill(invalid);
  await browseManaged.click();
  await expect(managedPicker.getByRole('alert')).toHaveText(/有效的服务器绝对目录/);
  expect(requests.at(-1)).toBe(invalid);
  expect(requests).toHaveLength(5);
  await cancelPicker.click();

  await storage.fill(source);
  await page.route(
    folders,
    (route) => route.fulfill({ status: 403, json: { detail: 'folder_not_readable' } }),
    { times: 1 },
  );
  await browseManaged.click();
  await expect(managedPicker.getByRole('alert')).toHaveText(/没有读取这个目录的权限/);
  await expect(managedPicker.getByRole('button', { name: '常用位置' })).toBeVisible();
  expect(requests).toHaveLength(6);
  await capture(page, info, 'music-picker-denied', managedPicker);
  await cancelPicker.click();

  await storage.fill(primary.sources[0].root);
  await browseManaged.click();
  await expect(managedPicker.getByText('导入来源保持只读')).toBeVisible();
  await expect(managedPicker.getByRole('button', { name: '新建文件夹' })).toBeDisabled();
  expect(requests).toHaveLength(7);
  await cancelPicker.click();
  page.off('request', observe);

  await storage.clear();
  await browseManaged.click();
  await expect(managedPicker.getByRole('button', { name: /^服务器根目录/ })).toBeVisible();
  await expect(managedPicker.getByRole('button', { name: /^默认音乐来源（只读）/ })).toHaveCount(0);
  await capture(page, info, 'music-picker-managed', managedPicker);
  await cancelPicker.click();

  await storage.fill(managed);
  await capture(page, info, 'music-create', panel);
  await capture(page, info, 'music-create-storage', storage);
  await page.route(musicList, (route) => route.abort('failed'), { times: 1 });
  const created = page.waitForResponse(
    (response) =>
      response.url().endsWith('/api/v1/libraries') && response.request().method() === 'POST',
  );
  await panel.getByRole('button', { name: '保存音乐库', exact: true }).click();
  const saved = await (await created).json();
  createdMusicLibraries.push(saved.id);
  const title = panel.getByRole('heading', { name, exact: true });
  await expect(title).toBeFocused();
  await expect(panel.getByRole('status').filter({ hasText: '音乐库已创建。' })).toHaveText(
    '音乐库已创建。',
  );
  await expect(panel.getByRole('alert')).toHaveText(/网络连接失败/);
  await panel.getByRole('button', { name: '重新读取配置' }).click();
  await expect(panel.getByRole('alert')).toHaveCount(0);
  expect(await selectedMusic(page)).toBe(scope);
  const jobs = await page.request.get('/api/v1/manage/jobs', {
    headers: { 'X-Wildstring-Library': saved.id },
  });
  expect((await jobs.json()).total).toBe(0);
  await capture(page, info, 'music-detail', panel);
  if (!isMobile) await checkStorageLayout(panel, panel.getByLabel('新的音乐保存位置'));
  await capture(
    page,
    info,
    'music-storage',
    panel.getByRole('heading', { name: '音乐保存位置', exact: true }),
  );

  await panel.getByRole('button', { name: '浏览迁移目标目录' }).click();
  const migratePicker = page.getByRole('dialog', { name: '选择迁移目标目录' });
  await expect(migratePicker.getByLabel('服务器目录路径')).toHaveValue(root);
  await expect(migratePicker.getByRole('button', { name: '选择此文件夹' })).toBeEnabled();
  await migratePicker.getByRole('button', { name: '常用位置' }).click();
  await expect(migratePicker.getByRole('button', { name: /^服务器根目录/ })).toBeVisible();
  await expect(migratePicker.getByRole('button', { name: /^默认音乐来源（只读）/ })).toHaveCount(0);
  await capture(page, info, 'music-picker-migrate', migratePicker);
  await migratePicker.getByRole('button', { name: '取消', exact: true }).click();
  await expect(panel.getByLabel('新的音乐保存位置')).toHaveValue('');

  await panel.getByRole('button', { name: '编辑配置', exact: true }).click();
  await capture(page, info, 'music-edit', panel);
  await panel.getByRole('button', { name: '取消', exact: true }).click();
  await expect(title).toBeFocused();
  await panel.getByRole('button', { name: '返回库列表', exact: true }).click();
  await capture(page, info, 'music-list', panel);
  if (!isMobile) {
    await captureCardHover(
      page,
      info,
      'music-card-hover',
      panel.getByRole('button', { name, exact: true }),
    );
  }
  const trigger = panel.getByRole('button', { name: `${name}的更多操作`, exact: true });
  await trigger.click();
  const menu = page.getByRole('menu', { name: `${name}的操作` });
  await expect(menu.getByRole('menuitem', { name: '管理详情' })).toBeFocused();
  await capture(page, info, 'music-menu', panel);
  const scan = page.waitForResponse(
    (response) => response.url().endsWith('/manage/jobs') && response.request().method() === 'POST',
  );
  await menu.getByRole('menuitem', { name: '立即扫描' }).click();
  expect((await scan).request().headers()['x-wildstring-library']).toBe(saved.id);
  await expect(panel.getByText(/扫描已提交/)).toBeVisible();
  expect(await selectedMusic(page)).toBe(scope);
  await panel.getByRole('button', { name: '在音乐中打开', exact: true }).click();
  await expect(page.locator('.space-back')).toContainText(saved.name);
  await manageTab(page, '存储与曲库');
  await expect(create).toBeVisible();
  await expect(title).toHaveCount(0);
});

for (const kind of ['book', 'music'] as const) {
  test(`${kind} 库编辑固定草稿版本，迟到的重读保留当前库`, async ({ page }, info) => {
    await login(page);
    const { source } = await roots(page, info, `edit-race-${kind}`);
    const books = kind === 'book';
    const endpoint = books ? '/api/v1/book-libraries' : '/api/v1/libraries';
    const list = books ? bookList : musicList;
    const name = `并发 A ${info.project.name}`;
    const otherName = `并发 B ${info.project.name}`;
    const serverName = `服务器版本 A ${info.project.name}`;
    const data = { source_roots: [source], paused_source_roots: [source] };
    if (books) {
      const bookDir = join(source, 'RaceBook');
      await mkdir(bookDir);
      await copyFile(
        new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url),
        join(bookDir, '01.mp3'),
      );
      await writeFile(join(bookDir, 'Release.txt'), 'short release note\n');
    }
    const otherSource = `${source}-other`;
    await mkdir(otherSource);
    const created = await page.request.post(endpoint, { headers, data: { ...data, name } });
    const other = await page.request.post(endpoint, {
      headers,
      data: { name: otherName, source_roots: [otherSource], paused_source_roots: [otherSource] },
    });
    expect(created.status()).toBe(201);
    expect(other.status()).toBe(201);
    const { id, version } = await created.json();
    const { id: otherId } = await other.json();
    if (!books) createdMusicLibraries.push(id, otherId);
    if (books) {
      const scanResp = await page.request.post(`${endpoint}/${id}/scan`, { headers });
      expect(scanResp.status()).toBe(200);
    }
    await manageTab(page, books ? '书库与存储' : '存储与曲库');
    const panel = page.getByRole('region', { name: books ? '书库与存储配置' : '音乐库配置' });
    const edit = panel.getByRole('button', { name: '编辑配置', exact: true });
    const back = panel.getByRole('button', { name: '返回库列表', exact: true });
    const saveButton = panel.getByRole('button', {
      name: books ? '保存书库' : '保存音乐库',
      exact: true,
    });
    const draft = panel.getByRole('textbox', { name: books ? '名称' : '库名称', exact: true });
    let releaseScans: (() => void) | undefined;
    if (books) {
      const holdScans = new Promise<void>((resolve) => {
        releaseScans = resolve;
      });
      await page.route(
        `**/api/v1/book-libraries/${id}/scans`,
        async (route) => {
          await holdScans;
          await route.continue();
        },
        { times: 1 },
      );
    }
    await panel.getByRole('button', { name, exact: true }).click();
    if (books) {
      let releaseBg!: () => void;
      const holdBg = new Promise<void>((resolve) => {
        releaseBg = resolve;
      });
      let beganBg!: () => void;
      const bgStarted = new Promise<void>((resolve) => {
        beganBg = resolve;
      });
      const bgRefreshed = page.waitForResponse(
        (response) =>
          response.request().method() === 'GET' && new URL(response.url()).pathname === endpoint,
      );
      await page.route(
        list,
        async (route) => {
          beganBg();
          await holdBg;
          const response = await route.fetch();
          await route.fulfill({ response });
        },
        { times: 1 },
      );
      try {
        const queue = panel.getByRole('region', { name: /^待确认文件/ });
        await queue.locator('details summary').first().click();
        const ignoreButton = queue.getByRole('button', { name: '忽略所有同名文件' });
        await expect(ignoreButton).toBeVisible();
        const intakeRefreshed = page.waitForResponse(
          (response) =>
            response.request().method() === 'GET' &&
            new URL(response.url()).pathname === `/api/v1/book-libraries/${id}/skipped-files`,
        );
        releaseScans?.();
        await intakeRefreshed;
        await expect(ignoreButton).toBeVisible();
        await ignoreButton.click();
        await bgStarted;
        await edit.click();
        await draft.fill('本地草稿');
        const serverRecord = (await (await page.request.get(endpoint)).json()).items.find(
          (item: { id: string }) => item.id === id,
        );
        const concurrent = await page.request.put(`${endpoint}/${id}`, {
          headers,
          data: { ...data, name: serverName, version: serverRecord.version },
        });
        expect(concurrent.status()).toBe(200);
      } finally {
        releaseScans?.();
        releaseBg();
      }
      const bgItems = (await (await bgRefreshed).json()).items;
      expect(bgItems.find((item: { id: string }) => item.id === id).version).toBeGreaterThan(
        version,
      );
      await expect(draft).toHaveValue('本地草稿');
    } else {
      await edit.click();
      await draft.fill('本地草稿');
      const concurrent = await page.request.put(`${endpoint}/${id}`, {
        headers,
        data: { ...data, name: serverName, version, enabled: false },
      });
      expect(concurrent.status()).toBe(200);
      const refreshed = page.waitForResponse((response) =>
        response.url().endsWith('libraries?include_disabled=true'),
      );
      await page.evaluate(() =>
        window.dispatchEvent(new Event('wildstring:drive-account-changed')),
      );
      expect(
        (await (await refreshed).json()).find((item: { id: string }) => item.id === id),
      ).toMatchObject({ version: version + 1, enabled: false });
      await expect(draft).toHaveValue('本地草稿');
    }
    const saved = page.waitForResponse(
      (resp) => resp.url().endsWith(`${endpoint}/${id}`) && resp.request().method() === 'PUT',
    );
    let release!: () => void;
    const hold = new Promise<void>((resolve) => {
      release = resolve;
    });
    let began!: () => void;
    const beganReading = new Promise<void>((resolve) => {
      began = resolve;
    });
    await page.route(
      list,
      async (route) => {
        const response = await route.fetch();
        began();
        await hold;
        await route.fulfill({ response }).catch(() => {});
      },
      { times: 1 },
    );
    try {
      await saveButton.click();
      const rejected = await saved;
      expect(rejected.status()).toBe(409);
      expect(rejected.request().postDataJSON()).toMatchObject({
        version,
        ...(!books ? { enabled: true } : {}),
      });
      await beganReading;
      await expect(draft).toHaveValue('本地草稿');
      await expect(draft).toBeDisabled();
      await expect(saveButton).toBeDisabled();
      const cancel = panel.getByRole('button', { name: '取消', exact: true });
      await expect(cancel).toBeEnabled();
      await cancel.click();
      await back.click();
      await panel.getByRole('button', { name: otherName, exact: true }).click();
      await expect(panel.getByRole('heading', { name: otherName, exact: true })).toBeFocused();
    } finally {
      release();
    }
    await expect(draft).toHaveCount(0);

    const currentList = await (
      await page.request.get(books ? endpoint : `${endpoint}?include_disabled=true`)
    ).json();
    if (books) {
      await edit.click();
      await draft.fill('即将失去访问权限');
      await page.route(
        `**${endpoint}/${otherId}`,
        (route) => route.fulfill({ status: 409, json: { detail: 'library_version_conflict' } }),
        { times: 1 },
      );
    }
    await page.route(
      list,
      (route) => {
        const items = (books ? currentList.items : currentList).filter(
          (item: { id: string }) => item.id !== otherId,
        );
        return route.fulfill({ json: books ? { items } : items });
      },
      { times: 1 },
    );
    if (books) {
      await panel.getByRole('button', { name: '保存书库', exact: true }).click();
    } else {
      await page.evaluate(() =>
        window.dispatchEvent(new Event('wildstring:drive-account-changed')),
      );
    }
    await expect(
      panel.getByRole('status').filter({ hasText: '该库已被删除或已失去访问权限。' }),
    ).toBeVisible();
    await expect(
      panel.getByRole('button', { name: books ? '新建书库' : '新建音乐库', exact: true }),
    ).toBeVisible();
    await expect(panel.getByRole('button', { name: otherName, exact: true })).toHaveCount(0);
  });
}

test('较早发起的音乐库读取无法覆盖新建结果', async ({ page }, info) => {
  await login(page);
  const { source } = await roots(page, info, 'create-race');
  const name = `新建期间刷新 ${info.project.name}`;
  await manageTab(page, '存储与曲库');
  const panel = page.getByRole('region', { name: '音乐库配置' });
  await panel.getByRole('button', { name: '新建音乐库', exact: true }).click();
  await panel.getByLabel('库名称', { exact: true }).fill(name);
  await panel.getByLabel('源文件夹，每行一个', { exact: true }).fill(source);

  let release!: () => void;
  const hold = new Promise<void>((resolve) => {
    release = resolve;
  });
  let snapshot!: () => void;
  const readStarted = new Promise<void>((resolve) => {
    snapshot = resolve;
  });
  let finished!: () => void;
  const readFinished = new Promise<void>((resolve) => {
    finished = resolve;
  });
  await page.route(
    musicList,
    async (route) => {
      const response = await route.fetch();
      snapshot();
      await hold;
      try {
        await route.fulfill({ response });
      } finally {
        finished();
      }
    },
    { times: 1 },
  );
  try {
    await page.evaluate(() => window.dispatchEvent(new Event('wildstring:drive-account-changed')));
    await readStarted;
    const created = page.waitForResponse(
      (response) =>
        response.url().endsWith('/api/v1/libraries') && response.request().method() === 'POST',
    );
    const fresh = page.waitForResponse((response) =>
      response.url().endsWith('libraries?include_disabled=true'),
    );
    await panel.getByRole('button', { name: '保存音乐库', exact: true }).click();
    createdMusicLibraries.push((await (await created).json()).id);
    await (await fresh).finished();
    await expect(panel.getByRole('heading', { name, exact: true })).toBeFocused();
    await expect(panel.getByText('音乐库已创建。', { exact: true })).toBeVisible();
  } finally {
    release();
  }
  await readFinished;
  await panel.getByRole('button', { name: '返回库列表', exact: true }).click();
  await expect(panel.getByRole('button', { name, exact: true })).toBeVisible();
  await expect(panel.getByText('该库已被删除或已失去访问权限。')).toHaveCount(0);
});

test('库卡片菜单支持焦点、互斥、边界夹紧和短视口内部滚动', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 900 });
  await login(page);
  const { source } = await roots(page, info, 'menu-books');
  for (const suffix of ['A', 'B']) {
    const librarySource = `${source}-${suffix}`;
    await mkdir(librarySource);
    const created = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: {
        name: `000 菜单 ${info.project.name} ${suffix}`,
        source_roots: [librarySource],
        paused_source_roots: [librarySource],
      },
    });
    expect(created.status()).toBe(201);
  }
  await manageTab(page, '书库与存储');
  const panel = page.getByRole('region', { name: '书库与存储配置' });
  const nameA = `000 菜单 ${info.project.name} A`;
  const nameB = `000 菜单 ${info.project.name} B`;
  const cardA = panel.getByRole('button', { name: nameA, exact: true });
  const cardB = panel.getByRole('button', { name: nameB, exact: true });
  const triggerA = panel.getByRole('button', { name: `${nameA}的更多操作`, exact: true });
  const triggerB = panel.getByRole('button', { name: `${nameB}的更多操作`, exact: true });
  const menuA = page.getByRole('menu', { name: `${nameA}的操作` });
  const menuB = page.getByRole('menu', { name: `${nameB}的操作` });

  if (!isMobile) await captureCardHover(page, info, 'books-card-hover', cardA);

  await triggerA.click();
  await expect(menuA.getByRole('menuitem', { name: '管理详情' })).toBeFocused();
  await page.keyboard.press('End');
  await expect(menuA.getByRole('menuitem', { name: '删除书库' })).toBeFocused();
  await page.keyboard.press('Home');
  await expect(menuA.getByRole('menuitem', { name: '管理详情' })).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(menuA).toHaveCount(0);
  await expect(cardB).toBeFocused();

  await triggerA.click();
  await expect(menuA.getByRole('menuitem', { name: '管理详情' })).toBeFocused();
  await page.keyboard.press('Shift+Tab');
  await expect(menuA).toHaveCount(0);
  await expect(cardA).toBeFocused();

  await triggerA.click();
  await expect(menuA).toBeVisible();
  await triggerA.click();
  await expect(menuA).toHaveCount(0);
  await expect(triggerA).toBeFocused();

  await triggerA.click();
  await expect(menuA).toBeVisible();
  await triggerB.click();
  await expect(menuA).toHaveCount(0);
  await expect(menuB.getByRole('menuitem', { name: '管理详情' })).toBeFocused();
  await panel.getByRole('heading', { name: '书库与存储配置' }).click();
  await expect(menuB).toHaveCount(0);
  await expect(panel.getByRole('heading', { name: '书库与存储配置' })).toBeFocused();

  const width = page.viewportSize()!.width;
  await page.setViewportSize({ width, height: 215 });
  await page.evaluate(
    () =>
      new Promise<void>((resolve) => {
        requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
      }),
  );
  await cardB.evaluate(
    (card, clientX) =>
      card.dispatchEvent(
        new MouseEvent('contextmenu', { clientX, clientY: 214, bubbles: true, cancelable: true }),
      ),
    width - 1,
  );
  await expect(menuB).toBeVisible();
  await expect
    .poll(() =>
      menuB.evaluate((element) => {
        const rect = element.getBoundingClientRect();
        return (
          rect.left >= 8 &&
          rect.top >= 8 &&
          rect.right <= window.innerWidth - 8 &&
          rect.bottom <= window.innerHeight - 8
        );
      }),
    )
    .toBe(true);
  const box = (await menuB.boundingBox())!;
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
  await page.mouse.wheel(0, 200);
  await expect.poll(() => menuB.evaluate((node) => node.scrollTop)).toBeGreaterThan(0);
  await menuB.dispatchEvent('touchmove');
  await expect(menuB).toBeVisible();
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    if (process.env.WILDSTRING_LIFECYCLE_EVIDENCE === '1') {
      await page.screenshot({
        path: info.outputPath(`books-menu-short-${theme}.png`),
        scale: 'css',
      });
    }
  }
  await page.keyboard.press('Escape');
  await expect(cardB).toBeFocused();
});
