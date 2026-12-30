import fs from 'node:fs';
import path from 'node:path';
import { expect, type Locator, type Page } from '@playwright/test';
import { captureExperience, login, section, test } from './helpers';

const SHOTS_DIR = process.env.DRAFT_REVERT_SHOTS_DIR || '';
const TRACE_HEX_BATCH = 'b'.repeat(32);
const TRACE_HEX_CONFLICT = 'c'.repeat(32);

async function maybeShot(page: Page, target: Locator | null, name: string) {
  if (!SHOTS_DIR) return;
  fs.mkdirSync(SHOTS_DIR, { recursive: true });
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    const out = path.join(SHOTS_DIR, `${name}-${theme}.png`);
    if (target) {
      await target.screenshot({ path: out, animations: 'disabled', scale: 'css' });
    } else {
      await page.screenshot({ path: out, animations: 'disabled', scale: 'css', fullPage: true });
    }
  }
  await page.emulateMedia({ colorScheme: 'light' });
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
}

test('通知中心支持按运行分组撤销本组、单条撤销与 409 冲突提示', async ({ page }) => {
  await page.setViewportSize({ width: 1360, height: 900 });
  const now = '2026-10-19T08:00:00Z';
  let version = 10;
  let batchPosts: unknown[] = [];
  let singlePosts: unknown[] = [];
  let failFirstSingle = true;

  let notices: Record<string, unknown>[] = [
    {
      id: 'notice-b1',
      event_id: 'evt-b1',
      event_type: 'draft.applied',
      title: '草案已应用',
      summary: '整理《夜航船》专辑年份',
      severity: 'info',
      task_id: null,
      draft_id: 'draft-b1',
      draft_status: 'applied',
      draft_version: 2,
      draft_kind: 'metadata',
      draft_revertible: true,
      trace_id: TRACE_HEX_BATCH,
      created_at: '2026-10-19T08:02:00Z',
      read_at: null,
      version: 1,
      detail_route: 'drafts/draft-b1',
      actions: [],
    },
    {
      id: 'notice-b2',
      event_id: 'evt-b2',
      event_type: 'draft.applied',
      title: '草案已应用',
      summary: '创建《深夜整理》歌单',
      severity: 'info',
      task_id: null,
      draft_id: 'draft-b2',
      draft_status: 'applied',
      draft_version: 3,
      draft_kind: 'playlist',
      draft_revertible: true,
      trace_id: TRACE_HEX_BATCH,
      created_at: '2026-10-19T08:01:00Z',
      read_at: null,
      version: 2,
      detail_route: 'drafts/draft-b2',
      actions: [],
    },
    {
      id: 'notice-s1',
      event_id: 'evt-s1',
      event_type: 'draft.applied',
      title: '草案已应用',
      summary: '修正《晴天》演职员',
      severity: 'info',
      task_id: null,
      draft_id: 'draft-s1',
      draft_status: 'applied',
      draft_version: 4,
      draft_kind: 'metadata',
      draft_revertible: true,
      trace_id: 'a'.repeat(32),
      created_at: '2026-10-19T08:00:00Z',
      read_at: null,
      version: 3,
      detail_route: 'drafts/draft-s1',
      actions: [],
    },
  ];

  await page.route('**/api/v1/agent/notifications**', (route) => {
    const q = new URL(route.request().url()).searchParams;
    const cursor = q.get('cursor');
    const items = cursor ? notices.filter((n) => Number(n.version) > Number(cursor)) : notices;
    return route.fulfill({
      json: {
        items,
        total: notices.length,
        limit: 100,
        offset: 0,
        next_cursor: String(version),
        high_watermark: version,
        unread_count: notices.filter((n) => !n.read_at).length,
      },
    });
  });

  await page.route('**/api/v1/agent/drafts/revert-batch', async (route) => {
    const body = route.request().postDataJSON();
    batchPosts.push(body);
    notices = notices.map((n) =>
      body.draft_ids.includes(n.draft_id)
        ? {
            ...n,
            draft_status: 'reverted',
            draft_revertible: false,
            read_at: now,
            version: ++version,
          }
        : n,
    );
    await route.fulfill({
      json: {
        reverted_ids: body.draft_ids,
        items: [],
      },
    });
  });

  await page.route('**/api/v1/agent/drafts/draft-s1/revert', async (route) => {
    const body = route.request().postDataJSON();
    singlePosts.push(body);
    if (failFirstSingle) {
      failFirstSingle = false;
      return route.fulfill({
        status: 409,
        headers: { 'X-Wildstring-Trace-Id': TRACE_HEX_CONFLICT },
        json: {
          detail: {
            code: 'draft_revert_conflict',
            conflicts: [
              {
                object_id: 'track-1',
                reason: 'metadata_version_conflict',
                expected_version: 2,
                current_version: 3,
              },
            ],
          },
        },
      });
    }
    notices = notices.map((n) =>
      n.draft_id === 'draft-s1'
        ? {
            ...n,
            draft_status: 'reverted',
            draft_revertible: false,
            read_at: now,
            version: ++version,
          }
        : n,
    );
    return route.fulfill({
      json: {
        id: 'draft-s1',
        can_apply: true,
        kind: 'metadata',
        title: '修正《晴天》演职员',
        payload: { track_id: 't1', metadata_version: 1, overrides: {} },
        evidence: [],
        status: 'reverted',
        version: 5,
        approved_version: 4,
        created_at: now,
        updated_at: now,
        reverted_at: now,
        revertible: false,
        result: null,
      },
    });
  });

  await login(page);
  await section(page, '通知中心');
  const panel = page.getByRole('region', { name: '通知中心', exact: true });

  await expect(panel.getByRole('heading', { name: '已应用 2 项整理', exact: true })).toBeVisible();
  await expect(panel).toContainText('整理《夜航船》专辑年份');
  await expect(panel).toContainText('创建《深夜整理》歌单');
  await expect(panel.getByRole('button', { name: '撤销本组 2 份', exact: true })).toBeVisible();
  await expect(panel.getByRole('button', { name: '撤销', exact: true })).toHaveCount(1);

  await maybeShot(page, panel, 'notifications-grouped-1360');

  await panel.getByRole('button', { name: '撤销本组 2 份', exact: true }).click();
  await expect(panel).toContainText('仅逆序撤销本组 2 份');
  expect(batchPosts).toHaveLength(0);
  await maybeShot(page, panel, 'notifications-confirm-1360');

  await page.setViewportSize({ width: 900, height: 800 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, null, 'notifications-grouped-900');
  await page.setViewportSize({ width: 1360, height: 900 });

  await panel.getByRole('button', { name: '确认撤销', exact: true }).click();
  await expect(panel.locator('.workspace-notice')).toContainText('已整批撤销 2 项整理');
  expect(batchPosts).toEqual([{ draft_ids: ['draft-b1', 'draft-b2'] }]);
  await expect(panel.getByRole('button', { name: '撤销本组 2 份', exact: true })).toHaveCount(0);

  notices = notices.map((n) => ({
    ...n,
    summary: '整理《晴天》专辑歌词',
    draft_kind: 'lyrics_batch',
    version: ++version,
  }));
  await page.reload();
  await section(page, '通知中心');
  await panel.getByRole('button', { name: '撤销', exact: true }).click();
  await expect(panel).toContainText('将整批恢复为应用前的歌词状态');
  await captureExperience(page, 'lyrics-revert');
  await panel.getByRole('button', { name: '取消', exact: true }).click();
  expect(singlePosts).toHaveLength(0);
  notices = notices.map((n) => ({
    ...n,
    summary: '修正《晴天》演职员',
    draft_kind: 'metadata',
    version: ++version,
  }));
  await page.reload();
  await section(page, '通知中心');
  await panel.getByRole('button', { name: '撤销', exact: true }).click();
  await expect(panel.getByRole('alert')).toContainText('涉及 1 项冲突。');
  await expect(panel.getByRole('alert')).not.toContainText(TRACE_HEX_CONFLICT);
  await expect(panel.getByRole('alert').getByRole('button')).toHaveCount(0);
  await maybeShot(page, panel, 'notifications-conflict-1360');

  await panel.getByRole('button', { name: '撤销', exact: true }).click();
  await expect(panel.locator('.workspace-notice')).toContainText('已撤销此项整理');
  expect(singlePosts).toEqual([{ version: 4 }, { version: 4 }]);
  await expect(panel.getByRole('button', { name: '已读记录', exact: true })).toBeVisible();
  await panel.getByRole('button', { name: '已读记录', exact: true }).click();
  await expect(panel.locator('.notification-status.state-reverted')).toHaveCount(3);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('整理记录详情支持单条撤销、批量二次确认、不可撤销说明与冲突恢复', async ({ page }) => {
  await page.setViewportSize({ width: 1360, height: 900 });
  const now = '2026-10-19T09:00:00Z';
  let conflictOnce = true;

  const drafts: Record<string, Record<string, unknown>> = {
    'meta-applied': {
      id: 'meta-applied',
      can_apply: true,
      kind: 'metadata',
      title: '补全《晴天》发行年份',
      payload: { track_id: 'track-meta-1', metadata_version: 2, overrides: { date: '2003-07-31' } },
      before: { title: '晴天测试曲', date: null },
      evidence: [{ source: '本地资料', summary: '专辑发行日核对一致' }],
      status: 'applied',
      version: 3,
      approved_version: 2,
      created_at: now,
      updated_at: now,
      revertible: true,
      reverted_at: null,
      result: { track_id: 'track-meta-1', application_mode: 'automatic' },
    },
    'batch-applied': {
      id: 'batch-applied',
      kind: 'metadata_batch',
      can_apply: true,
      title: '统一《叶惠美》专辑艺人',
      payload: {
        items: [
          {
            track_id: 'track-meta-1',
            metadata_version: 2,
            overrides: { album_artists: ['周杰伦'] },
          },
          {
            track_id: 'track-meta-2',
            metadata_version: 1,
            overrides: { album_artists: ['周杰伦'] },
          },
        ],
      },
      before: {
        items: [
          { track_id: 'track-meta-1', title: '晴天测试曲', effective: { album_artists: [] } },
          { track_id: 'track-meta-2', title: '夜晚测试曲', effective: { album_artists: [] } },
        ],
      },
      evidence: [{ source: '曲库结构规则', summary: '对齐多首同专辑署名' }],
      status: 'applied',
      version: 2,
      approved_version: 1,
      created_at: now,
      updated_at: now,
      revertible: true,
      reverted_at: null,
      result: { track_count: 2 },
    },
    'intake-applied': {
      id: 'intake-applied',
      kind: 'intake',
      can_apply: true,
      title: '导入测试曲目到托管目录',
      payload: { item_id: 'intake-1', version: 1, overrides: { title: '未命名' } },
      before: { title: '未命名', source_path: 'Inbox/test.flac' },
      evidence: [{ source: '导入扫描', summary: '已安排复制' }],
      status: 'applied',
      version: 2,
      approved_version: 1,
      created_at: now,
      updated_at: now,
      revertible: false,
      reverted_at: null,
      result: { item_id: 'intake-1' },
    },
  };

  await page.route('**/api/v1/manage/tracks/*/metadata', (route) =>
    route.fulfill({ json: { effective: { date: '2003-07-31' } } }),
  );
  await page.route('**/api/v1/agent/drafts?*', (route) => {
    const status = new URL(route.request().url()).searchParams.get('status') || '';
    const all = Object.values(drafts);
    const items = status ? all.filter((d) => d.status === status) : all;
    return route.fulfill({ json: { items, total: items.length, limit: 20, offset: 0 } });
  });
  await page.route('**/api/v1/agent/drafts/**', async (route) => {
    const pathname = new URL(route.request().url()).pathname;
    const parts = pathname.split('/');
    if (parts.at(-1) === 'revert') {
      const id = parts.at(-2) || '';
      if (id === 'meta-applied' && conflictOnce) {
        conflictOnce = false;
        return route.fulfill({
          status: 409,
          headers: { 'X-Wildstring-Trace-Id': TRACE_HEX_CONFLICT },
          json: {
            detail: {
              code: 'draft_revert_conflict',
              conflicts: [
                { object_id: 'track-meta-1', reason: 'metadata_version_conflict' },
                { object_id: 'track-meta-2', reason: 'metadata_version_conflict' },
              ],
            },
          },
        });
      }
      const next = {
        ...drafts[id],
        status: 'reverted',
        version: Number(drafts[id].version) + 1,
        revertible: false,
        reverted_at: now,
        updated_at: now,
      };
      drafts[id] = next;
      return route.fulfill({ json: next });
    }
    const id = parts.at(-1) || '';
    if (drafts[id]) return route.fulfill({ json: drafts[id] });
    return route.continue();
  });

  await login(page);
  await section(page, '待审 AI 草案');
  await page.getByRole('button', { name: '处理记录', exact: true }).click();
  await page.getByRole('button', { name: '已应用', exact: true }).click();

  await page.getByRole('button', { name: '查看草案 补全《晴天》发行年份', exact: true }).click();
  const detail = page.getByRole('article', { name: '草案详情' });
  await expect(detail.getByRole('button', { name: '撤销此变更', exact: true })).toBeVisible();
  await maybeShot(page, detail, 'draft-applied-1360');

  await detail.getByRole('button', { name: '撤销此变更', exact: true }).click();
  await expect(detail.getByRole('alert')).toContainText('涉及 2 项冲突。');
  await expect(detail.getByRole('alert')).not.toContainText(TRACE_HEX_CONFLICT);
  await maybeShot(page, detail, 'draft-conflict-1360');

  await detail.getByRole('button', { name: '撤销此变更', exact: true }).click();
  await expect(detail).toContainText('已撤销');
  await expect(detail).toContainText('目标对象已恢复为应用前状态');
  await expect(detail.getByRole('button', { name: '撤销此变更', exact: true })).toHaveCount(0);
  await maybeShot(page, detail, 'draft-reverted-1360');

  await page.getByRole('button', { name: '← 返回草案列表', exact: true }).click();
  await page.getByRole('button', { name: '查看草案 统一《叶惠美》专辑艺人', exact: true }).click();
  await detail.getByRole('button', { name: '撤销此变更', exact: true }).click();
  await expect(detail).toContainText('将整批恢复为应用前的资料（含连带封面）');
  await captureExperience(page, 'draft-revert');
  await maybeShot(page, null, 'draft-batch-confirm-1360');

  await detail.getByRole('button', { name: '确认撤销', exact: true }).click();
  await expect(detail).toContainText('已撤销');

  await page.getByRole('button', { name: '← 返回草案列表', exact: true }).click();
  await page.getByRole('button', { name: '查看草案 导入测试曲目到托管目录', exact: true }).click();
  await expect(detail).toContainText('此记录暂不支持一键撤销。');
  await expect(detail.getByRole('button', { name: '撤销此变更', exact: true })).toHaveCount(0);

  await page.getByRole('button', { name: '← 返回草案列表', exact: true }).click();
  await page.getByRole('button', { name: '已撤销', exact: true }).click();
  await expect(
    page.getByRole('button', { name: '查看草案 补全《晴天》发行年份', exact: true }),
  ).toBeVisible();
  await expect(
    page.getByRole('button', { name: '查看草案 统一《叶惠美》专辑艺人', exact: true }),
  ).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);

  await page.setViewportSize({ width: 900, height: 800 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, null, 'draft-reverted-list-900');

  await page.getByRole('button', { name: '通知中心', exact: true }).click();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, null, 'notifications-narrow-900');
});

test('自动整理模式下进入整理页默认展示处理记录并提示剩余待确认数', async ({ page }) => {
  await page.setViewportSize({ width: 1360, height: 900 });
  const now = '2026-10-19T10:00:00Z';
  const pendingDraft = {
    id: 'auto-pending-1',
    can_apply: true,
    kind: 'playlist',
    title: '手动核对导入歌单',
    payload: { name: '手动核对导入歌单', track_ids: [] },
    evidence: [{ source: '本地规则', summary: '待人工核对确认' }],
    status: 'pending',
    version: 1,
    approved_version: null,
    created_at: now,
    updated_at: now,
    revertible: false,
    reverted_at: null,
    result: null,
  };
  const historyDrafts = [
    {
      id: 'auto-applied-1',
      can_apply: true,
      kind: 'metadata',
      title: '自动补全《夜航船》年份',
      payload: { track_id: 'track-auto-1', metadata_version: 2, overrides: { date: '2016-01-01' } },
      before: { title: '夜航船', date: null },
      evidence: [{ source: '曲库核对', summary: '自动整理已应用' }],
      status: 'applied',
      version: 2,
      approved_version: 1,
      created_at: now,
      updated_at: now,
      revertible: true,
      reverted_at: null,
      result: { track_id: 'track-auto-1', application_mode: 'automatic' },
    },
    {
      id: 'auto-reverted-1',
      can_apply: true,
      kind: 'playlist',
      title: '历史撤销歌单',
      payload: { name: '历史撤销歌单', track_ids: [] },
      evidence: [{ source: '本地规则', summary: '此前已撤销' }],
      status: 'reverted',
      version: 3,
      approved_version: 2,
      created_at: now,
      updated_at: now,
      revertible: false,
      reverted_at: now,
      result: null,
    },
  ];

  await page.route('**/api/v1/agent/application-policy', (route) =>
    route.fulfill({
      json: {
        mode: 'automatic',
        kinds: ['metadata', 'playlist'],
        version: 1,
        allowed_kinds: ['metadata', 'playlist'],
      },
    }),
  );
  await page.route('**/api/v1/agent/drafts?*', (route) => {
    const status = new URL(route.request().url()).searchParams.get('status') || '';
    const items = status === 'pending' ? [pendingDraft] : historyDrafts;
    return route.fulfill({ json: { items, total: items.length, limit: 20, offset: 0 } });
  });

  await login(page);
  await section(page, '待审 AI 草案');

  await expect(page.getByRole('button', { name: '全部', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  await expect(
    page.getByRole('button', { name: '查看草案 自动补全《夜航船》年份', exact: true }),
  ).toBeVisible();
  await expect(
    page.getByRole('button', { name: '查看草案 历史撤销歌单', exact: true }),
  ).toBeVisible();
  await expect(page.getByRole('button', { name: '待确认 · 1', exact: true })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, null, 'organize-auto-history-1360');

  await page.setViewportSize({ width: 900, height: 800 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, null, 'organize-auto-history-900');
  await page.setViewportSize({ width: 1360, height: 900 });

  await page.getByRole('button', { name: '待确认 · 1', exact: true }).click();
  await expect(
    page.getByRole('button', { name: '查看草案 手动核对导入歌单', exact: true }),
  ).toBeVisible();
  await expect(page.getByRole('button', { name: '处理记录', exact: true })).toBeVisible();

  await page.getByRole('button', { name: '处理记录', exact: true }).click();
  await expect(page.getByRole('button', { name: '全部', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  await expect(
    page.getByRole('button', { name: '查看草案 自动补全《夜航船》年份', exact: true }),
  ).toBeVisible();
});

test('歌单增量 patch 草案仅加载变更曲目并支持应用与一键撤销', async ({ page }) => {
  await page.setViewportSize({ width: 1360, height: 900 });
  const now = '2026-10-19T11:00:00Z';
  const fetchedTrackIds: string[] = [];

  let draft: Record<string, unknown> = {
    id: 'pl-patch-1',
    can_apply: true,
    kind: 'playlist',
    title: '微调《深夜电台》歌单',
    payload: {
      operation: 'patch',
      playlist_id: 'pl-1',
      playlist_version: 2,
      name: '深夜电台精选',
      add_track_ids: ['track-add-1'],
      remove_track_ids: ['track-rem-1'],
    },
    before: { name: '深夜电台', track_count: 18, operation: 'patch' },
    evidence: [{ source: '个人听歌偏好', summary: '补充近期常听并移出不匹配曲目' }],
    status: 'pending',
    version: 1,
    approved_version: null,
    created_at: now,
    updated_at: now,
    revertible: false,
    reverted_at: null,
    result: null,
  };

  await page.route('**/api/v1/tracks/*', async (route) => {
    const id = decodeURIComponent(route.request().url().split('/tracks/')[1]?.split('?')[0] || '');
    fetchedTrackIds.push(id);
    if (id === 'track-add-1') {
      return route.fulfill({
        json: { id, title: '新增夜曲', artists: ['歌手甲'], album: '深夜专辑' },
      });
    }
    return route.fulfill({
      json: { id, title: '移出旧歌', artists: ['歌手乙'], album: '旧专辑' },
    });
  });

  await page.route('**/api/v1/agent/drafts?*', (route) =>
    route.fulfill({ json: { items: [draft], total: 1, limit: 20, offset: 0 } }),
  );

  await page.route('**/api/v1/agent/drafts/pl-patch-1/accept', (route) => {
    draft = {
      ...draft,
      status: 'applied',
      version: 2,
      approved_version: 1,
      revertible: true,
      result: { playlist_id: 'pl-1', application_mode: 'manual' },
    };
    return route.fulfill({ json: draft });
  });

  await page.route('**/api/v1/agent/drafts/pl-patch-1/revert', (route) => {
    draft = {
      ...draft,
      status: 'reverted',
      version: 3,
      revertible: false,
      reverted_at: now,
    };
    return route.fulfill({ json: draft });
  });

  await login(page);
  await section(page, '待审 AI 草案');

  await page.getByRole('button', { name: '查看草案 微调《深夜电台》歌单', exact: true }).click();
  const detail = page.getByRole('article', { name: '草案详情' });
  await expect(detail).toContainText('深夜电台精选 · 新增 1 首 / 移出 1 首');
  await expect(detail).toContainText('现有歌单：深夜电台 · 18 首 → 深夜电台精选');
  await expect(detail).toContainText('将移出的歌曲');
  await expect(detail).toContainText('移出旧歌');
  await expect(detail).toContainText('歌手乙 · 旧专辑');
  await expect(detail).toContainText('将新增的歌曲');
  await expect(detail).toContainText('新增夜曲');
  expect(fetchedTrackIds.sort()).toEqual(['track-add-1', 'track-rem-1']);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, detail, 'playlist-patch-pending-1360');

  await detail.getByRole('button', { name: '接受并应用', exact: true }).click();
  await expect(detail).toContainText('应用结果：歌单已保存。');
  await expect(detail.getByRole('button', { name: '撤销此变更', exact: true })).toBeVisible();
  await maybeShot(page, detail, 'playlist-patch-applied-1360');

  await page.setViewportSize({ width: 900, height: 800 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, null, 'playlist-patch-applied-900');

  await detail.getByRole('button', { name: '撤销此变更', exact: true }).click();
  await expect(detail).toContainText('已撤销');
  await expect(detail).toContainText('目标对象已恢复为应用前状态');
  await expect(page.getByRole('region', { name: '资料核对' })).toContainText(
    '已撤销此变更，目标内容已恢复。',
  );
});

test('lyrics_batch 草案展示逐曲对比、校验 preview_digest 且支持二次确认整批撤销', async ({
  page,
}) => {
  await page.setViewportSize({ width: 1360, height: 900 });
  const now = '2026-10-19T12:00:00Z';
  const digest = 'b'.repeat(64);
  const acceptBodies: Record<string, unknown>[] = [];

  let draft: Record<string, unknown> = {
    id: 'lyr-batch-1',
    can_apply: true,
    kind: 'lyrics_batch',
    title: '批量补全《夜航》专辑歌词',
    payload: {
      scan_id: 'scan-1',
      items: [
        { item_id: 'item-1', candidate_id: 'cand-1', offset_ms: 0 },
        { item_id: 'item-2', candidate_id: 'cand-2', offset_ms: 120 },
      ],
    },
    before: {
      scan_id: 'scan-1',
      count: 2,
      items: [
        {
          item_id: 'item-1',
          track_id: 't1',
          title: '夜航序曲',
          candidate_id: 'cand-1',
          offset_ms: 0,
          provider: 'fixture-source',
          match: { title: 'exact' },
          current_quality: { level: 0, label: '无歌词' },
          candidate_quality: { level: 3, label: '双语逐行' },
          current_lines: [],
          candidate_lines: [{ text: '夜风吹过甲板', translation: 'Night breeze over deck' }],
        },
        {
          item_id: 'item-2',
          track_id: 't2',
          title: '深海回响',
          candidate_id: 'cand-2',
          offset_ms: 120,
          provider: 'fixture-source',
          match: { title: 'exact' },
          current_quality: { level: 1, label: '纯文本' },
          candidate_quality: { level: 5, label: '双语逐字' },
          current_lines: [{ text: '旧歌词文本' }],
          candidate_lines: [{ text: '潮汐缓缓退去', translation: 'The tide slowly recedes' }],
        },
      ],
    },
    evidence: [{ source: '歌词扫描', summary: '共 2 首达到目标双语质量' }],
    status: 'pending',
    version: 1,
    approved_version: null,
    preview_digest: digest,
    created_at: now,
    updated_at: now,
    revertible: false,
    reverted_at: null,
    result: null,
  };

  await page.route('**/api/v1/agent/drafts?*', (route) =>
    route.fulfill({ json: { items: [draft], total: 1, limit: 20, offset: 0 } }),
  );

  await page.route('**/api/v1/agent/drafts/lyr-batch-1/accept', async (route) => {
    acceptBodies.push(route.request().postDataJSON() as Record<string, unknown>);
    draft = {
      ...draft,
      status: 'applied',
      version: 2,
      approved_version: 1,
      revertible: true,
      result: { scan_id: 'scan-1', track_ids: ['t1', 't2'], application_mode: 'manual' },
    };
    return route.fulfill({ json: draft });
  });

  await page.route('**/api/v1/agent/drafts/lyr-batch-1/revert', (route) => {
    draft = {
      ...draft,
      status: 'reverted',
      version: 3,
      revertible: false,
      reverted_at: now,
    };
    return route.fulfill({ json: draft });
  });

  await login(page);
  await section(page, '待审 AI 草案');

  await page
    .getByRole('button', { name: '查看草案 批量补全《夜航》专辑歌词', exact: true })
    .click();
  const detail = page.getByRole('article', { name: '草案详情' });
  await expect(detail).toContainText('2 首歌曲 · 整批应用歌词，任一冲突时整批取消。');
  await expect(detail).toContainText('夜航序曲 · 来源：fixture-source');
  await expect(detail).toContainText('深海回响 · 来源：fixture-source');
  await expect(detail).toContainText('夜风吹过甲板 / Night breeze over deck');
  await expect(detail).toContainText('来源：fixture-source · 偏移 120 ms');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, detail, 'lyrics-batch-pending-1360');

  await detail.getByRole('button', { name: '接受并应用', exact: true }).click();
  expect(acceptBodies[0]?.preview_digest).toBe(digest);
  await expect(detail.getByRole('button', { name: '撤销此变更', exact: true })).toBeVisible();

  await page.setViewportSize({ width: 900, height: 800 });
  await detail.getByRole('button', { name: '撤销此变更', exact: true }).click();
  await expect(detail).toContainText(
    '将整批恢复为应用前的歌词状态，若任一曲目或其音频文件已变化则整批取消。',
  );
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, null, 'lyrics-batch-confirm-900');

  await detail.getByRole('button', { name: '确认撤销', exact: true }).click();
  await expect(detail).toContainText('已撤销');
  await expect(detail).toContainText('目标对象已恢复为应用前状态');
});

test('同专辑封面复用 cover 草案展示来源曲目与目标列表并要求预览后应用', async ({ page }) => {
  await page.setViewportSize({ width: 1360, height: 900 });
  const now = '2026-10-19T12:10:00Z';
  const digest = 'c'.repeat(64);
  const tinyPng = Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aF1cAAAAASUVORK5CYII=',
    'base64',
  );

  let draft: Record<string, unknown> = {
    id: 'cover-reuse-1',
    can_apply: true,
    kind: 'cover',
    title: '复用同专辑封面至缺失曲目',
    payload: {
      source_track_id: 'src-1',
      source_metadata_version: 1,
      image_sha256: 'd'.repeat(64),
      candidate_key: 'e'.repeat(64),
      targets: [
        { track_id: 't1', metadata_version: 1 },
        { track_id: 't2', metadata_version: 1 },
      ],
    },
    before: {
      track_id: 't1',
      title: '第二曲',
      has_cover: false,
      source_track_id: 'src-1',
      source_title: '第一曲（带原图）',
      provider: 'album_track',
      source_url: null,
      items: [
        { track_id: 't1', title: '第二曲', metadata_version: 1, has_cover: false },
        { track_id: 't2', title: '第三曲', metadata_version: 1, has_cover: false },
      ],
    },
    evidence: [{ source: '同专辑曲目封面', summary: '复用同专辑第一曲内嵌原图至缺封面曲目' }],
    status: 'pending',
    version: 1,
    approved_version: null,
    preview_digest: digest,
    created_at: now,
    updated_at: now,
    revertible: false,
    reverted_at: null,
    result: null,
  };

  await page.route('**/api/v1/agent/drafts?*', (route) =>
    route.fulfill({ json: { items: [draft], total: 1, limit: 20, offset: 0 } }),
  );
  await page.route('**/api/v1/agent/drafts/cover-reuse-1/cover-preview*', (route) =>
    route.fulfill({ status: 200, contentType: 'image/png', body: tinyPng }),
  );
  await page.route('**/api/v1/agent/drafts/cover-reuse-1/accept', (route) => {
    draft = {
      ...draft,
      status: 'applied',
      version: 2,
      approved_version: 1,
      revertible: true,
      result: { track_id: 't1', track_ids: ['t1', 't2'], application_mode: 'manual' },
    };
    return route.fulfill({ json: draft });
  });

  await login(page);
  await section(page, '待审 AI 草案');

  await page
    .getByRole('button', { name: '查看草案 复用同专辑封面至缺失曲目', exact: true })
    .click();
  const detail = page.getByRole('article', { name: '草案详情' });
  await expect(detail).toContainText('复用《第一曲（带原图）》的封面至同专辑 2 首歌曲');
  await expect(detail).toContainText('将覆盖以下 2 首歌曲的封面');
  await expect(detail).toContainText('第二曲');
  await expect(detail).toContainText('第三曲');

  const acceptBtn = detail.getByRole('button', { name: '接受并应用', exact: true });
  await expect(acceptBtn).toBeEnabled();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, detail, 'cover-reuse-pending-1360');

  await page.setViewportSize({ width: 900, height: 800 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await maybeShot(page, null, 'cover-reuse-pending-900');

  await acceptBtn.click();
  await expect(detail).toContainText('应用结果：歌曲信息已更新。');
  await expect(detail.getByRole('button', { name: '撤销此变更', exact: true })).toBeVisible();
});
