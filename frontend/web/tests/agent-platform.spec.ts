import {
  answerConfirmation,
  confirmWithKeyboard,
  installControlledAccountEvents,
  inspectOptions,
  expectSelectArrow,
  chooseOption,
  captureThemes,
  expectInstantFormFocus,
  section,
  manageTab,
  simulateClipboardFallback,
  test,
} from './helpers';
import { expect, type Page } from '@playwright/test';
import { login, readingModel } from './helpers';
const now = '2026-10-17T09:00:00Z';

const list = (items: unknown[], extra = {}) => ({
  items,
  total: items.length,
  limit: 100,
  offset: 0,
  ...extra,
});

test('从离线音乐进入助手，历史返回时输入框与模型不换位', async ({ page }) => {
  await fixture(page);
  await login(page);
  const history = [{ id: 'entry', title: '测试对话', created_at: now, updated_at: now }];
  const measure = () =>
    page.evaluate(() => {
      const edges = (selector: string) => {
        const rect = document.querySelector(selector)?.getBoundingClientRect();
        return rect && [rect.left, rect.top, rect.right, rect.bottom];
      };
      return {
        frame: edges('.assistant-workspace'),
        composer: edges('.assistant-composer'),
        model: edges('.assistant-workspace .ws-select'),
        refresh: edges('.assistant-page .workspace-refresh'),
      };
    });
  for (const items of [history, []]) {
    await section(page, '离线保存');
    const response = page.waitForRequest('**/api/v1/agent/conversations?*');
    let release!: () => void;
    const gate = new Promise<void>((resolve) => (release = resolve));
    await page.route(
      '**/api/v1/agent/conversations?*',
      async (route) => {
        await gate;
        await route.fulfill({ json: list(items) });
      },
      { times: 1 },
    );
    await section(page, 'AI 助手');
    await response;
    await expect(page.locator('.assistant-workspace')).toBeVisible();
    const pending = await measure();
    release();
    await expect(page.locator('.assistant-composer textarea')).toBeEnabled();
    await expect(page.locator('#assistant-history')).toHaveCount(items.length);
    await expect(page.locator('.assistant-page .workspace-refresh')).toBeEnabled();
    const ready = await measure();
    expect(pending.frame).toEqual(ready.frame);
    for (const key of ['composer', 'model', 'refresh'] as const) {
      if (pending[key]) expect(pending[key]).toEqual(ready[key]);
    }
  }
});

test('历史逐条改名和删除，失败保留对话，删除其他历史不影响当前会话', async ({ page }, info) => {
  await fixture(page);
  let history = ['a', 'b'].map((id) => ({
    id: `history-${id}`,
    title: id === 'a' ? '旧名字' : '另一段对话',
    connection_id: null,
    created_at: now,
    updated_at: now,
    messages: [{ id: `message-${id}`, role: 'user', content: `保留内容 ${id}`, created_at: now }],
    runs: [],
  }));
  let renamed: unknown = null,
    deletes: string[] = [],
    rejectDelete = true;
  await page.route('**/api/v1/agent/conversations?*', (route) =>
    route.fulfill({ json: list(history) }),
  );
  await page.route('**/api/v1/agent/conversations/history-*', (route) => {
    const id = new URL(route.request().url()).pathname.split('/').pop();
    const item = history.find((entry) => entry.id === id)!;
    if (route.request().method() === 'PATCH') {
      renamed = route.request().postDataJSON();
      item.title = (renamed as { title: string }).title;
    }
    if (route.request().method() === 'DELETE') {
      deletes.push(id!);
      if (rejectDelete) {
        rejectDelete = false;
        return route.fulfill({ status: 409, json: { detail: 'conversation_busy' } });
      }
      history = history.filter((entry) => entry.id !== id);
      return route.fulfill({ json: { ok: true } });
    }
    return route.fulfill({ json: item });
  });
  await login(page);
  await section(page, 'AI 助手');
  const panel = page.getByRole('region', { name: '撒野助手' });
  await panel.getByRole('button', { name: '另一段对话', exact: true }).click();
  await expect(panel).toContainText('保留内容 b');
  await panel.getByRole('button', { name: '旧名字的更多操作', exact: true }).click();
  await page.getByRole('menuitem', { name: '改名', exact: true }).click();
  const renameDialog = page.getByRole('dialog', { name: '对话改名', exact: true });
  await renameDialog.getByLabel('对话名称').fill('   ');
  await expect(renameDialog.getByRole('button', { name: '保存', exact: true })).toBeDisabled();
  await renameDialog.getByLabel('对话名称').fill('  夜晚的摇滚歌单  ');
  await renameDialog.getByRole('button', { name: '保存', exact: true }).click();
  await expect(renameDialog).not.toBeVisible();
  expect(renamed).toEqual({ title: '夜晚的摇滚歌单' });
  await expect(panel.getByRole('button', { name: '夜晚的摇滚歌单', exact: true })).toBeVisible();
  await expect(panel).toContainText('保留内容 b');
  const remove = panel.getByRole('button', { name: '夜晚的摇滚歌单的更多操作', exact: true });
  await remove.click();
  await page.getByRole('menuitem', { name: '删除', exact: true }).click();
  const deleteDialog = page.getByRole('dialog', { name: '删除对话', exact: true });
  await expect(deleteDialog).toContainText('已有草案和歌单会保留');
  await page.screenshot({
    path: `../../artifacts/041-verification/history-delete-${info.project.name}.png`,
    fullPage: true,
  });
  await deleteDialog.getByRole('button', { name: '取消', exact: true }).click();
  expect(deletes).toEqual([]);
  await remove.click();
  await page.getByRole('menuitem', { name: '删除', exact: true }).click();
  await deleteDialog.getByRole('button', { name: '删除', exact: true }).click();
  await expect(deleteDialog.getByRole('alert')).toContainText('正在生成回复');
  await deleteDialog.getByRole('button', { name: '删除', exact: true }).click();
  await expect(deleteDialog).not.toBeVisible();
  await expect(panel.getByRole('button', { name: '夜晚的摇滚歌单', exact: true })).toHaveCount(0);
  await expect(panel).toContainText('保留内容 b');
  await panel.getByRole('button', { name: '收起最近对话' }).click();
  await panel.getByRole('button', { name: '当前对话的更多操作' }).click();
  await page.getByRole('menuitem', { name: '删除', exact: true }).click();
  await expect(deleteDialog).toContainText('另一段对话');
  await deleteDialog.getByRole('button', { name: '删除', exact: true }).click();
  await expect(panel).not.toContainText('保留内容 b');
  await expect(panel.getByRole('heading', { name: '最近对话' })).toHaveCount(0);
  expect(deletes).toEqual(['history-a', 'history-a', 'history-b']);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});
async function fixture(page: Page) {
  await page.route('**/api/v1/agent/**', (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith('/connections'))
      return route.fulfill({
        json: list([{ id: 'fixture', enabled: true, name: '测试模型', model: 'test' }]),
      });
    if (url.pathname.endsWith('/notifications'))
      return route.fulfill({
        json: list([], { next_cursor: '0', high_watermark: 0, unread_count: 0 }),
      });
    if (url.pathname.endsWith('/access')) return route.continue();
    if (url.pathname.endsWith('/notification-preferences'))
      return route.fulfill({
        json: {
          telegram_enabled: false,
          event_types: [],
          min_severity: 'info',
          quiet_start: null,
          quiet_end: null,
          timezone: 'Asia/Shanghai',
        },
      });
    return route.fulfill({ json: list([]) });
  });
}

test('通知跨页、已读补拉、快照批量已读与待确认跳转', async ({ page }, info) => {
  await fixture(page);
  let readPosts = 0,
    readAll: any = null,
    version = 1;
  const notices = Array.from({ length: 107 }, (_, i) => ({
    id: `notice-${i}`,
    event_id: `event-${i}`,
    event_type: 'draft.created',
    title: `待确认草案 ${i}`,
    summary: '已找到资料依据，尚未应用。',
    severity: 'info',
    task_id: null,
    draft_id: 'draft-one',
    trace_id: 'trace-notify-040',
    created_at: new Date(Date.parse(now) + i * 1000).toISOString(),
    read_at: null as string | null,
    version: 1,
    detail_route: null,
  }));
  const draft = {
    id: 'draft-one',
    can_apply: true,
    kind: 'playlist',
    title: '轻摇滚候选',
    payload: { name: '轻摇滚候选', track_ids: [] },
    evidence: [{ source: '本地规则', summary: '来自真实曲库候选' }],
    status: 'pending',
    version: 1,
    approved_version: null,
    created_at: now,
    updated_at: now,
    result: null,
  };
  await page.route('**/api/v1/agent/drafts/draft-one', (r) => r.fulfill({ json: draft }));
  await page.route('**/api/v1/agent/notifications?*', (r) => {
    const q = new URL(r.request().url()).searchParams;
    const offset = Number(q.get('offset') || 0);
    const changed = notices
      .filter((n) => n.version > Number(q.get('cursor')))
      .sort((a, b) => a.version - b.version);
    const page = q.has('cursor') ? changed.slice(0, 100) : notices.slice(offset, offset + 100);
    return r.fulfill({
      json: list(page, {
        total: notices.length,
        limit: 100,
        offset,
        next_cursor: String(
          q.has('cursor') && page.length === 100 ? page.at(-1)!.version : version,
        ),
        high_watermark: 107,
        unread_count: notices.filter((n) => !n.read_at).length,
      }),
    });
  });
  await page.route('**/api/v1/agent/notifications/read', async (r) => {
    readPosts++;
    const ids = r.request().postDataJSON().ids;
    for (const n of notices)
      if (ids.includes(n.id)) {
        n.read_at = now;
        n.version = ++version;
      }
    return r.fulfill({ json: {} });
  });
  await page.route('**/api/v1/agent/notifications/read-all', async (r) => {
    readAll = r.request().postDataJSON();
    for (const n of notices) {
      n.read_at = now;
      n.version = ++version;
    }
    return r.fulfill({ json: {} });
  });
  await login(page);
  await section(page, '通知中心');
  const panel = page.getByRole('region', { name: '通知中心', exact: true });
  await expect(panel.getByRole('heading', { name: /待确认草案 / })).toHaveCount(107);
  expect(readPosts).toBe(0);
  await panel.getByRole('button', { name: '标为已读 待确认草案 0', exact: true }).click();
  await expect(panel.getByRole('button', { name: '未读 · 106', exact: true })).toBeVisible();
  expect(readPosts).toBe(1);
  await panel.getByRole('button', { name: '将当前通知标为已读', exact: true }).click();
  await expect.poll(() => readAll).toEqual({ high_watermark: 107 });
  await expect(panel.getByRole('heading', { name: /待确认草案 / })).toHaveCount(0);
  await panel.getByRole('button', { name: '已读记录', exact: true }).click();
  await expect(panel.getByRole('heading', { name: /待确认草案 / })).toHaveCount(107);
  expect(readPosts).toBe(1);
  await panel.getByRole('button', { name: '查看草案', exact: true }).first().click();
  await expect(page.getByRole('region', { name: '资料核对' })).toContainText('轻摇滚候选');
  await page.screenshot({
    path: `../../artifacts/agent-drafts-${info.project.name}.png`,
    fullPage: true,
  });
});

