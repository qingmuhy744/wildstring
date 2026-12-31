import { expect, type Page } from '@playwright/test';
import { login, mockAssistantModel, section, test, captureExperience } from './helpers';

const trace = 'a'.repeat(32);
const now = '2026-12-13T08:40:00Z';
const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true });
function draft(id: string, status = 'pending') {
  return {
    id,
    title: '海岸来信 · ' + id,
    can_apply: true,
    kind: 'playlist',
    payload: { track_ids: [], name: '夜航' },
    before: {},
    version: 3,
    status,
    preview_digest: 'reviewed',
    created_at: now,
    updated_at: now,
    evidence: [{ source: '个人曲库', summary: '参考收藏与收听记录' }],
    result: null,
    trace_id: trace,
  };
}
async function fixtures(page: Page, applied = false) {
  const writes: string[] = [];
  let lists = 0;
  await page.route('**/api/v1/agent/application-policy', (r) =>
    r.fulfill({ json: { mode: 'automatic', kinds: [] } }),
  );
  await page.route('**/api/v1/agent/drafts?*', (r) => {
    lists++;
    return r.fulfill({ json: { items: [draft('unrelated')], total: 1, offset: 0, limit: 20 } });
  });
  await page.route('**/api/v1/agent/drafts/**', (r) => {
    const [id, action] = decodeURIComponent(
      new URL(r.request().url()).pathname.split('/drafts/')[1],
    ).split('/');
    if (id === 'lost' || id === 'forbidden')
      return r.fulfill({ status: id === 'lost' ? 404 : 403, json: { detail: 'draft_not_found' } });
    if (action) {
      writes.push(id + '/' + action);
      expect(r.request().postDataJSON()).toMatchObject({
        version: 3,
        ...(action === 'accept'
          ? { preview_digest: 'reviewed', idempotency_key: expect.any(String) }
          : {}),
      });
    }
    return r.fulfill({
      json: draft(id, action === 'reject' ? 'rejected' : action || applied ? 'applied' : 'pending'),
    });
  });
  return { writes, lists: () => lists };
}

