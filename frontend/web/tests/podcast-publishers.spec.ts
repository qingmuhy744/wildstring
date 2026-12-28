import { expect, test, type Page } from '@playwright/test';
import { captureThemes, login, section, podcastCatalog, grantRole } from './helpers';

test.skip(process.env.WILDSTRING_TEST_PUBLISHERS !== '1', 'Run make test-publisher-web.');
const headers = { 'X-Wildstring-Client': 'web' };

async function reset(page: Page) {
  await login(page);
  for (const id of ['radio-test', 'publisher-second', 'publisher-unconfirmed']) {
    const current = await (await page.request.get(`/api/v1/podcasts/${id}`)).json();
    expect(
      (
        await page.request.put(`/api/v1/podcasts/${id}/publisher`, {
          headers,
          data: { version: current.podcast.publisher_version, publisher_id: null },
        })
      ).status(),
    ).toBe(200);
  }
  await podcastCatalog(page);
}

async function open(page: Page, id: string, title: string) {
  const loaded = page.waitForResponse(
    (response) =>
      new URL(response.url()).pathname === `/api/v1/podcasts/${id}/episodes` &&
      response.request().method() === 'GET',
  );
  await page.locator('.podcast-card').filter({ hasText: title }).click();
  const response = await loaded;
  expect(response.ok()).toBe(true);
  await response.finished();
  await expect(page.locator('.podcast-meta-card').getByRole('heading', { level: 1 })).toHaveText(
    title,
  );
  await expect(page.locator('.podcasts-loading')).toHaveCount(0);
}

function publisherMenu(page: Page) {
  return page.locator('.podcasts-header').getByRole('button', { name: '更多操作', exact: true });
}

async function editPublisher(page: Page) {
  await publisherMenu(page).click();
  await page.getByRole('menuitem', { name: '设置出品方', exact: true }).click();
}