test('草案接受即应用，网络重试沿用幂等键且保留诊断编号', async ({ page }) => {
  await fixture(page);
  let draft: any = {
    id: 'playlist-draft',
    can_apply: true,
    kind: 'playlist',
    title: '待确认歌单',
    payload: { name: '待确认歌单', track_ids: [] },
    evidence: [{ source: '本地曲库', summary: '真实曲目集合' }],
    status: 'pending',
    version: 2,
    approved_version: null,
    created_at: now,
    updated_at: now,
    result: null,
  };
  let approves = 0,
    applies: any[] = [];
  await page.route('**/api/v1/agent/drafts?*', (r) => r.fulfill({ json: list([draft]) }));
  await page.route('**/api/v1/agent/drafts/playlist-draft/approve', (r) => {
    approves++;
    return r.abort();
  });
  await page.route('**/api/v1/agent/drafts/playlist-draft/accept', (r) => {
    applies.push(r.request().postDataJSON());
    if (applies.length === 1)
      return r.fulfill({
        status: 503,
        headers: { 'X-Wildstring-Trace-Id': 'trace-apply-040' },
        json: { detail: 'temporary_unavailable' },
      });
    draft = { ...draft, status: 'applied', version: 4, result: { playlist_id: 'saved' } };
    return r.fulfill({ json: draft });
  });
  await login(page);
  await section(page, '待审 AI 草案');
  await page.getByRole('button', { name: '查看草案 待确认歌单', exact: true }).click();
  await page.getByRole('button', { name: '接受并应用', exact: true }).click();
  expect(approves).toBe(0);
  const copy = page.getByRole('alert').getByRole('button', { name: '复制诊断编号' });
  await expect(copy).toBeVisible();
  await expect(page.getByRole('alert')).not.toContainText('trace-apply-040');
  await page.getByRole('button', { name: '接受并应用', exact: true }).click();
  await expect(page.getByRole('article', { name: '草案详情' })).toContainText('歌单已保存');
  await expect(copy).toHaveCount(0);
  expect(applies[1].idempotency_key).toBe(applies[0].idempotency_key);
});

test('草案处理后自动已读且通知展示最新状态标签', async ({ page }, info) => {
  await fixture(page);
  let draftOne: any = {
    id: 'draft-notice-accept',
    can_apply: true,
    kind: 'playlist',
    title: '自动已读歌单草案',
    payload: { name: '自动已读歌单草案', track_ids: [] },
    evidence: [{ source: '本地规则', summary: '测试自动已读与状态标签' }],
    status: 'pending',
    version: 1,
    approved_version: null,
    created_at: now,
    updated_at: now,
    result: null,
  };
  let draftTwo: any = {
    id: 'draft-notice-reject',
    can_apply: true,
    kind: 'playlist',
    title: '待拒绝歌单草案',
    payload: { name: '待拒绝歌单草案', track_ids: [] },
    evidence: [{ source: '本地规则', summary: '测试拒绝草案自动已读' }],
    status: 'pending',
    version: 1,
    approved_version: null,
    created_at: now,
    updated_at: now,
    result: null,
  };
  let version = 2;
  const notices: any[] = [
    {
      id: 'notice-accept-pending',
      event_id: 'event-accept-pending',
      event_type: 'draft.pending',
      title: '草案待确认',
      summary: draftOne.title,
      severity: 'info',
      task_id: null,
      draft_id: draftOne.id,
      draft_status: 'pending',
      trace_id: 'trace-notice-accept-01',
      created_at: '2026-10-17T09:02:00Z',
      read_at: null,
      version: 1,
      detail_route: `drafts/${draftOne.id}`,
      actions: [],
    },
    {
      id: 'notice-reject-pending',
      event_id: 'event-reject-pending',
      event_type: 'draft.pending',
      title: '草案待确认',
      summary: draftTwo.title,
      severity: 'info',
      task_id: null,
      draft_id: draftTwo.id,
      draft_status: 'pending',
      trace_id: 'trace-notice-reject-01',
      created_at: '2026-10-17T09:01:00Z',
      read_at: null,
      version: 2,
      detail_route: `drafts/${draftTwo.id}`,
      actions: [],
    },
  ];
  await page.route('**/api/v1/agent/drafts?*', (r) =>
    r.fulfill({
      json: list([draftOne, draftTwo].filter((d) => d.status === 'pending')),
    }),
  );
  await page.route('**/api/v1/agent/drafts/*', async (r) => {
    const pathname = new URL(r.request().url()).pathname;
    if (pathname.endsWith(`/${draftOne.id}`)) return r.fulfill({ json: draftOne });
    if (pathname.endsWith(`/${draftTwo.id}`)) return r.fulfill({ json: draftTwo });
    return r.continue();
  });
  await page.route(`**/api/v1/agent/drafts/${draftOne.id}/accept`, (r) => {
    draftOne = {
      ...draftOne,
      status: 'applied',
      version: 2,
      result: { playlist_id: 'saved-one' },
    };
    notices[0] = {
      ...notices[0],
      read_at: now,
      draft_status: 'applied',
      version: ++version,
    };
    notices.unshift({
      id: 'notice-accept-applied',
      event_id: 'event-accept-applied',
      event_type: 'draft.applied',
      title: '草案已应用',
      summary: draftOne.title,
      severity: 'info',
      task_id: null,
      draft_id: draftOne.id,
      draft_status: 'applied',
      trace_id: 'trace-notice-accept-01',
      created_at: '2026-10-17T09:03:00Z',
      read_at: now,
      version: ++version,
      detail_route: `drafts/${draftOne.id}`,
      actions: [],
    });
    return r.fulfill({ json: draftOne });
  });
  await page.route(`**/api/v1/agent/drafts/${draftTwo.id}/reject`, (r) => {
    draftTwo = { ...draftTwo, status: 'rejected', version: 2 };
    notices[2] = {
      ...notices[2],
      read_at: now,
      draft_status: 'rejected',
      version: ++version,
    };
    return r.fulfill({ json: draftTwo });
  });
  await page.route('**/api/v1/agent/notifications?*', (r) => {
    const q = new URL(r.request().url()).searchParams;
    const cursor = q.get('cursor');
    const items = cursor ? notices.filter((n) => n.version > Number(cursor)) : notices;
    return r.fulfill({
      json: list(items, {
        next_cursor: String(version),
        high_watermark: version,
        unread_count: notices.filter((n) => !n.read_at).length,
      }),
    });
  });

  if (info.project.name === 'desktop') {
    await page.setViewportSize({ width: 1360, height: 900 });
  }
  await login(page);
  await section(page, '通知中心');
  const panel = page.getByRole('region', { name: '通知中心', exact: true });
  await expect(panel.getByRole('button', { name: '未读 · 2', exact: true })).toBeVisible();
  await expect(panel.locator('.notification-status.state-pending')).toHaveCount(2);
  if (info.project.name === 'desktop') {
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await panel.screenshot({
        path: `../../artifacts/fix-visual/notifications-unread-${theme}.png`,
      });
    }
    await page.emulateMedia({ colorScheme: 'light' });
  }
  await panel.getByRole('button', { name: '查看草案', exact: true }).first().click();
  await page.getByRole('button', { name: '接受并应用', exact: true }).click();
  await expect(page.getByRole('article', { name: '草案详情' })).toContainText('待拒绝歌单草案');
  await expect(page.locator('.notification-corner-count')).toHaveText('1');

  await page.getByRole('button', { name: '拒绝草案', exact: true }).click();
  await expect(page.locator('.notification-corner-count')).toHaveCount(0);
  await section(page, '通知中心');
  await expect(panel.getByRole('button', { name: '未读 · 0', exact: true })).toBeVisible();
  await panel.getByRole('button', { name: '已读记录', exact: true }).click();
  await expect(panel.locator('.notification-status.state-applied')).toHaveCount(2);
  await expect(panel.locator('.notification-status.state-rejected')).toHaveCount(1);
  if (info.project.name === 'desktop') {
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await panel.screenshot({
        path: `../../artifacts/fix-visual/notifications-read-${theme}.png`,
      });
    }
  }
});

test('旧服务端不支持新接口时明确降级，通知不误报成功', async ({ page }) => {
  await page.route('**/api/v1/agent/**', (r) =>
    r.fulfill({ status: 404, json: { detail: 'not_found' } }),
  );
  await login(page);
  await section(page, '通知中心');
  await expect(page.getByRole('region', { name: '通知中心' })).toContainText(
    '当前服务端尚未提供这项功能',
  );
  await expect(
    page.locator('.sidebar').getByRole('button', { name: 'AI 助手', exact: true }),
  ).toHaveCount(0);
  await section(page, '歌曲');
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
});

