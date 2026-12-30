import { openBookLibrary, login, section, test } from './helpers';
import { expect, type Page, type TestInfo } from '@playwright/test';
import { copyFile, mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { AgentDraft } from '../src/agent-api';

test.use({ serviceWorkers: 'block' });

const headers = { 'X-Wildstring-Client': 'web' };
const evidence = fileURLToPath(new URL('../../../artifacts/bookshelf-phase3/', import.meta.url));

async function capture(page: Page, info: TestInfo, view: string) {
  await mkdir(evidence, { recursive: true });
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
      path: join(evidence, `${info.project.name}-${theme}-${view}.png`),
      scale: 'css',
    });
  }
}

test('单书 AI 整理与待确认页面都能预览真实草案并应用', async ({ page, isMobile }, info) => {
  test.setTimeout(70000);
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await page.route('**/api/v1/agent/connections?*', (route) =>
    route.fulfill({ json: { items: [], total: 0 } }),
  );
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-curation-'));
  const title = '海岸声音档案';
  const note = '海岸声音档案收录两段潮汐录音和一次码头访谈。';
  const fixture = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
  const folder = join(source, title);
  let connectionId: string | undefined;
  try {
    await mkdir(folder);
    await Promise.all([
      copyFile(fixture, join(folder, '01.mp3')),
      copyFile(fixture, join(folder, '02.mp3')),
      writeFile(join(folder, 'metadata.json'), JSON.stringify({ title })),
      writeFile(join(folder, '目录简介.txt'), note),
    ]);
    const library = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: {
        name: `${title} ${info.project.name}`,
        source_roots: [source],
        paused_source_roots: [source],
      },
    });
    expect(library.status()).toBe(201);
    const { id: libraryId, managed_root: managed } = await library.json();
    const scan = await page.request.post(`/api/v1/book-libraries/${libraryId}/scan`, { headers });
    expect(scan.ok()).toBeTruthy();
    const catalog = await page.request.get(`/api/v1/books?library_id=${libraryId}`);
    const {
      items: [book],
    } = await catalog.json();
    const skipped = await page.request.get(
      `/api/v1/book-libraries/${libraryId}/skipped-files?book_id=${book.id}`,
      { headers },
    );
    expect(skipped.ok()).toBeTruthy();
    const {
      items: [item],
    } = await skipped.json();

    async function openBook(bookTitle: string) {
      await section(page, '书架');
      await openBookLibrary(page, libraryId);
      await page
        .locator('.bookshelf-grid')
        .getByRole('button', { name: new RegExp(bookTitle) })
        .click();
      await expect(page.getByRole('heading', { name: bookTitle, exact: true })).toBeVisible();
    }

    await openBook(title);
    const trigger = page.getByRole('button', { name: 'AI 整理', exact: true });
    await expect(trigger).toHaveCount(0);
    await expect(page.getByRole('button', { name: '编辑书籍' })).toBeEnabled();
    await expect(page.getByRole('button', { name: '收听', exact: true })).toBeEnabled();
    await page.route('**/api/v1/agent/connections?*', (route) =>
      route.fulfill({ status: 503, json: { detail: 'ai_connection_not_found' } }),
    );
    const unavailable = page.waitForResponse(
      (response) =>
        response.url().includes('/api/v1/agent/connections?') && response.status() === 503,
    );
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    expect((await unavailable).status()).toBe(503);
    await expect(trigger).toHaveCount(0);
    await expect(page.getByRole('button', { name: '收听', exact: true })).toBeEnabled();
    await page.unroute('**/api/v1/agent/connections?*');

    const connection = await page.request.post('/api/v1/agent/connections', {
      headers,
      data: {
        name: '书目测试模型',
        model: 'curation-fixture',
        base_url: 'https://model.example/v1',
      },
    });
    expect(connection.ok()).toBeTruthy();
    connectionId = (await connection.json()).id;
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(trigger).toBeVisible();

    let draft: AgentDraft;
    let held: (() => void) | undefined;
    let attempts = 0;
    await page.route(`**/api/v1/agent/books/${book.id}/curation-draft`, async (route) => {
      const { connection_id } = route.request().postDataJSON();
      expect(connection_id).toBeUndefined();
      attempts++;
      if (attempts === 1) {
        await new Promise<void>((resolve) => {
          held = resolve;
        });
        return route.fulfill({ status: 502, json: { detail: 'ai_invalid_response' } });
      }
      if (attempts === 2)
        return route.fulfill({
          json: {
            draft: null,
            summary: '现有章节和书目信息一致。',
            tool_calls: 1,
            trace_id: 'no-changes',
          },
        });
      const response = await page.request.post('/api/v1/agent/drafts', {
        headers,
        data: {
          kind: 'book_curation',
          title: '书目整理建议',
          payload: {
            book_id: book.id,
            metadata: { title: '海岸声音档案修订版', authors: ['周岚'] },
            chapters: [
              { chapter_index: 0, title: '清晨潮汐与码头访谈', section_title: '第一卷 · 海岸' },
              { chapter_index: 1, title: '录制测试片段', hidden: true },
            ],
            skipped_files: [{ item_id: item.id, action: 'absorb_description' }],
          },
          evidence: [
            { source: '书目与章节', summary: '对照目录简介和音轨标题，提取简介并区分测试片段。' },
          ],
        },
      });
      expect(response.ok()).toBeTruthy();
      draft = await response.json();
      return route.fulfill({
        json: { draft, summary: '草案待确认。', tool_calls: 2, trace_id: draft.trace_id },
      });
    });
    await page.getByRole('button', { name: '收听', exact: true }).click();
    const pause = page.getByRole('button', { name: '暂停收听', exact: true });
    await expect(pause).toBeVisible();
    await pause.click();
    await trigger.click();
    const dialog = page.getByRole('dialog', { name: 'AI 整理' });
    const generate = dialog.getByRole('button', { name: '生成整理草案' });
    await expect(dialog.getByLabel('AI 连接')).toHaveAttribute('data-value', 'auto');
    await dialog.getByLabel('整理说明（选填）').fill('保留真实章节内容，不补写未见信息。');
    await generate.click();
    await expect(dialog.getByRole('status')).toHaveText('正在核对书目和章节…');
    await capture(page, info, 'loading');
    await expect.poll(() => Boolean(held)).toBe(true);
    held!();
    await expect(dialog.getByRole('alert')).toBeVisible();
    await expect(dialog.getByRole('button', { name: /管理模型连接/ })).toBeVisible();
    await capture(page, info, 'error');
    await generate.click();
    await expect(dialog.getByRole('status')).toContainText('无需改动');
    await expect(dialog.getByRole('status')).toContainText('现有章节和书目信息一致。');
    await capture(page, info, 'empty');
    await generate.click();
    await expect(dialog.getByRole('cell', { name: '海岸声音档案修订版' })).toBeVisible();
    await expect(dialog.getByText('目录简介.txt', { exact: false })).toBeVisible();
    await expect(dialog.getByRole('cell', { name: /第一卷 · 海岸/ })).toBeVisible();
    await expect(
      dialog.getByText('对照目录简介和音轨标题，提取简介并区分测试片段。'),
    ).toBeAttached();
    expect(await dialog.evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(
      true,
    );
    await capture(page, info, 'dialog');
    if (isMobile) {
      await dialog
        .getByText('对照目录简介和音轨标题，提取简介并区分测试片段。')
        .scrollIntoViewIfNeeded();
      await capture(page, info, 'dialog-evidence');
    }
    await dialog.getByRole('button', { name: '重新生成', exact: true }).click();
    await expect(generate).toBeVisible();
    const replaced = await page.request.get(`/api/v1/agent/drafts/${draft!.id}`);
    expect((await replaced.json()).status).toBe('rejected');
    await generate.click();
    await expect(dialog.getByRole('cell', { name: '海岸声音档案修订版' })).toBeVisible();
    await dialog.getByRole('button', { name: '接受并应用', exact: true }).click();
    await expect(dialog).toHaveCount(0);
    await expect(page.getByRole('heading', { name: '海岸声音档案修订版' })).toBeVisible();
    await expect(page.getByRole('status').filter({ hasText: '书目已更新。' })).toBeVisible();
    await expect(
      page.locator('.book-detail-chapter-list').getByRole('button', { name: /清晨潮汐与码头访谈/ }),
    ).toBeVisible();
    await expect(page.getByRole('button', { name: /录制测试片段/ })).toHaveCount(0);
    await expect(page.locator('.book-intake-detail')).toHaveCount(0);
    const applied = await page.request.get(`/api/v1/agent/drafts/${draft!.id}`);
    expect((await applied.json()).status).toBe('applied');
    const files = await readdir(managed, { recursive: true });
    const manifestName = files.find((path) => path.endsWith('.wildstring/manifest.json'))!;
    const manifest = JSON.parse(await readFile(join(managed, manifestName), 'utf8'));
    expect(manifest.title).toBe('海岸声音档案修订版');
    expect(manifest.audiobook.chapters[1].hidden).toBe(true);
    expect(await readFile(join(folder, '目录简介.txt'), 'utf8')).toBe(note);

    const manualTitle = `补充出版信息 ${info.project.name}`;
    const longValue = '沿海步道录音与访谈档案'.repeat(5);
    const manual = await page.request.post('/api/v1/agent/drafts', {
      headers,
      data: {
        kind: 'book_curation',
        title: manualTitle,
        payload: {
          book_id: book.id,
          metadata: { publisher: longValue, language: 'zh' },
          chapters: [{ chapter_index: 0, section_title: '卷一 · 潮汐' }],
        },
        evidence: [{ source: '目录版权页', summary: '以现有版权页为准。' }],
      },
    });
    expect(manual.ok()).toBeTruthy();
    await section(page, '待审 AI 草案');
    await page.getByRole('button', { name: `查看草案 ${manualTitle}`, exact: true }).click();
    const detail = page
      .locator('.workspace-card')
      .filter({ has: page.getByRole('heading', { name: manualTitle }) });
    await expect(detail.getByRole('cell', { name: longValue })).toBeVisible();
    await expect(detail.getByRole('button', { name: '修改草案' })).toBeDisabled();
    await detail
      .locator('.book-curation-preview')
      .evaluate((element) => element.scrollIntoView({ block: 'start' }));
    await capture(page, info, 'workbench');
    if (isMobile) {
      await detail
        .getByRole('button', { name: '接受并应用', exact: true })
        .scrollIntoViewIfNeeded();
      await capture(page, info, 'workbench-actions');
    }
    await detail.getByRole('button', { name: '接受并应用', exact: true }).click();
    await expect(detail.getByRole('status')).toContainText('书目已更新。');
    await openBook('海岸声音档案修订版');
    const chapter = page
      .locator('.book-detail-chapter-list')
      .getByRole('button', { name: /清晨潮汐与码头访谈/ });
    await chapter.click();
    await expect(page.getByRole('button', { name: '暂停收听', exact: true })).toBeVisible();
    await page.getByRole('button', { name: '返回书架', exact: true }).click();
    await expect(page.locator('.bookshelf-grid')).toBeVisible();

    await page.route(`**/api/v1/agent/books/${book.id}/curation-draft`, (route) =>
      route.fulfill({ status: 403, json: { detail: 'permission_required' } }),
    );
    await openBook('海岸声音档案修订版');
    await trigger.click();
    await generate.click();
    await expect(dialog.getByRole('alert')).toContainText('请联系所有者获取书目编辑权限');
    await expect(generate).toBeDisabled();
    await capture(page, info, 'permission');
    await dialog.getByRole('button', { name: '关闭', exact: true }).click();
    await expect(dialog).toHaveCount(0);

    await section(page, '助手设置');
    await page.getByRole('button', { name: '整理方式', exact: true }).click();
    const policy = page.getByRole('region', { name: '自动整理设置' });
    await expect(policy.getByLabel('书目整理', { exact: true })).toBeChecked();
    await policy.scrollIntoViewIfNeeded();
    await capture(page, info, 'policy');
  } finally {
    if (connectionId)
      await page.request.delete(`/api/v1/agent/connections/${connectionId}`, { headers });
    await rm(source, { recursive: true, force: true });
  }
});

