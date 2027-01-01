import {
  inspectOptions,
  chooseOption,
  openBookLibrary,
  login,
  manageTab,
  section,
  test,
} from './helpers';
import { expect, type Locator, type Page } from '@playwright/test';
import { copyFile, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { AgentDraft } from '../src/agent-api';

test.use({ serviceWorkers: 'block' });

const headers = { 'X-Wildstring-Client': 'web' };
const destination = fileURLToPath(
  new URL('../../../artifacts/bookshelf-series-visual/', import.meta.url),
);
const series = '北岸来信';
const titles = ['北岸来信全集', '北岸来信 · 第一卷', '北岸来信 · 第二卷'];

async function capture(page: Page, state: string, detail?: Locator) {
  for (const [width, height] of [
    [1360, 900],
    [1024, 720],
    [390, 844],
  ]) {
    await page.setViewportSize({ width, height });
    for (const theme of ['light', 'dark']) {
      await page.evaluate((value) => {
        localStorage.setItem('wildstring-theme', value);
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
      }, theme);
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      const path = join(destination, `${width}x${height}-${theme}-${state}`);
      const resetScroll = () =>
        page.evaluate(() => {
          window.scrollTo(0, 0);
          document.querySelector('main')?.scrollTo(0, 0);
        });
      await resetScroll();
      expect(
        await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth),
      ).toBe(true);
      await page.screenshot({ path: `${path}.png`, scale: 'css', animations: 'disabled' });
      if (detail) {
        await resetScroll();
        expect(
          await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth),
        ).toBe(true);
        await detail.screenshot({
          path: `${path}-detail.png`,
          scale: 'css',
          animations: 'disabled',
          // The full-width fixed transport can cross tall locator captures.
          style: '.player { visibility: hidden; }',
        });
      }
    }
  }
  await page.setViewportSize({ width: 1360, height: 900 });
}

async function createLibrary(page: Page, name: string, source?: string): Promise<string> {
  const response = await page.request.post('/api/v1/book-libraries', {
    headers,
    data: {
      name,
      source_roots: source ? [source] : [],
      paused_source_roots: source ? [source] : [],
    },
  });
  expect(response.status()).toBe(201);
  return (await response.json()).id;
}

async function upload(
  page: Page,
  libraryId: string,
  title: string,
  index?: number | null,
): Promise<string> {
  const response = await page.request.post('/api/v1/books', {
    headers,
    multipart: {
      library_id: libraryId,
      file: {
        name: `${title}.txt`,
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n' + '从北岸寄出的一封信。'.repeat(80)),
      },
    },
  });
  expect(response.status()).toBe(201);
  const { id } = await response.json();
  const update = await page.request.patch(`/api/v1/books/${id}/metadata`, {
    headers,
    data: {
      title,
      authors: ['林雨'],
      ...(index !== undefined ? { series_name: series, series_index: index } : {}),
    },
  });
  expect(update.ok()).toBeTruthy();
  return id;
}

async function createConnection(page: Page): Promise<string> {
  const response = await page.request.post('/api/v1/agent/connections', {
    headers,
    data: {
      name: '书目测试模型',
      background_allowed: true,
      model: 'curation-fixture',
      base_url: 'https://model.example/v1',
    },
  });
  expect(response.ok()).toBeTruthy();
  await page.reload();
  return (await response.json()).id;
}

async function draft(
  page: Page,
  kind: 'book_curation' | 'book_curation_batch',
  title: string,
  payload: object,
): Promise<AgentDraft> {
  const response = await page.request.post('/api/v1/agent/drafts', {
    headers,
    data: {
      kind,
      title,
      payload,
      evidence: [{ source: '书目元数据', summary: '核对书名、署名和系列归属。' }],
    },
  });
  expect(response.ok()).toBeTruthy();
  return response.json();
}

const job = {
  job_id: 'fixture-job',
  status: 'running',
  candidate_count: 2,
  draft_ids: [],
  summary: '',
};

