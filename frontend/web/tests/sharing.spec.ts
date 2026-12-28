import { expect, type Page } from '@playwright/test';
import { captureThemes, login, manageTab, personalSettings, section, test } from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };

async function captureWindows(page: Page, info: Parameters<typeof captureThemes>[2], name: string) {
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    const target = page.locator('dialog:modal,.settings-content:visible').last();
    await captureThemes(page, target, info, name + '-' + width, { viewport: true });
  }
  await page.setViewportSize({ width: 1360, height: 900 });
}

test('个人书架默认私密，跨账号分享、预览和审核后保留独立共享版', async ({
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
    await manageTab(page, '共享权限');
    await page.getByLabel('库与目录').selectOption('book/' + id);
    const row = page.getByRole('group', { name: credentials.username, exact: true });
    for (const permission of ['成员', '可添加', '审核']) {
      await row.getByLabel(permission).click();
      await expect(row.getByLabel(permission)).toBeChecked();
    }
    await expect(row.getByLabel('编辑资料')).not.toBeChecked();
    page.once('dialog', (entry) => entry.accept());
    const mode = page.getByLabel('发布模式');
    await mode.selectOption('collaboration');
    await expect(mode).toHaveValue('collaboration');
    await captureWindows(page, info, 'grants');

    expect(
      (await reader.request.post('/api/v1/auth/login', { headers, data: credentials })).ok(),
    ).toBeTruthy();
    await reader.goto('/');
    await section(reader, '书架');
    await expect(reader.getByLabel('上传目标')).toHaveValue('');
    const chooser = reader.waitForEvent('filechooser');
    await reader.getByRole('button', { name: '上传电子书', exact: true }).click();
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
    expect((await upload).status()).toBe(201);
    await expect(reader.getByRole('heading', { name: title })).toBeVisible();
    await expect(reader.getByText('个人书架 · 仅自己可见', { exact: false })).toBeVisible();
    const visibleToOwner = async () =>
      (await (await page.request.get('/api/v1/books?library_id=' + id)).json()).items;
    expect(await visibleToOwner()).toHaveLength(0);
    const actions = reader.getByRole('button', { name: '书目操作', exact: true });
    await actions.click();
    await reader.getByRole('button', { name: '分享到书库' }).click();
    const share = reader.getByRole('dialog', { name: '分享到书库' });
    await expect(share.getByLabel('上传目标')).toHaveValue(id);
    await captureWindows(reader, info, 'book-share');
    const pending = reader.waitForResponse((res) => res.url().endsWith('/share'));
    await share.getByRole('button', { name: '提交审核' }).click();
    const submitted = await pending;
    expect(submitted.status()).toBe(202);
    const { submission_id } = await submitted.json();
    await expect(share).toHaveCount(0);
    await actions.click();
    reader.once('dialog', (entry) => entry.accept());
    await reader.getByRole('button', { name: '删除个人版' }).click();
    await expect(reader.getByRole('heading', { name: title })).toHaveCount(0);
    await personalSettings(reader, 'sharing');
    const open = reader.getByRole('button', { name: '查看投稿' });
    await open.click();
    const own = reader.getByRole('dialog', { name: '查看投稿' });
    await expect(own.getByRole('button', { name: '撤回投稿' })).toBeVisible();
    await expect(own.getByRole('button', { name: '通过并发布' })).toHaveCount(0);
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
    const approve = review.getByRole('button', { name: '通过并发布' });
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
    await page.getByRole('button', { name: '查看投稿' }).first().click();
    await expect(review).toContainText(title + ' 上卷');
    const decision = page.waitForRequest((request) =>
      request.url().endsWith('/' + submission_id + '/approve'),
    );
    await approve.click();
    expect((await decision).postDataJSON().preview_token).toBeTruthy();
    await expect(review).toHaveCount(0);
    expect(await visibleToOwner()).toMatchObject([{ title: title + ' 上卷', personal: false }]);
    await section(page, '书架');
    await page.getByLabel('书库', { exact: true }).selectOption(id);
    await page.locator('.bookshelf-grid').getByRole('button', { name: '书目操作' }).click();
    page.once('dialog', (entry) => entry.accept());
    await page.getByRole('button', { name: '移入回收站' }).click();
    await expect(page.getByText(title + ' 上卷')).toHaveCount(0);
    await personalSettings(page, 'sharing');
    await page.getByRole('button', { name: '恢复', exact: true }).click();
    await expect(page.getByRole('button', { name: '恢复', exact: true })).toHaveCount(0);
    expect(await visibleToOwner()).toHaveLength(1);
  } finally {
    await reader.close();
    await page.request.delete('/api/v1/book-libraries/' + id, { headers });
  }
});

test('预览失败后可重试，过期版本禁止继续审核', async ({ page }) => {
  await login(page);
  const item = {
    id: 'sample',
    kind: 'music',
    library_id: 'one',
    library_name: '晨间音乐',
    title: '周末散步',
    submitter: 'member',
    version: 1,
    status: 'pending',
    can_review: true,
  };
  await page.route('**/api/v1/sharing', (route) =>
    route.fulfill({ json: { spaces: [], podcasts: [], submissions: [item] } }),
  );
  const path = '**/api/v1/sharing/submissions/sample';
  await page.route(path, (route) =>
    route.fulfill({
      json: {
        ...item,
        preview_token: 'fixture',
        preview_type: 'audio/mpeg',
        preview_url: '/api/v1/sharing/submissions/sample/preview',
      },
    }),
  );
  await page.route(path + '/preview', (route) =>
    route.fulfill({ path: '../../tests/fixtures/audio/playback.mp3', contentType: 'audio/mpeg' }),
  );
  await page.route(path + '/preview', (route) => route.fulfill({ status: 403 }), { times: 1 });
  await page.route(path + '/approve', (route) =>
    route.fulfill({ status: 409, json: { detail: 'submission_version_conflict' } }),
  );
  await personalSettings(page, 'sharing');
  await page.getByRole('button', { name: '查看投稿' }).click();
  const dialog = page.getByRole('dialog', { name: '查看投稿' });
  const approve = dialog.getByRole('button', { name: '通过并发布' });
  await expect(approve).toBeDisabled();
  await dialog.getByRole('button', { name: '重试' }).click();
  await approve.click();
  await expect(dialog.getByRole('alert')).toContainText('投稿已更新');
  await expect(approve).toHaveCount(0);
  item.version++;
  await dialog.getByRole('button', { name: '刷新' }).click();
  await expect(dialog).toContainText('第 2 版');
});
