import { grantRole, login, section, manageTab } from './helpers';
import { expect, test, type Page } from '@playwright/test';

const headers = { 'X-Wildstring-Client': 'web' };

async function signInAs(page: Page, username: string, role: 'editor' | 'manager') {
  const libraries = await (await page.request.get('/api/v1/libraries')).json();
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: {
      username,
      password: `${username}-password-1`,
      profile: 'user',
      library_ids: libraries.map((library: { id: string }) => library.id),
    },
  });
  expect(created.status()).toBe(201);
  await grantRole(page.request, 'music/' + libraries[0].id, (await created.json()).id, role);
  await page.request.post('/api/v1/auth/logout', { headers });
  const signedIn = await page.request.post('/api/v1/auth/login', {
    headers,
    data: { username, password: `${username}-password-1` },
  });
  expect(signedIn.status()).toBe(200);
  await page.reload();
}

test.skip(
  process.env.WILDSTRING_TEST_PODCAST !== '1',
  'Run make test-podcast-web for the local podcast fixture.',
);

test('所有者可调整播客搜索区域与成人内容过滤', async ({ page }) => {
  await login(page);
  await section(page, '管理');
  await manageTab(page, '目录搜索');
  const card = page.getByRole('region', { name: '播客目录搜索', exact: true });
  const regions = card.getByRole('list', { name: '搜索区域' });
  await expect(regions.getByRole('listitem')).toHaveText([/美国/, /台湾/, /中国大陆/]);
  await expect(card).toContainText('（当前使用默认）');

  await card.getByRole('button', { name: '移除美国' }).click();
  await card.getByRole('button', { name: '下移台湾' }).click();
  await card.getByLabel('添加区域').selectOption('hk');
  await card.getByRole('button', { name: '添加', exact: true }).click();
  await expect(regions.getByRole('listitem')).toHaveText([/中国大陆/, /台湾/, /香港/]);
  const explicit = card.getByRole('checkbox', { name: '从搜索结果中隐藏含成人内容的节目' });
  await expect(explicit).not.toBeChecked();
  await explicit.check();
  await card.getByRole('button', { name: '保存播客搜索设置' }).click();
  await expect(card.getByRole('status')).toHaveText('播客搜索设置已保存。');

  const saved = await (await page.request.get('/api/v1/podcasts/search-settings')).json();
  expect(saved.regions).toEqual(['cn', 'tw', 'hk']);
  expect(saved.filter_explicit).toBe(true);
  expect(saved.custom_regions).toBe(true);

  await explicit.uncheck();
  await card.getByRole('button', { name: '恢复默认区域' }).click();
  await expect(card.getByRole('status')).toHaveText('播客搜索设置已保存。');
  await expect(regions.getByRole('listitem')).toHaveText([/美国/, /台湾/, /中国大陆/]);
  const reset = await (await page.request.get('/api/v1/podcasts/search-settings')).json();
  expect(reset).toMatchObject({
    regions: ['us', 'tw', 'cn'],
    custom_regions: false,
    filter_explicit: false,
  });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

for (const role of ['manager', 'editor'] as const)
  test(`音乐库 ${role} 权限不开放播客实例设置`, async ({ page }, info) => {
    await login(page);
    await signInAs(page, `pod-${role}-${info.project.name}`, role);
    await manageTab(page, '歌曲信息');
    await expect(page.getByRole('heading', { name: '管理中心', exact: true })).toBeVisible();
    await expect(
      page.getByRole('main').getByRole('button', { name: '播客', exact: true }),
    ).toHaveCount(0);
    await expect(page.getByRole('button', { name: '共享音频管理', exact: true })).toHaveCount(0);
    const current = await (await page.request.get('/api/v1/podcasts/search-settings')).json();
    expect(current.can_manage).toBe(false);
    const denied = await page.request.put('/api/v1/podcasts/search-settings', {
      headers,
      data: { version: current.version, regions: ['jp'], filter_explicit: true },
    });
    expect(denied.status()).toBe(403);
    expect((await page.request.get('/api/v1/podcasts/identity/backfill')).status()).toBe(403);
  });