test('书架默认折叠系列，可展开、返回、筛选和平铺', async ({ page }) => {
  test.setTimeout(65000);
  await login(page);
  const libraryId = await createLibrary(page, '系列样本书库');
  const last = await upload(page, libraryId, titles[2], 2);
  await upload(page, libraryId, titles[0], null);
  await upload(page, libraryId, titles[1], 1);
  await upload(page, libraryId, '远方车站');
  const saved = await page.request.put(`/api/v1/books/${last}/reading-progress`, {
    headers,
    data: {
      spine_index: 0,
      block_index: 0,
      char_offset: 2,
      session_id: 'series-resume-fixture',
      device_id: 'fixture',
      base_version: 0,
      sequence: 1,
    },
  });
  expect(saved.ok(), await saved.text()).toBeTruthy();
  const flatRequests: string[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.pathname === '/api/v1/books' && !url.searchParams.has('group_by_series'))
      flatRequests.push(url.search);
  });
  await section(page, '书架');
  await openBookLibrary(page, libraryId);
  const card = page.getByRole('button', { name: `${series} · 共 3 册`, exact: true });
  await expect(card).toBeVisible();
  await expect(card.locator('img')).toHaveCount(0);
  await expect(page.getByRole('button', { name: new RegExp(titles[0]) })).toHaveCount(0);
  await expect(
    page.getByRole('button', { name: `继续阅读《${titles[2]}》`, exact: true }),
  ).toBeVisible();
  expect(flatRequests).toEqual([]);
  await capture(page, 'series-shelf');

  await card.click();
  const listTitles = page.locator('.bookshelf-grid [data-book-id] strong');
  await expect(page.getByRole('heading', { name: series, exact: true })).toBeVisible();
  await expect(listTitles).toHaveText(titles);
  await capture(page, 'series-detail');
  await page.getByRole('button', { name: '批量管理', exact: true }).click();
  await expect(page.locator('.bookshelf-grid').getByRole('checkbox')).toHaveCount(3);
  await page.getByRole('button', { name: '完成选择', exact: true }).click();
  await page.getByRole('button', { name: /返回书架/ }).click();
  await expect(card).toBeVisible();

  const filter = page.getByRole('combobox', { name: '全部系列' });
  await inspectOptions(filter, async (options) => {
    await expect(options.filter({ hasText: `${series} (3)` })).toBeAttached();
  });
  await page.getByRole('searchbox', { name: '查找书籍' }).fill('远方车站');
  await expect(listTitles).toHaveText(['远方车站']);
  await chooseOption(filter, series);
  await expect(listTitles).toHaveText(titles);
  await chooseOption(filter, '');
  await page.getByRole('button', { name: '平铺全部' }).click();
  await expect(listTitles).toHaveCount(4);
  await page.getByRole('button', { name: '按系列' }).click();
  await expect(card).toBeVisible();
});