test('手动确认、聚合本服节目、修正与解除归属，保留来源作者', async ({ page }, info) => {
  await reset(page);
  await open(page, 'radio-test', '午后广播测试');
  const byline = page.locator('.podcast-meta-subline');
  await expect(byline).toHaveText('撒野测试');
  await expect(byline.getByRole('button')).toHaveCount(0);
  await captureThemes(page, byline, info, 'unlinked-publisher', { viewport: true });
  await publisherMenu(page).press('Enter');
  await captureThemes(page, page.getByRole('menu'), info, 'publisher-menu', { viewport: true });
  await page.emulateMedia({ colorScheme: 'light' });
  await page.getByRole('menuitem', { name: '设置出品方', exact: true }).press('Enter');
  const dialog = page.getByRole('dialog', { name: '出品方归属', exact: true });
  await expect(dialog).toContainText('来源作者：撒野测试');
  const name = `聚合测试-${info.project.name}`;
  await dialog.getByLabel('出品方名称', { exact: true }).fill(name);
  await page.screenshot({
    animations: 'disabled',
    path: `../../artifacts/publisher-editor-light-${info.project.name}.png`,
  });
  const saved = page.waitForResponse(
    (response) =>
      response.url().endsWith('/radio-test/publisher') && response.request().method() === 'PUT',
  );
  await dialog.getByRole('button', { name: '确认并保存', exact: true }).click();
  const response = await saved;
  expect(response.status()).toBe(200);
  const publisher = (await response.json()).podcast.publisher;
  await expect(dialog).toHaveCount(0);
  await page.getByRole('button', { name, exact: true }).click();
  await expect(page.getByRole('heading', { name, exact: true })).toBeVisible();
  await expect(page.locator('.podcast-card')).toHaveCount(1);
  await page.getByRole('button', { name: '← 返回电台列表', exact: true }).click();
  await expect(page).toHaveURL('/?view=podcasts');
  await expect(page.locator('.podcast-meta-card')).toHaveCount(0);
  await open(page, 'publisher-second', '同出品方节目测试');
  await editPublisher(page);
  await dialog.getByLabel('选择出品方', { exact: true }).selectOption(publisher.id);
  await dialog.getByRole('button', { name: '确认并保存', exact: true }).click();
  await expect(dialog).toHaveCount(0);
  await page.getByRole('button', { name, exact: true }).click();
  await expect(page.locator('.podcast-card')).toHaveCount(2);
  await expect(page.getByRole('button', { name: `出品方：${name}`, exact: true })).toHaveCount(0);
  await expect(page.locator('.podcast-card').filter({ hasText: '未确认归属节目测试' })).toHaveCount(
    0,
  );
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({ path: `../../artifacts/publisher-${theme}-${info.project.name}.png` });
  }
  const detailUrl = '**/api/v1/podcasts/publisher-second/episodes?*';
  await page.route(detailUrl, () => {});
  const detailRequested = page.waitForRequest(detailUrl);
  await page.locator('.podcast-card').filter({ hasText: '同出品方节目测试' }).click();
  const pendingDetail = await detailRequested;
  const detailCanceled = page.waitForEvent('requestfailed', (request) => request === pendingDetail);
  await page.getByRole('button', { name: `← 返回${name}`, exact: true }).click();
  await detailCanceled;
  await page.unroute(detailUrl);
  await expect(page).toHaveURL(`/?view=podcasts&publisher=${publisher.id}`);
  await expect(page.getByRole('heading', { name, exact: true })).toBeVisible();
  await expect(page.locator('.podcast-meta-card')).toHaveCount(0);
  // Review the publisher and show headers with the same notification trigger.
  await page.evaluate(() => {
    window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: 'system' }));
  });
  const bell = page.getByRole('button', { name: '通知中心', exact: true });
  const header = page.locator('.podcasts-header');
  const assertHeader = async (name: string) => {
    for (const size of [
      { width: 1360, height: 900 },
      { width: 1024, height: 720 },
    ]) {
      await page.setViewportSize(size);
      await expect(header).toHaveCSS('padding-right', '56px');
      const bellBox = (await bell.boundingBox())!;
      for (const action of await header.getByRole('button').all()) {
        const box = (await action.boundingBox())!;
        expect(box.x + box.width).toBeLessThanOrEqual(bellBox.x - 10);
      }
      await captureThemes(page, header, info, `context-${size.width}-${name}`, { viewport: true });
      await bell.click();
      const notifications = page.getByRole('region', { name: '通知中心', exact: true });
      await expect(notifications).toBeInViewport({ ratio: 1 });
      await page.keyboard.press('Escape');
      await expect(notifications).toBeHidden();
    }
  };
  await assertHeader('podcast-publisher');
  await open(page, 'publisher-second', '同出品方节目测试');
  await assertHeader('podcast-detail');
  await page.setViewportSize({ width: 1360, height: 900 });
  await editPublisher(page);
  await expect(dialog).toBeVisible();
  await page.screenshot({
    animations: 'disabled',
    path: `../../artifacts/publisher-editor-dark-${info.project.name}.png`,
  });
  await dialog.getByLabel('选择出品方', { exact: true }).selectOption('new');
  const correction = `修正-${name}-${'LongStudioName'.repeat(5)}`;
  await dialog.getByLabel('出品方名称', { exact: true }).fill(correction);
  await dialog.getByRole('button', { name: '确认并保存', exact: true }).click();
  await expect(dialog).toHaveCount(0);
  await expect(byline.getByRole('button', { name: correction, exact: true })).toBeVisible();
  await captureThemes(page, byline, info, 'publisher-long');
  const oldGroup = await (
    await page.request.get(`/api/v1/podcasts/publishers/${publisher.id}`)
  ).json();
  expect(oldGroup.podcasts.map((item: { id: string }) => item.id)).toEqual(['radio-test']);
  await editPublisher(page);
  await dialog.getByLabel('选择出品方', { exact: true }).selectOption('none');
  await dialog.getByRole('button', { name: '确认并保存', exact: true }).click();
  await expect(dialog).toHaveCount(0);
  await expect(byline).toHaveText('另一种作者署名');
  await expect(byline.getByRole('button')).toHaveCount(0);
});