test('待确认草案支持顶部队列切换、接受后自动进下一条、自动归档同书旧草案并区分已归档文案', async ({
  page,
  isMobile,
}) => {
  test.setTimeout(90000);
  if (isMobile) return;
  const visualDir = fileURLToPath(
    new URL('../../../artifacts/draft-queue-visual/', import.meta.url),
  );
  await mkdir(visualDir, { recursive: true });
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'wildstring-draft-queue-'));
  const fixture = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
  const folderA = join(source, '队列测试书目甲');
  const folderB = join(source, '队列测试书目乙');
  const captureView = async (name: string) => {
    for (const vp of [
      { label: 'desktop', width: 1360, height: 900 },
      { label: 'narrow', width: 1024, height: 720 },
      { label: 'mobile', width: 390, height: 844 },
    ]) {
      await page.setViewportSize({ width: vp.width, height: vp.height });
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
          path: join(visualDir, `${vp.label}-${theme}-${name}.png`),
          scale: 'css',
        });
      }
    }
    await page.setViewportSize({ width: 1360, height: 900 });
  };
  try {
    await Promise.all([mkdir(folderA), mkdir(folderB)]);
    await Promise.all([
      copyFile(fixture, join(folderA, '01.mp3')),
      writeFile(join(folderA, 'metadata.json'), JSON.stringify({ title: '队列测试书目甲' })),
      copyFile(fixture, join(folderB, '01.mp3')),
      writeFile(join(folderB, 'metadata.json'), JSON.stringify({ title: '队列测试书目乙' })),
    ]);
    const libResp = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: {
        name: '草案队列测试书库',
        source_roots: [source],
        paused_source_roots: [source],
      },
    });
    expect(libResp.status()).toBe(201);
    const { id: libraryId } = await libResp.json();
    const scanResp = await page.request.post(`/api/v1/book-libraries/${libraryId}/scan`, {
      headers,
    });
    expect(scanResp.ok()).toBeTruthy();
    const books = (await (await page.request.get(`/api/v1/books?library_id=${libraryId}`)).json())
      .items as { id: string; title: string }[];
    const bookA = books.find((b) => b.title === '队列测试书目甲')!;
    const bookB = books.find((b) => b.title === '队列测试书目乙')!;

    const createBookDraft = async (bookId: string, draftTitle: string, nextTitle: string) => {
      const resp = await page.request.post('/api/v1/agent/drafts', {
        headers,
        data: {
          kind: 'book_curation',
          title: draftTitle,
          payload: { book_id: bookId, metadata: { title: nextTitle } },
          evidence: [{ source: '书目测试', summary: '测试队列连续审阅' }],
        },
      });
      expect(resp.ok()).toBeTruthy();
      return (await resp.json()) as AgentDraft;
    };

    await createBookDraft(bookB.id, '队列草案乙', '书目乙新版');
    const olderA = await createBookDraft(bookA.id, '同书旧草案甲', '书目甲旧建议');
    await createBookDraft(bookA.id, '同书新草案甲', '书目甲新版');

    await section(page, '待审 AI 草案');
    await page.getByRole('button', { name: '查看草案 同书新草案甲', exact: true }).click();
    const detail = page.getByRole('article', { name: '草案详情' });
    await expect(detail).toContainText('同书新草案甲');
    const nav = page.locator('.draft-detail-nav');
    await expect(nav).toContainText('1 / 3');
    const prevBtn = nav.getByRole('button', { name: '上一条', exact: true });
    const nextBtn = nav.getByRole('button', { name: '下一条', exact: true });
    await expect(prevBtn).toBeDisabled();
    await expect(nextBtn).toBeEnabled();
    await captureView('queue-nav');

    await nextBtn.click();
    await expect(detail).toContainText('同书旧草案甲');
    await expect(nav).toContainText('2 / 3');
    await expect(prevBtn).toBeEnabled();
    await prevBtn.click();
    await expect(detail).toContainText('同书新草案甲');
    await expect(nav).toContainText('1 / 3');

    await detail.getByRole('button', { name: '接受并应用', exact: true }).click();
    await expect(detail).toContainText('队列草案乙');
    await expect(nav.locator('.draft-detail-nav-controls')).toHaveCount(0);
    const queueStatus = page
      .locator('[role="status"].workspace-notice')
      .filter({ hasText: '已应用「同书新草案甲」' });
    await expect(queueStatus).toContainText('还有 1 条待确认');
    await expect(queueStatus).toContainText('已自动归档 1 条同书过期旧草案');
    await captureView('queue-auto-advanced');

    await detail.getByRole('button', { name: '拒绝草案', exact: true }).click();
    await expect(detail).toContainText('队列草案乙');
    await expect(detail).toContainText('此草案已拒绝。');
    await captureView('queue-last-rejected');

    await page.getByRole('button', { name: '← 返回草案列表', exact: true }).click();
    await page.getByRole('button', { name: '处理记录', exact: true }).click();
    await page.getByRole('button', { name: '查看草案 同书旧草案甲', exact: true }).click();
    await expect(detail).toContainText('因同一书目已应用新草案，此旧草案已自动归档。');
    await captureView('queue-superseded-history');

    const olderResp = await (await page.request.get(`/api/v1/agent/drafts/${olderA.id}`)).json();
    expect(olderResp.status).toBe('rejected');
    expect(olderResp.result.reason).toBe('book_state_changed');
  } finally {
    await page.setViewportSize({ width: 1360, height: 900 }).catch(() => {});
    await rm(source, { recursive: true, force: true });
  }
});
