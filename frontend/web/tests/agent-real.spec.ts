import { chooseOption, section, login } from './helpers';
import { expect, test, type Page } from '@playwright/test';
const headers = { 'X-Wildstring-Client': 'web' };

test('真实后端：草案确认后应用一次，歌单和通知可从网页补拉', async ({ page }, info) => {
  await login(page);
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  const title = `真实工作台歌单-${info.project.name}`;
  const created = await page.request.post('/api/v1/agent/drafts', {
    headers,
    data: {
      kind: 'playlist',
      title,
      payload: { name: title, track_ids: tracks.map((t: { id: string }) => t.id) },
      evidence: [{ source: '合成测试曲库', summary: '两首由测试创建的真实曲目；未调用模型。' }],
    },
  });
  expect(created.ok()).toBe(true);
  const draft = await created.json();
  await section(page, '待审 AI 草案');
  await page.getByRole('button', { name: `查看草案 ${title}`, exact: true }).click();
  const detail = page.getByRole('article', { name: '草案详情' });
  await expect(detail).toContainText('晴天测试曲');
  await expect(detail).toContainText('夜晚测试曲');
  await detail.getByRole('button', { name: '接受并应用', exact: true }).click();
  await expect(detail).toContainText('歌单已保存');
  const applied = await (await page.request.get(`/api/v1/agent/drafts/${draft.id}`)).json();
  expect(applied.status).toBe('applied');
  const list = (await (await page.request.get('/api/v1/playlists')).json()).items.find(
    (p: { name: string }) => p.name === title,
  );
  expect(list.track_count).toBe(2);
  await section(page, '通知中心');
  const inbox = page.getByRole('region', { name: '通知中心', exact: true });
  await inbox.getByRole('button', { name: '刷新', exact: true }).click();
  await expect(inbox).not.toContainText(title);
  await inbox.getByRole('button', { name: '已读记录', exact: true }).click();
  await expect(inbox).toContainText(title);
  await expect(inbox).toContainText('已应用');
  const settled = await (await page.request.get('/api/v1/agent/notifications')).json();
  const appliedNotices = settled.items.filter((n: { draft_id: string }) => n.draft_id === draft.id);
  expect(appliedNotices.map((n: { event_type: string }) => n.event_type).sort()).toEqual([
    'draft.applied',
    'draft.pending',
  ]);
  for (const notice of appliedNotices) {
    expect(notice.read_at).not.toBeNull();
    expect(notice.draft_status).toBe('applied');
  }

  const pendingTitle = `待确认补拉歌单-${info.project.name}`;
  const pendingCreated = await page.request.post('/api/v1/agent/drafts', {
    headers,
    data: {
      kind: 'playlist',
      title: pendingTitle,
      payload: { name: pendingTitle, track_ids: tracks.map((t: { id: string }) => t.id) },
      evidence: [{ source: '合成测试曲库', summary: '用于验证通知未读与补拉；未调用模型。' }],
    },
  });
  expect(pendingCreated.ok()).toBe(true);
  const pendingDraft = await pendingCreated.json();
  const before = await (await page.request.get('/api/v1/agent/notifications')).json();
  const readTarget = before.items.find(
    (n: { draft_id: string; read_at: string | null }) =>
      n.draft_id === pendingDraft.id && !n.read_at,
  );
  expect(readTarget).toBeTruthy();
  await page.request.post('/api/v1/agent/notifications/read', {
    headers,
    data: { ids: [readTarget.id] },
  });
  await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect
    .poll(async () => {
      const data = await (await page.request.get('/api/v1/agent/notifications')).json();
      return data.items.find((n: { id: string }) => n.id === readTarget.id).read_at;
    })
    .not.toBeNull();
  await page.screenshot({
    path: `../../artifacts/agent-real-inbox-${info.project.name}.png`,
    fullPage: true,
  });
  await page.request.post(`/api/v1/agent/drafts/${pendingDraft.id}/reject`, {
    headers,
    data: { version: pendingDraft.version },
  });
  await page.request.delete(`/api/v1/playlists/${list.id}?version=${list.version}`, { headers });
});

test('真实后端：纯规则巡检完成、任务回读和关闭的计划可启停删除', async ({ page }, info) => {
  await login(page);
  await section(page, '曲库检查');
  const panel = page.getByRole('region', { name: '曲库检查', exact: true });
  await panel.getByLabel('检查歌曲上限', { exact: true }).fill('1');
  await panel.getByRole('button', { name: '开始检查', exact: true }).click();
  await expect(panel.getByRole('status').filter({ hasText: '检查已提交' })).toBeVisible();
  const detail = page.getByRole('article', { name: '检查任务详情' });
  await expect(detail).toContainText('已检查 1 / 1 首', { timeout: 15000 });
  const total = (await (await page.request.get('/api/v1/tracks')).json()).total;
  expect(total).toBeGreaterThan(1);
  await chooseOption(panel.getByRole('combobox', { name: '检查范围', exact: true }), 'library');
  await panel.getByRole('button', { name: '开始检查', exact: true }).click();
  await expect(detail).toContainText(`已检查 ${total} / ${total} 首`, { timeout: 15000 });
  await panel.getByRole('button', { name: '定时检查', exact: true }).click();
  await panel.getByLabel('计划名称', { exact: true }).fill(`测试计划-${info.project.name}`);
  await panel.getByRole('button', { name: '保存关闭的计划', exact: true }).click();
  await expect(panel.getByRole('button', { name: '开启计划', exact: true }).last()).toBeVisible();
  await panel.getByRole('button', { name: '开启计划', exact: true }).last().click();
  await expect(panel.getByRole('button', { name: '关闭计划', exact: true }).last()).toBeVisible();
  await panel.getByRole('button', { name: '关闭计划', exact: true }).last().click();
  page.once('dialog', (d) => d.accept());
  await panel.getByRole('button', { name: '删除', exact: true }).last().click();
  await expect(panel).not.toContainText(`测试计划-${info.project.name}`);
});

test('只读成员可查看个人草案，不请求资料编辑的专辑审核', async ({ page }) => {
  await login(page);
  const account = { username: 'review-librarian', password: 'disposable-review-test-password' };
  const [library] = await (await page.request.get('/api/v1/libraries')).json();
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...account, profile: 'user', library_ids: [library.id] },
  });
  expect(created.status()).toBe(201);
  await page.request.post('/api/v1/auth/logout', { headers });
  const loginResponse = await page.request.post('/api/v1/auth/login', { headers, data: account });
  expect(loginResponse.ok()).toBeTruthy();
  await page.reload();
  const requests: string[] = [];
  page.on('request', (request) => {
    if (request.url().includes('/agent/metadata-review/')) requests.push(request.url());
  });
  await section(page, '通知中心');
  const inbox = page.getByRole('region', { name: '通知中心', exact: true });
  const result = page.waitForResponse('**/api/v1/agent/drafts?*');
  await inbox.getByRole('button', { name: '个人草案', exact: true }).click();
  expect((await result).ok()).toBe(true);
  await expect(inbox).toBeHidden();
  await expect(page.getByRole('heading', { name: '个人草案', exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '整理台', exact: true })).toHaveCount(0);
  await expect(page.getByRole('tablist', { name: '整理台', exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '管理中心', exact: true })).toHaveCount(0);
  const drafts = page.getByRole('region', { name: '资料核对' });
  await expect(drafts).toContainText('暂无待确认的建议');
  await expect(drafts.getByRole('alert')).toHaveCount(0);
  expect(requests).toEqual([]);
});