test('同库批量 AI 整理和整批草案连续审阅', async ({ page }) => {
  test.setTimeout(90000);
  await login(page);
  const libraryId = await createLibrary(page, '海岸书库');
  const otherLibrary = await createLibrary(page, '山谷书库');
  const first = await upload(page, libraryId, '潮汐信笺');
  const second = await upload(page, libraryId, '码头日志');
  const other = await upload(page, otherLibrary, '山谷日记');
  const connectionId = await createConnection(page);
  try {
    const next = await draft(page, 'book_curation', '山谷书目草案', {
      book_id: other,
      metadata: { authors: ['周岚'] },
    });
    const old = await draft(page, 'book_curation', '潮汐旧草案', {
      book_id: first,
      metadata: { authors: ['周岚'] },
    });
    let created: AgentDraft;
    let polls = 0;
    await page.route(`**/api/v1/agent/book-libraries/${libraryId}/curate-batch`, async (route) => {
      const data = route.request().postDataJSON();
      expect(data).toMatchObject({
        mode: 'selection',
        connection_id: connectionId,
        max_calls: 8,
        instructions: '统一书目署名',
        locale: 'zh-CN',
      });
      expect([...data.book_ids].sort()).toEqual([first, second].sort());
      created = await draft(page, 'book_curation_batch', '海岸书目整理草案', {
        items: [
          { book_id: first, metadata: { title: '潮汐来信', authors: ['林雨', '周岚'] } },
          {
            book_id: second,
            metadata: { title: '北岸码头日志', series_name: '海岸声音档案', series_index: 2 },
          },
        ],
      });
      return route.fulfill({ status: 202, json: job });
    });
    await page.route('**/api/v1/agent/book-curation-jobs/fixture-job', (route) =>
      route.fulfill({
        json: ++polls === 1 ? job : { ...job, status: 'completed', draft_ids: [created.id] },
      }),
    );

    await section(page, '书架');
    await page.getByRole('button', { name: '批量管理', exact: true }).click();
    const firstBook = page.getByRole('checkbox', { name: /潮汐信笺/ });
    const secondBook = page.getByRole('checkbox', { name: /码头日志/ });
    const otherBook = page.getByRole('checkbox', { name: /山谷日记/ });
    const open = page.getByRole('button', { name: 'AI 整理', exact: true });
    const dialog = page.getByRole('dialog', { name: 'AI 整理' });
    const submit = dialog.getByRole('button', { name: 'AI 整理', exact: true });
    await firstBook.click();
    await otherBook.click();
    await expect(open).toHaveCount(0);
    await expect(page.getByRole('status').filter({ hasText: '请只选择同一个书库' })).toBeVisible();
    await otherBook.click();
    await secondBook.click();
    await open.click();
    const model = dialog.getByRole('combobox', { name: 'AI 连接' });
    await expect(model).toHaveAttribute('data-value', 'auto');
    await chooseOption(model, connectionId);
    await expect(dialog.getByLabel('模型轮数上限（1–24）')).toBeHidden();
    await dialog.getByLabel('整理说明（可选）').fill('统一书目署名');
    await capture(page, 'selection-dialog');
    await dialog.getByText('高级设置', { exact: true }).click();
    const batchMaxCalls = dialog.getByLabel('模型轮数上限（1–24）');
    await expect(batchMaxCalls).toHaveValue('8');
    await batchMaxCalls.fill('25');
    await expect(dialog.getByRole('alert')).toContainText('1–24');
    await expect(submit).toBeDisabled();
    await batchMaxCalls.fill('8');
    await expect(dialog.getByRole('alert')).toHaveCount(0);
    await expect(submit).toBeEnabled();
    await submit.click();
    await expect(dialog.getByRole('status')).toHaveText('正在识别书目信息…');
    await expect(dialog.getByRole('status')).toHaveText('已生成 1 份待确认草案');
    expect(polls).toBe(2);
    await dialog.getByRole('button', { name: '审阅本次 1 份草案' }).click();

    await expect(page.getByText('第 1 / 1 份')).toBeVisible();
    const detail = page.getByRole('article', { name: '草案详情' });
    await expect(detail.getByText('共 2 本书')).toBeVisible();
    await expect(detail.getByRole('cell', { name: '潮汐来信', exact: true })).toBeVisible();
    await expect(detail.getByRole('cell', { name: '北岸码头日志', exact: true })).toBeVisible();
    await expect(detail.getByRole('button', { name: '修改草案' })).toBeDisabled();
    await capture(page, 'batch-draft', detail.locator(':scope > .book-curation-preview'));
    const acceptance = page.waitForRequest((request) =>
      request.url().endsWith(`/drafts/${created.id}/accept`),
    );
    await detail.getByRole('button', { name: '接受并继续' }).click();
    expect((await acceptance).postDataJSON().preview_digest).toBe(created!.preview_digest);
    await expect(page.getByText('本次审阅总结')).toBeVisible();
    await expect(page.getByText(next.title)).toHaveCount(0);
    await page.getByRole('button', { name: '查看全部草案' }).click();
    await page.getByRole('button', { name: '查看草案 ' + next.title }).click();
    const applied = await (await page.request.get(`/api/v1/agent/drafts/${created!.id}`)).json();
    expect(applied.status).toBe('applied');
    expect(applied.result.book_ids.sort()).toEqual([first, second].sort());
    expect(applied.result.superseded_draft_ids).toContain(old.id);
    const policy = await (await page.request.get('/api/v1/agent/application-policy')).json();
    expect(policy.allowed_kinds).not.toContain('book_curation_batch');
    await detail.getByRole('button', { name: '拒绝草案', exact: true }).click();
  } finally {
    await page.request.delete(`/api/v1/agent/connections/${connectionId}`, { headers });
  }
});