test('多轮助手保留中文组合输入，失败不丢草稿，成功展示回答与草案', async ({ page }, info) => {
  await fixture(page);
  await page.clock.install();
  let conversation: any = { id: 'chat-one', title: '中文找歌', messages: [], runs: [] },
    fail = true;
  let finishSend!: () => void;
  const sending = new Promise<void>((resolve) => {
    finishSend = resolve;
  });
  let submitted: string[] = [];
  await page.route('**/api/v1/agent/conversations', (r) => r.fulfill({ json: conversation }));
  await page.route('**/api/v1/agent/drafts/draft-one', (r) =>
    r.fulfill({
      json: {
        id: 'draft-one',
        can_apply: true,
        kind: 'playlist',
        title: '中文找歌',
        payload: { track_ids: [] },
        evidence: [],
        status: 'pending',
        version: 1,
      },
    }),
  );
  await page.route('**/api/v1/agent/conversations/chat-one', (r) =>
    r.fulfill({ json: conversation }),
  );
  await page.route('**/api/v1/agent/conversations/chat-one/messages', async (r) => {
    const content = r.request().postDataJSON().content;
    submitted.push(content);
    if (submitted.length === 1) {
      return r.fulfill({
        status: 403,
        headers: { 'X-Wildstring-Trace-Id': 'trace-denied-040' },
        json: { detail: 'admin_required' },
      });
    }
    if (fail) {
      fail = false;
      return r.fulfill({
        status: 502,
        headers: { 'X-Wildstring-Trace-Id': 'trace-chat-040' },
        json: { detail: 'ai_connection_failed' },
      });
    }
    await sending;
    conversation = {
      ...conversation,
      messages: [
        { id: 'u', role: 'user', content, created_at: now },
        {
          id: 'a',
          role: 'assistant',
          content: '找到了真实曲库候选，先核对歌单草案。',
          created_at: now,
        },
      ],
      runs: [
        {
          id: 'run',
          status: 'succeeded',
          connection_id: null,
          error_code: null,
          tool_calls: [],
          draft_ids: ['draft-one'],
          trace_id: 'trace-local-040',
        },
      ],
    };
    return r.fulfill({ json: conversation });
  });
  await login(page);
  await section(page, 'AI 助手');
  const box = page.getByRole('textbox', { name: '给助手的消息' });
  await box.fill('找出许嵩的歌曲，先生成草案');
  await box.dispatchEvent('compositionstart');
  await box.press('Enter');
  await box.dispatchEvent('compositionend');
  expect(submitted).toHaveLength(0);
  await box.press('Enter');
  const failure = page.getByRole('alert');
  await expect(failure).toContainText('管理员权限');
  await expect(failure).not.toContainText('trace-denied-040');
  await expect(failure.getByRole('button')).toHaveCount(0);
  await expect(page.getByText(/正在查找依据|连接中断时/)).toHaveCount(0);
  await expect(box).toHaveValue(/找出许嵩/);
  await captureThemes(page, failure, info, 'chat-permission');
  await box.press('Enter');
  await expect(failure.getByRole('button', { name: '复制诊断编号' })).toBeVisible();
  await expect(failure).not.toContainText('trace-chat-040');
  await captureThemes(page, failure, info, 'chat-technical');
  await expect(box).toHaveValue(/找出许嵩/);
  const request = page.waitForRequest('**/api/v1/agent/conversations/chat-one/messages');
  await page.getByRole('button', { name: '发送', exact: true }).click();
  await request;
  await page.clock.fastForward(21_000);
  await expect(box).toBeDisabled();
  finishSend();
  await expect(page.getByRole('region', { name: '撒野助手' })).toContainText(
    '找到了真实曲库候选，先核对歌单草案。',
  );
  await expect(page.getByRole('button', { name: '查看草案与应用结果' })).toBeVisible();
  await expect(box).toHaveValue('');
  await page.screenshot({
    path: `../../artifacts/agent-chat-${info.project.name}.png`,
    fullPage: true,
  });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('外部推送经真实后端新增吱与 Webhook，长地址不会撑开操作，松手取消删除', async ({
  page,
}, info) => {
  await login(page);
  await section(page, '助手设置');
  await page.getByRole('button', { name: '外部推送', exact: true }).click();
  const content = page.locator('.settings-content .workspace-page');
  const cards = content.locator(':scope > .management-card');
  await expect(cards.getByRole('heading')).toHaveText([
    '外部推送渠道',
    '通知订阅',
    '免打扰静默时间',
    '投递记录',
  ]);
  await expect(cards.locator('.management-card,details')).toHaveCount(0);
  const add = page.getByRole('button', { name: '添加渠道' });
  const dialog = page.getByRole('dialog', { name: '添加渠道' });
  const name = dialog.getByLabel('渠道名称');
  const save = dialog.getByRole('button', { name: '保存渠道' });
  const channels = page.getByRole('region', { name: '外部推送渠道' });
  await add.click();
  await expect(dialog.getByLabel('服务器地址')).toHaveValue('https://push.qingmuhy.com');
  await name.fill('随身设备');
  await dialog.getByLabel('设备 Key 或 Topic').fill('topic_synthetic');
  await dialog.getByLabel('AES-256-GCM', { exact: false }).fill('synthetic-key');
  await dialog.getByLabel('分组（可选）').fill('播客');
  await chooseOption(dialog.getByRole('combobox', { name: '代理模式' }), 'direct');
  await save.click();
  await expect(dialog).toBeHidden();
  await expect(add).toBeFocused();
  const device = channels.getByRole('article', { name: '随身设备' });
  await expect(device).toContainText('push.qingmuhy.com · E2EE · 直接连接');
  const toggle = device.getByRole('switch');
  await toggle.click();
  await expect(toggle).not.toBeChecked();
  await expect(device.getByRole('button', { name: '测试' })).toBeDisabled();

  await page.setViewportSize({ width: 820, height: 550 });
  await add.click();
  await dialog.getByLabel('设备 Key 或 Topic').fill('unsubmitted-topic');
  await dialog.getByRole('tab', { name: 'Webhook' }).click();
  const longName = '夜间巡检'.repeat(25);
  const host = 'service-'.repeat(7) + '.' + 'internal'.repeat(7) + '.example.org';
  const url = 'https://' + host + '/' + 'example'.repeat(140);
  await name.fill(longName);
  await dialog.getByLabel('Webhook URL').fill(url);
  await dialog.getByLabel('签名密钥', { exact: false }).fill('synthetic-secret');
  await dialog.getByLabel('Bearer Token', { exact: false }).fill('synthetic-token');
  await page.keyboard.press('Escape');
  await answerConfirmation(page, '取消');
  await expect(dialog.getByLabel('Webhook URL')).toHaveValue(url);
  const body = dialog.locator('.ws-modal-body');
  await body.hover();
  await page.mouse.wheel(0, 650);
  await expect.poll(() => body.evaluate((node) => node.scrollTop)).toBeGreaterThan(0);
  await expect(save).toBeInViewport();
  await expect(dialog.getByRole('heading')).toBeInViewport();
  await page.mouse.wheel(0, -650);
  await expect.poll(() => body.evaluate((node) => node.scrollTop)).toBe(0);
  const request = page.waitForRequest(
    (r) => r.method() === 'POST' && r.url().endsWith('/agent/notification-targets'),
  );
  await save.click();
  expect((await request).postDataJSON()).toEqual({
    name: longName,
    kind: 'webhook',
    webhook_url: url,
    secret: 'synthetic-secret',
    bearer_token: 'synthetic-token',
    proxy_mode: 'inherit',
  });
  await expect(dialog).toBeHidden();
  const hook = channels.getByRole('article', { name: longName });
  await expect(hook).toContainText(host);
  await expect(hook.getByRole('switch')).toBeChecked();
  await expect(channels).not.toContainText('synthetic-');
  await page.clock.install({ time: new Date(2026, 0, 1) });
  await page.clock.pauseAt(new Date(2026, 0, 1, 0, 0, 1));
  const remove = hook.getByRole('button', { name: '按住删除' });
  for (const width of [1360, 820]) {
    await page.setViewportSize({ width, height: 1800 });
    await captureThemes(page, content, info, 'push-' + width);
    expect(
      await cards.evaluateAll((nodes) =>
        nodes.every(
          (node) =>
            node.clientWidth >= node.scrollWidth &&
            parseFloat(getComputedStyle(node).borderRadius) > 0,
        ),
      ),
    ).toBe(true);

    for (const colorScheme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme });
      await remove.hover();
      await page.mouse.down();
      await expect(remove).toHaveAttribute('data-holding', 'true');
      await expect
        .poll(() =>
          remove.evaluate((button) => {
            const progress = new DOMMatrix(getComputedStyle(button, '::after').transform).a;
            return progress >= 0.25 && progress < 1;
          }),
        )
        .toBe(true);
      await channels.screenshot({ path: info.outputPath(`push-hold-${width}-${colorScheme}.png`) });
      await page.mouse.up();
      await expect(remove).not.toHaveAttribute('data-holding', 'true');
    }
  }
  await page.clock.fastForward(1300);
  await page.clock.resume();
  await expect(hook).toBeVisible();
  await remove.hover();
  await page.mouse.down();
  await expect(hook).toHaveCount(0);
  await page.mouse.up();
  await confirmWithKeyboard(device.getByRole('button', { name: '按住删除' }));
  await expect(device).toHaveCount(0);
});

test('Telegram 目标需显式验证，未验证无测试入口，未知投递先确认', async ({ page }, info) => {
  await fixture(page);
  let targets: any[] = [],
    verifySends = 0,
    testSends = 0,
    retries = 0;
  await page.route('**/api/v1/agent/notification-targets?*', (r) =>
    r.fulfill({ json: list(targets) }),
  );
  await page.route('**/api/v1/agent/notification-targets', (r) => {
    expect(r.request().postDataJSON()).toEqual({
      kind: 'telegram',
      name: '私人结果',
      enabled: false,
      bot_token: '12345:synthetic-private-bot-token',
      chat_id: '98765',
      topic_id: 123,
      proxy_mode: 'inherit',
    });
    targets = [
      {
        id: 'tg',
        name: '私人结果',
        kind: 'telegram',
        summary: '',
        proxy_mode: 'inherit',
        has_token: true,
        verified: false,
        enabled: false,
        version: 1,
        created_at: now,
      },
    ];
    return r.fulfill({ json: targets[0] });
  });
  await page.route('**/api/v1/agent/notification-targets/tg/verify-send', (r) => {
    verifySends++;
    return r.fulfill({ json: { sent: true } });
  });
  await page.route('**/api/v1/agent/notification-targets/tg/verify', (r) => {
    expect(r.request().postDataJSON()).toEqual({ code: '123456' });
    targets[0] = { ...targets[0], verified: true, enabled: true, version: 2 };
    return r.fulfill({ json: targets[0] });
  });
  await page.route('**/api/v1/agent/notification-targets/tg/test', (r) => {
    testSends++;
    return r.fulfill({ json: {} });
  });
  await page.route('**/api/v1/agent/deliveries?*', (r) =>
    r.fulfill({
      json: list([
        {
          id: 'unknown-delivery',
          target_id: 'retired',
          target_name: '已移除的工作频道',
          target_kind: 'webhook',
          event_id: 'event1',
          status: 'unknown',
          attempt: 1,
          next_attempt_at: now,
          error_code: 'timeout',
          message_id: null,
          trace_id: 'trace-delivery-040',
        },
      ]),
    }),
  );
  await page.route('**/api/v1/agent/deliveries/unknown-delivery/retry', (r) => {
    retries++;
    expect(r.request().postDataJSON()).toEqual({ acknowledge_unknown: true });
    return r.fulfill({ json: {} });
  });
  await login(page);
  await section(page, '助手设置');
  await page.getByRole('button', { name: '外部推送', exact: true }).click();
  await page.getByRole('button', { name: '添加渠道' }).click();
  await page.getByRole('tab', { name: 'Telegram' }).click();
  await page.getByLabel('渠道名称', { exact: true }).fill('私人结果');
  await page.getByLabel('Bot Token', { exact: true }).fill('12345:synthetic-private-bot-token');
  await page.getByLabel('Chat ID', { exact: true }).fill('98765');
  await page.getByLabel('Topic ID（可选）').fill('123');
  await page.getByRole('button', { name: '保存待验证渠道' }).click();
  await expect(page.getByRole('button', { name: '发送验证消息', exact: true })).toBeVisible();
  expect(verifySends).toBe(0);
  await expect(page.getByRole('button', { name: '测试', exact: true })).toHaveCount(0);
  await page.getByRole('button', { name: '发送验证消息', exact: true }).click();
  await expect.poll(() => verifySends).toBe(1);
  const dialog = page.getByRole('dialog', { name: '验证 Telegram 渠道' });
  await expect(dialog).toContainText('私人结果');
  await dialog.getByLabel('验证码', { exact: true }).fill('123456');
  await page.getByRole('button', { name: '确认验证码', exact: true }).click();
  await page.getByRole('button', { name: '测试', exact: true }).click();
  await expect.poll(() => testSends).toBe(1);
  const history = page.getByRole('region', { name: '投递记录' });
  await expect(history).toContainText('已移除的工作频道');
  await expect(history).toContainText('计划投递');
  await expect(history).toContainText('timeout');
  await expect(history.locator('.workspace-badge').filter({ hasText: 'Webhook' })).toBeVisible();
  const retry = history.getByRole('button', { name: '重试投递' });
  await retry.click();
  await answerConfirmation(page, '取消');
  expect(retries).toBe(0);
  await retry.click();
  await answerConfirmation(page, '确认');
  await expect.poll(() => retries).toBe(1);
  expect(await page.getByRole('region', { name: '外部推送渠道' }).textContent()).not.toContain(
    'synthetic-private-bot-token',
  );
  await page.screenshot({
    path: `../../artifacts/agent-telegram-${info.project.name}.png`,
    fullPage: true,
  });
});

test('场景默认模型仅可选已启用连接，过期修改须重新加载', async ({ page }) => {
  await fixture(page);
  const items = [
    { id: 'live', name: '共享模型', model: 'text', enabled: true },
    { id: 'off', name: '已停用', model: 'old', enabled: false },
  ];
  await page.route('**/api/v1/agent/connections?*', (r) => r.fulfill({ json: list(items) }));
  let roles = { chat: null as string | null, deep: null, vision: null, version: 1 };
  await page.route('**/api/v1/agent/model-roles', (r) => {
    if (r.request().method() === 'GET') return r.fulfill({ json: roles });
    const data = r.request().postDataJSON();
    if (data.version !== roles.version)
      return r.fulfill({ status: 409, json: { detail: 'ai_model_roles_version_conflict' } });
    roles = { ...data, version: roles.version + 1 };
    return r.fulfill({ json: roles });
  });
  await login(page);
  await manageTab(page, 'AI 服务');
  const panel = page.getByRole('region', { name: '场景默认模型' });
  const chat = panel.getByRole('combobox', { name: '日常对话与歌单' });
  await expect(panel.getByRole('combobox')).toHaveCount(3);
  await inspectOptions(chat, async (items) => {
    await expect(items).toHaveCount(2);
    await expect(items.filter({ hasText: '已停用' })).toHaveCount(0);
  });
  await chooseOption(chat, 'live');
  await expect(chat).toHaveAttribute('data-value', 'live');
  expect(roles).toEqual({ chat: 'live', deep: null, vision: null, version: 2 });
  roles = { ...roles, version: 3, chat: null };
  await chooseOption(chat, 'auto');
  await expect(panel.getByRole('alert')).toContainText('场景默认模型已变更');
  await panel.getByRole('button', { name: '刷新' }).click();
  await expect(chat).toHaveAttribute('data-value', 'auto');
});