test('同一轮按顺序处理，跳过暂留、继续、总结和退出均限定在任务内', async ({ page }) => {
  const fixture = await fixtures(page);
  await mockAssistantModel(page);
  const chat = { id: 'wave', title: '夜航', messages: [], runs: [] };
  await page.route('**/api/v1/agent/conversations', (r) => r.fulfill({ json: chat }));
  await page.route('**/api/v1/agent/conversations/wave', (r) => r.fulfill({ json: chat }));
  await page.route('**/api/v1/agent/conversations/wave/messages', (r) =>
    r.fulfill({
      json: {
        ...chat,
        messages: [
          {
            id: 'reply',
            role: 'assistant',
            content: '已整理三份草案。',
            created_at: now,
            run_id: 'one',
          },
        ],
        runs: [
          {
            id: 'one',
            status: 'succeeded',
            draft_ids: ['晨光', '暮色', '星夜'],
            tool_calls: [],
            trace_id: trace,
          },
        ],
      },
    }),
  );
  await login(page);
  await section(page, 'AI 助手');
  const input = page.getByRole('textbox', { name: '给助手的消息' });
  await input.fill('按时间整理歌单');
  await input.press('Control+Enter');
  const before = fixture.lists();
  await button(page, '审阅本次 3 份草案').click();
  await expect(page.getByText('第 1 / 3 份')).toBeVisible();
  await button(page, '接受并继续').click();
  await expect(page.getByText('第 2 / 3 份')).toBeVisible();
  await captureExperience(page, 'review');
  await button(page, '跳过 / 暂留').click();
  await expect(page.getByText('第 3 / 3 份')).toBeVisible();
  await button(page, '拒绝并继续').click();
  await expect(page.getByText('本次审阅总结')).toBeVisible();
  await expect(page.getByText('已处理 2 · 暂留 1')).toBeVisible();
  await captureExperience(page, 'summary');
  await button(page, '打开暂留项').click();
  await expect(page.getByText('第 2 / 3 份')).toBeVisible();
  await button(page, '接受并继续').click();
  await expect(page.getByText('已处理 3 · 暂留 0')).toBeVisible();
  expect(fixture.lists()).toBe(before);
  expect(fixture.writes).toEqual(['晨光/accept', '星夜/reject', '暮色/accept']);
  await button(page, '查看全部草案').click();
  await expect(page.getByText('海岸来信 · unrelated')).toBeVisible();
});
test('任务中 403 和 404 独立提示，批整理结果直达本批', async ({ page }) => {
  const fixture = await fixtures(page);
  const books = ['晨光', '星夜'].map((title, i) => ({
    id: 'book' + i,
    title,
    library_id: 'shelf',
    role: 'manager',
    has_ebook: true,
    authors: [],
    narrators: [],
    progress_status: 'unread',
  }));
  await page.route('**/api/v1/book-libraries', (r) =>
    r.fulfill({
      json: {
        items: [
          { id: 'shelf', name: '阅读室', role: 'manager', displayed: true, storage_mode: 'copy' },
        ],
      },
    }),
  );
  await page.route('**/api/v1/books?*', (r) =>
    r.fulfill({
      json: {
        items: books.map((book) => ({ entry_kind: 'book', book })),
        total: 2,
        has_more: false,
      },
    }),
  );
  await page.route('**/api/v1/agent/connections**', (r) =>
    r.fulfill({
      json: {
        items: [
          {
            id: 'model',
            name: '测试连接',
            enabled: true,
            background_allowed: true,
            model: 'fixture',
          },
        ],
        total: 1,
      },
    }),
  );
  await page.route('**/api/v1/agent/book-libraries/shelf/curate-batch', (r) =>
    r.fulfill({
      json: {
        job_id: 'job',
        status: 'completed',
        draft_ids: ['lost', 'second', 'forbidden'],
        summary: '核对系列与署名',
        trace_id: trace,
        candidate_count: 2,
      },
    }),
  );
  await login(page);
  await section(page, '书架');
  await button(page, '批量管理').click();
  await page.getByRole('checkbox', { name: /晨光/ }).click();
  await page.getByRole('checkbox', { name: /星夜/ }).click();
  await button(page, 'AI 整理').click();
  await page.getByRole('dialog').getByRole('button', { name: 'AI 整理', exact: true }).click();
  await page.getByRole('dialog').getByRole('button', { name: '审阅本次 3 份草案' }).click();
  await expect(page.getByText('第 2 / 3 份')).toBeVisible();
  await expect(
    page.getByRole('region', { name: '任务审阅' }).getByText('核对系列与署名'),
  ).toBeVisible();
  await expect(page.getByText(/不存在或无权查看/)).toHaveCount(2);
  await button(page, '拒绝并继续').click();
  await expect(page.getByText('已处理 1 · 暂留 0')).toBeVisible();
  expect(fixture.writes).toEqual(['second/reject']);
});
test('通知只预览三项，展开组内成员，撤销只确认本组并能审阅组内已处理项', async ({ page }) => {
  await fixtures(page, true);
  const items = ['first', 'second', 'third', 'fourth', 'fifth'].map((id, i) => ({
    id: 'notice-' + id,
    event_id: id,
    event_type: 'draft.applied',
    title: '已应用',
    summary: '更新歌单 · ' + ['海岸', '落日', '群岛', '野径', '月光'][i],
    severity: 'info',
    draft_id: id,
    draft_kind: 'playlist',
    draft_version: 3,
    draft_status: 'applied',
    draft_revertible: true,
    trace_id: trace,
    read_at: null,
    created_at: new Date(Date.parse(now) - i * 1000).toISOString(),
    version: i + 1,
    actions: [],
  }));
  await page.route('**/api/v1/agent/notifications**', (r) =>
    r.fulfill({
      json: {
        items,
        total: 5,
        unread_count: 5,
        next_cursor: '5',
        high_watermark: 5,
        limit: 100,
        offset: 0,
      },
    }),
  );
  await login(page);
  await section(page, '通知中心');
  const list = page.locator('.notification-group-list li');
  await expect(list).toHaveCount(3);
  await button(page, '展开全部 5 项').click();
  await expect(list).toHaveCount(5);
  await expect(list.last()).toContainText('月光');
  await captureExperience(page, 'notifications');
  await button(page, '收起').click();
  await expect(list).toHaveCount(3);
  await button(page, '撤销本组 5 份').click();
  await expect(page.getByText(/仅逆序撤销本组 5 份.*整个任务/)).toBeVisible();
  await captureExperience(page, 'confirm');
  await button(page, '取消').click();
  await button(page, '审阅本次 5 份草案').click();
  await expect(page.getByText('已处理 5 · 暂留 0')).toBeVisible();
  await page.getByRole('button', { name: /海岸来信 · fourth/ }).click();
  await expect(page.getByText('第 4 / 5 份')).toBeVisible();
});
test('自动整理模式下哈希仍直达指定待确认草案', async ({ page }) => {
  await fixtures(page);
  await login(page);
  await page.goto('/#agent/drafts/target');
  await expect(page.getByRole('heading', { name: '海岸来信 · target' })).toBeVisible();
  await expect(button(page, '接受并应用')).toBeVisible();
});