test('书库规则扫描先完成，按需跳过干净增量或打开已生成的草案', async ({ page }) => {
  test.setTimeout(65000);
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'wildstring-series-scan-'));
  const connectionId = await createConnection(page);
  try {
    const name = '扫描识别样本库';
    const libraryId = await createLibrary(page, name, source);
    const first = await upload(page, libraryId, '沿海手记');
    let seed: string[];
    let batches = 0;
    let scans = 0;
    await page.route(`**/api/v1/book-libraries/${libraryId}/scan`, async (route) => {
      const response = await route.fetch();
      const result = await response.json();
      expect(result.status).toBe('completed');
      seed = result.affected_book_ids;
      scans++;
      return route.fulfill({ response });
    });
    await page.route(`**/api/v1/agent/book-libraries/${libraryId}/curate-batch`, async (route) => {
      expect(route.request().postDataJSON()).toEqual({
        mode: 'scan',
        seed_book_ids: seed,
        max_calls: 8,
        locale: 'zh-CN',
      });
      batches++;
      if (batches === 1) {
        expect(scans).toBe(2);
        const clean = await route.fetch();
        expect(clean.status()).toBe(200);
        expect(await clean.json()).toMatchObject({
          status: 'skipped_clean',
          candidate_count: 0,
          draft_ids: [],
        });
        return route.fulfill({ response: clean });
      }
      expect(seed.length).toBeGreaterThan(0);
      expect(scans).toBe(batches === 2 ? 3 : 4);
      return route.fulfill({ status: 202, json: job });
    });
    await page.route('**/api/v1/agent/book-curation-jobs/fixture-job', async (route) => {
      if (batches === 2) {
        return route.fulfill({
          json: { ...job, status: 'failed', error_code: 'ai_run_budget_exhausted' },
        });
      }
      const created = await draft(page, 'book_curation_batch', '扫描后的书目草案', {
        items: [{ book_id: first, metadata: { title: '沿海手记校订本' } }],
      });
      return route.fulfill({ json: { ...job, status: 'completed', draft_ids: [created.id] } });
    });

    await manageTab(page, '书库与存储');
    const panel = page.getByRole('region', { name: '书库与存储配置' });
    await panel.getByRole('button', { name, exact: true }).click();
    const optIn = panel.getByRole('checkbox', { name: '扫描后按需启用 AI 识别' });
    const scan = panel.getByRole('button', { name: '立即扫描', exact: true });
    await expect(optIn).not.toBeChecked();
    await scan.click();
    await expect.poll(() => scans).toBe(1);
    await expect(scan).toBeEnabled();
    expect(batches).toBe(0);
    await optIn.check();
    await expect(panel.getByLabel('模型轮数上限（1–24）')).toBeHidden();
    await capture(page, 'scan-opt-in', panel.locator('.book-curation-scan'));
    const scanAdvanced = panel.getByText('高级设置', { exact: true });
    await scanAdvanced.click();
    const scanMaxCalls = panel.getByLabel('模型轮数上限（1–24）');
    await expect(scanMaxCalls).toHaveValue('8');
    await scanMaxCalls.fill('25');
    await expect(panel.getByRole('alert')).toContainText('1–24');
    await expect(scan).toBeDisabled();
    await scanMaxCalls.fill('8');
    await expect(panel.getByRole('alert')).toHaveCount(0);
    await expect(scan).toBeEnabled();
    await scanAdvanced.click();
    await scan.click();
    await expect(panel.getByText('规则扫描已完成，未发现疑点，未调用模型。')).toBeVisible();
    await writeFile(
      join(source, '新入库的旅行记录.txt'),
      '第一章\n' + '沿着潮水的方向走。'.repeat(80),
    );
    await scan.click();
    await expect(panel.getByRole('alert')).toContainText('本地扫描已完成；AI 识别未完成');
    await expect(panel.getByRole('alert')).toContainText('已达到本次模型轮数上限');
    await expect(panel.locator('.book-scan-status')).toContainText('扫描完成');
    await writeFile(
      join(source, '再次扫描的旅行记录.txt'),
      '第二章\n' + '远处有另一座港口。'.repeat(80),
    );
    await scan.click();
    await expect(panel.getByText('已生成 1 份待确认草案')).toBeVisible();
    await panel.getByRole('button', { name: '审阅本次 1 份草案' }).click();
    await expect(page.getByRole('heading', { name: '扫描后的书目草案' })).toBeVisible();
    await page.getByRole('button', { name: '拒绝并继续', exact: true }).click();
  } finally {
    await page.request.delete(`/api/v1/agent/connections/${connectionId}`, { headers });
    await rm(source, { recursive: true, force: true });
  }
});