test('连接编辑仅发送允许字段，MCP 凭据只显示一次且可撤销', async ({ page }, info) => {
  await fixture(page);
  let connection: any = {
    id: 'model-test',
    name: '服务模型',
    direct_connection: false,
    base_url: 'https://model.example/v1',
    model: 'test-model',
    timeout: 30,
    shared: false,
    background_allowed: false,
    daily_call_budget: 100,
    enabled: true,
    has_api_key: true,
    version: 2,
    capabilities: { text: true, tools: false, tested_at: now },
    created_at: now,
  };
  let edited: any = null,
    credential: any = null;
  await page.route('**/api/v1/agent/connections?*', (r) => r.fulfill({ json: list([connection]) }));
  await page.route('**/api/v1/agent/connections/model-test', (r) => {
    edited = r.request().postDataJSON();
    connection = { ...connection, ...edited, version: 3 };
    return r.fulfill({ json: connection });
  });
  await page.route('**/api/v1/agent/credentials?*', (r) =>
    r.fulfill({ json: list(credential ? [credential] : []) }),
  );
  await page.route('**/api/v1/agent/credentials', (r) => {
    credential = {
      id: 'credential',
      name: r.request().postDataJSON().name,
      scopes: r.request().postDataJSON().scopes,
      created_at: now,
      expires_at: now,
      revoked_at: null,
    };
    return r.fulfill({ json: { ...credential, token: 'ws_synthetic-once-only-secret' } });
  });
  await page.route('**/api/v1/agent/credentials/credential', (r) => {
    credential = { ...credential, revoked_at: now };
    return r.fulfill({ status: 204 });
  });
  await login(page);
  await manageTab(page, 'AI 服务');
  await page.getByRole('button', { name: '编辑连接', exact: true }).click();
  const advanced = page
    .getByRole('region', { name: '模型连接管理' })
    .getByRole('button', { name: '高级设置' });
  await advanced.click();
  const direct = page.getByRole('switch', { name: '强制直连' });
  await expect(direct).not.toBeChecked();
  await direct.click();
  await page.getByLabel('连接名称', { exact: true }).fill('重命名服务模型');
  await page.getByRole('button', { name: '保存连接修改', exact: true }).click();
  await expect.poll(() => edited?.name).toBe('重命名服务模型');
  expect(edited.version).toBe(2);
  expect(edited.direct_connection).toBe(true);
  expect(edited.reasoning_effort).toBe('auto');
  expect(edited.max_output_tokens).toBe(8192);
  await page.getByRole('button', { name: '编辑连接', exact: true }).click();
  await advanced.click();
  await expect(direct).toBeChecked();
  await captureThemes(page, direct.locator('xpath=ancestor::div[1]'), info, 'model-routing');
  expect(edited.id).toBeUndefined();
  expect(edited.capabilities).toBeUndefined();
  expect(edited.api_key).toBeUndefined();
  expect(edited.scope).toBeUndefined();
  await section(page, '助手设置');
  await expect(page.getByRole('region', { name: '模型连接管理' })).toHaveCount(0);
  await page.getByRole('button', { name: 'MCP 工具凭据', exact: true }).click();
  const notes = page.getByLabel('读取个人笔记');
  await expect(notes).not.toBeChecked();
  await notes.check();
  await expect(page.getByText(/外部客户端可搜索你的个人笔记/)).toBeVisible();
  const textScope = page.getByLabel('读取书籍正文');
  await expect(textScope).not.toBeChecked();
  await textScope.check();
  await expect(page.getByText(/整章原文/)).toBeVisible();
  await captureThemes(page, textScope.locator('xpath=ancestor::fieldset'), info, 'text-scope');
  await textScope.uncheck();
  await page.getByLabel('工具凭据名称', { exact: true }).fill('本机 Codex');
  await page.getByRole('button', { name: '生成工具凭据', exact: true }).click();
  await expect(page.getByRole('region', { name: 'MCP 工具凭据' })).toContainText(
    'ws_synthetic-once-only-secret',
  );
  expect(credential.scopes).toEqual(['library:read', 'notes:read']);
  await expect(notes).not.toBeChecked();
  const setup = page.getByRole('region', { name: '外部 AI 接入配置' });
  await setup.getByLabel('MCP 地址', { exact: true }).fill('https://music.example.test/base/mcp');
  await setup.getByText('用 ws 上传媒体与配置 Agent Skill').click();
  await expect(setup.getByRole('textbox', { name: 'ws 命令', exact: true })).toHaveValue(
    /ws --json auth status/,
  );
  await expect(setup.getByRole('textbox', { name: 'Agent Skill', exact: true })).toHaveValue(
    /upload_asset_id/,
  );
  await setup.getByText('查看配置与提示词', { exact: true }).click();
  for (const client of ['codex', 'cursor', 'antigravity', 'opencode', 'generic']) {
    await chooseOption(setup.getByRole('combobox', { name: 'AI 客户端', exact: true }), client);
    await expect(setup.getByLabel('AI 接入提示词', { exact: true })).toHaveValue(/保留其他 MCP/);
    expect(await setup.getByLabel('AI 接入提示词', { exact: true }).inputValue()).not.toContain(
      'ws_synthetic-once-only-secret',
    );
  }
  await setup.getByLabel('MCP 地址', { exact: true }).fill('http://192.168.1.2/mcp');
  await expect(setup.getByRole('alert')).toContainText('明确允许这条线路');
  await setup.getByRole('checkbox').check();
  await expect(setup.getByRole('button', { name: '复制 AI 接入提示词' })).toBeVisible();
  await page.getByRole('button', { name: '隐藏凭据', exact: true }).click();
  await expect(page.getByRole('region', { name: 'MCP 工具凭据' })).not.toContainText(
    'ws_synthetic-once-only-secret',
  );
  await page.getByRole('button', { name: '撤销凭据', exact: true }).click();
  await answerConfirmation(page, '确认');
  await expect(
    page.getByRole('region', { name: 'MCP 工具凭据' }).getByRole('status'),
  ).toContainText('凭据已撤销');
});

test('手动模型可巡检，定时计划仍要求自动使用授权', async ({ page }, info) => {
  await fixture(page);
  const manual = {
    id: 'manual',
    name: '手动巡检模型',
    model: 'synthetic',
    enabled: true,
    read_only: false,
    background_allowed: false,
  };
  const automatic = {
    ...manual,
    id: 'automatic',
    name: '自动巡检模型',
    background_allowed: true,
  };
  let readOnly = false;
  await page.route('**/api/v1/agent/connections?*', (r) =>
    r.fulfill({
      json: list([manual, automatic].map((model) => ({ ...model, read_only: readOnly }))),
    }),
  );
  let submitted: any = null;
  await page.route('**/api/v1/agent/tasks', (r) => {
    submitted = r.request().postDataJSON();
    return r.fulfill({ json: { id: 'task-manual' } });
  });
  await page.route('**/api/v1/agent/tasks/task-manual?*', (r) =>
    r.fulfill({
      json: { id: 'task-manual', status: 'queued', stage: 'queued', counts: { total: 2 } },
    }),
  );
  await login(page);
  await section(page, '曲库检查');
  await page.getByLabel('使用 AI 辅助检查', { exact: true }).check();
  const submit = page.getByRole('button', { name: '开始 AI 辅助检查', exact: true });
  await expect(submit).toBeDisabled();
  await expect(page.getByText('请选择用于本次检查的 AI 连接。', { exact: true })).toBeVisible();
  await chooseOption(page.getByRole('combobox', { name: '检查模型连接', exact: true }), 'manual');
  await expect(submit).toBeEnabled();
  await page.screenshot({ path: info.outputPath('manual-ai-inspection.png'), fullPage: true });
  await submit.click();
  await expect
    .poll(() => submitted)
    .toEqual({
      scope: 'recent',
      max_tracks: 500,
      max_calls: 4,
      use_ai: true,
      connection_id: 'manual',
    });
  await page.getByRole('button', { name: '定时检查', exact: true }).click();
  const save = page.getByRole('button', { name: '保存关闭的计划', exact: true });
  await expect(save).toBeDisabled();
  await inspectOptions(page.getByRole('combobox', { name: '检查模型连接' }), async (options) => {
    await expect(options.and(page.locator('[data-value="legacy"]'))).toHaveCount(0);
  });
  await chooseOption(page.getByRole('combobox', { name: '检查模型连接' }), 'automatic');
  await expect(save).toBeEnabled();
  readOnly = true;
  await page.goto('/');
  await section(page, '曲库检查');
  await page.getByLabel('使用 AI 辅助检查', { exact: true }).check();
  await inspectOptions(page.getByRole('combobox', { name: '检查模型连接' }), async (options) => {
    await expect(options.and(page.locator('[data-value="manual"]'))).toHaveCount(0);
    await expect(options.and(page.locator('[data-value="automatic"]'))).toHaveCount(1);
  });
});