test('并发修改要求重新读取当前归属', async ({ page }, info) => {
  await reset(page);
  await open(page, 'radio-test', '午后广播测试');
  await publisherMenu(page).press('Enter');
  await page.getByRole('menuitem', { name: '设置出品方', exact: true }).press('Enter');
  const dialog = page.getByRole('dialog', { name: '出品方归属', exact: true });
  const current = await (await page.request.get('/api/v1/podcasts/radio-test')).json();
  expect(
    (
      await page.request.put('/api/v1/podcasts/radio-test/publisher', {
        headers,
        data: { version: current.podcast.publisher_version, name: `其他编辑-${info.project.name}` },
      })
    ).status(),
  ).toBe(200);
  await dialog.getByLabel('出品方名称', { exact: true }).fill('过期的修改');
  await dialog.getByRole('button', { name: '确认并保存', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('归属已被修改');
  await expect(dialog.getByRole('button', { name: '确认并保存', exact: true })).toBeDisabled();
  await dialog.getByRole('button', { name: '重新读取当前归属', exact: true }).click();
  await expect(dialog).toContainText(`当前归属：其他编辑-${info.project.name}`);
  await expect(dialog.getByRole('button', { name: '确认并保存', exact: true })).toBeEnabled();
  await dialog.getByRole('button', { name: '取消', exact: true }).click();
  await expect(publisherMenu(page)).toBeFocused();
});

test('听众可以查看聚合但没有修改入口', async ({ page }, info) => {
  await reset(page);
  const current = await (await page.request.get('/api/v1/podcasts/radio-test')).json();
  expect(
    (
      await page.request.put('/api/v1/podcasts/radio-test/publisher', {
        headers,
        data: { version: current.podcast.publisher_version, name: current.podcast.author },
      })
    ).status(),
  ).toBe(200);
  const catalogPolicy = await (await page.request.get('/api/v1/podcasts/catalog-settings')).json();
  await page.request.put('/api/v1/podcasts/catalog-settings', {
    headers,
    data: { version: catalogPolicy.version, allow_user_subscriptions: true },
  });
  const username = `pub-listener-${info.project.name}`;
  expect(
    (
      await page.request.post('/api/v1/manage/users', {
        headers,
        data: { username, password: 'publisher-test-password', profile: 'listener' },
      })
    ).status(),
  ).toBe(201);
  await page.request.post('/api/v1/auth/logout', { headers });
  expect(
    (
      await page.request.post('/api/v1/auth/login', {
        headers,
        data: { username, password: 'publisher-test-password' },
      })
    ).status(),
  ).toBe(200);
  await page.request.post('/api/v1/podcasts', {
    headers,
    data: { feed_url: current.podcast.feed_url },
  });
  await page.reload();
  await section(page, '播客');
  await open(page, 'radio-test', '午后广播测试');
  const byline = page.locator('.podcast-meta-subline');
  await expect(byline).toHaveText(current.podcast.author);
  await captureThemes(page, byline, info, 'same-name-publisher', { viewport: true });
  await publisherMenu(page).click();
  await expect(page.getByRole('menuitem', { name: '播放缓存' })).toBeVisible();
  await expect(page.getByRole('menuitem', { name: '设置出品方' })).toHaveCount(0);
  await page.keyboard.press('Escape');
  await byline.getByRole('button', { name: current.podcast.author, exact: true }).press('Enter');
  await expect(page.locator('.podcast-card')).toHaveCount(1);
});

test('公开节目主动分享后成员自行关注，下架仍可收听', async ({ page, browser }, info) => {
  await reset(page);
  const reader = await browser.newPage({ baseURL: new URL(page.url()).origin, locale: 'zh-CN' });
  const credentials = { username: 'directory-' + Date.now(), password: 'disposable-sharing-test' };
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...credentials, library_ids: [] },
  });
  expect(created.status()).toBe(201);
  const user = await created.json();
  await grantRole(page.request, 'podcast/family', user.id, 'edit');
  try {
    expect(
      (await reader.request.post('/api/v1/auth/login', { headers, data: credentials })).ok(),
    ).toBeTruthy();
    await reader.goto('/');
    await section(reader, '播客');
    const directory = reader.getByRole('button', { name: '共享目录', exact: true });
    await directory.click();
    const catalog = reader.getByRole('dialog', { name: '共享目录' });
    await expect(catalog).toContainText('暂时没有共享节目');
    await reader.keyboard.press('Escape');
    await open(page, 'radio-test', '午后广播测试');
    const menu = page.getByRole('button', { name: '午后广播测试的更多操作', exact: true });
    await menu.click();
    const shared = page.waitForResponse((response) => response.url().endsWith('/radio-test/share'));
    page.once('dialog', async (entry) => {
      expect(entry.message()).toContain('私人密钥');
      await entry.accept();
    });
    await page.getByRole('menuitem', { name: '分享到共享目录' }).click();
    expect((await shared).status()).toBe(201);
    await directory.click();
    await expect(catalog).toContainText('午后广播测试');
    await captureThemes(reader, catalog, info, 'shared-directory', { viewport: true });
    await catalog.getByRole('button', { name: '查看节目' }).click();
    await reader.getByRole('button', { name: '关注节目', exact: true }).click();
    await expect(reader.getByRole('button', { name: /^已关注/ })).toBeVisible();
    await publisherMenu(reader).click();
    await expect(reader.getByRole('menuitem', { name: '设置出品方' })).toBeVisible();
    await reader.keyboard.press('Escape');
    await menu.click();
    page.once('dialog', (entry) => entry.accept());
    const removed = page.waitForResponse((response) =>
      response.url().endsWith('/sharing/podcasts/radio-test'),
    );
    await page.getByRole('menuitem', { name: '从共享目录下架' }).click();
    expect((await removed).status()).toBe(200);
    await reader.reload();
    await expect(reader.getByRole('heading', { name: '午后广播测试', exact: true })).toBeVisible();
    await publisherMenu(reader).click();
    await expect(reader.getByRole('menuitem', { name: '播放缓存' })).toBeVisible();
    await expect(reader.getByRole('menuitem', { name: '设置出品方' })).toHaveCount(0);
  } finally {
    await reader.close();
  }
});