test('有声书支持系列连播、演播者一致校验、偏好持久化与冲突阻断', async ({ page }) => {
  test.setTimeout(90000);
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'ws-series-autoplay-'));
  const fixture = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
  const libraryId = await createLibrary(page, `连播测试书库 ${Date.now()}`, source);
  const autoplaySeries = '海上夜航';
  const progressWrites: Array<{ bookId: string; completed: boolean; pos: number }> = [];
  let injectConflictOnce = false;
  let listeningBook1Id = '';

  const onProgressRoute = async (route: import('@playwright/test').Route) => {
    const req = route.request();
    const url = req.url();
    const match = url.match(/\/api\/v1\/books\/([^/]+)\/listening-progress$/);
    if (req.method() === 'PUT' && match) {
      const body = req.postDataJSON() as { completed?: boolean; chapter_position_ms?: number };
      progressWrites.push({
        bookId: match[1],
        completed: Boolean(body.completed),
        pos: Number(body.chapter_position_ms ?? 0),
      });
      if (injectConflictOnce && match[1] === listeningBook1Id && body.completed) {
        injectConflictOnce = false;
        await route.fulfill({
          status: 409,
          contentType: 'application/json',
          body: JSON.stringify({ detail: 'checkpoint_conflict' }),
        });
        return;
      }
    }
    await route.continue();
  };

  await page.route('**/api/v1/books/*/listening-progress', onProgressRoute);

  try {
    const folder1 = join(source, `${autoplaySeries} 第1卷`);
    const folder3 = join(source, `${autoplaySeries} 第3卷`);
    const folder4 = join(source, `${autoplaySeries} 第4卷`);
    await Promise.all([
      mkdir(folder1, { recursive: true }),
      mkdir(folder3, { recursive: true }),
      mkdir(folder4, { recursive: true }),
    ]);
    await Promise.all([
      copyFile(fixture, join(folder1, '01.mp3')),
      copyFile(fixture, join(folder1, '02.mp3')),
      copyFile(fixture, join(folder3, '01.mp3')),
      copyFile(fixture, join(folder3, '02.mp3')),
      copyFile(fixture, join(folder4, '01.mp3')),
      copyFile(fixture, join(folder4, '02.mp3')),
    ]);
    const scanRes = await page.request.post(`/api/v1/book-libraries/${libraryId}/scan`, {
      headers,
    });
    expect(scanRes.status()).toBe(200);

    const listRes = await page.request.get(`/api/v1/books?library_id=${libraryId}&limit=50`);
    const scannedItems = (await listRes.json()).items as Array<{ id: string; title: string }>;
    const book1 = scannedItems.find((item) => item.title.includes('第1卷'))!;
    const book3 = scannedItems.find((item) => item.title.includes('第3卷'))!;
    const book4 = scannedItems.find((item) => item.title.includes('第4卷'))!;
    expect(book1 && book3 && book4).toBeTruthy();
    listeningBook1Id = book1.id;

    for (const [id, title, index, narrators] of [
      [book1.id, '海上夜航 · 第一卷', 1, ['周建龙']],
      [book3.id, '海上夜航 · 第三卷', 3, ['周建龙']],
      [book4.id, '海上夜航 · 第四卷', 4, ['艾宝良']],
    ] as const) {
      const patch = await page.request.patch(`/api/v1/books/${id}/metadata`, {
        headers,
        data: {
          title,
          authors: ['林雨'],
          series_name: autoplaySeries,
          series_index: index,
          narrators: [...narrators],
        },
      });
      expect(patch.ok()).toBeTruthy();
    }

    const txtRes = await page.request.post('/api/v1/books', {
      headers,
      multipart: {
        library_id: libraryId,
        file: {
          name: '海上夜航第二卷.txt',
          mimeType: 'text/plain',
          buffer: Buffer.from('第一章\n' + '夜航日志文字版内容。'.repeat(80)),
        },
      },
    });
    expect(txtRes.status()).toBe(201);
    const { id: book2Id } = await txtRes.json();
    await page.request.patch(`/api/v1/books/${book2Id}/metadata`, {
      headers,
      data: {
        title: '海上夜航 · 第二卷文字',
        authors: ['林雨'],
        series_name: autoplaySeries,
        series_index: 2,
      },
    });

    const openAndPlayBook = async (bookTitle: string) => {
      await section(page, '书架');
      await openBookLibrary(page, libraryId);
      const seriesCard = page.getByRole('button', {
        name: `${autoplaySeries} · 共 4 册`,
        exact: true,
      });
      const bookCard = page.getByRole('button', { name: bookTitle, exact: false });
      await expect(seriesCard.or(bookCard).first()).toBeVisible();
      await expect(async () => {
        if (await seriesCard.isVisible().catch(() => false)) {
          await seriesCard.click({ timeout: 2000 });
        }
        await expect(bookCard.first()).toBeVisible({ timeout: 1000 });
        await bookCard.first().click({ timeout: 2000 });
      }).toPass({ timeout: 15000 });
      await page.getByRole('button', { name: /^(?:收听|继续收听|重新收听)$/ }).click();
    };

    const waitAudioPlaying = async (expectedBookId: string, fileIndex = 0) => {
      const audioEl = page.locator(
        `audio[src*="/api/v1/books/${expectedBookId}/audiobook/files/${fileIndex}/stream"]`,
      );
      await expect(audioEl).toHaveCount(1);
      await expect
        .poll(() =>
          audioEl.evaluate(
            (el: HTMLAudioElement) => Number.isFinite(el.duration) && el.duration > 0 && !el.paused,
          ),
        )
        .toBe(true);
      await expect(playerBar.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
      return audioEl;
    };

    const finishLastChapter = async (bookId: string) => {
      await waitAudioPlaying(bookId, 0);
      await playerBar.getByRole('button', { name: '下一章', exact: true }).click();
      const lastAudio = await waitAudioPlaying(bookId, 1);
      await lastAudio.evaluate((el: HTMLAudioElement) => {
        el.currentTime = Math.max(0, el.duration - 0.1);
      });
      return lastAudio;
    };

    await openAndPlayBook('海上夜航 · 第一卷');
    const playerBar = page.locator('.book-player-bar');
    const desktopAutoplay = playerBar
      .locator('.book-series-autoplay-toggle')
      .getByRole('checkbox', { name: '系列连播', exact: true });
    await expect(playerBar.locator('.now-playing-credits .now-playing-link')).toHaveText(
      '海上夜航 · 第一卷',
    );
    await expect(desktopAutoplay).toBeChecked();
    await waitAudioPlaying(book1.id, 0);
    await capture(page, 'series-autoplay-player');

    await page.setViewportSize({ width: 390, height: 844 });
    await expect(playerBar).toHaveCSS('height', '64px');
    await playerBar.getByRole('button', { name: '展开有声书播放器', exact: true }).click();
    const stage = page.getByRole('dialog', { name: '展开有声书播放器' });
    const mobileAutoplay = stage.getByRole('checkbox', { name: '系列连播', exact: true });
    await expect(mobileAutoplay).toBeVisible();
    await expect(mobileAutoplay).toBeChecked();
    await stage.getByRole('button', { name: /收起/ }).click();
    await expect(stage).toBeHidden();
    await page.setViewportSize({ width: 1360, height: 900 });

    const writesBeforeAdvance = progressWrites.length;
    await finishLastChapter(book1.id);

    await expect(playerBar.locator('.now-playing-credits .now-playing-link')).toHaveText(
      '海上夜航 · 第三卷',
      {
        timeout: 15000,
      },
    );
    const book1Progress = await (
      await page.request.get(`/api/v1/books/${book1.id}/listening-progress`)
    ).json();
    expect(book1Progress.completed).toBe(true);
    await waitAudioPlaying(book3.id, 0);

    const book1CompletedWrite = progressWrites
      .slice(writesBeforeAdvance)
      .find((item) => item.bookId === book1.id && item.completed);
    expect(book1CompletedWrite).toBeTruthy();
    const dirtyWritesToBook3 = progressWrites
      .slice(writesBeforeAdvance)
      .filter(
        (item) =>
          item.bookId === book3.id &&
          (item.completed ||
            item.pos >= Math.max(200, Math.floor((book1CompletedWrite?.pos ?? 400) / 2))),
      );
    expect(dirtyWritesToBook3).toEqual([]);

    const audio3 = await finishLastChapter(book3.id);
    await expect
      .poll(async () => {
        const saved = await (
          await page.request.get(`/api/v1/books/${book3.id}/listening-progress`)
        ).json();
        return saved.completed;
      })
      .toBe(true);
    await expect(audio3.evaluate((el: HTMLAudioElement) => el.paused)).resolves.toBe(true);
    await expect(playerBar.locator('.now-playing-credits .now-playing-link')).toHaveText(
      '海上夜航 · 第三卷',
    );

    await desktopAutoplay.uncheck();
    await expect(desktopAutoplay).not.toBeChecked();
    await page.reload();
    await openAndPlayBook('海上夜航 · 第一卷');
    await expect(desktopAutoplay).not.toBeChecked();
    const audio1Off = await finishLastChapter(book1.id);
    await expect.poll(() => audio1Off.evaluate((el: HTMLAudioElement) => el.paused)).toBe(true);
    await page.waitForTimeout(400);
    await expect(playerBar.locator('.now-playing-credits .now-playing-link')).toHaveText(
      '海上夜航 · 第一卷',
    );

    await desktopAutoplay.check();
    await expect(desktopAutoplay).toBeChecked();
    injectConflictOnce = true;
    await page.getByRole('button', { name: /^(?:收听|继续收听|重新收听)$/ }).click();
    await finishLastChapter(book1.id);
    await expect(playerBar.locator('.player-error')).toBeVisible();
    await expect(playerBar.locator('.now-playing-credits .now-playing-link')).toHaveText(
      '海上夜航 · 第一卷',
    );
  } finally {
    await page.unroute('**/api/v1/books/*/listening-progress', onProgressRoute);
    await page.request.delete(`/api/v1/book-libraries/${libraryId}`, { headers }).catch(() => {});
    await rm(source, { recursive: true, force: true });
  }
});