test('规则巡检不调用模型，计划默认关闭并通过完整版本参数启用', async ({ page }) => {
  await fixture(page);
  let submitted: any = null,
    changed: any = null,
    schedules: any[] = [];
  await page.route('**/api/v1/agent/tasks?*', (r) => r.fulfill({ json: list([]) }));
  await page.route('**/api/v1/agent/tasks', (r) => {
    submitted = r.request().postDataJSON();
    return r.fulfill({ json: { id: 'task' } });
  });
  const reads: number[] = [];
  await page.route('**/api/v1/agent/tasks/task?*', (r) => {
    const offset = Number(new URL(r.request().url()).searchParams.get('result_offset'));
    reads.push(offset);
    const full = submitted?.scope === 'library';
    const issue = new URL(r.request().url()).searchParams.get('issue');
    if (issue) expect(issue).toBe('missing_cover');
    return r.fulfill({
      json: {
        id: 'task',
        status: 'running',
        stage: 'rules',
        counts: { processed: full ? 50 : 1, total: full ? 75 : 2 },
        ...(issue
          ? {
              result_total: 42,
              results: [
                { track_id: 'fixture', title: offset ? '第二页检查结果' : '第一页检查结果' },
              ],
            }
          : { issue_groups: [{ code: 'missing_cover', count: full ? 42 : 1 }] }),
      },
    });
  });
  await page.route('**/api/v1/agent/schedules?*', (r) => r.fulfill({ json: list(schedules) }));
  await page.route('**/api/v1/agent/schedules', (r) => {
    const body = r.request().postDataJSON();
    expect(body.enabled).toBe(false);
    schedules = [{ id: 'schedule', ...body, version: 1, next_run_at: null }];
    return r.fulfill({ json: schedules[0] });
  });
  await page.route('**/api/v1/agent/schedules/schedule', (r) => {
    changed = r.request().postDataJSON();
    schedules[0] = { ...schedules[0], ...changed, version: 2 };
    return r.fulfill({ json: schedules[0] });
  });
  await login(page);
  await section(page, '曲库检查');
  await page.getByRole('button', { name: '开始检查', exact: true }).click();
  await expect
    .poll(() => submitted)
    .toEqual({ scope: 'recent', max_tracks: 500, max_calls: 0, use_ai: false });
  const scope = page.getByRole('combobox', { name: '检查范围', exact: true });
  await chooseOption(scope, 'library');
  await expect(page.getByLabel('检查歌曲上限', { exact: true })).toBeHidden();
  await page.getByRole('button', { name: '开始检查', exact: true }).click();
  await expect.poll(() => submitted).toEqual({ scope: 'library', max_calls: 0, use_ai: false });
  const detail = page.getByRole('article', { name: '检查任务详情' });
  await expect(detail).toContainText('已检查 50 / 75 首');
  const inspection = detail.getByRole('progressbar', { name: '歌曲检查进度' });
  await expect(inspection).toHaveAttribute('aria-valuemax', '75');
  await expect(inspection).toHaveAttribute('aria-valuenow', '50');
  const missingCover = detail.getByRole('button', { name: '缺少封面 42 首', exact: true });
  await expect(missingCover).toHaveAttribute('aria-expanded', 'false');
  await missingCover.click();
  await expect(detail).toContainText('第一页检查结果');
  await detail.getByRole('button', { name: '下一页', exact: true }).click();
  await expect(detail).toContainText('第二页检查结果');
  expect(reads).toContain(20);
  await page.getByRole('button', { name: '定时检查', exact: true }).click();
  await page.getByRole('button', { name: '保存关闭的计划', exact: true }).click();
  await expect(page.getByRole('button', { name: '开启计划', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '开启计划', exact: true }).click();
  await expect.poll(() => changed?.enabled).toBe(true);
  expect(changed).toMatchObject({
    name: '每日曲库检查',
    version: 1,
    interval_hours: 24,
    parameters: { use_ai: false },
  });
  expect(changed.id).toBeUndefined();
});

test('受控诊断保存采集设置、展开错误栈，临时调试最长15分钟', async ({ page }) => {
  await fixture(page);
  let queries: URLSearchParams[] = [],
    debug: any = null;
  let logSettings = { level: 'INFO', capture_stack: true };
  let failSave = true;
  await page.route('**/api/v1/manage/diagnostics/status', (r) =>
    r.fulfill({
      json: {
        version: '0.4.0',
        schema_version: 17,
        logging: {
          retention_days: 7,
          max_bytes: 209715200,
          degraded: false,
          debug_until: null,
          ...logSettings,
        },
        external_services: ['musicbrainz'],
        agent_available: true,
      },
    }),
  );
  await page.route('**/api/v1/manage/diagnostics/events?*', (r) => {
    queries.push(new URL(r.request().url()).searchParams);
    return r.fulfill({
      json: {
        items: [
          {
            id: 'event',
            time: now,
            level: 'ERROR',
            event: 'outbound.failed',
            trace_id: 'trace-log-040',
            service: 'musicbrainz',
            code: 'timeout',
            elapsed_ms: 1000,
            domain: 'musicbrainz.org',
            source: 'wildstring.outbound',
            exception_type: 'RuntimeError',
            line: 80,
            stack: {
              exceptions: [
                {
                  type: 'RuntimeError',
                  relation: 'raised',
                  frames: [{ module: 'wildstring.outbound', function: 'request', line: 120 }],
                  frames_truncated: false,
                },
                {
                  type: 'TimeoutError',
                  relation: 'cause',
                  frames: [{ module: 'http.client', function: 'connect', line: 90 }],
                  frames_truncated: false,
                },
              ],
              chain_truncated: false,
            },
          },
        ],
        next_cursor: null,
        debug_until: null,
        degraded: false,
      },
    });
  });
  await page.route('**/api/v1/manage/diagnostics/debug', (r) => {
    debug = r.request().postDataJSON();
    return r.fulfill({ json: { debug_until: now, module: debug.module } });
  });
  await page.route('**/api/v1/manage/diagnostics/settings', (r) => {
    expect(r.request().method()).toBe('PUT');
    if (failSave) {
      failSave = false;
      return r.fulfill({ status: 503, json: { detail: 'diagnostic_settings_unavailable' } });
    }
    logSettings = r.request().postDataJSON();
    return r.fulfill({ json: logSettings });
  });
  await login(page);
  if (await page.getByRole('combobox', { name: '浏览方式', exact: true }).isVisible())
    await chooseOption(page.getByRole('combobox', { name: '浏览方式', exact: true }), 'manage');
  else await page.getByRole('button', { name: '管理中心', exact: true }).click();
  await manageTab(page, '诊断');
  const panel = page.getByRole('region', { name: '系统诊断' });
  await expect(panel).toContainText('outbound.failed');
  await panel.getByText('查看错误栈', { exact: true }).click();
  await expect(panel).toContainText('wildstring.outbound.request:120');
  await expect(panel.getByRole('button', { name: /诊断编号.*trace-log-040/ })).toBeVisible();
  await expect(panel).toContainText('直接原因 · TimeoutError');
  const logging = panel.getByRole('region', { name: '日志设置' });
  const search = panel.getByRole('region', { name: '日志查询' });
  await expect(logging.getByRole('checkbox', { name: '记录诊断调用栈' })).toBeChecked();
  await expect(search.getByRole('button', { name: '查询日志' })).toBeVisible();
  await chooseOption(logging.getByRole('combobox', { name: '最低记录等级', exact: true }), 'ERROR');
  await panel.getByLabel('记录诊断调用栈', { exact: true }).uncheck();
  await panel.getByRole('button', { name: '保存日志设置', exact: true }).click();
  await expect(panel.getByRole('alert')).toBeVisible();
  await expect(panel.getByRole('combobox', { name: '最低记录等级', exact: true })).toHaveAttribute(
    'data-value',
    'ERROR',
  );
  await expect(panel.getByLabel('记录诊断调用栈', { exact: true })).not.toBeChecked();
  await panel.getByRole('button', { name: '保存日志设置', exact: true }).click();
  await expect(panel).toContainText('日志设置已保存并生效。');
  expect(logSettings).toEqual({ level: 'ERROR', capture_stack: false });
  await panel.getByRole('button', { name: '刷新', exact: true }).click();
  await expect(panel.getByRole('combobox', { name: '最低记录等级', exact: true })).toHaveAttribute(
    'data-value',
    'ERROR',
  );
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await panel.getByLabel('筛选诊断编号', { exact: true }).fill('trace-log-040');
  await panel.getByRole('button', { name: '查询日志', exact: true }).click();
  await expect.poll(() => queries.at(-1)?.get('trace_id')).toBe('trace-log-040');
  await panel.getByText('临时详细日志', { exact: true }).click();
  await panel.getByLabel('详细日志分钟数', { exact: true }).fill('16');
  await expect(panel.getByRole('button', { name: '开启临时详细日志', exact: true })).toBeDisabled();
  await panel.getByLabel('详细日志分钟数', { exact: true }).fill('5');
  await panel.getByRole('button', { name: '开启临时详细日志', exact: true }).click();
  await expect.poll(() => debug).toEqual({ minutes: 5, module: 'outbound' });
});

test('账号事件只刷新相关快照，断线恢复轮询，重连补齐检查、通知和接续', async ({ page }) => {
  await fixture(page);
  const stream = await installControlledAccountEvents(page);
  const reads = { tasks: 0, inbox: 0, handoff: 0 };
  await page.route('**/api/v1/agent/tasks?*', (route) => {
    reads.tasks++;
    return route.fulfill({ json: list([]) });
  });
  await page.route('**/api/v1/agent/notifications?*', (route) => {
    reads.inbox++;
    return route.fulfill({
      json: list([], { next_cursor: 'c', high_watermark: 0, unread_count: 0 }),
    });
  });
  await page.route('**/api/v1/playback/state', (route) => {
    reads.handoff++;
    return route.continue();
  });
  await page.clock.install();
  await login(page, { automaticSync: true });
  await stream('open');
  await section(page, '曲库检查');
  await expect(page.getByText('还没有检查记录。')).toBeVisible();
  await expect.poll(() => Object.values(reads).every((n) => n > 0)).toBe(true);
  const before = { ...reads };
  await stream('job.updated', { kind: 'music' });
  await page.clock.fastForward(300001);
  expect(reads).toEqual(before);
  await stream('job.updated', { kind: 'agent' });
  await stream('notification.created');
  await stream('handoff.updated', { kind: 'music', version: 2 });
  const counts = (n: number) => ({
    tasks: before.tasks + n,
    inbox: before.inbox + n,
    handoff: before.handoff + n,
  });
  await expect.poll(() => reads).toEqual(counts(1));
  await stream('drop');
  await page.clock.fastForward(300001);
  await expect.poll(() => reads).toEqual(counts(2));
  await stream('open');
  await expect.poll(() => reads).toEqual(counts(3));
  await page.clock.fastForward(300001);
  expect(reads).toEqual(counts(3));
});

test('通知游标过期自动完整补拉，隐藏页面停止定时请求，前台与恢复网络再同步', async ({ page }) => {
  await fixture(page);
  await page.clock.install();
  let reads = 0,
    fullReads = 0,
    expired = false;
  await page.route('**/api/v1/agent/notifications?*', (r) => {
    reads++;
    const q = new URL(r.request().url()).searchParams;
    if (!q.has('cursor')) fullReads++;
    if (q.has('cursor') && !expired) {
      expired = true;
      return r.fulfill({ status: 410, json: { detail: 'notification_cursor_expired' } });
    }
    return r.fulfill({
      json: list([], { next_cursor: 'valid-cursor', high_watermark: 0, unread_count: 0 }),
    });
  });
  await login(page);
  await section(page, '通知中心');
  const panel = page.getByRole('region', { name: '通知中心', exact: true });
  const refresh = panel.getByRole('button', { name: '刷新', exact: true });
  await expect.poll(() => reads).toBeGreaterThanOrEqual(2);
  await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect.poll(() => fullReads).toBe(2);
  // A route match only means the request started. Drain cursor and queued reads
  // before measuring whether hiding the page starts any additional requests.
  await expect(refresh).toBeEnabled();
  await page.evaluate(() => {
    Object.defineProperty(document, 'hidden', { configurable: true, value: true });
    document.dispatchEvent(new Event('visibilitychange'));
  });
  const before = reads;
  await page.clock.fastForward(300001);
  await page.evaluate(() => window.dispatchEvent(new Event('online')));
  expect(reads).toBe(before);
  await page.evaluate(() => {
    Object.defineProperty(document, 'hidden', { configurable: true, value: false });
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await expect.poll(() => reads).toBeGreaterThan(before);
  await expect(refresh).toBeEnabled();
  const after = reads;
  await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect.poll(() => reads).toBeGreaterThan(after);
});

test('巡检模型超限展示原因和失败阶段，历史 completed 不误示成功', async ({ page }, info) => {
  await fixture(page);
  const task = {
    id: 'limited-task',
    status: 'failed',
    stage: 'completed',
    parameters: { use_ai: true },
    counts: { processed: 134, issues: 0, failed: 0, skipped: 0, calls: 1 },
    error_code: 'ai_output_limit',
    created_at: now,
    updated_at: now,
    version: 1,
    results: [{ track_id: 'fixture', title: '合成测试曲', issues: [] }],
  };
  await page.route('**/api/v1/agent/tasks?*', (r) => r.fulfill({ json: list([task]) }));
  await page.route('**/api/v1/agent/tasks/limited-task?*', (r) => r.fulfill({ json: task }));
  await login(page);
  await section(page, '曲库检查');
  await page.getByRole('button', { name: '查看任务', exact: true }).click();
  const detail = page.getByRole('article', { name: '检查任务详情' });
  await expect(detail).toContainText('处理结束，未全部完成');
  await expect(detail).toContainText('模型达到输出 Token 上限');
  await expect(detail).toContainText('降低推理强度');
  await expect(detail.getByRole('button', { name: '从进度恢复', exact: true })).toBeVisible();
  await expect(detail).not.toContainText('ai_output_limit');
  await page.screenshot({
    path: `../../artifacts/051-verification/inspection-${info.project.name}.png`,
    fullPage: true,
  });
});

test('AI 巡检混合结果与草案入口可显示，旧计划编辑保留范围与版本', async ({ page }, info) => {
  await fixture(page);
  let changed: any = null;
  let schedule: any = {
    id: 'existing',
    name: '指定范围巡检',
    enabled: false,
    interval_hours: 24,
    timezone: 'Asia/Shanghai',
    parameters: { track_ids: ['kept-id'], max_tracks: 50, max_calls: 0, use_ai: false },
    next_run_at: null,
    version: 3,
  };
  const task = {
    id: 'ai-task',
    parameters: { use_ai: true },
    status: 'succeeded',
    stage: 'completed',
    counts: { processed: 1, issues: 1, calls: 2 },
    created_at: now,
    updated_at: now,
    trace_id: 'trace-ai-task-040',
    version: 1,
    results: [
      { track_id: 'track', title: '合成测试曲', issues: ['missing_album'], metadata_version: 1 },
      { analysis: '依据缺失专辑生成草案，请先核对。', draft_ids: ['draft-one'] },
    ],
  };
  await page.route('**/api/v1/agent/tasks?*', (r) => r.fulfill({ json: list([task]) }));
  await page.route('**/api/v1/agent/tasks/ai-task?*', (r) => r.fulfill({ json: task }));
  await page.route('**/api/v1/agent/schedules?*', (r) => r.fulfill({ json: list([schedule]) }));
  await page.route('**/api/v1/agent/schedules/existing', (r) => {
    changed = r.request().postDataJSON();
    schedule = { ...schedule, ...changed, version: 4 };
    return r.fulfill({ json: schedule });
  });
  await login(page);
  await section(page, '曲库检查');
  await page.getByRole('button', { name: '查看任务', exact: true }).click();
  await expect(page.getByRole('article', { name: '检查任务详情' })).toContainText(
    '依据缺失专辑生成草案',
  );
  await expect(page.getByRole('button', { name: '查看草案与应用结果', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '定时检查', exact: true }).click();
  const form = page.locator('#inspection-form');
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await expectInstantFormFocus(
    page.getByRole('button', { name: '编辑计划', exact: true }),
    form,
    page.getByLabel('计划名称', { exact: true }),
  );
  await captureThemes(page, form, info, 'schedule-edit', { viewport: true });
  await page.getByLabel('计划名称', { exact: true }).fill('已调整的范围巡检');
  await page.getByRole('button', { name: '保存计划修改', exact: true }).click();
  await expect.poll(() => changed?.name).toBe('已调整的范围巡检');
  expect(changed.version).toBe(3);
  expect(changed.parameters.track_ids).toEqual(['kept-id']);
  expect(changed.enabled).toBe(false);
});

test('工作台视觉验收：前台入口、通知与错误草案在浅色深色均保持对齐', async ({ page }, info) => {
  await fixture(page);
  const draft = {
    id: 'visual',
    can_apply: true,
    kind: 'playlist',
    title: '把明天留给摇滚',
    payload: { name: '把明天留给摇滚', track_ids: [] },
    evidence: [{ source: '本地曲库', summary: '根据你收藏过的曲目整理候选，等待确认后应用。' }],
    status: 'pending',
    version: 1,
    approved_version: null,
    created_at: now,
    updated_at: now,
    result: null,
    trace_id: 'trace-visual-040',
  };
  await page.route('**/api/v1/agent/drafts?*', (r) => r.fulfill({ json: list([draft]) }));
  await page.route('**/api/v1/agent/drafts/visual/accept', (r) =>
    r.fulfill({
      status: 409,
      headers: { 'X-Wildstring-Trace-Id': 'trace-visual-conflict-040' },
      json: { detail: 'draft_version_conflict' },
    }),
  );
  const notices = [
    {
      id: 'notification',
      event_id: 'event',
      event_type: 'draft.created',
      title: '歌单草案已准备好',
      summary: '3 项依据已核对。先看一眼，确认后再应用到歌单。',
      severity: 'info',
      task_id: null,
      draft_id: 'visual',
      trace_id: 'trace-visual-040',
      created_at: now,
      read_at: null,
      version: 1,
      detail_route: null,
    },
  ];
  await page.route('**/api/v1/agent/notifications?*', (r) =>
    r.fulfill({
      json: list(new URL(r.request().url()).searchParams.has('cursor') ? [] : notices, {
        next_cursor: '1',
        unread_count: 1,
        high_watermark: 1,
      }),
    }),
  );
  await login(page);
  for (const color of ['light', 'dark'] as const) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, color);
    await section(page, 'AI 助手');
    await page.screenshot({
      path: `../../artifacts/agent-workspace-${info.project.name}-${color}.png`,
      fullPage: true,
    });
    const composer = page.getByRole('textbox', { name: '给助手的消息' });
    await composer.focus();
    if (info.project.name === 'mobile') {
      const field = await composer.boundingBox(),
        player = await page.getByRole('region', { name: '音乐播放器' }).boundingBox();
      expect(field && player && field.y + field.height <= player.y).toBeTruthy();
      await page.screenshot({
        path: `../../artifacts/agent-composer-${info.project.name}-${color}.png`,
      });
    }
    await section(page, '通知中心');
    await page.screenshot({
      path: `../../artifacts/agent-notifications-${info.project.name}-${color}.png`,
      fullPage: true,
    });
    await section(page, '待审 AI 草案');
    await page.getByRole('button', { name: '查看草案 把明天留给摇滚', exact: true }).click();
    await page.getByRole('button', { name: '接受并应用', exact: true }).click();
    const conflict = page.getByRole('alert');
    await expect(conflict).toContainText('草案已变化');
    await expect(conflict).not.toContainText('trace-visual-conflict-040');
    await expect(conflict.getByRole('button')).toHaveCount(0);
    await page.screenshot({
      path: `../../artifacts/agent-review-${info.project.name}-${color}.png`,
      fullPage: true,
    });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
  }
});

test('站外安全详情链接登录后打开本人草案，发消息只使用显示的有效模型', async ({ page }) => {
  await fixture(page);
  const draft = {
    id: 'deep-draft',
    can_apply: true,
    kind: 'playlist',
    title: '站外通知详情',
    payload: { name: '站外通知详情', track_ids: [] },
    evidence: [],
    status: 'pending',
    version: 1,
    approved_version: null,
    created_at: now,
    updated_at: now,
    result: null,
  };
  await page.route('**/api/v1/agent/drafts/deep-draft', (r) => r.fulfill({ json: draft }));
  let chosen: any = null;
  const conversation = {
    id: 'local-test',
    title: '已有对话',
    messages: [],
    runs: [],
    connection_id: null,
  };
  await page.route('**/api/v1/agent/conversations', (r) => r.fulfill({ json: conversation }));
  await page.route('**/api/v1/agent/conversations/local-test', (r) =>
    r.fulfill({ json: conversation }),
  );
  await page.route('**/api/v1/agent/conversations/local-test/messages', (r) => {
    chosen = r.request().postDataJSON().connection_id;
    return r.fulfill({ json: conversation });
  });
  await page.route('**/api/v1/agent/connections?*', (r) =>
    r.fulfill({
      json: list([{ id: 'paid', name: '已有付费连接', model: 'paid-model', enabled: true }]),
    }),
  );
  await login(page);
  await page.goto('/#agent/drafts/deep-draft');
  await expect(page.getByRole('article', { name: '草案详情' })).toContainText('站外通知详情');
  await section(page, 'AI 助手');
  await chooseOption(page.getByRole('combobox', { name: '助手模型' }), 'paid');
  await page.getByLabel('给助手的消息', { exact: true }).fill('找歌');
  await page.getByRole('button', { name: '发送', exact: true }).click();
  await expect.poll(() => chosen).toBe('paid');
});

test('外部推送按真实事件名订阅，与免打扰独立保存', async ({ page }) => {
  await fixture(page);
  let submitted: Record<string, unknown> | null = null;
  await page.route('**/api/v1/agent/notification-preferences', (route) => {
    if (route.request().method() === 'PUT') submitted = route.request().postDataJSON();
    return route.fulfill({
      json: submitted || {
        telegram_enabled: true,
        event_types: [],
        min_severity: 'info',
        quiet_start: null,
        quiet_end: null,
        timezone: 'Asia/Shanghai',
      },
    });
  });
  await login(page);
  await section(page, '助手设置');
  await page.getByRole('button', { name: '外部推送', exact: true }).click();
  const toggle = page.getByRole('switch', { name: '接收外部推送' });
  await expect(toggle).toBeChecked();
  await toggle.click();
  for (const name of ['草案待确认', '任务暂停，需要处理', '插件登录过期']) {
    await page.getByRole('switch', { name, exact: true }).click();
  }
  await chooseOption(page.getByRole('combobox', { name: '最低级别' }), 'warning');
  await page.getByLabel('开始时间', { exact: true }).fill('22:00');
  await page.getByLabel('结束时间', { exact: true }).fill('07:00');
  await page.getByRole('button', { name: '保存订阅' }).click();
  const saved = {
    outbound_enabled: false,
    event_types: ['draft.pending', 'task.paused', 'plugin.auth.expired'],
    min_severity: 'warning',
    quiet_start: null,
    quiet_end: null,
    timezone: 'Asia/Shanghai',
  };
  await expect.poll(() => submitted).toEqual(saved);
  await expect(page.getByLabel('结束时间', { exact: true })).toHaveValue('07:00');
  await toggle.click();
  await page.getByRole('button', { name: '保存免打扰设置' }).click();
  await expect
    .poll(() => submitted)
    .toEqual({ ...saved, quiet_start: '22:00', quiet_end: '07:00' });
  await expect(toggle).toBeChecked();
});

test('通知补拉忙碌时合并恢复联网事件，完成后再拉取最新结果', async ({ page }) => {
  await fixture(page);
  let reads = 0,
    blockNext = false,
    latest = false,
    release: (() => void) | undefined;
  const notification = {
    id: 'after-network',
    event_id: 'event-after-network',
    event_type: 'task.completed',
    title: '恢复联网后的任务结果',
    summary: '在上一轮响应截取后才产生。',
    severity: 'info',
    task_id: null,
    draft_id: null,
    trace_id: null,
    created_at: now,
    read_at: null,
    version: 1,
    detail_route: null,
  };
  await page.route('**/api/v1/agent/notifications?*', async (route) => {
    reads++;
    // Freeze the response snapshot before the next online event arrives.
    const response = list(latest ? [notification] : [], {
      next_cursor: latest ? 'cursor-2' : 'cursor-1',
      high_watermark: latest ? 1 : 0,
      unread_count: latest ? 1 : 0,
    });
    if (blockNext) {
      blockNext = false;
      await new Promise<void>((resolve) => {
        release = resolve;
      });
    }
    await route.fulfill({ json: response });
  });
  await login(page);
  await section(page, '通知中心');
  const panel = page.getByRole('region', { name: '通知中心', exact: true });
  await expect(panel.getByRole('button', { name: '刷新', exact: true })).toBeEnabled();
  blockNext = true;
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await expect.poll(() => !!release).toBe(true);
  const before = reads;
  latest = true;
  await page.evaluate(() => {
    for (let i = 0; i < 5; i++) window.dispatchEvent(new Event('online'));
  });
  expect(reads).toBe(before);
  release!();
  await expect(panel.getByRole('heading', { name: notification.title, exact: true })).toBeVisible();
  await expect(panel.getByRole('button', { name: '刷新', exact: true })).toBeEnabled();
  expect(reads).toBe(before + 1);
  await expect(panel.getByRole('button', { name: '未读 · 1', exact: true })).toBeVisible();
});

test('整理方式由用户选择、按类型授权并保存，重新打开仍保留', async ({ page }, info) => {
  await fixture(page);
  let policy = {
    mode: 'manual',
    kinds: ['playlist', 'metadata', 'cover'],
    version: 1,
    allowed_kinds: ['playlist', 'metadata', 'album_metadata', 'cover'],
  };
  await page.route('**/api/v1/agent/application-policy', (route) => {
    if (route.request().method() === 'PUT') {
      const value = route.request().postDataJSON();
      expect(value.version).toBe(policy.version);
      policy = { ...policy, ...value, version: policy.version + 1 };
    }
    return route.fulfill({ json: policy });
  });
  await login(page);
  await section(page, '助手设置');
  await page.getByRole('button', { name: '整理方式', exact: true }).click();
  const panel = page.getByRole('region', { name: '自动整理设置' });
  await chooseOption(panel.getByRole('combobox', { name: '应用方式', exact: true }), 'automatic');
  await expect(panel.getByRole('checkbox', { name: '专辑简介', exact: true })).toBeVisible();
  await panel.getByRole('checkbox', { name: '封面', exact: true }).uncheck();
  await panel.getByRole('button', { name: '保存整理方式', exact: true }).click();
  await expect(panel.getByRole('status')).toContainText('整理方式已保存');
  expect(policy.kinds).toEqual(['playlist', 'metadata']);
  await page.reload();
  await section(page, '助手设置');
  await page.getByRole('button', { name: '整理方式', exact: true }).click();
  await expect(panel.getByRole('combobox', { name: '应用方式', exact: true })).toHaveAttribute(
    'data-value',
    'automatic',
  );
  await expect(panel.getByRole('checkbox', { name: '封面', exact: true })).not.toBeChecked();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({
    path: `../../artifacts/application-policy-${info.project.name}.png`,
    fullPage: true,
  });
  await captureThemes(page, panel, info, 'album-policy');
  await page.route('**/api/v1/auth/status', async (route) => {
    const response = await route.fetch();
    const status = await response.json();
    status.user.language = 'en';
    await route.fulfill({ response, json: status });
  });
  await page.reload();
  await page.locator('.sidebar .account-entry').click();
  await page.getByRole('button', { name: /^Assistant & notifications/ }).click();
  await page.getByRole('button', { name: 'Organization Policy', exact: true }).click();
  await expect(
    page.getByRole('checkbox', { name: 'Album description', exact: true }),
  ).toBeVisible();
});

test('检查任务只在成功返回空列表后显示空态，隐藏与离线后可继续读取', async ({
  page,
  isMobile,
}, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await fixture(page);
  let release = () => {};
  const firstRead = new Promise<void>((resolve) => {
    release = resolve;
  });
  let reads = 0;
  await page.route('**/api/v1/agent/tasks?*', async (route) => {
    if (++reads === 1) await firstRead;
    return route.fulfill({ json: list([]) });
  });
  await login(page);
  await section(page, '曲库检查');
  const panel = page.getByRole('region', { name: '曲库检查', exact: true });
  try {
    await expect(panel.getByRole('status').filter({ hasText: '正在加载…' })).toBeVisible();
    await expect(panel.getByText('还没有检查记录。')).toHaveCount(0);
    await captureThemes(page, panel, info, 'audit-tasks-loading');
    await page.evaluate(() => {
      Object.defineProperty(document, 'hidden', { value: true, configurable: true });
      document.dispatchEvent(new Event('visibilitychange'));
    });
    await expect(panel.getByText('正在加载…', { exact: true })).toHaveCount(0);
    await expect(panel.getByText('还没有检查记录。')).toHaveCount(0);
    await page.evaluate(() => {
      Object.defineProperty(navigator, 'onLine', { value: false, configurable: true });
      window.dispatchEvent(new Event('offline'));
    });
    await expect(panel.getByRole('alert')).toContainText('无法连接音乐服务');
    await page.evaluate(() => {
      Object.defineProperty(document, 'hidden', { value: false, configurable: true });
      document.dispatchEvent(new Event('visibilitychange'));
      Object.defineProperty(navigator, 'onLine', { value: true, configurable: true });
      window.dispatchEvent(new Event('online'));
    });
    await expect(panel.getByText('还没有检查记录。')).toBeVisible();
  } finally {
    release();
  }
});

test('通知中心以弹出浮层展示，不打断当前页面且支持外部点击和 Escape 关闭', async ({
  page,
  isMobile,
}, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await fixture(page);
  const notices = [
    {
      id: 'pop-1',
      event_id: 'event-pop-1',
      event_type: 'draft.created',
      title: '歌单草案已准备好',
      summary: '3 项依据已核对，确认后应用到歌单。',
      severity: 'info',
      task_id: null,
      draft_id: 'pop-draft',
      trace_id: null,
      created_at: now,
      read_at: null,
      version: 1,
      detail_route: null,
    },
  ];
  await page.route('**/api/v1/agent/notifications?*', (route) =>
    route.fulfill({
      json: list(new URL(route.request().url()).searchParams.has('cursor') ? [] : notices, {
        next_cursor: '1',
        unread_count: 1,
        high_watermark: 1,
      }),
    }),
  );
  await login(page);
  const bell = page.getByRole('button', { name: '通知中心', exact: true });
  await expect(bell).toHaveAttribute('aria-expanded', 'false');
  await bell.click();
  await expect(bell).toHaveAttribute('aria-expanded', 'true');
  const popover = page.getByRole('region', { name: '通知中心', exact: true });
  await expect(popover).toBeVisible();
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  await expect(
    popover.getByRole('heading', { name: '歌单草案已准备好', exact: true }),
  ).toBeVisible();
  for (const theme of ['light', 'dark'] as const) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
    await page.screenshot({
      path: info.outputPath(`notification-popover-${theme}.png`),
      animations: 'disabled',
    });
  }
  await page.keyboard.press('Escape');
  await expect(popover).toHaveCount(0);
  await expect(bell).toHaveAttribute('aria-expanded', 'false');
  await expect(bell).toBeFocused();
  await bell.click();
  await expect(popover).toBeVisible();
  await page.getByText('夜晚测试曲').click();
  await expect(popover).toHaveCount(0);
});

test('对话偏好加载、错误和权限不足时禁用保存', async ({ page }) => {
  await login(page);
  let status = 500;
  let release: () => void = () => {};
  const loading = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route('**/api/v1/agent/assistant-preferences', async (route) => {
    await loading;
    await route.fulfill({ status, json: { detail: 'test_preference_error' } });
  });
  const openHistory = async () => {
    await section(page, '助手设置');
    await page.getByRole('button', { name: '对话历史', exact: true }).click();
  };
  const history = page.getByRole('region', { name: '助手历史设置' });
  const save = history.getByRole('button', { name: '保存保留时间' });
  try {
    await openHistory();
    await expect(save).toBeDisabled();
    await expect(history.getByRole('alert')).toHaveCount(0);
  } finally {
    release();
  }
  await expect(history.getByRole('alert')).toBeVisible();
  await expect(save).toBeDisabled();
  status = 403;
  await page.reload();
  await openHistory();
  await expect(history.getByRole('alert')).toBeVisible();
  await expect(save).toBeDisabled();
  status = 404;
  await page.reload();
  await openHistory();
  await expect(history).toHaveCount(0);
});

test('助手发送快捷键即时生效、保护组合输入并在刷新后保留', async ({ page }, info) => {
  await login(page);
  const removeModel = await readingModel(page);
  try {
    await section(page, '助手设置');
    await page.getByRole('button', { name: '对话历史', exact: true }).click();
    const shortcut = page.getByRole('combobox', { name: '发送快捷键' });
    await expect(shortcut).toHaveAttribute('data-value', 'enter');
    const maxCalls = page.getByRole('spinbutton', { name: '单次对话最大调用轮数' });
    await expect(maxCalls).toHaveValue('12');
    await expect(maxCalls).toHaveAttribute('min', '1');
    await expect(maxCalls).toHaveAttribute('max', '24');
    await expect(page.getByText(/1–24 次（默认 12 次）/)).toBeVisible();
    let saves = 0;
    page.on('request', (request) => {
      if (request.url().endsWith('/agent/assistant-preferences') && request.method() === 'PUT')
        saves++;
    });
    await chooseOption(shortcut, 'mod_enter');
    expect(saves).toBe(0);
    const settings = page.getByRole('region', { name: '助手历史设置' });
    const desktop = page.viewportSize()!;
    for (const width of [desktop.width, 980, 390]) {
      await page.setViewportSize({ width, height: desktop.height });
      await expect(maxCalls).toHaveValue('12');
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
        true,
      );
      await captureThemes(page, settings, info, `assistant-shortcut-settings-${width}`);
    }
    await page.setViewportSize(desktop);
    await section(page, 'AI 助手');
    await expect(page.getByText('Ctrl / ⌘ + Enter 发送 · Enter 换行')).toBeVisible();
    const box = page.getByRole('textbox', { name: '给助手的消息' });
    await box.fill('晴天测试曲');
    await box.press('End');
    await box.press('Enter');
    await expect(box).toHaveValue('晴天测试曲\n');
    await box.dispatchEvent('compositionstart');
    await box.press('Control+Enter');
    await expect(page.locator('.workspace-message')).toHaveCount(0);
    await box.dispatchEvent('compositionend');
    await box.press('Control+Enter');
    await expect(page.locator('.workspace-message.assistant')).toContainText('Synthetic response');
    await page.reload();
    await section(page, 'AI 助手');
    await expect(page.getByText('Ctrl / ⌘ + Enter 发送 · Enter 换行')).toBeVisible();
    await section(page, '助手设置');
    await page.getByRole('button', { name: '对话历史', exact: true }).click();
    await expect(shortcut).toHaveAttribute('data-value', 'mod_enter');
    await chooseOption(shortcut, 'enter');
  } finally {
    await removeModel();
  }
});

for (const { width, height } of [
  { width: 1360, height: 900 },
  { width: 1024, height: 720 },
  { width: 390, height: 844 },
]) {
  test(`助手视口与原地重试 ${width}×${height}`, async ({ page }, info) => {
    await page.setViewportSize({ width, height });
    const pageErrors = await simulateClipboardFallback(page);
    await page.clock.install();
    const title = '合成多轮对话';
    await page.route('**/api/v1/agent/access', (route) =>
      route.fulfill({
        json: {
          enabled: true,
          daily_limit: 200,
          used_today: 26,
          timezone: 'Europe/Berlin',
          remaining: 174,
          background_allowed: false,
          search_available: false,
          search_enabled: false,
        },
      }),
    );
    await page.route('**/api/v1/agent/connections?*', (route) =>
      route.fulfill({
        json: list([
          {
            id: 'quota-fixture',
            name: 'Google AI Studio',
            model: 'gemini-4-hydrogen',
            enabled: true,
          },
        ]),
      }),
    );
    await login(page);
    const conversation = {
      id: 'retry-fixture',
      connection_id: 'quota-fixture',
      title,
      created_at: now,
      messages: [
        {
          id: 'old-user',
          role: 'user',
          content: '找几首晴天听的歌',
          run_id: 'failed',
          created_at: now,
        },
        {
          id: 'old-answer',
          role: 'assistant',
          content: '模型连接暂时不可用，请重试。',
          run_id: 'failed',
          created_at: now,
        },
        {
          id: 'later-user',
          role: 'user',
          content: '还有适合晚上的歌吗？',
          run_id: 'later',
          created_at: now,
        },
        {
          id: 'later-answer',
          role: 'assistant',
          content: '可以试试听《夜晚测试曲》。',
          run_id: 'later',
          created_at: now,
        },
      ],
      runs: [
        { id: 'later', status: 'succeeded', draft_ids: [] as string[], trace_id: '' },
        { id: 'failed', status: 'failed', draft_ids: ['draft-one'], trace_id: 'trace-retry-040' },
      ],
    };
    await page.route('**/api/v1/agent/conversations?*', (route) =>
      route.fulfill({ json: list([conversation]) }),
    );
    await page.route('**/api/v1/agent/conversations/retry-fixture', (route) =>
      route.fulfill({ json: conversation }),
    );
    let finishRetry!: () => void;
    const release = new Promise<void>((resolve) => {
      finishRetry = resolve;
    });
    let retryBody: unknown;
    await page.route(
      '**/api/v1/agent/conversations/retry-fixture/runs/failed/retry',
      async (route) => {
        retryBody = route.request().postDataJSON();
        conversation.runs[1] = { ...conversation.runs[1], id: 'retried', status: 'running' };
        conversation.messages[0].run_id = 'retried';
        conversation.messages[1] = {
          ...conversation.messages[1],
          id: 'new-answer',
          run_id: 'retried',
          content: '',
        };
        await release;
        conversation.runs[1].status = 'succeeded';
        conversation.messages[1].content = '可以试试听《晴天测试曲》。';
        await route.fulfill({ json: conversation });
      },
    );
    await section(page, 'AI 助手');
    const panel = page.getByRole('region', { name: '撒野助手' });
    const box = panel.getByRole('textbox', { name: '给助手的消息' });
    const composer = panel.locator('.assistant-composer');
    const checkViewport = async (player?: boolean) => {
      const layout = await composer.evaluate((element) => {
        const root = document.documentElement;
        const barHeight =
          parseFloat(getComputedStyle(root).getPropertyValue('--player-bar-height')) || 0;
        return {
          wide: root.scrollWidth > innerWidth,
          tall: root.scrollHeight > innerHeight,
          clipped: element.getBoundingClientRect().bottom > innerHeight - barHeight,
          barHeight,
        };
      });
      expect(layout.wide).toBe(false);
      expect(layout.tall).toBe(false);
      expect(layout.clipped).toBe(false);
      if (width > 800) {
        if (player !== undefined) expect(layout.barHeight > 0).toBe(player);
      }
    };
    await expect(box).toBeEnabled();
    if (width > 800) {
      await expect
        .poll(() =>
          page.evaluate(() =>
            document.documentElement.style.getPropertyValue('--player-bar-height'),
          ),
        )
        .not.toBe('');
      await checkViewport(true);
      const originalHeight = await page.evaluate(() => {
        const style = document.documentElement.style;
        const value = style.getPropertyValue('--player-bar-height');
        style.removeProperty('--player-bar-height');
        return value;
      });
      await checkViewport(false);
      await page.evaluate(
        (value) => document.documentElement.style.setProperty('--player-bar-height', value),
        originalHeight,
      );
    }
    await captureThemes(
      page,
      width > 800 ? panel : panel.getByRole('heading', { level: 3 }),
      info,
      `assistant-${width}-empty`,
      { viewport: true },
    );
    if (width === 390) await panel.getByRole('button', { name: '展开最近对话' }).click();
    await panel.getByRole('button', { name: title, exact: true }).click();
    const select = panel.getByRole('combobox', { name: '助手模型' });
    await expect(select).toHaveAttribute('data-value', 'quota-fixture');
    await expectSelectArrow(select);
    const quota = panel.locator('.model-budget-chip');
    await expect(quota).toHaveText('今日余 174/200');
    await expect(quota).toHaveAttribute('title', /00:00.*Europe\/Berlin/);
    // At the narrowest two-column width the quota used to obscure the model.
    if (width === 1024) await page.setViewportSize({ width: 801, height });
    const modelBox = (await select.boundingBox())!;
    const quotaBox = (await quota.boundingBox())!;
    expect(modelBox.width).toBeGreaterThanOrEqual(100);
    expect(
      quotaBox.x >= modelBox.x + modelBox.width || quotaBox.y >= modelBox.y + modelBox.height,
    ).toBe(true);
    if (width === 1024) await page.setViewportSize({ width, height });
    if (width === 1360) {
      const messages = panel.locator('.assistant-messages');
      for (const expanded of [true, false]) {
        const metrics = await messages.evaluate((node) => ({
          height: node.clientHeight,
          document: document.documentElement.scrollHeight,
          viewport: innerHeight,
        }));
        expect(metrics.height).toBeGreaterThanOrEqual(530);
        expect(metrics.document).toBeLessThanOrEqual(metrics.viewport);
        console.log(`Assistant ${expanded ? 'expanded' : 'collapsed'}: ${JSON.stringify(metrics)}`);
        await captureThemes(
          page,
          panel,
          info,
          `assistant-1360-${expanded ? 'expanded' : 'collapsed'}`,
          {
            viewport: true,
          },
        );
        await panel
          .getByRole('button', { name: expanded ? '收起最近对话' : '展开最近对话' })
          .click();
        await expect(panel.getByRole('complementary', { name: '最近对话' })).toHaveCount(
          expanded ? 0 : 1,
        );
      }
    }
    const replies = panel.locator('article.assistant');
    const retry = panel.getByRole('button', { name: '重试', exact: true });
    await expect(replies.nth(0).getByRole('button', { name: '重试', exact: true })).toBeVisible();
    await expect(replies.nth(1).getByRole('button', { name: '重试', exact: true })).toHaveCount(0);
    await expect(panel.getByText('已完成', { exact: true })).toHaveCount(0);
    const more = panel.getByRole('button', { name: '当前对话的更多操作' });
    await expect(more).toBeVisible();
    await expect(panel.getByRole('button', { name: '刷新', exact: true })).toBeVisible();
    if (width === 390)
      await expect(panel.getByRole('button', { name: '展开最近对话' })).toBeVisible();
    await checkViewport();
    console.log(
      `Assistant ${width}×${height} reading height: ${await panel.locator('.assistant-messages').evaluate((node) => node.clientHeight)}`,
    );
    await replies.nth(0).scrollIntoViewIfNeeded();
    const copy = replies.nth(0).getByRole('button', { name: '复制诊断编号' });
    await page.evaluate(() => {
      document.documentElement.dataset.failCopy = 'true';
    });
    await copy.click();
    await expect(copy).toContainText('复制失败');
    await expect(replies.nth(0)).toContainText('trace-retry-040');
    await page.evaluate(() => {
      delete document.documentElement.dataset.failCopy;
    });
    await copy.click();
    await expect(copy).toContainText('已复制');
    await expect(copy).toBeFocused();
    await expect(replies.nth(0)).not.toContainText('trace-retry-040');
    await expect(page.locator('html')).toHaveAttribute('data-copied-text', 'trace-retry-040');
    expect(pageErrors).toEqual([]);
    await captureThemes(
      page,
      width > 800 ? panel : replies.nth(0),
      info,
      `assistant-${width}-failed`,
      { viewport: true },
    );

    await page.clock.fastForward(2500);
    await expect(copy).toHaveText('复制诊断编号');
    await inspectOptions(select, async (options) => {
      await expect(options.and(page.locator('[data-value="local"]'))).toHaveCount(0);
    });
    await retry.click();
    await expect(box).toBeDisabled();
    await expect(panel.getByText('正在分析已有资料…', { exact: true })).toBeVisible();
    expect(retryBody).toEqual({ connection_id: 'quota-fixture', locale: 'zh' });
    if (width === 1360) {
      await replies.nth(0).scrollIntoViewIfNeeded();
      await captureThemes(page, panel, info, 'assistant-1360-retrying', { viewport: true });
    }
    await page.clock.fastForward(21_000);
    await expect(box).toBeDisabled();
    finishRetry();
    await expect(replies.nth(0)).toContainText('晴天测试曲');
    await expect(replies.nth(1)).toContainText('夜晚测试曲');
    await expect(retry).toHaveCount(0);
    await expect(panel.getByText('找几首晴天听的歌', { exact: true })).toHaveCount(1);
    await expect(box).toBeEnabled();

    await box.fill('另一条提问');
    const oneLine = (await box.boundingBox())!.height;
    await box.press('End');
    await box.press('Shift+Enter');
    await expect(box).toHaveValue('另一条提问\n');
    await box.fill('这是一条会在输入盒里自动换行的提问。'.repeat(18));
    const dimensions = await box.evaluate((node) => ({
      height: node.getBoundingClientRect().height,
      content: node.scrollHeight,
      max: parseFloat(getComputedStyle(node).maxHeight),
    }));
    expect(dimensions.height).toBeGreaterThan(oneLine);
    expect(dimensions.height).toBeCloseTo(dimensions.max, 0);
    expect(dimensions.content).toBeGreaterThan(dimensions.height);
    await checkViewport();
    await box.focus();
    if (width <= 800) {
      await composer.evaluate((node) => node.scrollIntoView({ block: 'center' }));
      expect(
        await composer.evaluate((node) => {
          const bar = document.querySelector('.player');
          return (
            node.getBoundingClientRect().bottom <= (bar?.getBoundingClientRect().top ?? innerHeight)
          );
        }),
      ).toBe(true);
    }
    await captureThemes(
      page,
      width > 800 ? panel : composer,
      info,
      `assistant-${width}-recovered`,
      {
        viewport: true,
      },
    );

    if (width === 1360) {
      await page.route('**/api/v1/agent/conversations/retry-fixture', (route) =>
        route.fulfill({ status: 403, json: { detail: 'ai_connection_disabled' } }),
      );
      await panel.getByRole('button', { name: '新对话', exact: true }).click();
      await panel.getByRole('button', { name: title, exact: true }).click();
      await expect(panel.getByRole('alert')).toContainText('此模型连接已停用');
      await expect(box).toBeDisabled();
      await expect(panel.getByRole('button', { name: '新对话', exact: true })).toBeEnabled();
      await captureThemes(page, panel, info, 'assistant-1360-permission', { viewport: true });
    }

    await section(page, '歌曲');
    await page.getByRole('button', { name: '播放全部', exact: true }).click();
    await expect(page.locator('.player')).toContainText('晴天测试曲');
    await section(page, 'AI 助手');
    await checkViewport();
  });
}

test('没有可用模型时隐藏助手与提问，设置仍可用，停用最后一项后退出助手', async ({ page }) => {
  let enabled = false;
  await page.route('**/api/v1/agent/connections?*', (route) =>
    route.fulfill({
      json: list([{ id: 'available', name: '测试模型', model: 'test', enabled }]),
    }),
  );
  await login(page);
  await page.goto('/?view=assistant');
  const link = page.locator('.sidebar').getByRole('button', { name: 'AI 助手', exact: true });
  await expect(page.locator('.app-shell')).toBeVisible();
  await expect.poll(() => new URL(page.url()).searchParams.get('view')).not.toBe('assistant');
  await expect(link).toHaveCount(0);
  await page.goto('/?view=assistant-settings');
  await expect(page.getByRole('region', { name: 'AI 用量' })).toBeVisible();
  enabled = true;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await link.click();
  await expect(page.getByRole('combobox', { name: '助手模型' })).toHaveAttribute(
    'data-value',
    'auto',
  );
  await page.route('**/api/v1/agent/access', (route) =>
    route.fulfill({
      json: {
        enabled: true,
        daily_limit: 10,
        used_today: 10,
        remaining: 0,
        background_allowed: false,
        search_available: false,
        search_enabled: false,
      },
    }),
  );
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(page.locator('.assistant-page')).toContainText('服务器当地时间 00:00');
  await page.locator('.assistant-page textarea').fill('测试限额');
  await expect(
    page.locator('.assistant-page').getByRole('button', { name: '发送', exact: true }),
  ).toBeDisabled();
  enabled = false;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(link).toHaveCount(0);
  await expect(page.locator('.assistant-page')).toHaveCount(0);
});
