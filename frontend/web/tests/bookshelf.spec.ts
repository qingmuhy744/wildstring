import {
  answerConfirmation,
  confirmWithKeyboard,
  waitForEntrance,
  inspectOptions,
  chooseOption,
  openBookLibrary,
  grantRole,
  newTestShelf,
  readingModel,
  captureExperience,
  captureThemes,
  login,
  manageTab,
  section,
  test,
} from './helpers';
import { expect, type Page } from '@playwright/test';
import { copyFile, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { gzipSync } from 'node:zlib';

function encodeVarint(value: number): number[] {
  const bytes: number[] = [];
  let v = value >>> 0;
  while (v > 0x7f) {
    bytes.push((v & 0x7f) | 0x80);
    v >>>= 7;
  }
  bytes.push(v);
  return bytes;
}

function encodeNumericRun(values: number[], scale: number): Buffer {
  const offset = values[0];
  const packed: number[] = [];
  let prev = 0;
  for (const val of values) {
    const q = Math.round((val - offset) / scale);
    const delta = q - prev;
    prev = q;
    const zz = (delta << 1) ^ (delta >> 31);
    packed.push(...encodeVarint(zz));
  }
  const scaleBuf = Buffer.alloc(4);
  scaleBuf.writeFloatLE(scale, 0);
  const offsetBuf = Buffer.alloc(4);
  offsetBuf.writeFloatLE(offset, 0);
  return Buffer.concat([
    Buffer.from([(1 << 3) | 2, ...encodeVarint(packed.length), ...packed, (2 << 3) | 5]),
    scaleBuf,
    Buffer.from([(3 << 3) | 5]),
    offsetBuf,
  ]);
}

function encodeTestInkBatch(points: [number, number][], pressures?: number[]): string {
  const chunks: Buffer[] = [];
  const runs: [number, Buffer][] = [
    [
      1,
      encodeNumericRun(
        points.map((p) => p[0]),
        0.01,
      ),
    ],
    [
      2,
      encodeNumericRun(
        points.map((p) => p[1]),
        0.01,
      ),
    ],
    [
      3,
      encodeNumericRun(
        points.map((_, i) => i * 0.008),
        0.001,
      ),
    ],
  ];
  if (pressures) runs.push([4, encodeNumericRun(pressures, 0.001)]);
  for (const [field, run] of runs) {
    chunks.push(Buffer.from([(field << 3) | 2, ...encodeVarint(run.length)]), run);
  }
  chunks.push(Buffer.from([(7 << 3) | 0, 3]));
  return gzipSync(Buffer.concat(chunks)).toString('base64');
}

const bookClientHeaders = { 'X-Wildstring-Client': 'web' };

async function uploadReaderFixture(
  page: Page,
  title: string,
  content = '第一章\n晨间正文。\n\n第二章\n午后正文。\n\n第三章\n夜间正文。',
) {
  const library = await page.request.post('/api/v1/book-libraries', {
    headers: bookClientHeaders,
    data: { name: title },
  });
  expect(library.status()).toBe(201);
  const { id: libraryId } = await library.json();
  const created = await page.request.post('/api/v1/books', {
    headers: bookClientHeaders,
    multipart: {
      library_id: libraryId,
      file: {
        name: `${title}.txt`,
        mimeType: 'text/plain',
        buffer: Buffer.from(content),
      },
    },
  });
  expect(created.status()).toBe(201);
  const { id } = await created.json();
  return { id, libraryId };
}

async function selectReaderText(page: Page, text: string) {
  const paragraph = page.getByText(text, { exact: true });
  await paragraph.evaluate((element) => {
    const range = document.createRange();
    range.selectNodeContents(element);
    const selection = window.getSelection()!;
    selection.removeAllRanges();
    selection.addRange(range);
    element.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
  });
}

test('从详情点阅读后返回书籍，迟到详情响应不会重开阅读器', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const title = `短篇返回 ${info.project.name} ${Date.now()}`;
  const { id, libraryId } = await uploadReaderFixture(page, title);
  await section(page, '书架');
  await openBookLibrary(page, libraryId);
  const card = page.locator('.bookshelf-grid').getByRole('button', { name: new RegExp(title) });
  let release!: () => void;
  const held = new Promise<void>((resolve) => (release = resolve));
  await page.route(
    `**/api/v1/books/${id}`,
    async (route) => {
      const response = await route.fetch();
      await held;
      await route.fulfill({ response });
    },
    { times: 1 },
  );
  try {
    const requested = page.waitForRequest((request) => request.url().endsWith(`/books/${id}`));
    await card.click();
    const old = await requested;
    const aborted = page.waitForEvent('requestfailed', (request) => request === old);
    await page.getByRole('button', { name: '阅读', exact: true }).click();
    const reader = page.getByRole('dialog', { name: title });
    await expect(reader.getByRole('article')).toContainText('晨间正文。');
    await reader.getByRole('button', { name: '返回书籍' }).click();
    release();
    await aborted;
    await expect(reader).toHaveCount(0);
    await expect(page.getByRole('heading', { name: title })).toBeVisible();
    await expect(page.getByRole('button', { name: /^(继续)?阅读$/ })).toBeFocused();
    await expect(page).toHaveURL(new RegExp(`[?&]book=${id}(?:&|$)`));
    await expect
      .poll(async () => {
        const response = await page.request.get(`/api/v1/books/${id}`);
        return (await response.json()).progress_status;
      })
      .toBe('in_progress');
    await page.getByRole('button', { name: '返回书架', exact: true }).click();
    await expect(card).toBeFocused();
  } finally {
    release();
    await page.unrouteAll({ behavior: 'wait' });
  }
});

async function captureReader(page: Page, name: string) {
  const dir = process.env.WILDSTRING_EXPERIENCE_SHOTS;
  if (!dir) return;
  const reader = page.locator('.book-reader');
  const size = page.viewportSize()!;
  const togglePaper = async () => {
    await reader.getByRole('button', { name: '排版', exact: true }).click();
    await reader.getByRole('button', { name: '深色阅读' }).click();
    await reader.getByRole('button', { name: '排版', exact: true }).click();
    await expect(reader.locator('.book-reader-drawer')).toHaveCount(0);
  };
  await expect(reader.locator('.book-reader-drawer')).toHaveCount(0);
  for (const theme of ['light', 'dark'] as const) {
    for (const width of [1360, 900]) {
      await page.setViewportSize({ width, height: width === 900 ? 720 : 900 });
      await page.screenshot({
        path: join(dir, name + '-' + width + '-' + theme + '.png'),
        animations: 'disabled',
      });
    }
    await togglePaper();
  }
  await page.setViewportSize(size);
}

test('书架笔记和书内搜索区分关键词回退与语义匹配，改词清除上次状态', async ({ page }) => {
  await login(page);
  const title = '站台送别 ' + Date.now();
  const { id, libraryId } = await uploadReaderFixture(page, title);
  const saved = await page.request.post(`/api/v1/books/${id}/annotations`, {
    headers: bookClientHeaders,
    data: {
      spine_index: 1,
      start_block_index: 1,
      end_block_index: 1,
      start_char_offset: 0,
      end_char_offset: 2,
      selected_text: '午后',
      note: '赵阳在站台送行',
      color: 'amber',
    },
  });
  expect(saved.ok()).toBeTruthy();
  await section(page, '书架');
  await openBookLibrary(page, libraryId);
  await page.getByRole('tab', { name: '笔记', exact: true }).click();
  const notes = page.getByRole('searchbox', { name: '搜索所有书的笔记与划线' });
  const consent = page.getByRole('switch', { name: /处理我的笔记和查询/ });
  await expect(consent).not.toBeChecked();
  const settings = () => page.request.get('/api/v1/books/note-settings').then((res) => res.json());
  const initial = await settings();
  await consent.click();
  await expect(consent).toBeChecked();
  expect(await settings()).toEqual({ ...initial, allow_worker_note_processing: true });
  await consent.click();
  await expect(consent).not.toBeChecked();
  expect(await settings()).toEqual(initial);
  const fallback = page.getByText('语义搜索不可用，仅按关键词搜索');
  const hybrid = page.getByText('已使用关键词和语义搜索');
  await expect(fallback).toHaveCount(0);
  const response = page.waitForResponse('**/books/notes/search?*');
  await notes.fill('赵阳');
  const { items, semantic_available } = await (await response).json();
  expect(semantic_available).toBe(false);
  expect(items).toMatchObject([{ book_id: id, match_kind: 'exact' }]);
  await expect(fallback).toBeVisible();
  await expect(page.getByRole('button', { name: /赵阳在站台送行/ })).toBeVisible();
  await page.route(
    '**/books/notes/search?*',
    (route) =>
      route.fulfill({
        json: { items: [{ ...items[0], match_kind: 'semantic' }], semantic_available: true },
      }),
    { times: 1 },
  );
  await notes.fill('关于离别的笔记');
  await expect(hybrid).toBeVisible();
  await expect(fallback).toHaveCount(0);
  await page.getByRole('button', { name: /语义匹配.*赵阳在站台送行/ }).click();
  const reader = page.getByRole('dialog', { name: title });
  await expect(reader.getByRole('article')).toContainText('午后正文');
  await reader.getByRole('button', { name: '搜索', exact: true }).click();
  const search = reader.getByRole('searchbox', { name: '搜索本书' });
  await page.route(
    '**/ebook/search?*',
    (route) =>
      route.fulfill({
        json: {
          items: [
            {
              spine_index: 2,
              block_index: 1,
              char_offset: 0,
              excerpt: '夜间正文。',
              match_kind: 'semantic',
            },
          ],
          semantic_available: true,
        },
      }),
    { times: 1 },
  );
  await search.fill('晚上');
  await search.press('Enter');
  await expect(reader.getByText('已使用关键词和语义搜索')).toBeVisible();
  await expect(reader.getByRole('button', { name: /语义匹配.*夜间正文/ })).toBeVisible();
  await search.fill('晨间');
  await expect(reader.getByText('已使用关键词和语义搜索')).toHaveCount(0);
  await expect(reader.getByText('夜间正文。')).toHaveCount(0);
  await search.press('Enter');
  await expect(reader.getByText('语义搜索不可用，仅按关键词搜索')).toBeVisible();
  await reader.getByRole('button', { name: '晨间正文。' }).click();
  await expect(reader.getByRole('article')).toContainText('晨间正文');
});

test('前文回顾以选区起点截止，跨章返回恢复原来的滚动位置和字符锚点', async ({ page }) => {
  await login(page);
  const title = '河畔旧事';
  const line = '🌙夜色里， 顾舟 站在桥上，后文不能泄露。';
  const long = '水面上只剩远处的灯火。'.repeat(11);
  const { id } = await uploadReaderFixture(
    page,
    title,
    [
      '第一章',
      '小镇的渡口旁，顾舟第一次看到了海。',
      '顾舟常去的旧书店已经打烊。',
      '顾舟托人捎信。',
      '桥边的顾舟听见了汽笛。',
      '那封信落到了顾舟手里。',
      '第二章',
      ...Array.from({ length: 25 }, (_, i) => '窗外，树影映在水面上。' + (i + 1)),
      line,
      '新来的客人',
      long,
      ...Array.from({ length: 22 }, (_, i) => '风吹过长街。' + (i + 1)),
    ].join('\n'),
  );
  await page.goto('/books/' + id + '/read');
  const reader = page.getByRole('dialog', { name: title });
  const viewport = reader.locator('.book-reader-viewport');
  await expect(viewport).toContainText('第一次看到了海');
  await reader.getByRole('button', { name: '下一章' }).click();
  const origin = reader.getByText(line, { exact: true });
  const progress = async () =>
    (await page.request.get('/api/v1/books/' + id + '/reading-progress')).json();
  const recall = reader.getByRole('button', { name: '前文回顾' });
  const back = reader.getByRole('button', { name: '回到刚才读的位置' });
  const dir = process.env.WILDSTRING_EXPERIENCE_SHOTS;
  for (const theme of ['light', 'dark']) {
    if (theme === 'dark') {
      if (!dir) break;
      await reader.getByRole('button', { name: '排版', exact: true }).click();
      await reader.getByRole('button', { name: '深色阅读' }).click();
      await reader.getByRole('button', { name: '排版', exact: true }).click();
      await expect(reader.locator('.book-reader-drawer')).toHaveCount(0);
    }
    for (const width of [1360, 390]) {
      const narrow = width < 900;
      await page.setViewportSize({ width, height: narrow ? 844 : 900 });
      await expect(origin).toBeVisible();
      await origin.evaluate((el) => el.scrollIntoView({ block: 'center' }));
      const block_index = await viewport.evaluate((el) => {
        const top = el.getBoundingClientRect().top;
        const range = document.createRange();
        const first = [...el.querySelectorAll<HTMLElement>('[data-block]')].find((block) => {
          range.selectNodeContents(block);
          return range.getBoundingClientRect().bottom > top;
        });
        return Number(first?.dataset.block);
      });
      const char_offset = 0;
      await expect.poll(progress).toMatchObject({ spine_index: 1, block_index, char_offset });
      const top = await viewport.evaluate((el) => el.scrollTop);
      const size = await viewport.evaluate((el) => el.clientWidth);
      await origin.evaluate((el) => {
        const range = document.createRange();
        const text = el.firstChild!;
        const start = text.textContent!.indexOf(' 顾舟 ');
        range.setStart(text, start);
        range.setEnd(text, start + 4);
        const selection = window.getSelection()!;
        selection.removeAllRanges();
        selection.addRange(range);
        el.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
      });
      const request = page.waitForResponse((response) => response.url().includes('/ebook/recall?'));
      await recall.click();
      const response = await request;
      expect(response.status()).toBe(200);
      expect(Object.fromEntries(new URL(response.url()).searchParams)).toEqual({
        q: '顾舟',
        spine_index: '1',
        block_index: await origin.getAttribute('data-block'),
        char_offset: '5',
      });
      const panel = reader.getByRole(narrow ? 'dialog' : 'complementary', { name: '前文回顾' });
      await expect(panel.getByRole('status')).toHaveText('前文共提及 5 次');
      await expect(panel.getByRole('heading', { name: '首次出场' })).toBeVisible();
      await expect(panel.getByRole('heading', { name: '前文最近提及' })).toBeVisible();
      await expect(panel).not.toContainText('后文不能泄露');
      const hits = panel.getByRole('button', { name: /第一章/ });
      await expect(hits).toHaveText([/第一次/, /那封信/, /汽笛/, /捎信/]);
      if (narrow) expect(await viewport.evaluate((el) => el.clientWidth)).toBe(size);
      else
        expect(
          (await viewport.boundingBox())!.x + (await viewport.boundingBox())!.width,
        ).toBeLessThanOrEqual((await panel.boundingBox())!.x);
      if (dir)
        await page.screenshot({
          path: join(dir, `book-recall-${width}-${theme}.png`),
          animations: 'disabled',
        });
      await hits.first().click();
      await expect(panel).toBeHidden();
      await expect(viewport).toContainText('第一次看到了海');
      await expect.poll(progress).toMatchObject({ spine_index: 0, block_index: 1, char_offset: 7 });
      await back.click();
      await expect(back).toBeHidden();
      await expect(origin).toBeInViewport();
      await expect.poll(() => viewport.evaluate((el) => el.scrollTop)).toBe(top);
      await expect.poll(progress).toMatchObject({ spine_index: 1, block_index, char_offset });
    }
  }
  await selectReaderText(page, long);
  await expect(recall).toHaveCount(0);
  await selectReaderText(page, '新来的客人');
  await recall.click();
  await expect(reader.getByText('前文未提及这段文字。')).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(reader.getByRole('dialog', { name: '前文回顾' })).toBeHidden();
  await expect(origin).toBeInViewport();
});

test('目录、书签、批注与全文搜索跨章返回保留字符锚点', async ({ page }) => {
  await login(page);
  const { id } = await uploadReaderFixture(page, '山中三时');
  const prefix = '/api/v1/books/' + id;
  const anchor = { spine_index: 0, block_index: 1, char_offset: 2 };
  const read = async () => (await page.request.get(prefix + '/reading-progress')).json();
  expect(
    (
      await page.request.put(prefix + '/reading-progress', {
        headers: bookClientHeaders,
        data: {
          ...anchor,
          session_id: 'reader-jump-fixture',
          device_id: 'fixture',
          base_version: 0,
          sequence: 1,
        },
      })
    ).ok(),
  ).toBe(true);
  expect(
    (
      await page.request.post(prefix + '/bookmarks', {
        headers: bookClientHeaders,
        data: {
          kind: 'ebook',
          spine_index: 1,
          block_index: 1,
          char_offset: 1,
          excerpt: '午后书签',
        },
      })
    ).ok(),
  ).toBe(true);
  expect(
    (
      await page.request.post(prefix + '/annotations', {
        headers: bookClientHeaders,
        data: {
          spine_index: 1,
          start_block_index: 1,
          end_block_index: 1,
          start_char_offset: 0,
          end_char_offset: 2,
          selected_text: '午后',
          color: 'amber',
        },
      })
    ).ok(),
  ).toBe(true);
  await page.goto('/books/' + id + '/read');
  const reader = page.getByRole('dialog', { name: '山中三时' });
  const body = reader.getByRole('article');
  const back = reader.getByRole('button', { name: '返回刚才的位置' });
  await expect(body).toContainText('晨间正文');
  for (const [panel, item] of [
    ['目录', '第二章'],
    ['笔记', '午后书签'],
    ['笔记', '午后'],
    ['搜索', '午后正文。'],
  ]) {
    await reader.getByRole('button', { name: new RegExp('^' + panel) }).click();
    const drawer = reader.getByRole('group', { name: panel });
    if (panel === '搜索') {
      await drawer.getByRole('searchbox').fill('午后');
      await drawer.getByRole('button', { name: '搜索' }).click();
    }
    await drawer.getByRole('button', { name: item, exact: panel !== '目录' }).click();
    await expect(body).toContainText('午后正文');
    await expect(reader.getByRole('status')).toHaveText('已跳到 第二章');
    await expect.poll(read).toMatchObject({ spine_index: 1 });
    if (panel === '目录') await captureReader(page, 'reader-jump-back');
    await back.click();
    await expect(back).toHaveCount(0);
    await expect(body).toContainText('晨间正文');
    await expect.poll(read).toMatchObject(anchor);
  }
  await reader.getByRole('button', { name: '目录', exact: true }).click();
  await reader.getByRole('button', { name: /^第三章(?: |$)/ }).click();
  await reader.locator('.book-jump-notice').getByRole('button', { name: '关闭' }).click();
  await expect(back).toHaveCount(0);
  await expect(body).toContainText('夜间正文');
  await reader.getByRole('button', { name: /^笔记/ }).click();
  const bookmark = reader.getByRole('button', { name: '删除 午后书签' });
  await confirmWithKeyboard(bookmark);
  await expect(bookmark).toHaveCount(0);
});

test('书架单行和双行接续操作与同名候选版本', async ({ page }) => {
  await login(page);
  const { id, libraryId } = await uploadReaderFixture(page, '旧桥');
  const book = await (await page.request.get('/api/v1/books/' + id)).json();
  const audio = {
    title: '旧桥',
    authors: ['林川', '小雪'],
    has_ebook: false,
    has_audiobook: true,
    library_id: libraryId,
    audiobook_summary: { chapter_count: 3, total_duration_ms: 3600000 },
  };
  const reading = { chapter_title: '第一章 旧桥', overall_ratio: 0.17, updated_at: 3 };
  const listening = {
    chapter_title: '第二章',
    overall_ratio: 0.48,
    chapter_position_ms: 756000,
    updated_at: 2,
  };
  const items = [
    {
      ...book,
      ...audio,
      id: 'dual',
      title: '江南往事',
      has_ebook: true,
      reading_progress: reading,
      listening_progress: listening,
      resume_kind: 'reading',
    },
    { ...book, reading_progress: { ...reading, chapter_title: null }, resume_kind: 'reading' },
    {
      ...audio,
      id: 'voice-1',
      has_cover: true,
      narrators: ['余声'],
      listening_progress: { ...listening, chapter_title: null },
      resume_kind: 'listening',
    },
    {
      ...audio,
      id: 'voice-2',
      narrators: ['陆遥'],
      listening_progress: {
        ...listening,
        chapter_title: '第二章 沿着江岸穿过连绵不断的青山和古老的村落',
      },
      resume_kind: 'listening',
    },
    { ...book, id: 'unread', title: '冬日来信', has_cover: true },
  ];
  let coverRequests = 0;
  await page.route('**/api/v1/books/voice-1/cover', (route) => {
    coverRequests++;
    return route.fulfill({
      contentType: 'image/svg+xml',
      body: '<svg xmlns="http://www.w3.org/2000/svg" width="108" height="100"><rect width="108" height="100" fill="steelblue"/></svg>',
    });
  });
  await page.route('**/api/v1/books/unread/cover', (route) => route.fulfill({ status: 404 }));
  await page.route(/\/api\/v1\/books\?/, (route) =>
    route.fulfill({ json: { items, total: items.length, has_more: false } }),
  );
  await section(page, '书架');
  const grid = page.locator('.bookshelf-grid');
  await expect(grid).toContainText('读至 第一章 旧桥');
  await expect(grid).toContainText('听至 第二章 · 12:36');
  await expect(grid).toContainText('读至 17%');
  await expect(grid).toContainText('听至 48%');
  await expect(grid.getByRole('group', { name: '江南往事' }).getByRole('button')).toHaveCount(2);
  await expect(grid.getByRole('group', { name: '冬日来信' })).toHaveCount(0);
  const covers = grid.locator('.ws-book-cover');
  await expect(covers).toHaveCount(items.length);
  for (const cover of await covers.all()) {
    const bounds = (await cover.boundingBox())!;
    expect(Math.abs(bounds.height - bounds.width * 1.5)).toBeLessThan(1);
  }
  const unread = grid.locator('[data-book-id="unread"]');
  await expect(unread.locator('.ws-art-book svg')).toBeVisible();
  await expect(unread.locator('.ws-book-cover')).toHaveText('');
  await expect(unread.locator('.bookshelf-card-body strong')).toHaveText('冬日来信');
  await expect(grid.locator('[data-book-id="dual"] .ws-art-audiobook svg')).toBeVisible();
  const voice = grid.locator('[data-book-id="voice-1"]');
  const square = voice.locator('.ws-art-square img');
  await expect(square).toBeVisible();
  await expect(square).toHaveCSS('object-fit', 'contain');
  await expect(voice.locator('.ws-book-badge svg')).toBeVisible();
  const badge = (await voice.locator('.ws-book-badge').boundingBox())!;
  const controls = (await voice.locator('..').locator('.bookshelf-card-actions').boundingBox())!;
  expect(badge.x + badge.width).toBeLessThan(controls.x);
  expect(coverRequests).toBe(1);
  await captureExperience(page, 'book-cards');
  await grid.locator('[data-book-id="' + id + '"]').click();
  await page.getByRole('button', { name: '编辑书籍' }).click();
  const select = page.getByRole('combobox', { name: '合并版本' });
  await inspectOptions(select, async (options) => {
    await expect(options).toHaveText([
      /选择/,
      /旧桥.*林川.*小雪.*有声书.*1:00:00.*余声/,
      /旧桥.*林川.*小雪.*有声书.*1:00:00.*陆遥/,
    ]);
  });
  await chooseOption(select, 'voice-2');
  await expect(select).toContainText('陆遥');
  expect(await select.evaluate((el) => new FormData(el.closest('form')!).get('book'))).toBe(
    'voice-2',
  );
  await select.evaluate((el) => el.scrollIntoView({ block: 'center' }));
  await captureExperience(page, 'book-pairing');
  if (process.env.WILDSTRING_EXPERIENCE_SHOTS) {
    await inspectOptions(select, async (options) => {
      await expect(options.nth(2)).toHaveAttribute('aria-selected', 'true');
      await captureExperience(page, 'book-pairing-options');
    });
  }
});

test('有声书章节转写共用当前会话，配对原文仅对命中段落开放跳转', async ({ page }, info) => {
  await login(page);
  const removeModel = await readingModel(page);
  const title = `山间来信 ${info.project.name} ${Date.now()}`;
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-alignment-'));
  try {
    const series = join(source, title);
    await mkdir(series);
    const sample = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
    await copyFile(sample, join(series, '01.mp3'));
    await copyFile(sample, join(series, '02.mp3'));
    const library = await page.request.post('/api/v1/book-libraries', {
      headers: bookClientHeaders,
      data: { name: title, source_roots: [source] },
    });
    expect(library.status()).toBe(201);
    const { id: libraryId } = await library.json();
    expect(
      (
        await page.request.post(`/api/v1/book-libraries/${libraryId}/scan`, {
          headers: bookClientHeaders,
        })
      ).ok(),
    ).toBe(true);
    const listing = await page.request.get(`/api/v1/books?library_id=${libraryId}`);
    const { id } = (await listing.json()).items[0];
    const prefix = `/api/v1/books/${id}`;
    expect(
      (
        await page.request.post(prefix + '/ebook', {
          headers: bookClientHeaders,
          multipart: {
            file: {
              name: `${title}.txt`,
              mimeType: 'text/plain',
              buffer: Buffer.from(
                '第一章\n晨间正文。\n\n第二章\n夏天的风吹过了那片金色的麦田。\n\n一段仅在原文中出现的旁白。\n\n第三章\n夜间正文。',
              ),
            },
          },
        })
      ).status(),
    ).toBe(201);
    expect(
      (
        await page.request.patch(prefix + '/audiobook/chapters/1', {
          headers: bookClientHeaders,
          data: { title: '第二章' },
        })
      ).ok(),
    ).toBe(true);

    const root = '/api/v1/podcasts/transcription-';
    const worker = await (
      await page.request.post(root + 'workers', {
        headers: bookClientHeaders,
        data: { name: 'chapter-stage' },
      })
    ).json();
    const headers = {
      Authorization: 'Bearer ' + worker.token,
      'X-WildString-Worker-Protocol': '1',
    };
    const claim = () =>
      page.request.post(root + 'jobs/claim', {
        headers,
        data: { capabilities: { job_types: ['audiobook'] } },
      });
    expect((await claim()).status()).toBe(204);
    expect(
      (
        await page.request.put(root + 'workers/' + worker.worker.id + '/book-libraries', {
          headers: bookClientHeaders,
          data: { library_ids: [libraryId] },
        })
      ).ok(),
    ).toBe(true);
    await section(page, '书架');
    await openBookLibrary(page, libraryId);
    await page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: new RegExp(title) })
      .click();
    await page
      .locator('.book-detail-chapter-list')
      .getByRole('button', { name: /第二章/ })
      .first()
      .click();
    const bar = page.locator('.book-player-bar');
    const audio = page.locator('audio[src*="/audiobook/files/"]');
    await expect.poll(() => audio.evaluate((a: HTMLAudioElement) => a.paused)).toBe(false);
    await bar.getByRole('button', { name: '暂停', exact: true }).click();
    await bar.getByRole('button', { name: /展开播放器，第二章/ }).click();
    const stage = page.getByRole('dialog', { name: '展开有声书播放器' });
    await stage.getByRole('button', { name: '逐字稿', exact: true }).click();
    await stage.getByRole('button', { name: '批量生成' }).click();
    await stage.getByRole('checkbox', { name: '第二章' }).check();
    await stage.getByRole('button', { name: '生成 1 章' }).click();
    await expect(
      stage.getByRole('status').filter({ hasText: /排队 1 章.*跳过 0 章/ }),
    ).toBeVisible();
    await expect(stage.getByText(/已加入转写队列/)).toBeVisible();
    const task = await (await claim()).json();
    expect(task.chapter_index).toBe(1);
    const done = await page.request.post(root + 'jobs/' + task.job_id + '/complete', {
      headers: { ...headers, 'Idempotency-Key': 'stage-fixture' },
      data: {
        job_type: 'transcribe',
        segments: [
          { start: 0, end: 2, text: '这里是序言。', speaker: 'S1' },
          { start: 3, end: 6, text: '下天的风吹过了那片金色的麦田。', speaker: 'S1' },
          { start: 7, end: 9, text: '这里是演播者增加的一句。', speaker: 'S1' },
        ],
      },
    });
    expect(done.ok()).toBeTruthy();
    await stage.getByRole('button', { name: /演播者增加/ }).click({ timeout: 8000 });
    await expect
      .poll(() => audio.evaluate((a: HTMLAudioElement) => Math.floor(a.currentTime)))
      .toBe(7);
    await expect(stage.locator('[aria-current=time]')).toContainText('演播者');
    await captureThemes(page, stage, info, 'chapter-asr');
    const search = stage.getByRole('searchbox', { name: '搜索全书逐字稿' });
    await search.fill('下天的风');
    await search.press('Enter');
    await expect(stage.getByText('语义搜索不可用，仅按关键词搜索')).toBeVisible();
    await stage.getByRole('button', { name: /第 2 章.*下天的风/ }).click();
    await expect
      .poll(() => audio.evaluate((a: HTMLAudioElement) => Math.floor(a.currentTime)))
      .toBe(3);
    await expect(audio).toHaveJSProperty('paused', true);
    await stage.getByRole('button', { name: /返回第.*章/ }).click();
    await expect
      .poll(() => audio.evaluate((a: HTMLAudioElement) => Math.floor(a.currentTime)))
      .toBe(7);
    await stage.getByRole('button', { name: '问 AI', exact: true }).click();
    const recap = stage.getByRole('button', { name: '回顾刚才的情节' });
    await recap.click();
    await expect(stage.getByText(/下天的风/)).not.toBeVisible();
    await stage.getByText(/查看依据/).click();
    await expect(stage.getByText(/下天的风/)).toBeVisible();
    await expect(stage.getByText(/演播者增加/)).toHaveCount(0);
    await captureThemes(page, stage.locator('.book-stage-sheet'), info, 'listening-recap');
    await stage.getByText(/下天的风/).click();
    await expect
      .poll(() => audio.evaluate((a: HTMLAudioElement) => Math.floor(a.currentTime)))
      .toBe(3);
    await expect(audio).toHaveJSProperty('paused', true);
    await stage.getByRole('button', { name: /返回第.*章/ }).click();
    await expect
      .poll(() => audio.evaluate((a: HTMLAudioElement) => Math.floor(a.currentTime)))
      .toBe(7);
    await stage.getByRole('button', { name: '问 AI', exact: true }).click();
    await recap.click();
    await expect(stage.getByText(/下天的风/)).not.toBeVisible();
    await stage.getByText(/查看依据/).click();
    await expect(stage.getByText(/下天的风/)).toBeVisible();
    await audio.evaluate((a: HTMLAudioElement) => {
      a.currentTime = 1;
    });
    await expect(stage.getByText(/下天的风/)).toHaveCount(0);
    const panel = stage.locator('.book-recap');
    await expect(panel.getByRole('combobox')).toHaveAttribute('data-value', /.+/);
    await page.route('**/audiobook/recap', (route) => {
      const request = route.request().postDataJSON();
      return route.fulfill({
        json: {
          summary: request.question === '谁来过？' ? '片段里没有明确姓名。' : '刚刚讲到了序言。',
          passages: [{ chapter_index: 1, start_ms: 0, text: '核对片段' }],
        },
      });
    });
    await panel.getByRole('button', { name: '回顾刚才的情节' }).click();
    await expect(panel.getByText('刚刚讲到了序言。')).toBeVisible();
    await expect(panel.getByText('核对片段')).not.toBeVisible();
    await panel.getByText(/查看依据/).click();
    await expect(panel.getByText('核对片段')).toBeVisible();
    await panel.getByRole('textbox').fill('谁来过？');
    await panel.getByRole('button', { name: '问 AI' }).click();
    await expect(panel.getByText('片段里没有明确姓名。')).toBeVisible();
    await expect(panel.getByText('核对片段')).not.toBeVisible();
    await captureThemes(page, stage.locator('.book-stage-sheet'), info, 'listening-question');
    await page.unroute('**/audiobook/recap');
    await stage.getByRole('button', { name: '原文', exact: true }).click();
    await stage.getByRole('button', { name: /夏天的风/ }).click();
    await expect
      .poll(() => audio.evaluate((a: HTMLAudioElement) => Math.floor(a.currentTime)))
      .toBe(3);
    await expect(stage.getByText('一段仅在原文中出现的旁白。')).toBeVisible();
    await expect(stage.getByRole('button', { name: /仅在原文/ })).toHaveCount(0);
    await captureThemes(page, stage, info, 'chapter-original');
    await stage.getByRole('button', { name: '重新匹配原文' }).click();
    await expect(stage.getByRole('button', { name: /夏天的风/ })).toBeVisible();
    await stage.getByRole('button', { name: '逐字稿', exact: true }).click();
    await chooseOption(stage.getByRole('combobox', { name: '转写模式' }), 'pingshu');
    await stage.getByRole('button', { name: '重新转写' }).click();
    await expect(stage.getByText(/成功后将替换/)).toBeVisible();
    await stage.getByRole('button', { name: '重新转写' }).click();
    await expect(stage.getByRole('button', { name: '取消转写' })).toBeVisible();
    await expect(stage.getByRole('button', { name: /演播者增加/ })).toBeVisible();
    await stage.getByRole('button', { name: '取消转写' }).click();
    await expect(stage.getByRole('button', { name: '重新转写' })).toBeVisible();
    await stage.getByRole('button', { name: /收起/ }).click();
    expect(await audio.evaluate((a: HTMLAudioElement) => a.paused)).toBe(true);
    const list = bar.getByRole('button', { name: '章节', exact: true });
    await expect(list).toContainText('2');
    await list.click();
    const drawer = page.getByRole('complementary', { name: '章节', exact: true });
    await expect(drawer.locator('.book-detail-chapter-play')).toHaveCount(2);
    await page.keyboard.press('Escape');
    await expect(list).toBeFocused();
    await expect(audio).toHaveJSProperty('paused', true);
    await page.request.delete(root + 'workers/' + worker.worker.id, { headers: bookClientHeaders });
  } finally {
    await removeModel();
    await rm(source, { recursive: true, force: true });
  }
});
test('双载体摘要、对齐与阅读器自定义高亮', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const title = `双载体配色复验 ${info.project.name} ${Date.now()}`;
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-alignment-'));
  try {
    const series = join(source, title);
    await mkdir(series);
    const sample = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
    await copyFile(sample, join(series, '01.mp3'));
    await copyFile(sample, join(series, '02.mp3'));
    const library = await page.request.post('/api/v1/book-libraries', {
      headers: bookClientHeaders,
      data: { name: title, source_roots: [source] },
    });
    expect(library.status()).toBe(201);
    const { id: libraryId } = await library.json();
    expect(
      (
        await page.request.post(`/api/v1/book-libraries/${libraryId}/scan`, {
          headers: bookClientHeaders,
        })
      ).ok(),
    ).toBe(true);
    const listing = await page.request.get(`/api/v1/books?library_id=${libraryId}`);
    const { id } = (await listing.json()).items[0];
    const prefix = `/api/v1/books/${id}`;
    expect(
      (
        await page.request.post(prefix + '/ebook', {
          headers: bookClientHeaders,
          multipart: {
            file: {
              name: `${title}.txt`,
              mimeType: 'text/plain',
              buffer: Buffer.from('第一章\n晨间正文。\n\n第二章\n午后正文。\n\n第三章\n夜间正文。'),
            },
          },
        })
      ).status(),
    ).toBe(201);
    expect(
      (
        await page.request.patch(prefix + '/audiobook/chapters/1', {
          headers: bookClientHeaders,
          data: { title: '第二章' },
        })
      ).ok(),
    ).toBe(true);
    const basics = { device_id: 'fixture', base_version: 0, sequence: 1 };
    expect(
      (
        await page.request.put(prefix + '/reading-progress', {
          headers: bookClientHeaders,
          data: {
            ...basics,
            session_id: 'fixture-reading-in-progress',
            spine_index: 0,
            block_index: 0,
            char_offset: 0,
          },
        })
      ).ok(),
    ).toBe(true);
    expect(
      (
        await page.request.put(prefix + '/listening-progress', {
          headers: bookClientHeaders,
          data: {
            ...basics,
            session_id: 'fixture-listening-in-progress',
            chapter_index: 1,
            chapter_position_ms: 500,
          },
        })
      ).ok(),
    ).toBe(true);

    await section(page, '书架');
    await openBookLibrary(page, libraryId);
    const card = page.locator('.bookshelf-grid').getByRole('button', { name: new RegExp(title) });
    await expect(card).toContainText('读至 第一章');
    await expect(card).toContainText('听至 第二章 · 0:00');
    const quick = page.getByRole('group', { name: title, exact: true });
    const single = page.locator('.shelf-volumes[data-sparse]');
    await expect(single).toBeVisible();
    const cover = (await card.locator('.ws-book-cover').boundingBox())!;
    const description = (await card.locator('.bookshelf-card-body').boundingBox())!;
    expect(cover.x + cover.width).toBeLessThan(description.x);
    await expect(quick.getByRole('button', { name: '继续收听' })).toHaveClass(/primary/);
    await expect(quick.getByRole('button', { name: '继续阅读' })).toBeVisible();
    await card.click();
    const read = page.getByRole('button', { name: '继续阅读', exact: true });
    await expect(read).toBeVisible();
    await expect(page.getByRole('button', { name: '继续收听', exact: true })).toBeVisible();
    await expect(page.locator('.book-carrier-progress')).toContainText('已听 · 第二章');
    const directory = page.locator('.book-detail-chapter-list');
    await expect(directory.locator('[aria-current=true]')).toContainText('听至 0:00 /');
    await expect(directory.locator('.ws-progress')).toHaveCount(1);
    await expect(directory.locator('.ws-progress')).toHaveAttribute('aria-valuenow', '500');
    const bookProgress = page.getByRole('progressbar', { name: '整本进度' });
    await expect(bookProgress).toHaveAttribute('aria-valuetext', /已播 .+，总时长 .+/);
    await expect(bookProgress).toHaveCSS('height', '4px');
    await expect(directory.locator('li').first()).toContainText('未听');
    const historyPath = `**${prefix}/chapter-progress`;
    await page.route(historyPath, async (route) => {
      const response = await route.fetch();
      await route.fulfill({
        response,
        json: { ...(await response.json()), incomplete: ['listening'] },
      });
    });
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(directory.locator('li').first()).toContainText('无记录');
    await expect(directory.locator('[aria-current=true]')).toContainText('听至 0:00 /');
    await page.unroute(historyPath);
    await page.route(historyPath, (route) => route.fulfill({ json: { items: [] } }));
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(directory.locator('li').first().locator('.book-chapter-status')).toHaveCount(0);
    await expect(directory.locator('[aria-current=true]')).toContainText('听至 0:00 /');
    await page.unroute(historyPath);
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(directory.locator('li').first()).toContainText('未听');
    await page.route(historyPath, (route) =>
      route.fulfill({ status: 403, json: { detail: 'denied' } }),
    );
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(directory.locator('li').first().locator('.book-chapter-status')).toHaveCount(0);
    await expect(directory.locator('[aria-current=true]')).toContainText('听至 0:00 /');
    await page.unroute(historyPath);
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(directory.locator('li').first()).toContainText('未听');
    if (!isMobile) {
      const original = page.viewportSize()!;
      for (const width of [1360, 900]) {
        await page.setViewportSize({ width, height: 900 });
        await captureThemes(page, directory, info, `chapter-history-${width}`);
      }
      await page.setViewportSize(original);
    }
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      await page.screenshot({
        path: info.outputPath(`book-detail-${theme}.png`),
        animations: 'disabled',
      });
    }
    await read.click();
    const reader = page.getByRole('dialog', { name: title });
    const hint = reader.locator('.book-align-notice');
    await expect(hint).toContainText('有声书已听到「第二章」');
    await expect(reader.getByRole('article')).toContainText('晨间正文。');
    await expect(hint.getByRole('button', { name: '从对应章节继续阅读' })).toBeEnabled();
    const setPaper = async (theme: '浅色阅读' | '深色阅读') => {
      await reader.getByRole('button', { name: '排版', exact: true }).click();
      const dark = reader.getByRole('button', { name: '深色阅读' });
      if ((await dark.getAttribute('aria-pressed')) !== String(theme === '深色阅读'))
        await dark.click();
      await reader
        .getByRole('group', { name: '排版' })
        .getByRole('button', { name: '关闭' })
        .click();
    };
    await page.screenshot({
      path: info.outputPath('align-reading-light.png'),
      animations: 'disabled',
    });
    await setPaper('深色阅读');
    await page.screenshot({
      path: info.outputPath('align-reading-dark.png'),
      animations: 'disabled',
    });
    await setPaper('浅色阅读');
    await hint.getByRole('button', { name: '忽略' }).click();
    await expect(hint).toHaveCount(0);
    expect((await (await page.request.get(prefix + '/reading-progress')).json()).version).toBe(1);
    await reader.getByRole('button', { name: '返回书籍' }).click();
    await page.getByRole('button', { name: '返回书架', exact: true }).click();
    await quick.getByRole('button', { name: '继续阅读' }).click();
    await expect(hint.getByRole('button', { name: '从对应章节继续阅读' })).toBeEnabled();
    await captureReader(page, 'reader-align-notice');
    await hint.getByRole('button', { name: '从对应章节继续阅读' }).click();
    await expect(reader.getByRole('article')).toContainText('午后正文。');
    await captureReader(page, 'reader-aligned');
    const undo = reader.getByRole('button', { name: '返回原位置' });
    await undo.click();
    await expect(undo).toHaveCount(0);
    await expect(reader.getByRole('article')).toContainText('晨间正文。');
    await expect
      .poll(
        async () =>
          (await (await page.request.get(prefix + '/reading-progress')).json()).spine_index,
      )
      .toBe(0);
    expect((await (await page.request.get(prefix + '/listening-progress')).json()).version).toBe(1);
    await reader.getByRole('button', { name: '返回书籍' }).click();
    const continueListening = page.getByRole('button', { name: '继续收听', exact: true });
    await continueListening.click();
    await expect(page.getByRole('button', { name: '尝试跳到相近章节' })).toBeEnabled();
    await read.click();
    await reader.getByRole('button', { name: '下一章' }).click();
    await expect(reader.getByRole('article')).toContainText('午后正文。');
    await expect
      .poll(
        async () =>
          (await (await page.request.get(prefix + '/reading-progress')).json()).spine_index,
      )
      .toBe(1);
    await reader.getByRole('button', { name: '返回书籍' }).click();
    await continueListening.click();
    await expect(page.getByRole('button', { name: '从对应章节开始收听' })).toBeEnabled();
    await read.click();
    await selectReaderText(page, '午后正文。');
    const toolbar = reader.getByRole('toolbar', { name: '批注' });
    await toolbar.getByLabel('自定义高亮颜色').fill('#3456ab');
    await page.screenshot({
      path: info.outputPath('custom-color-picker.png'),
      animations: 'disabled',
    });
    await toolbar.getByRole('button', { name: '应用自定义颜色' }).click();
    const mark = reader.locator('mark[data-color="#3456ab"]');
    await expect(mark).toHaveText('午后正文。');
    await page.screenshot({
      path: info.outputPath('custom-mark-light.png'),
      animations: 'disabled',
    });
    await setPaper('深色阅读');
    await expect(mark).toHaveCSS('color', 'rgb(244, 241, 236)');
    await page.screenshot({
      path: info.outputPath('custom-mark-dark.png'),
      animations: 'disabled',
    });
    await mark.click();
    await expect(reader.getByLabel('自定义高亮颜色')).toHaveValue('#3456ab');
    await page.screenshot({
      path: info.outputPath('custom-color-editor-dark.png'),
      animations: 'disabled',
    });
    await reader.getByLabel('自定义高亮颜色').fill('#892543');
    await reader.getByRole('button', { name: '保存', exact: true }).click();
    const recolored = reader.locator('mark[data-color="#892543"]');
    await expect(recolored).toHaveText('午后正文。');
    await recolored.click();
    await confirmWithKeyboard(reader.getByRole('button', { name: '删除', exact: true }));
    await expect(recolored).toHaveCount(0);
    const detailReads: string[] = [];
    await page.route(`**${prefix}`, (route) => {
      if (route.request().method() === 'GET') detailReads.push(route.request().url());
      return route.continue();
    });
    await reader.getByRole('button', { name: '下一章' }).click();
    await expect(reader.getByRole('article')).toContainText('夜间正文。');
    await expect
      .poll(
        async () =>
          (await (await page.request.get(prefix + '/reading-progress')).json()).spine_index,
      )
      .toBe(2);
    expect(detailReads).toHaveLength(0);
    await page.unroute(`**${prefix}`);
    await reader.getByRole('button', { name: '返回书籍' }).click();
    const audioHint = page.locator('.book-align-notice');
    await expect(audioHint).toHaveCount(0);
    await page.getByRole('button', { name: '继续收听', exact: true }).click();
    await expect(audioHint).toContainText('电子书已读到「第三章」');
    const audioTab = page.getByRole('tab', { name: /有声章节/ });
    const ebookTab = page.getByRole('tab', { name: /阅读目录/ });
    await expect(audioTab).toHaveAttribute('aria-selected', 'true');
    await expect(ebookTab).toHaveAttribute('aria-selected', 'false');
    await ebookTab.click();
    await expect(ebookTab).toHaveAttribute('aria-selected', 'true');
    await expect(audioTab).toHaveAttribute('aria-selected', 'false');
    await expect(directory.locator('[aria-current=true]')).toContainText('第三章');
    await expect(directory.locator('.book-chapter-status')).toHaveCount(3);
    await expect(directory.locator('li').nth(1)).toContainText('已读完');
    if (!isMobile) await captureThemes(page, directory, info, 'reading-history');
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      const activeStyle = await ebookTab.evaluate((el) => {
        const s = getComputedStyle(el);
        const indicator = el.querySelector('.ws-indicator')!;
        return { bg: getComputedStyle(indicator).backgroundColor, weight: Number(s.fontWeight) };
      });
      const inactiveStyle = await audioTab.evaluate((el) => {
        const s = getComputedStyle(el);
        return { bg: s.backgroundColor, weight: Number(s.fontWeight) };
      });
      expect(activeStyle.bg).not.toBe(inactiveStyle.bg);
      expect(activeStyle.weight).toBeGreaterThan(inactiveStyle.weight);
      await page.screenshot({
        path: info.outputPath(`align-listening-${theme}.png`),
        animations: 'disabled',
      });
    }
    await audioTab.click();
    await expect(audioTab).toHaveAttribute('aria-selected', 'true');
    await captureExperience(page, 'book-align-listening');
    await audioHint.getByRole('button', { name: /^跳到约 \d+% 的位置$/ }).click();
    await expect
      .poll(
        async () => (await (await page.request.get(prefix + '/listening-progress')).json()).version,
      )
      .toBeGreaterThan(1);
    const aligned = await (await page.request.get(prefix + '/listening-progress')).json();
    expect(aligned.chapter_index).toBe(1);
    expect(aligned.chapter_position_ms).toBeGreaterThan(500);
    await expect(page.locator('.player .play-button')).toHaveCSS('width', '38px');
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      await page.screenshot({
        path: info.outputPath(`book-transport-${theme}.png`),
        animations: 'disabled',
      });
    }
    const savedReading = await (await page.request.get(prefix + '/reading-progress')).json();
    const undoAudio = page.getByRole('button', { name: '返回原位置' });
    await expect(undoAudio).toBeVisible();
    await captureExperience(page, 'book-aligned-listening');
    await undoAudio.click();
    await expect(undoAudio).toHaveCount(0);
    await expect
      .poll(async () => (await page.request.get(prefix + '/listening-progress')).json())
      .toMatchObject({ chapter_index: 1, chapter_position_ms: 500 });
    expect((await (await page.request.get(prefix + '/reading-progress')).json()).version).toBe(
      savedReading.version,
    );
    // Repeat on the paused, already-loaded book, this time crossing audio files.
    await read.click();
    await reader.getByRole('button', { name: '目录', exact: true }).click();
    await reader.getByRole('button', { name: /^第一章(?: |$)/ }).click();
    await expect(reader.getByRole('article')).toContainText('晨间正文。');
    const reading = async () => (await page.request.get(prefix + '/reading-progress')).json();
    const listening = async () => (await page.request.get(prefix + '/listening-progress')).json();
    await expect.poll(reading).toMatchObject({ spine_index: 0 });
    await reader.getByRole('button', { name: '返回书籍' }).click();
    await continueListening.click();
    await audioHint.getByRole('button', { name: '尝试跳到相近章节' }).click();
    await expect.poll(listening).toMatchObject({ chapter_index: 0, chapter_position_ms: 0 });
    await undoAudio.click();
    await expect.poll(listening).toMatchObject({ chapter_index: 1, chapter_position_ms: 500 });
    expect(
      (
        await page.request.put(prefix + '/reading-progress', {
          headers: bookClientHeaders,
          data: {
            ...basics,
            base_version: (await reading()).version,
            session_id: 'fixture-finished-reading',
            spine_index: 2,
            block_index: 1,
            char_offset: 5,
            completed: true,
          },
        })
      ).ok(),
    ).toBe(true);
    expect(
      (
        await page.request.patch(prefix + '/audiobook/chapters/0', {
          headers: bookClientHeaders,
          data: { title: '第一章', hidden: true },
        })
      ).ok(),
    ).toBe(true);
    await page.getByRole('button', { name: '返回书架', exact: true }).click();
    await card.click();
    await page.getByRole('button', { name: '重新阅读', exact: true }).click();
    await expect(reader.getByRole('article')).toContainText('晨间正文。');
    await expect
      .poll(async () => {
        const progress = await (await page.request.get(prefix + '/reading-progress')).json();
        return [progress.spine_index, progress.completed];
      })
      .toEqual([0, false]);
    // A hidden chapter is excluded from title, index and estimated matches.
    await reader.getByRole('button', { name: '返回书籍' }).click();
    await continueListening.click();
    await audioHint.getByRole('button', { name: '跳到约 0% 的位置' }).click();
    await expect.poll(listening).toMatchObject({ chapter_index: 1, chapter_position_ms: 0 });
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});

test('正文、目录和初次阅读进度读取失败各自原位重试', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const title = `阅读重试 ${info.project.name} ${Date.now()}`;
  const { id } = await uploadReaderFixture(page, title);
  const prefix = `/api/v1/books/${id}`;
  const seeded = await page.request.put(`${prefix}/reading-progress`, {
    headers: bookClientHeaders,
    data: {
      session_id: 'reader-retry-fixture',
      device_id: 'reader-retry-other-device',
      base_version: 0,
      sequence: 1,
      spine_index: 1,
      block_index: 0,
      char_offset: 0,
    },
  });
  expect(seeded.status()).toBe(200);
  for (const path of ['/ebook/manifest', '/ebook/chapters/0', '/reading-progress']) {
    await page.route(
      `**${prefix}${path}`,
      (route) => route.fulfill({ status: 503, json: { detail: 'fixture_unavailable' } }),
      { times: 1 },
    );
  }
  await page.goto(`/books/${id}/read`);
  const reader = page.getByRole('dialog', { name: title });
  const retry = (message: string) =>
    reader.locator('.book-reader-alert').filter({ hasText: message });
  const chapter = retry('无法加载本章正文。');
  const contents = retry('无法加载目录。');
  const progress = retry('无法读取阅读进度。');
  await expect(chapter.getByRole('alert')).toBeVisible();
  await expect(contents.getByRole('alert')).toBeVisible();
  await expect(progress.getByRole('alert')).toBeVisible();
  await captureExperience(page, 'reader-errors');
  await page.screenshot({ scale: 'css', path: info.outputPath('reader-load-errors-light.png') });
  const appearance = reader.getByRole('button', { name: '排版', exact: true });
  await appearance.click();
  await reader.getByRole('button', { name: '深色阅读' }).click();
  await appearance.click();
  await page.screenshot({ scale: 'css', path: info.outputPath('reader-load-errors-dark.png') });

  await chapter.getByRole('button', { name: '重试' }).click();
  await expect(reader.getByRole('article')).toContainText('晨间正文。');
  await expect(progress.getByRole('alert')).toBeVisible();
  await contents.getByRole('button', { name: '重试' }).click();
  await expect(reader.getByRole('button', { name: '下一章' })).toBeEnabled();
  await expect(reader.getByRole('article')).toContainText('晨间正文。');

  await progress.getByRole('button', { name: '重试' }).click();
  await expect(reader.getByRole('article')).toContainText('午后正文。');
  await expect(reader.getByRole('alert')).toHaveCount(0);
  await expect(page).toHaveURL(new RegExp(`/books/${id}/read$`));
});

test('长章滚动到后段只测量可见文字并保存首行锚点', async ({ page }, info) => {
  await login(page);
  const title = `长章定位 ${info.project.name} ${Date.now()}`;
  const lines = Array.from({ length: 1800 }, (_, i) => `段${i}。`);
  const { id } = await uploadReaderFixture(page, title, lines.join('\n'));
  await page.goto(`/books/${id}/read`);
  const reader = page.getByRole('dialog', { name: title });
  await expect(reader.getByText(lines[1700], { exact: true })).toBeVisible();
  const saved = page.waitForResponse(
    (r) => r.url().endsWith(`/books/${id}/reading-progress`) && r.request().method() === 'PUT',
  );
  await waitForEntrance(reader);
  const reads = await reader.getByRole('article').evaluate(async (article) => {
    const viewport = article.parentElement!;
    const measure = Range.prototype.getClientRects;
    let count = 0;
    Range.prototype.getClientRects = function () {
      count++;
      return measure.call(this);
    };
    const target = article.children[1700];
    const scrolled = new Promise<void>((resolve) =>
      viewport.addEventListener('scroll', () => resolve(), { once: true }),
    );
    viewport.scrollTop += target.getBoundingClientRect().top - viewport.getBoundingClientRect().top;
    await scrolled;
    Range.prototype.getClientRects = measure;
    return count;
  });
  expect(await (await saved).json()).toMatchObject({ spine_index: 0, block_index: 1700 });
  await info.attach('reader-scroll', {
    body: JSON.stringify({ reads }),
    contentType: 'application/json',
  });
  expect(reads).toBeLessThan(100);
  await reader.screenshot({ path: info.outputPath('long-chapter-light.png') });
  const appearance = reader.getByRole('button', { name: '排版', exact: true });
  await appearance.click();
  await reader.getByRole('button', { name: '深色阅读' }).click();
  await appearance.click();
  await expect(reader.getByRole('button', { name: '深色阅读' })).toBeHidden();
  await reader.screenshot({ path: info.outputPath('long-chapter-dark.png') });
});

test('阅读进度冲突保持正文，显式读取最新位置后恢复保存', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const title = `阅读冲突 ${info.project.name} ${Date.now()}`;
  const { id } = await uploadReaderFixture(page, title);
  const path = `/api/v1/books/${id}/reading-progress`;
  let reads = 0;
  let writes = 0;
  await page.route(`**${path}`, async (route) => {
    if (route.request().method() === 'GET') reads++;
    else if (route.request().method() === 'PUT') writes++;
    await route.continue();
  });
  const initialRead = page.waitForResponse((response) => response.url().endsWith(path));
  await page.goto(`/books/${id}/read`);
  expect((await initialRead).ok()).toBe(true);
  const reader = page.getByRole('dialog', { name: title });
  await expect(reader.getByRole('article')).toContainText('晨间正文。');
  const otherDevice = await page.request.put(path, {
    headers: bookClientHeaders,
    data: {
      session_id: 'reader-conflict-fixture',
      device_id: 'reader-conflict-other-device',
      base_version: 0,
      sequence: 1,
      spine_index: 2,
      block_index: 0,
      char_offset: 0,
    },
  });
  expect(otherDevice.status()).toBe(200);
  const serverProgress = await otherDevice.json();
  const conflict = page.waitForResponse(
    (response) => response.url().endsWith(path) && response.request().method() === 'PUT',
  );
  await reader.getByRole('button', { name: '下一章' }).click();
  expect((await conflict).status()).toBe(409);
  await expect(reader.getByRole('article')).toContainText('午后正文。');
  await expect(reader.getByRole('alert')).toContainText('另一台设备更新了阅读进度');
  await reader.getByRole('button', { name: '分页', exact: true }).click();
  expect(reads).toBe(1);
  expect(writes).toBe(1);
  await page.screenshot({
    scale: 'css',
    path: info.outputPath('reader-progress-conflict-light.png'),
  });
  const appearance = reader.getByRole('button', { name: '排版', exact: true });
  await appearance.click();
  await reader.getByRole('button', { name: '深色阅读' }).click();
  await appearance.click();
  await page.screenshot({
    scale: 'css',
    path: info.outputPath('reader-progress-conflict-dark.png'),
  });

  await reader.getByRole('button', { name: '重新读取服务器进度' }).click();
  await expect(reader.getByRole('alert')).toHaveCount(0);
  await expect(reader.getByRole('article')).toContainText('夜间正文。');
  await expect(reader.getByRole('button', { name: '滚动', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  expect(reads).toBe(2);
  expect(writes).toBe(1);

  const resumed = page.waitForResponse(
    (response) => response.url().endsWith(path) && response.request().method() === 'PUT',
  );
  await reader.getByRole('button', { name: '上一章' }).click();
  const response = await resumed;
  expect(response.status()).toBe(200);
  expect(response.request().postDataJSON()).toMatchObject({
    base_version: serverProgress.version,
    intent: 'resume',
    sequence: 1,
  });
  await expect(reader.getByRole('article')).toContainText('午后正文。');
  expect(await response.json()).toMatchObject({ spine_index: 1, reading_mode: 'scroll' });
});

test('下一次自动保存成功后清除临时保存错误', async ({ page }, info) => {
  await login(page);
  const title = `阅读保存恢复 ${info.project.name} ${Date.now()}`;
  const { id } = await uploadReaderFixture(page, title);
  const path = `/api/v1/books/${id}/reading-progress`;
  let unavailable = true;
  await page.route(`**${path}`, async (route) => {
    if (route.request().method() === 'PUT' && unavailable) {
      await route.fulfill({ status: 503, json: { detail: 'fixture_unavailable' } });
    } else {
      await route.continue();
    }
  });
  const initialRead = page.waitForResponse((response) => response.url().endsWith(path));
  await page.goto(`/books/${id}/read`);
  expect((await initialRead).ok()).toBe(true);
  const reader = page.getByRole('dialog', { name: title });
  await expect(reader.getByRole('article')).toContainText('晨间正文。');
  const nextChapter = reader.getByRole('button', { name: '下一章', exact: true });
  await nextChapter.click();
  await expect(reader.getByRole('alert')).toBeVisible();
  await expect(reader.getByRole('article')).toContainText('午后正文。');

  unavailable = false;
  // Advancing from the end saves the outgoing chapter before the new anchor.
  const nextSave = page.waitForResponse(
    (response) =>
      response.url().endsWith(path) &&
      response.request().method() === 'PUT' &&
      response.request().postDataJSON().spine_index === 2,
  );
  await nextChapter.click();
  const response = await nextSave;
  expect(response.status()).toBe(200);
  expect(await response.json()).toMatchObject({ spine_index: 2 });
  await expect(reader.getByRole('article')).toContainText('夜间正文。');
  await expect(reader.getByRole('alert')).toHaveCount(0);
});

test('Esc 先关闭阅读面板，退出聚焦原书并丢弃迟到的路由请求', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const title = `退出阅读 ${info.project.name} ${Date.now()}`;
  const { id, libraryId } = await uploadReaderFixture(page, title);
  await section(page, '书架');
  await openBookLibrary(page, libraryId);
  const card = page.locator('.bookshelf-grid').getByRole('button', { name: new RegExp(title) });
  await card.click();
  await page.getByRole('button', { name: '阅读', exact: true }).click();
  const reader = page.getByRole('dialog', { name: title });
  await expect(reader.getByRole('article')).toContainText('晨间正文。');
  const search = reader.getByRole('button', { name: '搜索', exact: true });
  await search.click();
  await expect(reader.getByRole('searchbox', { name: '搜索本书' })).toBeFocused();
  await reader.getByRole('searchbox').fill('绝无此内容');
  const form = reader.locator('.book-search-form');
  const endpoint = '**/ebook/search?*';
  await page.route(endpoint, (route) => route.fulfill({ status: 503 }), { times: 1 });
  await form.getByRole('button', { name: '搜索' }).click();
  await expect(reader.getByRole('alert')).toContainText('搜索失败');
  await expect(form.getByRole('searchbox')).toBeFocused();
  await expect(form.getByRole('searchbox')).toHaveValue('绝无此内容');
  await form.getByRole('button', { name: '重试' }).click();
  await expect(reader.getByText('本书中未找到相关内容。')).toBeVisible();
  await captureExperience(page, 'search-empty');
  await page.route(endpoint, (route) => route.fulfill({ status: 403 }), { times: 1 });
  await form.getByRole('searchbox').press('Enter');
  await expect(reader.getByRole('alert')).toContainText('联系书库所有者');
  await expect(reader.getByText(/语义搜索/)).toHaveCount(0);
  await expect(form.getByRole('searchbox')).toBeFocused();
  await expect(form.getByRole('button')).toBeDisabled();
  await expect(form.getByRole('button', { name: '重试' })).toHaveCount(0);
  await page.keyboard.press('Escape');
  await expect(reader).toBeVisible();
  await expect(search).toHaveAttribute('aria-expanded', 'false');
  await expect(search).toBeFocused();

  const appearance = reader.getByRole('button', { name: '排版', exact: true });
  await appearance.click();
  const tools = reader.getByRole('group', { name: '排版' });
  await page.screenshot({
    scale: 'css',
    animations: 'disabled',
    path: info.outputPath('reader-appearance-light.png'),
  });
  await tools.getByRole('button', { name: '深色阅读' }).click();
  await page.screenshot({
    scale: 'css',
    animations: 'disabled',
    path: info.outputPath('reader-appearance-dark.png'),
  });
  await tools.getByRole('button', { name: '关闭' }).click();
  await expect(appearance).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(reader).not.toBeVisible();
  await expect(page).toHaveURL(new RegExp(`[?&]book=${id}(?:&|$)`));
  await expect(page.getByRole('button', { name: /^(继续)?阅读$/ })).toBeFocused();
  await page.getByRole('button', { name: '返回书架', exact: true }).click();
  await expect(card).toBeFocused();

  const details = `/api/v1/books/${id}`;
  let release!: () => void;
  const held = new Promise<void>((resolve) => (release = resolve));
  await page.route(`**${details}`, async (route) => {
    const response = await route.fetch();
    await held;
    await route.fulfill({ response });
  });
  try {
    const requested = page.waitForRequest((request) => request.url().endsWith(details));
    await page.evaluate(() => history.go(2));
    const oldRequest = await requested;
    const canceled = page.waitForEvent('requestfailed', (request) => request === oldRequest);
    await page.evaluate(() => history.go(-2));
    await expect(page).not.toHaveURL(/[?&]book=/);
    release();
    expect((await canceled).failure()?.errorText).toContain('ERR_ABORTED');
    await expect(reader).not.toBeVisible();
    await expect(card).toBeFocused();
  } finally {
    release();
    await page.unrouteAll({ behavior: 'wait' });
  }
});

test('书架进入全屏阅读，分页保留正文与书签，深链接可刷新', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await page.emulateMedia({ colorScheme: 'light' });
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const title = `阅读夹具 ${info.project.name} ${Date.now()}`;
  const library = await page.request.post('/api/v1/book-libraries', {
    headers,
    data: { name: title },
  });
  expect(library.status()).toBe(201);
  const created = await page.request.post('/api/v1/books', {
    headers,
    multipart: {
      library_id: (await library.json()).id,
      file: {
        name: `${title}.txt`,
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n这段正文在滚动与分页中均可读。\n第二章\n这里可以放书签。'),
      },
    },
  });
  expect(created.status()).toBe(201);
  const book = (await created.json()).id;
  const checkpoint = await page.request.put(`/api/v1/books/${book}/reading-progress`, {
    headers,
    data: {
      session_id: 'bookshelf-fixture-session',
      device_id: 'bookshelf-fixture',
      base_version: 0,
      sequence: 1,
      spine_index: 0,
      block_index: 1,
      char_offset: 0,
    },
  });
  expect(checkpoint.status()).toBe(200);
  if (info.project.name === 'mobile') {
    await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'books');
  } else {
    await page.locator('.sidebar').getByRole('button', { name: '书架', exact: true }).click();
  }
  const status = page.getByRole('combobox', { name: '阅读状态' });
  await chooseOption(status, 'unread');
  await expect(page.getByRole('button', { name: title, exact: false })).toHaveCount(0);
  await chooseOption(status, 'in_progress');
  await expect(page.getByRole('button', { name: title, exact: false })).toBeVisible();
  await chooseOption(status, 'all');
  const resume = page
    .getByRole('group', { name: title, exact: true })
    .getByRole('button', { name: '继续阅读', exact: true });
  await expect(resume).toBeVisible();
  await expect(
    page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: new RegExp(title) })
      .locator('small'),
  ).toHaveCSS('font-size', '12px');
  await page.screenshot({ scale: 'css', path: info.outputPath('bookshelf-light.png') });
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.screenshot({ scale: 'css', path: info.outputPath('bookshelf-dark.png') });
  await page.emulateMedia({ colorScheme: 'light' });
  await resume.click();
  await expect(page).toHaveURL(new RegExp(`/books/${book}/read$`));
  const reader = page.getByRole('dialog', { name: title });
  await expect(
    reader.getByRole('article').getByText('这段正文在滚动与分页中均可读。'),
  ).toBeVisible();
  await waitForEntrance(reader);
  await expect(reader.locator('.book-reader')).not.toHaveClass(/book-reader-dark/);
  await page.screenshot({ scale: 'css', path: info.outputPath('reader-light.png') });
  await reader.getByRole('button', { name: '分页', exact: true }).click();
  await reader.getByRole('button', { name: '排版', exact: true }).click();
  await reader.getByRole('button', { name: '深色阅读', exact: true }).click();
  await reader.getByRole('button', { name: '排版', exact: true }).click();
  await expect(reader.locator('.book-reader-drawer')).toHaveCount(0);
  await expect(reader.locator('.book-reader')).toHaveClass(/book-reader-dark/);
  await page.screenshot({ scale: 'css', path: info.outputPath('reader-dark.png') });
  await expect(
    reader.getByRole('article').getByText('这段正文在滚动与分页中均可读。'),
  ).toBeVisible();
  await reader.getByRole('button', { name: '笔记', exact: true }).click();
  await reader.getByRole('button', { name: '添加书签', exact: true }).click();
  await expect(reader.getByText('书签', { exact: true })).toBeVisible();
  await expect(reader.locator('.bookshelf-note-list')).toContainText('这段正文');
  await reader.getByRole('button', { name: /^笔记/ }).click();
  await expect
    .poll(async () => {
      const response = await page.request.get(`/api/v1/books/${book}/reading-progress`);
      return (await response.json()).reading_mode;
    })
    .toBe('paginated');
  await page.reload();
  await expect(reader.getByRole('button', { name: '分页', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  await expect(
    reader.getByRole('article').getByText('这段正文在滚动与分页中均可读。'),
  ).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(reader).toBeHidden();

  // Visiting a stale/deleted book deep-link redirects back to '/' cleanly instead of trapping the user with a retry error.
  await page.goto('/books/nonexistent-book-id/read');
  await expect(page).toHaveURL(/\/$/);
  await expect(page.getByText('原链接指向的书籍已不存在，已为你返回书架列表。')).toBeVisible();
  await expect(page.getByRole('alert')).toHaveCount(0);
  await page.getByRole('button', { name: '关闭', exact: true }).click();
  await expect(page.getByText('原链接指向的书籍已不存在，已为你返回书架列表。')).toHaveCount(0);
});

test('阅读器跨行拖选保留原文位置，排版重开可恢复', async ({ page }, info) => {
  await login(page);
  const first =
    '河上的灯笼一盏盏亮起来，照见石阶上深深浅浅的水印。摆渡人把缆绳绕过木桩，提着那盏旧灯，慢慢走到桥的另一头。';
  const second = '桥边📚的小书铺还亮着灯。推开木门，风从窗棂里吹过，桌上那本书又翻了一页。';
  const { id } = await uploadReaderFixture(
    page,
    '沿河而行',
    [
      '第一章 旧桥',
      first,
      second,
      '有些地方，一年四季都像是黄昏。早春的雾气还停在河滩，沿岸的柳树却已经生出了新芽。',
      '他把书翻回原处，纸页间夹着一张褪了色的船票。',
    ].join('\n'),
  );
  await page.goto(`/books/${id}/read`);
  const reader = page.locator('.book-reader');
  const body = reader.getByRole('article');
  const start = body.getByText(first, { exact: true });
  const end = body.getByText(second, { exact: true });
  const tools = reader.getByRole('button', { name: '排版', exact: true });
  await expect(start).toHaveCSS('text-indent', '36px');
  await expect(body.getByRole('heading')).toHaveCSS('text-indent', '0px');
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    for (const paper of ['light', 'dark']) {
      await page.screenshot({
        path: info.outputPath(`reader-${width}-${paper}.png`),
        animations: 'disabled',
      });
      await tools.click();
      await page.screenshot({
        path: info.outputPath(`reader-tools-${width}-${paper}.png`),
        animations: 'disabled',
      });
      await reader.getByRole('button', { name: '深色阅读' }).click();
      await tools.click();
      await expect(reader.getByRole('group', { name: '排版' })).toHaveCount(0);
    }
  }
  const point = (target: typeof start, offset: number) =>
    target.evaluate((el, i) => {
      const r = document.createRange();
      r.setStart(el.firstChild!, i);
      r.setEnd(el.firstChild!, i + 1);
      const box = r.getBoundingClientRect();
      return { x: box.left + 1, y: box.top + box.height / 2 };
    }, offset);
  const from = await point(start, 3);
  const to = await point(end, second.indexOf('。'));
  await page.mouse.move(from.x, from.y);
  await page.mouse.down();
  await page.mouse.move(to.x, to.y, { steps: 16 });
  await page.mouse.up();
  const mark = reader.getByRole('toolbar', { name: '批注' });
  await expect(mark).toBeVisible();
  const dot = (await mark.getByRole('button', { name: '琥珀' }).boundingBox())!;
  expect(Math.min(dot.width, dot.height)).toBeGreaterThanOrEqual(28);
  await mark.getByRole('button', { name: '写批注' }).click();
  await expect(mark.getByRole('textbox', { name: '批注想法' })).toBeFocused();
  const editor = (await mark.boundingBox())!;
  const stage = (await reader.locator('.book-reader-stage').boundingBox())!;
  expect(editor.y).toBeGreaterThanOrEqual(stage.y);
  expect(editor.y + editor.height).toBeLessThanOrEqual(stage.y + stage.height);
  await mark.getByRole('button', { name: '取消' }).click();
  await page.screenshot({ path: info.outputPath('reader-multiline.png'), animations: 'disabled' });
  const saved = page.waitForResponse(
    (r) => r.url().endsWith('/annotations') && r.request().method() === 'POST',
  );
  await mark.getByRole('button', { name: '琥珀' }).click();
  expect(await (await saved).json()).toMatchObject({
    start_block_index: 1,
    start_char_offset: 3,
    end_block_index: 2,
    end_char_offset: [...second.slice(0, second.indexOf('。'))].length,
  });
  await expect(body.locator('mark')).toHaveText([
    first.slice(3),
    second.slice(0, second.indexOf('。')),
  ]);
  await tools.click();
  await reader.getByRole('button', { name: '1 字', exact: true }).click();
  await reader.getByRole('button', { name: '窄', exact: true }).click();
  await reader.getByRole('slider', { name: '段距' }).press('End');
  await reader.getByRole('slider', { name: '字号' }).press('End');
  await reader.getByRole('button', { name: '深色阅读' }).click();
  await page.reload();
  await expect(reader).toHaveClass(/book-reader-dark/);
  await expect(body.locator('p').first()).toHaveCSS('text-indent', '24px');
  await expect(body.locator('p').first()).toHaveCSS('margin-bottom', '36px');
  await expect(body.locator('mark')).toHaveText([
    first.slice(3),
    second.slice(0, second.indexOf('。')),
  ]);
  await tools.click();
  await reader.getByRole('button', { name: '恢复默认排版' }).click();
  await expect(body.locator('p').first()).toHaveCSS('text-indent', '36px');
  await expect(reader.getByRole('button', { name: '标准', exact: true })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
});

test('翻页快照按方向滑入，连续翻页不丢页，减弱动效和不支持快照时立即落位', async ({ page }) => {
  await login(page);
  const { id } = await uploadReaderFixture(
    page,
    '长街',
    '第一章\n' + '沿街走过一盏灯。'.repeat(430),
  );
  await page.goto('/books/' + id + '/read');
  const reader = page.locator('.book-reader');
  const viewport = reader.locator('.book-reader-viewport');
  await expect(viewport).toContainText('沿街');
  await waitForEntrance(reader);
  await reader.getByRole('button', { name: '分页', exact: true }).click();
  const width = await viewport.evaluate((el) => el.clientWidth);
  for (const direction of [1, -1]) {
    const turn = await viewport.evaluate(async (el, direction) => {
      const box = () => el.getBoundingClientRect().toJSON();
      const boxes = [box()];
      if (direction > 0) {
        el.dispatchEvent(new KeyboardEvent('keydown', { key: 'PageDown', bubbles: true }));
      } else {
        document.querySelector<HTMLButtonElement>('.book-reader-pager button')!.click();
      }
      const transition = document.activeViewTransition;
      if (!transition) throw new Error('翻页未生成视图快照');
      await transition.ready;
      const name = getComputedStyle(el).viewTransitionName;
      const incoming = getComputedStyle(
        document.documentElement,
        '::view-transition-new(' + name + ')',
      );
      const outgoing = getComputedStyle(
        document.documentElement,
        '::view-transition-old(' + name + ')',
      );
      const duration = incoming.animationDuration;
      const offsets = [];
      const slide = [];
      while (document.activeViewTransition) {
        slide.push({
          x: new DOMMatrix(incoming.transform).m41,
          alpha: Number(incoming.opacity) - Number(outgoing.opacity),
        });
        offsets.push(el.scrollLeft);
        boxes.push(box());
        await new Promise(requestAnimationFrame);
      }
      boxes.push(box());
      return {
        duration,
        slide,
        offsets,
        stable: boxes.every((b) => JSON.stringify(b) === JSON.stringify(boxes[0])),
      };
    }, direction);
    expect(turn.stable).toBe(true);
    expect(turn.duration).toBe('0.18s');
    expect(turn.slide[0].x * direction).toBeGreaterThan(0);
    expect(turn.slide[0].alpha).toBeLessThan(0);
    expect(Math.abs(turn.slide.at(-1)!.x)).toBeLessThan(1);
    expect(turn.slide.at(-1)!.alpha).toBeGreaterThan(0);
    expect([...new Set(turn.offsets)]).toEqual([direction > 0 ? width : 0]);
  }
  const burst = await viewport.evaluate(async (el) => {
    const next = document.querySelector<HTMLButtonElement>('.book-reader-pager button:last-child')!;
    next.click();
    next.click();
    await document.activeViewTransition?.finished;
    return el.scrollLeft;
  });
  expect(burst).toBe(2 * width);
  // A paragraph spanning columns needs a character anchor, not just the block index.
  const progress = '/api/v1/books/' + id + '/reading-progress';
  await expect
    .poll(async () => (await (await page.request.get(progress)).json()).char_offset)
    .toBeGreaterThan(0);
  await page.reload();
  await expect.poll(() => viewport.evaluate((el) => el.scrollLeft)).toBe(2 * width);
  for (const reducedMotion of ['reduce', 'no-preference'] as const) {
    await page.emulateMedia({ reducedMotion });
    const result = await viewport.evaluate((el, unsupported) => {
      if (unsupported) Object.defineProperty(document, 'startViewTransition', { value: undefined });
      el.dispatchEvent(new KeyboardEvent('keydown', { key: 'PageUp', bubbles: true }));
      return { offset: el.scrollLeft, active: !!document.activeViewTransition };
    }, reducedMotion === 'no-preference');
    expect(result).toEqual({ offset: reducedMotion === 'reduce' ? width : 0, active: false });
  }
});

test('分页默认两侧各 28%，滚轮、选区、批注与抽屉保持正文和锚点', async ({ page }, info) => {
  await login(page);
  await page.setViewportSize({ width: 900, height: 720 });
  const title = '河灯';
  const lines = Array.from(
    { length: 100 },
    (_, i) => `河灯漂到第${i + 1}座桥，回头仍能看清脚下石阶。`,
  );
  const { id } = await uploadReaderFixture(page, title, ['第一章', ...lines].join('\n'));
  await page.goto('/books/' + id + '/read');
  const reader = page.getByRole('dialog', { name: title });
  const viewport = reader.locator('.book-reader-viewport');
  await expect(viewport).toContainText(lines[0]);
  await waitForEntrance(reader);
  const stage = (await reader.locator('.book-reader-stage').boundingBox())!;
  const tap = (fraction: number) =>
    page.mouse.click(stage.x + stage.width * fraction, stage.y + stage.height / 2);
  const offset = () => viewport.evaluate((el) => el.scrollLeft);
  await tap(0.95);
  expect(await offset()).toBe(0);
  await reader.getByRole('button', { name: '分页', exact: true }).click();
  const width = await viewport.evaluate((el) => el.clientWidth);
  await viewport.hover();
  await page.mouse.wheel(0, 143);
  await page.waitForTimeout(300);
  expect(await offset()).toBe(0);
  for (const delta of [16, 16, 16, 143, 100]) await page.mouse.wheel(delta, 0);
  await page.waitForTimeout(300);
  expect(await offset()).toBe(width);
  const touch = await page.context().newCDPSession(page);
  const x = stage.x + stage.width / 2;
  const y = stage.y + stage.height / 2;
  for (const [dx, dy, duration, column] of [
    [48, 100, 0.1, 1],
    [47, 0, 0.2, 1],
    [48, 0, 0.2, 0],
    [-32, 0, 0.04, 1],
    [130, 0, 0.2, 0],
  ]) {
    const end = Date.now() / 1000;
    await touch.send('Input.dispatchTouchEvent', {
      type: 'touchStart',
      touchPoints: [{ x, y }],
      timestamp: end - duration,
    });
    await touch.send('Input.dispatchTouchEvent', {
      type: 'touchMove',
      touchPoints: [{ x: x + dx, y: y + dy }],
      timestamp: end - 0.01,
    });
    await touch.send('Input.dispatchTouchEvent', {
      type: 'touchEnd',
      touchPoints: [],
      timestamp: end,
    });
    await expect.poll(offset, { message: `滑动 ${dx}, ${dy}` }).toBe(width * column);
  }
  await touch.detach();
  for (const [key, column] of [
    ['ArrowRight', 1],
    ['PageDown', 2],
    ['ArrowLeft', 1],
    ['PageUp', 0],
    ['Space', 1],
    ['ArrowLeft', 0],
  ] as const) {
    await viewport.press(key);
    await expect.poll(offset).toBe(width * column);
  }
  // A short drag in the empty margin has no text selection to suppress the click.
  await page.mouse.move(stage.x + stage.width * 0.95, stage.y + 50);
  await page.mouse.down();
  await page.mouse.move(stage.x + stage.width * 0.95, stage.y + 55);
  await page.mouse.up();
  await page.waitForTimeout(300);
  expect(await offset()).toBe(0);
  await tap(0.73);
  await expect.poll(offset).toBe(width);
  for (const fraction of [0.29, 0.5, 0.71]) {
    await tap(fraction);
    await page.waitForTimeout(260);
    expect(await offset()).toBe(width);
  }
  await tap(0.27);
  await expect.poll(offset).toBe(0);
  await tap(0.95);
  await expect.poll(offset).toBe(width);
  await page.evaluate(() => document.activeViewTransition?.finished);

  const first = await viewport.evaluate((el) => {
    const left = el.getBoundingClientRect().left;
    const line = [...el.querySelectorAll('p')].find((p) => p.getBoundingClientRect().left >= left)!;
    const range = document.createRange();
    range.setStart(line.firstChild!, 0);
    range.setEnd(line.firstChild!, 2);
    const rect = range.getBoundingClientRect();
    return {
      block: Number(line.dataset.block),
      left: rect.left,
      right: rect.right,
      y: rect.top + rect.height / 2,
    };
  });
  const progress = async () =>
    (await page.request.get('/api/v1/books/' + id + '/reading-progress')).json();
  const anchor = {
    reading_mode: 'paginated',
    spine_index: 0,
    block_index: first.block,
    char_offset: 0,
  };
  await expect.poll(progress).toMatchObject(anchor);
  expect(first.right).toBeLessThan(stage.x + stage.width * 0.28);
  const geometry = await viewport.boundingBox();
  const tools = reader.getByRole('toolbar', { name: '批注' });
  for (const clickCount of [2, 3]) {
    await page.mouse.click(first.left + 3, first.y, { clickCount });
    await page.waitForTimeout(300);
    expect(await offset()).toBe(width);
    await expect(tools.getByRole('button', { name: '前文回顾' })).toBeVisible();
    await page.keyboard.press('Escape');
  }
  async function selectText() {
    await page.mouse.move(first.left + 1, first.y);
    await page.mouse.down();
    await page.mouse.move(first.right - 1, first.y, { steps: 8 });
    await page.mouse.up();
    await expect(tools).toBeVisible();
  }
  await selectText();
  await page.mouse.wheel(143, 0);
  await page.waitForTimeout(300);
  expect(await offset()).toBe(width);
  await tap(0.22);
  await expect(tools).toBeHidden();
  expect(await offset()).toBe(width);
  await selectText();
  await tools.getByRole('button', { name: '琥珀' }).click();
  const highlight = viewport.locator('mark');
  await expect(highlight).toHaveText('河灯');
  // Creating the highlight moves the saved position to the end of the selection.
  const highlightedAnchor = { ...anchor, char_offset: 2 };
  await expect.poll(progress).toMatchObject(highlightedAnchor);
  await highlight.click();
  const note = reader.getByRole('textbox', { name: '批注想法' });
  await note.fill('河灯');
  await note.press('ArrowLeft');
  await note.press('Space');
  await expect(note).toHaveValue('河 灯');
  expect(await offset()).toBe(width);
  await page.keyboard.press('Escape');
  await reader.getByRole('button', { name: '目录', exact: true }).click();
  await tap(0.05);
  expect(await viewport.boundingBox()).toEqual(geometry);
  expect(await offset()).toBe(width);
  await page.screenshot({
    path: info.outputPath('reader-page-drawer.png'),
    animations: 'disabled',
  });
  await page.keyboard.press('Escape');
  await expect(reader.locator('.book-reader-drawer')).toHaveCount(0);
  expect(await viewport.boundingBox()).toEqual(geometry);
  expect(await offset()).toBe(width);
  expect(await progress()).toMatchObject(highlightedAnchor);
  await page.reload();
  await expect(highlight).toBeInViewport();
  await expect.poll(offset).toBe(width);
  await tap(0.05);
  await expect.poll(offset).toBe(0);
});

test('翻页热区覆盖阅读舞台，拖动、键盘和预设遵守边界并分宽窄保存', async ({ page }, info) => {
  await login(page);
  const { id } = await uploadReaderFixture(
    page,
    '云间小径',
    '第一章\n' +
      '溪水穿过石桥，云层在山腰缓缓散开。沿着湿润的山径向上走，林间忽然有鸟鸣传来。\n'.repeat(60),
  );
  await page.goto('/books/' + id + '/read');
  const reader = page.locator('.book-reader');
  const viewport = reader.locator('.book-reader-viewport');
  const stage = reader.locator('.book-reader-stage');
  const settings = reader.getByRole('button', { name: '排版', exact: true });
  const editor = page.getByRole('dialog', { name: '调整翻页热区' });
  const left = editor.getByRole('slider', { name: '左侧分界线' });
  const right = editor.getByRole('slider', { name: '右侧分界线' });
  const linked = editor.getByRole('switch', { name: '对称联动' });
  const button = (name: string) => editor.getByRole('button', { name, exact: true });
  const widths = (l: number, r: number) =>
    expect(editor.locator('.reader-zone-badge')).toHaveText([l + '%', 100 - l - r + '%', r + '%']);
  async function open(togglePaper = false) {
    await settings.click();
    if (togglePaper) await reader.getByRole('button', { name: '深色阅读' }).click();
    await reader.getByRole('button', { name: '调整翻页热区' }).click();
    await waitForEntrance(editor);
    await expect(left).toBeFocused();
    await expect(reader.locator('.book-reader-drawer')).toHaveCount(0);
  }
  await expect(viewport).toContainText('溪水');
  await reader.getByRole('button', { name: '分页', exact: true }).click();
  for (const theme of ['light', 'dark']) {
    await open(theme === 'dark');
    for (const width of [1360, 390]) {
      await page.setViewportSize({ width, height: width === 390 ? 844 : 900 });
      await widths(28, 28);
      await expect.poll(() => editor.boundingBox()).toEqual(await stage.boundingBox());
      await expect(editor.locator('.reader-zone strong')).toHaveText([
        '上一页',
        '菜单与选词',
        '下一页',
      ]);
      const card = editor.locator('.reader-zone-card');
      await expect(card).toBeInViewport({ ratio: 1 });
      expect(await card.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
      await page.screenshot({
        path: info.outputPath(`reader-zones-${width}-${theme}.png`),
        animations: 'disabled',
      });
    }
    await page.keyboard.press('Escape');
    await expect(settings).toBeFocused();
  }

  await page.setViewportSize({ width: 320, height: 600 });
  await open();
  await expect(linked).not.toBeChecked();
  await left.press('ArrowLeft');
  await widths(27, 28);
  await right.press('ArrowLeft');
  await widths(27, 29);
  const box = (await stage.boundingBox())!;
  async function drag(handle: typeof left, fraction: number) {
    const bounds = (await handle.boundingBox())!;
    const y = bounds.y + bounds.height * 0.4;
    await page.mouse.move(bounds.x + bounds.width / 2, y);
    await page.mouse.down();
    await page.mouse.move(box.x + box.width * fraction, y, { steps: 5 });
    await page.mouse.up();
  }
  await drag(left, 0.7);
  await widths(45, 29);
  await drag(right, 0.5);
  await widths(45, 35);
  await drag(left, 0.02);
  await widths(5, 35);
  await drag(right, 0.98);
  await widths(5, 5);
  await expect(editor.locator('.reader-zone-badge').first()).toBeInViewport({ ratio: 1 });
  await expect(editor.locator('.reader-zone-badge').last()).toBeInViewport({ ratio: 1 });
  await expect(button('完成')).toBeInViewport({ ratio: 1 });
  expect((await button('完成').boundingBox())!.y).toBe((await linked.boundingBox())!.y);
  await linked.click();
  await drag(right, 0.53);
  await widths(40, 40);
  await left.press('ArrowLeft');
  await widths(39, 39);
  await button('右手单手').click();
  await expect(linked).not.toBeChecked();
  await widths(18, 36);
  await button('左右互换').click();
  await widths(36, 18);
  await button('完成').click();
  await expect(settings).toBeFocused();

  await page.setViewportSize({ width: 768, height: 720 });
  await open();
  await widths(28, 28);
  await button('大翻页区').click();
  await widths(34, 34);
  await button('恢复默认').click();
  await widths(28, 28);
  await button('窄边缘').click();
  await widths(14, 14);
  await button('完成').click();
  await page.reload();
  await expect(viewport).toContainText('溪水');
  await open();
  await widths(14, 14);
  await page.setViewportSize({ width: 767, height: 720 });
  await widths(36, 18);
  await button('均衡').click();
  await widths(28, 28);
  await page.keyboard.press('Escape');
  await expect(settings).toBeFocused();
  const current = (await stage.boundingBox())!;
  const offset = () => viewport.evaluate((el) => el.scrollLeft);
  const tap = (fraction: number) =>
    page.mouse.click(current.x + current.width * fraction, current.y + current.height / 2);
  await tap(0.78);
  await page.waitForTimeout(300);
  expect(await offset()).toBe(0);
  await tap(0.9);
  await expect.poll(offset).toBe(await viewport.evaluate((el) => el.clientWidth));
  await tap(0.32);
  await expect.poll(offset).toBe(0);
});

test('阅读位置在滚动、分页和视口重排之间保留到字符', async ({ page }, info) => {
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const title = `重排夹具 ${info.project.name} ${Date.now()}`;
  const beginning = '这是用来跨行重排的合成文字。'.repeat(150);
  const marker = '窗边📚的灯还亮着';
  const tail = '继续阅读时还会显示正文。'.repeat(160);
  const anchor = { spine_index: 0, block_index: 1, char_offset: [...beginning].length };
  const library = await page.request.post('/api/v1/book-libraries', {
    headers,
    data: { name: title },
  });
  expect(library.status()).toBe(201);
  const created = await page.request.post('/api/v1/books', {
    headers,
    multipart: {
      library_id: (await library.json()).id,
      file: {
        name: `${title}.txt`,
        mimeType: 'text/plain',
        buffer: Buffer.from(`第一章\n${beginning}${marker}${tail}`),
      },
    },
  });
  expect(created.status()).toBe(201);
  const book = (await created.json()).id;
  const progress = `/api/v1/books/${book}/reading-progress`;
  const saved = await page.request.put(progress, {
    headers,
    data: {
      ...anchor,
      session_id: 'bookshelf-reflow-fixture',
      device_id: 'central',
      base_version: 0,
      sequence: 1,
    },
  });
  expect(saved.status()).toBe(200);
  await page.goto(`/books/${book}/read`);
  const reader = page.getByRole('dialog', { name: title });
  const paragraph = reader.getByRole('article').getByText(marker, { exact: false });
  async function markerVisible() {
    await expect
      .poll(() =>
        paragraph.evaluate((block, text) => {
          const node = block.firstChild!;
          const offset = node.textContent!.indexOf(text);
          const range = document.createRange();
          range.setStart(node, offset);
          range.setEnd(node, offset + 1);
          const glyph = range.getBoundingClientRect();
          const viewport = block.closest('[tabindex="0"]')!.getBoundingClientRect();
          return (
            glyph.right > viewport.left &&
            glyph.left < viewport.right &&
            glyph.bottom > viewport.top &&
            glyph.top < viewport.bottom
          );
        }, marker),
      )
      .toBe(true);
  }
  await markerVisible();
  await reader.getByRole('button', { name: '分页', exact: true }).click();
  await markerVisible();
  await reader.getByRole('button', { name: '排版', exact: true }).click();
  await chooseOption(reader.getByRole('combobox', { name: '字体' }), 'sans-serif');
  await reader.getByRole('slider', { name: '字号' }).press('End');
  await reader.getByRole('slider', { name: '行距' }).press('End');
  await reader.getByRole('button', { name: '排版', exact: true }).click();
  await page.setViewportSize(
    info.project.name === 'mobile' ? { width: 360, height: 740 } : { width: 1024, height: 780 },
  );
  await markerVisible();
  await reader.getByRole('button', { name: '滚动', exact: true }).click();
  await markerVisible();

  await reader.getByRole('button', { name: '笔记', exact: true }).click();
  const response = page.waitForResponse(
    (r) => r.url().endsWith('/bookmarks') && r.request().method() === 'POST',
  );
  await reader.getByRole('button', { name: '添加书签', exact: true }).click();
  expect(await (await response).json()).toMatchObject(anchor);
  await expect
    .poll(async () => await (await page.request.get(progress)).json())
    .toMatchObject({ ...anchor, reading_mode: 'scroll' });
});

test('服务端托管外部阅读字体上传、应用与删除', async ({ page }, info) => {
  if (info.project.name === 'mobile') return;
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const { id: library_id } = await (
    await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: '字体测试' + Date.now() },
    })
  ).json();
  // Minimal valid SFNT TTF buffer with head + name tables.
  const makeTtf = (family: string) => {
    const encoded = Buffer.from(family, 'utf16le').swap16();
    const record = Buffer.alloc(12);
    record.writeUInt16BE(3, 0);
    record.writeUInt16BE(1, 2);
    record.writeUInt16BE(0x0804, 4);
    record.writeUInt16BE(1, 6);
    record.writeUInt16BE(encoded.length, 8);
    record.writeUInt16BE(0, 10);
    const nameHeader = Buffer.alloc(6);
    nameHeader.writeUInt16BE(0, 0);
    nameHeader.writeUInt16BE(1, 2);
    nameHeader.writeUInt16BE(6 + record.length, 4);
    const nameTable = Buffer.concat([nameHeader, record, encoded]);
    const headTable = Buffer.alloc(54);
    const header = Buffer.alloc(12);
    Buffer.from([0, 1, 0, 0]).copy(header, 0);
    header.writeUInt16BE(2, 4);
    header.writeUInt16BE(32, 6);
    header.writeUInt16BE(1, 8);
    header.writeUInt16BE(0, 10);
    const headOffset = 12 + 32;
    const nameOffset = headOffset + headTable.length;
    const entries = Buffer.alloc(32);
    entries.write('head', 0, 'ascii');
    entries.writeUInt32BE(headOffset, 8);
    entries.writeUInt32BE(headTable.length, 12);
    entries.write('name', 16, 'ascii');
    entries.writeUInt32BE(nameOffset, 24);
    entries.writeUInt32BE(nameTable.length, 28);
    return Buffer.concat([header, entries, headTable, nameTable]);
  };
  try {
    const { id } = await (
      await page.request.post('/api/v1/books', {
        headers,
        multipart: {
          library_id,
          file: {
            name: '字体样书.txt',
            mimeType: 'text/plain',
            buffer: Buffer.from('第一章 墨香\n这是用于验证服务端托管外部阅读字体的正文。'),
          },
        },
      })
    ).json();
    await page.goto('/books/' + id + '/read');
    const reader = page.locator('.book-reader');
    await reader.getByRole('button', { name: '排版', exact: true }).click();
    await reader.getByRole('button', { name: '管理字体', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '阅读字体' });
    await expect(dialog).toBeVisible();
    const [chooser] = await Promise.all([
      page.waitForEvent('filechooser'),
      dialog.getByRole('button', { name: '上传字体', exact: true }).click(),
    ]);
    await chooser.setFiles({
      name: 'ws-demo.ttf',
      mimeType: 'font/ttf',
      buffer: makeTtf('测试书宋'),
    });
    await expect(dialog.getByText('测试书宋', { exact: true })).toBeVisible();
    await dialog.screenshot({
      path: info.outputPath('reader-fonts-dialog-light.png'),
      animations: 'disabled',
    });
    await page.keyboard.press('Escape');
    await expect(dialog).toBeHidden();
    await expect(reader.getByRole('button', { name: '管理字体', exact: true })).toBeFocused();
    const fontSelect = reader.getByRole('combobox', { name: '字体' });
    await inspectOptions(fontSelect, async (options) => {
      await expect(options.filter({ hasText: '测试书宋' })).toHaveCount(1);
    });
    await reader.getByRole('button', { name: '管理字体', exact: true }).click();
    await confirmWithKeyboard(dialog.getByRole('button', { name: '删除字体 测试书宋' }));
    await expect(dialog.getByText('尚未上传外部阅读字体。')).toBeVisible();
    await dialog.getByRole('button', { name: '关闭', exact: true }).click();
    await inspectOptions(fontSelect, async (options) => {
      await expect(options.filter({ hasText: '测试书宋' })).toHaveCount(0);
    });
  } finally {
    await page.request.delete('/api/v1/book-libraries/' + library_id, { headers });
  }
});

test('书库管理提供跨卷失败、导出反馈和访问受限说明', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const name = `存储边界 ${info.project.name} ${Date.now()}`;
  const source = info.outputPath('source');
  await mkdir(source, { recursive: true });
  const library = await page.request.post('/api/v1/book-libraries', {
    headers,
    data: { name, source_roots: [source], paused_source_roots: [source] },
  });
  expect(library.status()).toBe(201);
  const id = (await library.json()).id;

  async function openShelf() {
    if (info.project.name === 'mobile')
      await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'books');
    else await page.locator('.sidebar').getByRole('button', { name: '书架', exact: true }).click();
  }

  let release: () => void;
  const hold = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route(
    (url) => url.pathname === '/api/v1/books' && url.searchParams.get('group_by_series') === 'true',
    async (route) => {
      await hold;
      await route.continue();
    },
  );
  await openShelf();
  await expect(page.getByText('正在加载…', { exact: true })).toBeVisible();
  await page.screenshot({ scale: 'css', path: info.outputPath('storage-loading.png') });
  release!();
  await openBookLibrary(page, id);
  await expect(page.getByText('没有匹配的书籍')).toBeVisible();
  await expect(page.getByRole('button', { name: '立即扫描' })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '迁移书库存储' })).toHaveCount(0);

  await expect(page.getByRole('button', { name: '上传电子书', exact: true })).toBeDisabled();
  await chooseOption(page.getByRole('combobox', { name: '上传目标' }), id);
  const directTitle = `直传书目-${info.project.name}-${Date.now()}`;
  const [chooser] = await Promise.all([
    page.waitForEvent('filechooser'),
    page.getByRole('button', { name: '上传电子书', exact: true }).click(),
    answerConfirmation(page, '确认'),
  ]);
  await chooser.setFiles({
    name: `${directTitle}.txt`,
    mimeType: 'text/plain',
    buffer: Buffer.from('第一章\n选完文件立即直传。'),
  });
  await expect(page.getByRole('heading', { name: directTitle })).toBeVisible();
  await page.getByRole('button', { name: '返回书架', exact: true }).click();
  await expect(page.getByRole('button', { name: directTitle, exact: false })).toBeVisible();

  // Heavy library governance, storage migration and portable manifest export live in Management Center -> Bookshelf.
  await manageTab(page, '书库与存储');
  const panel = page.getByRole('region', { name: '书库与存储配置', exact: true });
  await panel.getByRole('button', { name, exact: true }).click();
  await page.route(`**/api/v1/book-libraries/${id}/migrations`, async (route) => {
    if (route.request().method() !== 'POST') {
      await route.continue();
      return;
    }
    await route.fulfill({ status: 422, json: { detail: 'hardlink_cross_device' } });
  });
  const error = panel.getByRole('alert');
  await chooseOption(panel.getByRole('combobox', { name: '目标存储模式' }), 'hardlink');
  await expect(panel.getByText('/audiobooks/source', { exact: false })).toBeVisible();
  await panel.getByRole('button', { name: '迁移书库存储', exact: true }).click();
  await expect(error).toContainText('同一挂载卷');
  await expect(error).toContainText('两个独立 bind mount');
  await expect(error).toBeInViewport();
  await expect(error).toBeFocused();
  await expect(error).toBeInViewport();
  await error.evaluate((element) => element.scrollIntoView({ block: 'center' }));
  await page.screenshot({ scale: 'css', path: info.outputPath('storage-cross-mount.png') });
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.screenshot({ scale: 'css', path: info.outputPath('storage-cross-mount-dark.png') });
  await panel.getByRole('button', { name: '导出便携元数据', exact: true }).click();
  await expect(panel.getByText('已导出 1 份清单')).toBeVisible();

  const trace = 'e1234567890abcdef1234567890abcde';
  await page.route(`**/api/v1/book-libraries/${id}/scan`, (route) =>
    route.fulfill({
      status: 409,
      headers: { 'X-Wildstring-Trace-Id': trace },
      json: { detail: 'scan_busy' },
    }),
  );
  await page.clock.install();
  let scanReads = 0;
  let status = 'running';
  await page.route(`**/api/v1/book-libraries/${id}/scans`, (route) => {
    scanReads++;
    return route.fulfill({
      json: {
        items: [
          {
            id: 'test-job',
            status,
            scanned_files: 8,
            added_books: 2,
            updated_books: 1,
          },
        ],
      },
    });
  });
  await panel.getByRole('button', { name: '立即扫描', exact: true }).click();
  await expect(panel.getByText('书库正在扫描，完成后重试。', { exact: true })).toBeVisible();
  const running = panel.getByText('正在扫描 · 已扫描 8 个文件', { exact: false });
  await expect(running).toBeVisible();
  await running.evaluate((element) => element.scrollIntoView({ block: 'center' }));
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await page.screenshot({
      scale: 'css',
      path: info.outputPath(`alpha3-scan-progress-${theme}.png`),
    });
  }
  await captureExperience(page, 'poll-book-scan');
  status = 'completed_with_errors';
  await page.clock.fastForward(1100);
  await expect(panel.locator('.book-scan-status')).toContainText('部分文件扫描失败');
  for (const [next, label] of [
    ['failed', '扫描失败'],
    ['completed', '扫描完成'],
  ]) {
    status = next;
    const reads = scanReads;
    await page.clock.fastForward(5000);
    await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
    await expect(panel.getByText(`${label} · 已扫描 8 个文件`, { exact: false })).toBeVisible();
    expect(scanReads).toBe(reads + 1);
  }

  await manageTab(page, '书目来源');
  const sourcesPanel = page.getByRole('region', { name: '元数据来源', exact: true });
  await expect(sourcesPanel.getByRole('checkbox', { name: 'Apple iTunes' })).toBeChecked();
  await expect(sourcesPanel.getByRole('checkbox', { name: 'Open Library' })).toBeChecked();
  await expect(sourcesPanel.getByRole('checkbox', { name: 'Google Books' })).not.toBeChecked();

  const credentials = {
    username: `shelf-${info.project.name}-${Date.now()}`,
    password: 'disposable-bookshelf-visitor',
  };
  const visitor = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...credentials, library_ids: [] },
  });
  expect(visitor.status()).toBe(201);
  await page.request.post('/api/v1/auth/logout', { headers });
  expect(
    (await page.request.post('/api/v1/auth/login', { headers, data: credentials })).status(),
  ).toBe(200);
  await page.reload();
  await openShelf();
  await expect(page.getByText('当前账号没有可访问的书库，请联系所有者授权。')).toBeVisible();
  await expect(page.getByRole('button', { name: '上传电子书', exact: true })).toHaveCount(0);
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.screenshot({ scale: 'css', path: info.outputPath('storage-restricted.png') });
});

test('校对有声书章节标题后立即写入侧车', async ({ page }, info) => {
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-audio-'));
  try {
    await copyFile(
      new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url),
      join(source, 'fixture.mp3'),
    );
    const library = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: `章节校对 ${info.project.name} ${Date.now()}`, source_roots: [source] },
    });
    expect(library.status()).toBe(201);
    const { id, managed_root } = await library.json();
    const scan = await page.request.post(`/api/v1/book-libraries/${id}/scan`, { headers });
    expect(scan.status()).toBe(200);
    const [book] = (await (await page.request.get(`/api/v1/books?library_id=${id}`)).json()).items;
    expect(book.has_audiobook).toBe(true);
    if (info.project.name === 'mobile')
      await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'books');
    else await page.locator('.sidebar').getByRole('button', { name: '书架', exact: true }).click();
    await openBookLibrary(page, id);
    await page.getByRole('button', { name: book.title, exact: false }).click();
    const chapters = page.locator('.book-detail-chapter-list');
    await page.getByRole('button', { name: '管理章节', exact: true }).click();
    const editor = page.getByRole('dialog', { name: '管理章节', exact: true });
    await editor.getByRole('textbox', { name: '章节标题' }).fill('校订后的第一章');
    await editor.getByRole('button', { name: '保存更改（1）', exact: true }).click();
    await expect(editor.getByRole('button', { name: '保存更改（0）', exact: true })).toBeDisabled();
    await editor.getByRole('button', { name: '关闭', exact: true }).click();
    await expect(chapters).toContainText('校订后的第一章');
    const file = join(managed_root, book.id, '.wildstring', 'manifest.json');
    const manifest = JSON.parse(await readFile(file, 'utf8'));
    expect(manifest.audiobook.chapters[0].title).toBe('校订后的第一章');
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});

test('批注高亮渲染与删除、切页续听有声书以及受限书库成员授权', async ({ page }, info) => {
  await page.route('**/api/v1/agent/connections?*', (route) =>
    route.fulfill({ json: { items: [], total: 0 } }),
  );
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const title = `批注与续听 ${info.project.name} ${Date.now()}`;
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-full-'));
  try {
    await copyFile(
      new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url),
      join(source, 'chapter1.mp3'),
    );
    const library = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: title, source_roots: [source] },
    });
    expect(library.status()).toBe(201);
    const lib = await library.json();
    expect(
      (await page.request.post(`/api/v1/book-libraries/${lib.id}/scan`, { headers })).status(),
    ).toBe(200);
    const uploaded = await page.request.post('/api/v1/books', {
      headers,
      multipart: {
        library_id: lib.id,
        file: {
          name: `${title}.txt`,
          mimeType: 'text/plain',
          buffer: Buffer.from('第一章\n这是一段用于高亮批注测试的文字内容。'),
        },
      },
    });
    expect(uploaded.status()).toBe(201);
    const ebookId = (await uploaded.json()).id;
    const ann = await page.request.post(`/api/v1/books/${ebookId}/annotations`, {
      headers,
      data: {
        spine_index: 0,
        start_block_index: 1,
        start_char_offset: 0,
        end_block_index: 1,
        end_char_offset: 4,
        selected_text: '这是一段',
        color: 'terracotta',
      },
    });
    expect(ann.status()).toBe(201);

    await page.goto(`/books/${ebookId}/read`);
    const reader = page.getByRole('dialog', { name: title });
    const mark = reader.locator('mark[data-color="terracotta"]');
    await expect(mark).toHaveText('这是一段');
    await reader.getByRole('button', { name: '笔记 (1)', exact: true }).click();
    await reader.getByRole('button', { name: '写批注 这是一段', exact: true }).click();
    await reader.getByRole('textbox', { name: '批注想法', exact: true }).fill('关键段落批注');
    await reader.getByRole('button', { name: '保存', exact: true }).click();
    await expect(reader.getByText('关键段落批注', { exact: true })).toBeVisible();
    await page.screenshot({ scale: 'css', path: info.outputPath('reader-notes-light.png') });
    await expect
      .poll(async () => {
        const res = await page.request.get(`/api/v1/books/${ebookId}/annotations`);
        return (await res.json()).items[0]?.note;
      })
      .toBe('关键段落批注');
    const remove = reader.getByRole('button', { name: '删除 这是一段' });
    await remove.click();
    await expect(mark).toHaveCount(1);
    await confirmWithKeyboard(remove);
    await expect(mark).toHaveCount(0);
    await page.keyboard.press('Escape');
    await page.getByRole('button', { name: '返回书架', exact: true }).click();

    // The system session follows the active player without needing a pause.
    await section(page, '歌曲');
    await page.getByRole('button', { name: '播放全部', exact: true }).click();
    await expect
      .poll(() => page.evaluate(() => navigator.mediaSession.metadata?.title))
      .toBeTruthy();
    await section(page, '书架');
    // Start audiobook and switch away to Tracks -> persistent dock remains visible.
    const audioBook = (
      await (await page.request.get(`/api/v1/books?library_id=${lib.id}`)).json()
    ).items.find((item: { id: string; has_audiobook: boolean }) => item.has_audiobook);
    await openBookLibrary(page, lib.id);
    await page.getByRole('button', { name: audioBook.title, exact: false }).click();
    const editToggle = page.getByRole('button', { name: '编辑书籍', exact: true });
    await expect(editToggle).toHaveAttribute('aria-haspopup', 'dialog');
    await editToggle.click();
    await expect(
      page.getByRole('dialog', { name: '编辑书籍' }).getByRole('textbox', { name: '书名' }),
    ).toBeFocused();
    await expect(page.getByRole('textbox', { name: '书名' })).toBeVisible();
    await expect(page.getByRole('checkbox', { name: 'Apple iTunes' })).toBeChecked();
    await expect(page.getByRole('checkbox', { name: 'Open Library' })).toBeChecked();
    await expect(page.getByRole('checkbox', { name: 'Google Books' })).toHaveCount(0);
    await page.keyboard.press('Escape');
    await expect(editToggle).toBeFocused();
    await page.getByRole('button', { name: '收听', exact: true }).click();
    const playerBar = page.getByRole('region', { name: '音乐播放器', exact: true });
    await expect(playerBar).toContainText(audioBook.title);
    await expect
      .poll(() => page.evaluate(() => navigator.mediaSession.metadata?.album))
      .toBe(audioBook.title);
    await expect
      .poll(() => page.evaluate(() => navigator.mediaSession.playbackState))
      .toBe('playing');
    await section(page, '歌曲');
    await expect(playerBar).toContainText(audioBook.title);
    await expect(page.locator('.book-audio-dock')).toHaveCount(0);
    await playerBar.getByRole('button', { name: '展开有声书播放器' }).click();
    const stage = page.getByRole('dialog', { name: '展开有声书播放器' });
    await expect(stage).toBeVisible();
    await captureThemes(page, stage, info, 'book-stage');
    await stage.getByRole('button', { name: '逐字稿', exact: true }).click();
    await expect(stage.getByRole('status')).toContainText('书库');
    await page.setViewportSize({ width: 935, height: 720 });
    await captureThemes(page, stage, info, 'book-stage-narrow');
    await page.setViewportSize({ width: 390, height: 844 });
    await expect(stage.getByRole('combobox', { name: '播放倍速' })).toBeInViewport();
    await expect(stage.getByRole('combobox', { name: '睡眠定时' })).toBeInViewport();
    expect(
      await stage
        .locator('.book-stage-left')
        .evaluate((node) => node.scrollWidth <= node.clientWidth),
    ).toBe(true);
    await captureExperience(page, 'book-stage', [390]);
    await expect(stage.getByRole('button', { name: '问 AI', exact: true })).toHaveCount(0);
    await page.keyboard.press('Escape');
    await expect(stage).toBeHidden();
    await page.setViewportSize({ width: 1360, height: 900 });
    await playerBar.getByRole('button', { name: audioBook.title, exact: true }).first().click();
    await expect(page.getByRole('heading', { name: audioBook.title })).toBeVisible();
    await section(page, '歌曲');
    await page.getByRole('button', { name: '播放全部', exact: true }).click();
    await expect(playerBar).not.toContainText(audioBook.title);
    await expect(page.locator('audio[src*="/audiobook/"]')).toHaveCount(0);
    await expect(playerBar.locator('audio')).toHaveJSProperty('paused', false);
    await expect
      .poll(() => page.evaluate(() => navigator.mediaSession.metadata?.album))
      .not.toBe(audioBook.title);

    // Owner grants member access in Management UI and member sees restricted book.
    const visitorCreds = {
      username: `member-${info.project.name}-${Date.now()}`,
      password: 'disposable-member-password',
    };
    const userRes = await page.request.post('/api/v1/manage/users', {
      headers,
      data: { ...visitorCreds, library_ids: [] },
    });
    expect(userRes.status()).toBe(201);
    await manageTab(page, '存储与成员');
    const space = page.locator('.storage-space').filter({ hasText: title });
    await space.getByRole('button', { name: '库成员' }).click();
    await space
      .locator('.sharing-row')
      .filter({ hasText: visitorCreds.username })
      .getByRole('button', { name: '添加为只读' })
      .click();
    await expect(
      space.getByRole('combobox', { name: visitorCreds.username + ' 的库角色' }),
    ).toHaveAttribute('data-value', 'viewer');

    await page.request.post('/api/v1/auth/logout', { headers });
    expect(
      (await page.request.post('/api/v1/auth/login', { headers, data: visitorCreds })).status(),
    ).toBe(200);
    await page.reload();
    if (info.project.name === 'mobile')
      await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'books');
    else await page.locator('.sidebar').getByRole('button', { name: '书架', exact: true }).click();
    await expect(page.getByRole('button', { name: title, exact: false })).toBeVisible();
    await page.getByRole('button', { name: audioBook.title, exact: false }).click();
    await expect(page.locator('.book-detail-chapter-list button').first()).toBeVisible();
    await expect(page.getByRole('button', { name: '管理章节', exact: true })).toHaveCount(0);
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});

test('有声书延迟读取进度时不覆盖原章节与倍速', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await page.emulateMedia({ colorScheme: 'light' });
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const title = `续听竞态 ${info.project.name} ${Date.now()}`;
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-audio-race-'));
  try {
    await copyFile(
      new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url),
      join(source, '01.mp3'),
    );
    await copyFile(
      new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url),
      join(source, '02.mp3'),
    );
    const library = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: title, source_roots: [source] },
    });
    expect(library.status()).toBe(201);
    const lib = await library.json();
    expect(
      (await page.request.post(`/api/v1/book-libraries/${lib.id}/scan`, { headers })).status(),
    ).toBe(200);
    const [audioBook] = (
      await (await page.request.get(`/api/v1/books?library_id=${lib.id}`)).json()
    ).items;
    expect(audioBook.has_audiobook).toBe(true);
    expect(audioBook.has_ebook).toBe(false);

    const chapterTitles = [
      '录音档案里尚未寄出的长信｜暮色降临前我们沿着海岸慢慢散步，街灯亮起来后再回去听唱片',
      'An exceptionally long title for the recording from the archive that follows every streetlight and the last train heading home',
    ];
    await page.route(`**/api/v1/books/${audioBook.id}/audiobook`, async (route) => {
      const response = await route.fetch();
      const manifest: { chapters: { title: string }[] } = await response.json();
      for (const [index, chapter] of manifest.chapters.entries()) {
        chapter.title = chapterTitles[index];
      }
      await route.fulfill({ response, json: manifest });
    });

    const progressPath = `/api/v1/books/${audioBook.id}/listening-progress`;
    const seeded = await page.request.put(progressPath, {
      headers,
      data: {
        session_id: 'audio-race-seed-0001',
        device_id: 'seed',
        base_version: 0,
        sequence: 1,
        chapter_index: 1,
        chapter_position_ms: 500,
        playback_rate: 1.25,
      },
    });
    expect(seeded.status()).toBe(200);

    await page.route(`**${progressPath}`, async (route) => {
      if (route.request().method() === 'GET') {
        await new Promise((resolve) => setTimeout(resolve, 450));
      }
      await route.continue();
    });

    if (info.project.name === 'mobile')
      await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'books');
    else await page.locator('.sidebar').getByRole('button', { name: '书架', exact: true }).click();
    await openBookLibrary(page, lib.id);
    await page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: audioBook.title, exact: false })
      .click();
    for (const title of chapterTitles)
      await expect(page.getByText(title, { exact: true })).toBeVisible();
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
      ),
    ).toBeLessThanOrEqual(0);

    // A cold decoder can ignore the first currentTime assignment without throwing.
    await page.evaluate(() => {
      const media = HTMLMediaElement.prototype;
      const time = Object.getOwnPropertyDescriptor(media, 'currentTime')!;
      const play = media.play;
      let ignored = false;
      Object.defineProperty(media, 'currentTime', {
        ...time,
        set(this: HTMLMediaElement, seconds: number) {
          if (!ignored && this.src.includes('/audiobook/files/') && seconds > 0) {
            ignored = true;
            return;
          }
          time.set!.call(this, seconds);
        },
      });
      media.play = function () {
        this.dataset.startedAt ??= String(this.currentTime);
        this.dataset.seekingAtStart ??= String(this.seeking);
        return play.call(this);
      };
    });
    await page.getByRole('button', { name: '继续收听', exact: true }).click();
    const audioEl = page.locator(`audio[src*="/api/v1/books/${audioBook.id}/audiobook/files/"]`);
    await expect(audioEl).toHaveAttribute('src', new RegExp(`/files/1/stream$`));
    await expect
      .poll(() => audioEl.evaluate((node: HTMLAudioElement) => node.playbackRate))
      .toBe(1.25);
    await expect.poll(() => audioEl.evaluate((node: HTMLAudioElement) => node.paused)).toBe(false);

    expect(Number(await audioEl.getAttribute('data-started-at'))).toBeCloseTo(0.5, 1);
    await expect(audioEl).toHaveAttribute('data-seeking-at-start', 'false');
    await expect
      .poll(async () => (await (await page.request.get(progressPath)).json()).chapter_position_ms)
      .toBeGreaterThanOrEqual(500);

    const playerBar = page.getByRole('region', { name: '音乐播放器', exact: true });
    const slider = playerBar.getByRole('slider', { name: '播放进度' });
    await expect(slider).toHaveAttribute('aria-valuetext', /已播 \d+:\d+，总时长 \d+:\d+/);
    if (info.project.name === 'mobile') {
      const more = playerBar.getByRole('button', { name: '展开有声书播放器', exact: true });
      const controls = page.getByRole('dialog', { name: '展开有声书播放器' });
      await more.tap();
      await expect(controls).toBeVisible();
      await page.keyboard.press('Escape');
      await expect(controls).toBeHidden();
      await more.press('Enter');
      const rate = controls.getByRole('combobox', { name: '播放倍速' });
      const timer = controls.getByRole('combobox', { name: '睡眠定时' });
      await rate.focus();
      await chooseOption(rate, '1.5');
      await page.keyboard.press('Tab');
      await expect(timer).toBeFocused();
      await chooseOption(timer, '15');
      await expect
        .poll(() => audioEl.evaluate((node: HTMLAudioElement) => node.playbackRate))
        .toBe(1.5);
      await page.screenshot({
        scale: 'css',
        path: info.outputPath('audiobook-controls-light.png'),
      });
      await page.emulateMedia({ colorScheme: 'dark' });
      await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
      await page.screenshot({ scale: 'css', path: info.outputPath('audiobook-controls-dark.png') });
      await page.keyboard.press('Escape');
      await expect(controls).not.toBeVisible();
      await expect(more).toBeFocused();
      await more.tap();
      await expect(timer).toHaveAttribute('data-value', '15');
      await chooseOption(timer, '0');
      await controls.getByRole('button', { name: /收起/ }).click();
      await expect(controls).not.toBeVisible();
    } else {
      await chooseOption(playerBar.getByRole('combobox', { name: '播放倍速' }), '1.5');
      await playerBar.getByRole('button', { name: '睡眠定时设置' }).click();
      const timer = playerBar.getByRole('combobox', { name: '睡眠定时' });
      await expect(timer).toBeVisible();
      await page.screenshot({
        scale: 'css',
        path: info.outputPath('audiobook-controls-light.png'),
      });
      await page.emulateMedia({ colorScheme: 'dark' });
      await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
      await page.screenshot({ scale: 'css', path: info.outputPath('audiobook-controls-dark.png') });
      await chooseOption(timer, '15');
    }
    const [saveResponse] = await Promise.all([
      page.waitForResponse(
        (res) => res.url().endsWith(progressPath) && res.request().method() === 'PUT',
      ),
      playerBar.getByRole('button', { name: '暂停', exact: true }).click(),
    ]);
    expect(saveResponse.status()).toBe(200);
    const saved = await (await page.request.get(progressPath)).json();
    expect(saved.chapter_index).toBe(1);
    expect(saved.playback_rate).toBe(1.5);
    await page.reload();
    await expect(playerBar.getByRole('button', { name: '章节', exact: true })).toBeVisible();
    await expect(audioEl).toHaveJSProperty('paused', true);
    await expect
      .poll(() => audioEl.evaluate((a: HTMLAudioElement) => a.currentTime))
      .toBeCloseTo(saved.chapter_position_ms / 1000, 1);
    await playerBar.locator('.play-button').click();
    await expect(audioEl).toHaveJSProperty('paused', false);
    expect(await audioEl.evaluate((a: HTMLAudioElement) => a.currentTime)).toBeGreaterThanOrEqual(
      saved.chapter_position_ms / 1000 - 0.05,
    );
    await playerBar.getByRole('button', { name: '暂停', exact: true }).click();
    await playerBar.getByRole('button', { name: '整本', exact: true }).click();
    await slider.fill('2.5');
    const firstAudio = page.locator('audio[src*="/audiobook/files/0/stream"]');
    await expect(firstAudio).toHaveJSProperty('paused', true);
    await expect
      .poll(() => firstAudio.evaluate((a: HTMLAudioElement) => a.currentTime))
      .toBeCloseTo(2.5, 1);
    await expect
      .poll(async () => (await (await page.request.get(progressPath)).json()).chapter_index)
      .toBe(0);
    await playerBar.getByRole('button', { name: '本章', exact: true }).click();
    await expect(slider).toHaveValue('2.5');
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});

test('书架快响应不闪骨架，失败后可重试，减弱动效也延后显示占位', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce', colorScheme: 'dark' });
  await page.setViewportSize({ width: 900, height: 720 });
  await login(page);
  await page.clock.install({ time: new Date(2026, 0, 1) });
  await page.clock.pauseAt(new Date(2026, 0, 1, 0, 0, 1));
  let release!: () => void;
  const pending = new Promise<void>((resolve) => (release = resolve));
  await page.route(
    '**/api/v1/books?**',
    async (route) => {
      await pending;
      await route.fulfill({ status: 503, json: {} });
    },
    { times: 1 },
  );
  await section(page, '书架');
  const placeholder = page.locator('.bookshelf-loading');
  await expect(placeholder.getByRole('status')).toBeAttached();
  await expect(placeholder.locator('.bookshelf-skeleton-card')).toHaveCount(6);
  await page.clock.runFor(249);
  expect(await placeholder.evaluate((el) => getComputedStyle(el).opacity)).toBe('0');
  release();
  const retry = page.locator('.bookshelf').getByRole('alert').getByRole('button', { name: '重试' });
  await expect(retry).toBeVisible();
  await page.clock.runFor(1);
  await expect(placeholder).toHaveCount(0);
  await page.route('**/api/v1/books?**', (route) => route.fulfill({ json: { items: [] } }));
  await retry.click();
  await expect(page.locator('.bookshelf .workspace-empty')).toBeVisible();
  await expect(placeholder).toHaveCount(0);
});

test('书架支持超过 100 本书的分页加载与服务端搜索筛选', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await page.emulateMedia({ colorScheme: 'light' });
  await login(page);

  const pageOneBooks = Array.from({ length: 100 }, (_, i) => ({
    id: `paged-book-${i + 1}`,
    library_id: 'paged-lib',
    title: `馆藏样本 ${String(i + 1).padStart(3, '0')}`,
    subtitle: null,
    authors: ['馆藏作者'],
    has_cover: false,
    has_ebook: true,
    has_audiobook: false,
    progress_status: 'unread' as const,
    resume_kind: null,
  }));
  const book101 = {
    id: 'paged-book-101',
    library_id: 'paged-lib',
    title: '第101本长篇小说',
    subtitle: '末页检索目标',
    authors: ['远方作者'],
    has_cover: false,
    has_ebook: true,
    has_audiobook: false,
    progress_status: 'unread' as const,
    resume_kind: null,
  };

  await page.route('**/api/v1/books?**', async (route) => {
    const url = new URL(route.request().url());
    const grouped = url.searchParams.get('group_by_series') === 'true';
    const entries = (books: ((typeof pageOneBooks)[number] | typeof book101)[]) =>
      grouped ? books.map((book) => ({ entry_kind: 'book', book })) : books;
    const q = url.searchParams.get('q') || '';
    const offset = Number(url.searchParams.get('offset') || '0');
    if (q === '第101本') {
      await route.fulfill({ json: { items: entries([book101]), total: 1, has_more: false } });
      return;
    }
    if (offset >= 100) {
      await route.fulfill({ json: { items: entries([book101]), total: 101, has_more: false } });
      return;
    }
    await route.fulfill({ json: { items: entries(pageOneBooks), total: 101, has_more: true } });
  });

  if (info.project.name === 'mobile')
    await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'books');
  else await page.locator('.sidebar').getByRole('button', { name: '书架', exact: true }).click();

  const loadMore = page.getByRole('button', { name: '加载更多', exact: true });
  await expect(loadMore).toBeVisible();
  await loadMore.scrollIntoViewIfNeeded();
  await page.screenshot({ scale: 'css', path: info.outputPath('bookshelf-pagination-light.png') });
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.screenshot({ scale: 'css', path: info.outputPath('bookshelf-pagination-dark.png') });
  await page.emulateMedia({ colorScheme: 'light' });

  await loadMore.click();
  await expect(page.getByRole('button', { name: '第101本长篇小说', exact: false })).toBeVisible();
  await expect(loadMore).toHaveCount(0);

  const scrollBefore = await page.evaluate(() => scrollY);
  expect(scrollBefore).toBeGreaterThan(0);
  await section(page, '主页');
  await section(page, '书架');
  await expect(page.getByRole('button', { name: '第101本长篇小说', exact: false })).toBeVisible();
  await expect.poll(() => page.evaluate(() => scrollY)).toBe(scrollBefore);
  await page.getByRole('searchbox', { name: '查找书籍', exact: true }).fill('第101本');
  await expect(page.getByRole('button', { name: '第101本长篇小说', exact: false })).toBeVisible();
  await expect(page.getByRole('button', { name: '馆藏样本 001', exact: false })).toHaveCount(0);
});

test('详情编辑保留署名和系列，目录只显示语义标题', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const series = `风雪来信 ${info.project.name} ${Date.now()}`;
  const titles = [`${series} 第二卷`, `${series} 第一卷`];
  const scopeId = await newTestShelf(page);
  for (const [offset, title] of titles.entries()) {
    const response = await page.request.post('/api/v1/books', {
      headers: bookClientHeaders,
      multipart: {
        library_id: scopeId,
        file: {
          name: `${title}.txt`,
          mimeType: 'text/plain',
          buffer: Buffer.from(
            '卷首文字\n第一季\n第一卷\n第一章\n第五个故事，重新回到西沙。\n' + '正文'.repeat(6200),
          ),
        },
      },
    });
    expect(response.status()).toBe(201);
    const { id } = await response.json();
    expect(
      (
        await page.request.patch(`/api/v1/books/${id}/metadata`, {
          headers: bookClientHeaders,
          data: {
            authors: ['林雨'],
            narrators: ['许舟'],
            series_name: series,
            series_index: 2 - offset,
            description: '沿途寄出的信。',
            publisher: '青山出版社',
          },
        })
      ).ok(),
    ).toBeTruthy();
  }
  await section(page, '书架');
  await page.getByRole('button', { name: `${series} · 共 2 册`, exact: true }).click();
  await page.getByRole('button', { name: titles[0] }).click();
  await expect(page.getByText('作者 · 林雨')).toBeVisible();
  await expect(page.getByText('演播 · 许舟')).toBeVisible();
  await page.getByText('简介', { exact: true }).click();
  await expect(page.getByText('沿途寄出的信。')).toBeVisible();
  await page.locator('.book-detail-information summary').filter({ hasText: series }).click();
  const seriesButtons = page.locator('.book-series-list button');
  await expect(seriesButtons).toHaveText([`${titles[1]} · 第 1 卷`, `${titles[0]} · 第 2 卷`]);
  await expect(page.locator('.book-detail-chapter-play .book-detail-chapter-title')).toHaveText([
    '第一季',
    '第一卷',
    '第一章',
  ]);
  await expect(page.getByRole('button', { name: '第一卷', exact: true })).toHaveAttribute(
    'data-level',
    '2',
  );
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await page.screenshot({ scale: 'css', path: info.outputPath(`alpha3-metadata-${theme}.png`) });
    await page
      .locator('.book-chapters-section')
      .evaluate((element) => element.scrollIntoView({ block: 'center' }));
    await page.screenshot({ scale: 'css', path: info.outputPath(`alpha3-contents-${theme}.png`) });
    await page.getByRole('heading', { name: titles[0], exact: true }).scrollIntoViewIfNeeded();
  }
  await page.getByRole('button', { name: '编辑书籍' }).click();
  const editor = page.getByRole('dialog', { name: '编辑书籍' });
  await expect(editor.getByRole('heading', { level: 3 })).toHaveText([
    '书目资料',
    '搜刮书目',
    '封面与载体',
  ]);
  await captureExperience(page, 'book-edit', [1360, 390]);
  await expect(page.getByRole('textbox', { name: '出版社' })).not.toBeVisible();
  await page.getByText('更多信息', { exact: true }).click();
  await expect(page.getByRole('textbox', { name: '出版社' })).toHaveValue('青山出版社');
  await page.getByRole('textbox', { name: '演播', exact: true }).fill('南北');
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await page.getByRole('textbox', { name: '演播', exact: true }).scrollIntoViewIfNeeded();
    await page.screenshot({
      scale: 'css',
      path: info.outputPath(`alpha3-metadata-edit-${theme}.png`),
    });
  }
  await page
    .getByRole('dialog', { name: '编辑书籍' })
    .getByRole('button', { name: '保存' })
    .click();
  await expect(page.getByText('演播 · 南北')).toBeVisible();
  await seriesButtons.first().click();
  await expect(page.getByRole('heading', { name: titles[1], exact: true })).toBeVisible();
  await page.getByRole('button', { name: '第一卷', exact: true }).click();
  const reader = page.getByRole('dialog');
  await expect(reader.getByText(/第五个故事，重新回到西沙/).first()).toBeVisible();
  await reader.getByRole('button', { name: '上一章' }).click();
  await expect(reader.getByText('卷首文字', { exact: true }).first()).toBeVisible();
  await reader.getByRole('button', { name: '下一章' }).click();
  await expect(reader.getByText(/第五个故事，重新回到西沙/).first()).toBeVisible();
});

test('书目快捷操作与书库删除走独立确认和个人进度', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const title = `管理回归 ${info.project.name} ${Date.now()}`;
  const { id, libraryId } = await uploadReaderFixture(page, title);
  await section(page, '书架');
  await openBookLibrary(page, libraryId);
  const card = page
    .locator('.bookshelf-grid li')
    .filter({ has: page.locator(`[data-book-id="${id}"]`) });
  const actions = card.getByRole('button', { name: '书目操作' });
  await actions.click();
  await page.screenshot({ scale: 'css', path: info.outputPath('management-card-light.png') });
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.screenshot({ scale: 'css', path: info.outputPath('management-card-dark.png') });
  await card.getByRole('button', { name: '标记为已完成' }).click();
  await expect(card.getByRole('button').first()).toContainText('已完成');
  await actions.click();
  await card.getByRole('button', { name: '从继续阅读/收听中移除' }).click();
  await expect(card.getByRole('button').first()).toContainText('未开始');

  await card.locator('[data-book-id]').click();
  const menu = page.getByRole('button', { name: '书目操作' });
  await menu.click();
  const rescan = page.waitForResponse((response) => response.url().endsWith(`/books/${id}/rescan`));
  await page.getByRole('button', { name: '重新扫描' }).click();
  expect((await rescan).status()).toBe(200);
  await menu.click();
  await page.getByRole('button', { name: '删除书目' }).click();
  {
    const message = await answerConfirmation(page, '取消');
    expect(message).toContain('保留导入源文件');
  }
  await expect(page.getByRole('heading', { name: title })).toBeVisible();
  await menu.click();
  const deleted = page.waitForResponse(
    (response) =>
      response.url().endsWith(`/books/${id}`) && response.request().method() === 'DELETE',
  );
  await page.getByRole('button', { name: '删除书目' }).click();
  await answerConfirmation(page, '确认');
  expect((await deleted).status()).toBe(204);
  await expect(page.getByRole('heading', { name: title })).toHaveCount(0);
  await expect(card).toHaveCount(0);
  expect((await page.request.get(`/api/v1/books/${id}`)).status()).toBe(404);
  await manageTab(page, '书库与存储');
  const library = page.getByRole('region', { name: '书库与存储配置' });
  await library.getByRole('button', { name: title, exact: true }).click();
  await library.getByRole('button', { name: '删除书库', exact: true }).click();
  {
    const message = await answerConfirmation(page, '确认');
    expect(message).toContain('导入源文件会保留');
  }
  await expect(library.getByRole('button', { name: title, exact: true })).toHaveCount(0);
});

test('书架导入治理：配置、待确认文件和单书快捷处置', async ({ page, isMobile }, info) => {
  test.setTimeout(60000);
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-intake-'));
  const name = `扫描治理 ${info.project.name} ${Date.now()}`;
  const evidence = fileURLToPath(new URL('../../../artifacts/bookshelf-phase1/', import.meta.url));
  const headers = bookClientHeaders;
  const title = '潮汐档案';
  const long = '这是一份保留原文供管理员对照的长文件名_扫描后可以编辑简介再保存.txt';
  const note = '[b]一次沿海声音的采集记录。[/b]\n\n仅供试听，请在 24 小时内删除。';
  try {
    const first = join(source, title);
    const second = join(source, '北岸手记');
    await mkdir(first);
    await mkdir(second);
    const sample = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
    await Promise.all([
      copyFile(sample, join(first, '01.mp3')),
      copyFile(sample, join(second, '01.mp3')),
      writeFile(join(first, 'metadata.json'), JSON.stringify({ title })),
      writeFile(join(second, 'metadata.json'), JSON.stringify({ title: '北岸手记' })),
      writeFile(join(first, long), note),
      writeFile(join(first, '短篇.txt'), '这份短篇需要由管理员确认后入库。'),
      writeFile(join(first, '临时备注.txt'), '本书的一条待忽略备注。'),
      writeFile(join(first, 'Release.txt'), '第一份同类发行说明。'),
      writeFile(join(second, 'RELEASE.TXT'), '第二份同类发行说明。'),
      writeFile(join(second, '不要导入.nfo.txt'), '第一章\n匹配规则，即使带章节标题也应跳过。'),
      mkdir(evidence, { recursive: true }),
    ]);

    const created = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name, source_roots: [source], paused_source_roots: [source] },
    });
    expect(created.status()).toBe(201);
    const { id } = await created.json();
    const base = `/api/v1/book-libraries/${id}`;

    async function capture(view: string, selector: string) {
      for (const theme of ['light', 'dark'] as const) {
        await page.evaluate((value) => {
          localStorage.setItem('wildstring-theme', value);
          window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
        }, theme);
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
        await page
          .locator(selector)
          .first()
          .evaluate((element) => element.scrollIntoView({ block: 'start', behavior: 'instant' }));
        if (isMobile && view === 'queue') {
          await page.getByRole('button', { name: '保存简介' }).evaluate((element) => {
            element.scrollIntoView({ block: 'end', behavior: 'instant' });
          });
        }
        await page.screenshot({
          path: join(evidence, `${info.project.name}-${theme}-${view}.png`),
          scale: 'css',
          animations: 'disabled',
        });
      }
    }

    await manageTab(page, '书库与存储');
    const panel = page.getByRole('region', { name: '书库与存储配置', exact: true });
    await panel.getByRole('button', { name, exact: true }).click();
    await panel.getByRole('button', { name: '编辑配置', exact: true }).click();
    await expect(panel.locator('form > .library-form-group > legend')).toHaveText([
      '书库信息',
      '存储位置',
      '导入来源',
      '整理与配对',
    ]);
    await capture('policy', '.music-library-manager form');
    const mode = panel.getByRole('combobox', { name: '外部侧车兼容' });
    const rules = panel.getByLabel('扫描忽略规则');
    await chooseOption(mode, 'off');
    await rules.fill('*.nfo.txt');
    const save = () =>
      Promise.all([
        page.waitForResponse((res) => res.url().endsWith(base) && res.request().method() === 'PUT'),
        panel.getByRole('button', { name: '保存书库' }).click(),
      ]);
    const [off] = await save();
    expect((await off.json()).external_metadata_mode).toBe('off');
    expect((await off.json()).ignore_patterns).toEqual(['*.nfo.txt']);
    await panel.getByRole('button', { name: '编辑配置', exact: true }).click();
    await chooseOption(mode, 'sanitized');
    const [sanitized] = await save();
    expect((await sanitized.json()).external_metadata_mode).toBe('sanitized');

    const queue = panel.getByRole('region', { name: /^待确认文件/ });
    await expect(queue.getByText('此状态下没有文件')).toBeVisible();
    await Promise.all([
      page.waitForResponse((res) => res.url().endsWith(`${base}/scan`) && res.status() === 200),
      panel.getByRole('button', { name: '立即扫描', exact: true }).click(),
    ]);
    await expect(queue.getByRole('heading')).toHaveText('待确认文件（5 项待处理）');
    const longFile = queue.locator('details').filter({ hasText: long });
    await longFile.locator('summary').click();
    await expect(longFile.getByText('一次沿海声音的采集记录。', { exact: true })).toBeVisible();
    await longFile.getByRole('button', { name: '原文', exact: true }).click();
    await expect(longFile.getByText(/24 小时内删除/)).toBeVisible();
    await longFile.getByRole('button', { name: '清洗预览' }).click();
    await longFile.getByRole('button', { name: '吸收为简介' }).click();
    await longFile.getByLabel('简介', { exact: true }).fill('管理员编辑后的沿海采集记录。');
    await capture('queue', '.book-intake');
    await longFile.getByRole('button', { name: '保存简介' }).click();
    await expect(longFile).toHaveCount(0);

    const release = queue.locator('details').filter({ hasText: `${title}/Release.txt` });
    await release.locator('summary').click();
    let allowList!: () => void;
    const listHold = new Promise<void>((resolve) => {
      allowList = resolve;
    });
    const refreshed = page.waitForResponse((res) =>
      res.url().endsWith('/api/v1/book-libraries?include_disabled=true'),
    );
    await page.route(
      '**/api/v1/book-libraries?include_disabled=true',
      async (route) => {
        const response = await route.fetch();
        await listHold;
        await route.fulfill({ response });
      },
      { times: 1 },
    );
    try {
      await release.getByRole('button', { name: '忽略所有同名文件' }).click();
      await expect(queue.getByRole('heading')).toHaveText('待确认文件（2 项待处理）');
      await panel.getByRole('button', { name: '编辑配置', exact: true }).click();
      await expect(rules).toHaveValue('*.nfo.txt');
      await rules.fill('*.nfo.txt\nlocal-draft.txt');
    } finally {
      allowList();
    }
    const list = await (await refreshed).json();
    const latest = list.items.find((library: { id: string }) => library.id === id);
    const [conflict] = await save();
    expect(conflict.status()).toBe(409);
    expect(conflict.request().postDataJSON().version).toBe(latest.version - 1);
    await expect(panel.getByRole('alert')).toHaveText(/书库配置已变化/);
    await expect(rules).toHaveValue('*.nfo.txt\nlocal-draft.txt');
    await expect(panel.locator('.edit-recovery')).toContainText('Release.txt');
    await panel.getByRole('button', { name: '放弃草稿，载入最新配置', exact: true }).click();
    await answerConfirmation(page, '确认');
    await expect(rules).toHaveValue('*.nfo.txt\nRelease.txt');
    await panel.getByRole('button', { name: '取消', exact: true }).click();
    await chooseOption(queue.getByRole('combobox', { name: '状态' }), 'ignored');
    await expect(queue.locator('details')).toHaveCount(2);
    await expect(queue.getByText('北岸手记/RELEASE.TXT', { exact: true })).toBeVisible();

    let releaseQueue!: () => void;
    const held = new Promise<void>((resolve) => (releaseQueue = resolve));
    await page.route(
      `**${base}/skipped-files?*`,
      async (route) => {
        await held;
        await route.fulfill({ status: 503, json: { detail: 'book_scan_file_unavailable' } });
      },
      { times: 1 },
    );
    try {
      await chooseOption(queue.getByRole('combobox', { name: '状态' }), 'pending');
      await expect(queue.getByRole('status')).toHaveText('正在加载…');
    } finally {
      releaseQueue();
    }
    await expect(queue.getByRole('alert')).toContainText('有来源文件无法读取');
    await queue.getByRole('button', { name: '重试' }).click();
    await expect(queue.locator('details')).toHaveCount(2);

    await section(page, '书架');
    await openBookLibrary(page, id);
    await page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: new RegExp(title) })
      .click();
    const detail = page.locator('.book-detail');
    const accordion = detail.locator('.book-intake-detail');
    await accordion.locator(':scope > summary').click();
    const ebook = accordion.locator('details').filter({ hasText: '短篇.txt' });
    await ebook.locator('summary').click();
    await ebook.getByRole('button', { name: '作为电子书导入' }).click();
    await expect(ebook.getByRole('combobox', { name: '目标书目' })).toHaveAttribute(
      'data-value',
      /.+/,
    );
    await capture('detail', '.book-intake-detail');
    await ebook.getByRole('button', { name: '确认导入' }).click();
    await expect(detail.getByRole('button', { name: '阅读', exact: true })).toBeVisible();
    const temporary = accordion.locator('details').filter({ hasText: '临时备注.txt' });
    await temporary.locator('summary').click();
    await temporary.getByRole('button', { name: '忽略', exact: true }).click();
    await expect(accordion).toHaveCount(0);
    await detail
      .locator('summary')
      .filter({ hasText: /^简介$/ })
      .click();
    await expect(detail.getByText('管理员编辑后的沿海采集记录。', { exact: true })).toBeVisible();
    await detail.getByRole('button', { name: '阅读', exact: true }).click();
    await expect(page.getByRole('article')).toContainText('这份短篇需要由管理员确认后入库。');
    await page.getByRole('button', { name: '返回书籍' }).click();
    await page.getByRole('button', { name: '返回书架', exact: true }).click();
    await page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: /北岸手记/ })
      .click();
    await expect(detail.getByRole('heading', { name: '北岸手记' })).toBeVisible();
    await expect(detail.locator('.book-intake-detail')).toHaveCount(0);
    await writeFile(join(second, '权限备注.txt'), '仅管理员能查看的待处理备注。');
    expect((await page.request.post(`${base}/scan`, { headers })).ok()).toBeTruthy();
    const credentials = {
      username: `intake-${info.project.name}-${Date.now()}`,
      password: 'disposable-intake-listener-password',
    };
    const visitor = await page.request.post('/api/v1/manage/users', {
      headers,
      data: { ...credentials, profile: 'user', library_ids: [] },
    });
    expect(visitor.status(), await visitor.text()).toBe(201);
    await grantRole(page.request, 'book/' + id, (await visitor.json()).id, 'viewer');
    await page.request.post('/api/v1/auth/logout', { headers });
    expect(
      (await page.request.post('/api/v1/auth/login', { headers, data: credentials })).status(),
    ).toBe(200);
    await page.reload();
    await section(page, '书架');
    await openBookLibrary(page, id);
    await page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: /北岸手记/ })
      .click();
    await expect(detail.getByRole('heading', { name: '北岸手记' })).toBeVisible();
    await expect(detail.locator('.book-intake-detail')).toHaveCount(0);
    expect((await page.request.get(`${base}/skipped-files`, { headers })).status()).toBe(403);
    expect(await readFile(join(first, long), 'utf8')).toBe(note);
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});

test('听书换文件失败后阅读器和迷你条可从目标章位置重试', async ({ page }, info) => {
  await login(page);
  const title = '听书重试 ' + Date.now();
  const source = await mkdtemp(join(tmpdir(), 'wildstring-audio-retry-'));
  try {
    const sample = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
    await copyFile(sample, join(source, '01.mp3'));
    await copyFile(sample, join(source, '02.mp3'));
    const headers = bookClientHeaders;
    const library = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: title, source_roots: [source] },
    });
    const { id: libraryId } = await library.json();
    expect(
      (await page.request.post('/api/v1/book-libraries/' + libraryId + '/scan', { headers })).ok(),
    ).toBe(true);
    const {
      items: [{ id }],
    } = await (await page.request.get('/api/v1/books?library_id=' + libraryId)).json();
    const prefix = '/api/v1/books/' + id;
    expect(
      (
        await page.request.post(prefix + '/ebook', {
          headers,
          multipart: {
            file: {
              name: title + '.txt',
              mimeType: 'text/plain',
              buffer: Buffer.from('第一章\n正文。'),
            },
          },
        })
      ).ok(),
    ).toBe(true);
    await page.goto('/books/' + id + '/read');
    const reader = page.locator('.book-audio');
    const bar = page.locator('.book-player-bar');
    await page.getByRole('button', { name: '收听', exact: true }).click();
    await expect(reader.locator('.book-play-pill')).toHaveAttribute('aria-busy', 'false');
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    await page.route(
      '**' + prefix + '/audiobook/files/1/stream',
      async (route) => {
        await gate;
        await route.fulfill({ status: 503 });
      },
      { times: 1 },
    );
    await reader.getByRole('button', { name: '章节', exact: true }).click();
    await page.locator('.book-chapter-drawer[open] .book-detail-chapter-play').nth(1).click();
    try {
      await expect(reader.locator('.book-play-pill')).toHaveAttribute('aria-busy', 'true');
      await expect(bar.locator('.play-button')).toHaveAttribute('aria-busy', 'true');
      await reader.getByRole('slider').fill('4000');
    } finally {
      release();
    }
    await expect(reader.getByRole('alert')).toContainText('本章音频加载失败');
    await reader.screenshot({
      path: info.outputPath('reader-audio-retry-light.png'),
      animations: 'disabled',
    });
    await page.getByRole('button', { name: '排版', exact: true }).click();
    await page.getByRole('button', { name: '深色阅读', exact: true }).click();
    await page.getByRole('group', { name: '排版' }).getByRole('button', { name: '关闭' }).click();
    await reader.screenshot({
      path: info.outputPath('reader-audio-retry-dark.png'),
      animations: 'disabled',
    });
    await page.getByRole('button', { name: '返回书籍' }).click();
    await expect(bar.getByRole('alert')).toContainText('本章音频加载失败');
    await captureThemes(page, bar, info, 'bar-audio-retry', { viewport: true });
    await bar.getByRole('button', { name: '重试', exact: true }).click();
    const audio = page.locator('audio[src*="/audiobook/files/1/stream"]');
    await expect
      .poll(() => audio.evaluate((a: HTMLAudioElement) => !a.paused && a.currentTime >= 4))
      .toBe(true);
    await expect(bar.getByRole('alert')).toHaveCount(0);
    await expect(bar.locator('.play-button')).toHaveAttribute('aria-busy', 'false');
    await bar.getByRole('slider', { name: '音量', exact: true }).fill('0.39');
    await bar.getByRole('button', { name: '静音', exact: true }).click();
    await expect.poll(() => audio.evaluate((a: HTMLAudioElement) => a.volume)).toBe(0);
    await bar.getByRole('button', { name: '取消静音' }).click();
    await expect.poll(() => audio.evaluate((a: HTMLAudioElement) => a.volume)).toBeCloseTo(0.39);
    await captureThemes(page, bar, info, 'book-volume');
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});

test('有声书章节批量编辑、音轨排序和隐藏章连播', async ({ page, isMobile }, info) => {
  test.setTimeout(90000);
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-phase2-'));
  const evidence = fileURLToPath(new URL('../../../artifacts/bookshelf-phase2/', import.meta.url));
  const title = '潮汐收听档案';
  const headers = bookClientHeaders;
  try {
    await mkdir(evidence, { recursive: true });
    const folder = join(source, title);
    await mkdir(folder);
    const sample = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
    const longTrack = `海岸录音 04 ${'沿海步道录音与访谈原始档案'.repeat(4)}.mp3`;
    await Promise.all(
      Array.from({ length: 22 }, (_, i) =>
        copyFile(
          sample,
          join(folder, i === 3 ? longTrack : `海岸录音 ${String(i + 1).padStart(2, '0')}.mp3`),
        ),
      ),
    );
    await writeFile(join(folder, 'metadata.json'), JSON.stringify({ title }));
    const created = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: `${title} ${info.project.name} ${Date.now()}`, source_roots: [source] },
    });
    expect(created.status()).toBe(201);
    const { id } = await created.json();
    const scan = await page.request.post(`/api/v1/book-libraries/${id}/scan`, { headers });
    expect(scan.status()).toBe(200);
    const {
      items: [book],
    } = await (await page.request.get(`/api/v1/books?library_id=${id}`)).json();
    const base = `/api/v1/books/${book.id}`;
    const seed = await page.request.patch(base + '/audiobook/chapters/batch', {
      headers,
      data: {
        items: [
          { chapter_index: 0, title: '正片 01', section_title: '卷一' },
          { chapter_index: 1, title: '预告 02', section_title: '卷一' },
          { chapter_index: 2, title: '正片 03', section_title: '卷二' },
          { chapter_index: 21, title: '片尾花絮', hidden: true },
        ],
      },
    });
    expect(seed.status()).toBe(200);

    async function capture(view: string) {
      for (const theme of ['light', 'dark'] as const) {
        await page.evaluate((value) => {
          localStorage.setItem('wildstring-theme', value);
          window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
        }, theme);
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
        await page.screenshot({
          path: join(evidence, `${info.project.name}-${theme}-${view}.png`),
          scale: 'css',
          animations: 'disabled',
        });
      }
    }
    async function phase(view: '章节' | '音轨') {
      if (isMobile) await editor.getByRole('tab', { name: view, exact: true }).click();
      await expect(editor.getByRole('region', { name: view, exact: true })).toBeVisible();
    }

    if (isMobile) await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'books');
    else await page.locator('.sidebar').getByRole('button', { name: '书架', exact: true }).click();
    await openBookLibrary(page, id);
    await page.route(
      `**${base}/audiobook`,
      (route) => route.fulfill({ status: 503, json: { detail: 'temporarily unavailable' } }),
      { times: 1 },
    );
    await page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: title, exact: false })
      .click();
    const details = page.locator('.book-chapters-section');
    await expect(details.getByRole('alert')).toContainText('无法加载有声书章节');
    await details.getByRole('button', { name: '重试', exact: true }).click();
    const rows = details.locator('.book-detail-chapter-list');
    await expect(rows.getByRole('button')).toHaveCount(21);
    await details.getByRole('button', { name: '卷二', exact: true }).click();
    await expect(rows.getByRole('button')).toHaveCount(1);
    await details.getByRole('button', { name: '全部', exact: true }).click();
    const search = details.getByRole('searchbox', { name: '搜索章节' });
    await search.fill('没有对应章节的关键词');
    await expect(details.getByRole('status')).toHaveText('没有匹配的章节');
    await search.fill('正片 03');
    await expect(rows.getByRole('button')).toHaveCount(1);
    await search.clear();
    await details.evaluate((element) =>
      element.scrollIntoView({ block: 'start', behavior: 'instant' }),
    );
    await capture('detail');

    await details.getByRole('button', { name: '管理章节', exact: true }).click();
    const editor = page.getByRole('dialog', { name: '管理章节', exact: true });
    const chapters = editor.getByRole('region', { name: '章节', exact: true });
    await phase('章节');
    await chapters.getByRole('searchbox', { name: '搜索章节' }).fill('预告');
    await chapters.getByRole('button', { name: '全选筛选结果', exact: true }).click();
    await chapters.getByRole('button', { name: '查找替换', exact: true }).click();
    await chapters.getByRole('textbox', { name: '查找文字' }).fill('预告');
    await chapters.getByRole('textbox', { name: '替换为' }).fill('非正片');
    await chapters.getByRole('button', { name: '应用到草稿' }).click();
    await chapters.getByRole('searchbox', { name: '搜索章节' }).fill('非正片');
    await expect(chapters.getByRole('textbox', { name: '章节标题' })).toHaveValue('非正片 02');
    await chapters.getByRole('button', { name: '批量设分组' }).click();
    await chapters.getByRole('textbox', { name: '分组', exact: true }).first().fill('番外');
    await chapters.getByRole('button', { name: '应用到草稿' }).click();
    await chapters.getByRole('button', { name: '隐藏所选章节', exact: true }).click();
    await expect(chapters.getByRole('checkbox', { name: '隐藏', exact: true })).toBeChecked();
    await capture('editor');
    await chapters.getByRole('button', { name: '保存更改（1）' }).click();
    await expect(chapters.getByRole('button', { name: '保存更改（0）' })).toBeDisabled();
    await chapters.getByRole('button', { name: '试听', exact: true }).click();
    const bookAudio = page.locator('audio[src*="/audiobook/files/"]');
    await expect
      .poll(() => bookAudio.evaluate((audio: HTMLAudioElement) => audio.paused))
      .toBe(false);
    await editor.getByRole('button', { name: '关闭', exact: true }).click();

    const player = page.locator('.book-player-bar');
    await expect(player.locator('.now-playing strong')).toHaveText('非正片 02');
    await expect(rows.getByRole('button', { name: /非正片/ })).toHaveCount(0);
    await details.getByRole('button', { name: '显示已隐藏章节（2）' }).click();
    await expect(rows.getByRole('button', { name: /非正片/ })).toBeVisible();
    await search.fill('正片 03');
    await details.getByRole('button', { name: '定位当前章节' }).click();
    await expect(rows.getByRole('button', { name: /非正片/ })).toBeFocused();

    await rows.getByRole('button', { name: /正片 01/ }).click();
    await player.getByRole('button', { name: '下一章', exact: true }).click();
    await expect(player.locator('.now-playing strong')).toHaveText('正片 03');
    await rows.getByRole('button', { name: /正片 01/ }).click();
    await expect(bookAudio).toHaveAttribute('src', /files\/0\/stream/);
    await expect
      .poll(() =>
        bookAudio.evaluate(
          (audio: HTMLAudioElement) => Number.isFinite(audio.duration) && !audio.paused,
        ),
      )
      .toBe(true);
    await bookAudio.evaluate((audio: HTMLAudioElement) => {
      audio.currentTime = audio.duration - 0.1;
    });
    await expect(player.locator('.now-playing strong')).toHaveText('正片 03');
    await player.getByRole('button', { name: '章节', exact: true }).click();
    const drawer = page.getByRole('complementary', { name: '章节', exact: true });
    await drawer.getByRole('button', { name: '卷二', exact: true }).click();
    await expect(drawer.locator('.book-detail-chapter-list button')).toHaveCount(1);
    await expect(player.getByRole('alert')).toHaveCount(0);
    await capture('drawer');
    await drawer.getByRole('button', { name: /正片 03/ }).click();
    await expect(drawer).toBeHidden();
    await expect(details.getByRole('button', { name: '管理章节', exact: true })).toBeEnabled();
    await rows.getByRole('button', { name: /海岸录音 21/ }).click();
    await expect(bookAudio).toHaveAttribute('src', /files\/20\/stream/);
    await expect
      .poll(() => bookAudio.evaluate((audio: HTMLAudioElement) => !audio.paused))
      .toBe(true);
    await player.getByRole('button', { name: '下一章', exact: true }).click();
    await expect
      .poll(async () => {
        const saved = await (await page.request.get(base + '/listening-progress')).json();
        return saved.completed;
      })
      .toBe(true);
    await expect(player.locator('.book-bar-remaining')).toHaveText('剩余 0:00');

    await details.getByRole('button', { name: '管理章节', exact: true }).click();
    await phase('音轨');
    const tracks = editor.getByRole('region', { name: '音轨', exact: true });
    await expect(tracks.getByRole('listitem').first()).toContainText('海岸录音 01.mp3');
    await tracks.getByRole('button', { name: '下移', exact: true }).first().click();
    await expect(tracks.getByText(longTrack, { exact: true })).toBeVisible();
    const horizontalOverflow = await tracks.evaluate(
      (panel) => panel.scrollWidth > panel.clientWidth,
    );
    expect(horizontalOverflow).toBe(false);
    await capture('tracks');
    await tracks.getByRole('button', { name: '保存音轨顺序' }).click();
    await expect(tracks.getByRole('listitem').first()).toContainText('海岸录音 02.mp3');
    await expect(tracks.getByRole('button', { name: '保存音轨顺序' })).toBeDisabled();
    await tracks.getByRole('button', { name: '将音轨设为章节' }).click();
    await tracks.getByRole('button', { name: '确认替换章节' }).click();
    await expect(tracks.getByRole('button', { name: '将音轨设为章节' })).toBeEnabled();
    await editor.getByRole('button', { name: '关闭', exact: true }).click();
    await expect(rows.getByRole('button').first()).toContainText('海岸录音 02');
    await expect(details.getByRole('button', { name: /显示已隐藏/ })).toHaveCount(0);
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});

test('从双载体书移除误导入的电子书，保留收听并立即回流待确认文件', async ({
  page,
  isMobile,
}, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'wildstring-book-carrier-removal-'));
  const evidence = fileURLToPath(
    new URL('../../../artifacts/bookshelf-repair-carrier/', import.meta.url),
  );
  const title = '沿海村落口述史与北岸潮汐记录';
  const note = '这份导入源文本应保留为书目简介。';
  const headers = bookClientHeaders;
  try {
    const original = join(source, '内容简介.txt');
    const sample = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
    await Promise.all([
      copyFile(sample, join(source, '01.mp3')),
      copyFile(sample, join(source, '02.mp3')),
      writeFile(join(source, 'metadata.json'), JSON.stringify({ title })),
      writeFile(original, note),
      mkdir(evidence, { recursive: true }),
    ]);
    const created = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: {
        name: `载体维护 ${info.project.name} ${Date.now()}`,
        source_roots: [source],
        paused_source_roots: [source],
      },
    });
    expect(created.status()).toBe(201);
    const { id: libraryId } = await created.json();
    const libraryPath = `/api/v1/book-libraries/${libraryId}`;
    expect((await page.request.post(libraryPath + '/scan', { headers })).ok()).toBe(true);
    const {
      items: [{ id }],
    } = await (await page.request.get(`/api/v1/books?library_id=${libraryId}`)).json();
    const {
      items: [skipped],
    } = await (await page.request.get(libraryPath + '/skipped-files', { headers })).json();
    const bookPath = `/api/v1/books/${id}`;
    expect(
      (
        await page.request.post(`${libraryPath}/skipped-files/${skipped.id}/resolve`, {
          headers,
          data: { book_id: id, action: 'import_ebook' },
        })
      ).ok(),
    ).toBe(true);
    expect(
      (
        await page.request.put(bookPath + '/listening-progress', {
          headers,
          data: {
            session_id: 'carrier-removal-fixture',
            device_id: 'fixture',
            base_version: 0,
            sequence: 1,
            chapter_index: 0,
            chapter_position_ms: 500,
          },
        })
      ).ok(),
    ).toBe(true);

    async function capture(view: string) {
      for (const theme of ['light', 'dark'] as const) {
        await page.evaluate((value) => {
          localStorage.setItem('wildstring-theme', value);
          window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
        }, theme);
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
        await page.screenshot({
          path: join(evidence, `${info.project.name}-${theme}-${view}.png`),
          scale: 'css',
          animations: 'disabled',
        });
      }
    }

    await section(page, '书架');
    await openBookLibrary(page, libraryId);
    const card = page.locator('.bookshelf-grid').getByRole('button', { name: new RegExp(title) });
    await card.click();
    const detail = page.locator('.book-detail');
    const read = detail.getByRole('button', { name: '阅读', exact: true });
    await expect(read).toBeVisible();
    await expect(detail.locator('.book-intake-detail')).toHaveCount(0);
    await detail.getByRole('button', { name: '编辑书籍' }).click();
    const actions = detail.locator('.book-edit-carrier-actions');
    const remove = actions.getByRole('button', { name: '移除电子书' });
    await expect(actions.getByRole('button', { name: '移除有声书' })).toBeVisible();
    await actions.evaluate((element) => element.scrollIntoView({ block: 'center' }));
    const layout = await actions.evaluate((element) => {
      const bounds = element.getBoundingClientRect();
      return {
        withinViewport: bounds.left >= 0 && bounds.right <= document.documentElement.clientWidth,
        buttonsFit: Array.from(element.querySelectorAll('button')).every((button) => {
          const box = button.getBoundingClientRect();
          return box.left >= bounds.left - 1 && box.right <= bounds.right + 1;
        }),
      };
    });
    expect(layout).toEqual({ withinViewport: true, buttonsFit: true });
    await capture('carrier-actions');

    await remove.click();
    {
      const message = await answerConfirmation(page, '取消');
      expect(message).toContain('有声书及其收听进度和书签会保留');
      expect(message).toContain('只读导入源文件保持原样');
    }
    await expect(remove).toBeEnabled();

    await page.route(
      `**${bookPath}/carriers/ebook`,
      (route) => route.fulfill({ status: 409, json: { detail: 'book_carrier_removal_invalid' } }),
      { times: 1 },
    );
    await remove.click();
    await answerConfirmation(page, '确认');
    await expect(page.getByRole('dialog', { name: '编辑书籍' }).getByRole('alert')).toContainText(
      '只有同时拥有电子书和有声书时',
    );
    await page.keyboard.press('Escape');
    await expect(read).toBeVisible();

    const player = page.getByRole('region', { name: '音乐播放器', exact: true });
    await detail.getByRole('button', { name: '继续收听', exact: true }).click();
    await expect(detail.getByRole('button', { name: '暂停收听', exact: true })).toBeVisible();
    await expect(player).toContainText(title);
    await detail.getByRole('button', { name: '编辑书籍' }).click();
    const [response] = await Promise.all([
      page.waitForResponse((result) => result.url().endsWith(`${bookPath}/carriers/ebook`)),
      remove.click(),
      answerConfirmation(page, '确认'),
    ]);
    expect(response.status()).toBe(200);
    expect(await response.json()).toEqual({ id, removed_carrier: 'ebook', requeued_skipped: true });
    await expect(
      page.getByRole('status').filter({ hasText: '源文本已移入待确认文件' }),
    ).toBeVisible();
    await expect(read).toHaveCount(0);
    await expect(actions).toHaveCount(0);
    await expect(detail.getByRole('button', { name: '暂停收听', exact: true })).toBeVisible();
    await expect(player).toContainText(title);
    const book = await (await page.request.get(bookPath)).json();
    expect(book.id).toBe(id);
    expect(book.has_ebook).toBe(false);
    expect(book.has_audiobook).toBe(true);
    expect(book.listening_progress.chapter_position_ms).toBeGreaterThanOrEqual(500);

    const queue = detail.locator('.book-intake-detail');
    await queue.locator(':scope > summary').click();
    const file = queue.locator('details').filter({ hasText: '内容简介.txt' });
    await file.locator('summary').click();
    await expect(file.getByText(note, { exact: true })).toBeVisible();
    await file.evaluate((element) => element.scrollIntoView({ block: 'center' }));
    await capture('requeued-file');
    await file.getByRole('button', { name: '吸收为简介' }).click();
    await file.getByRole('button', { name: '保存简介' }).click();
    await expect(queue).toHaveCount(0);
    await detail
      .locator('summary')
      .filter({ hasText: /^简介$/ })
      .click();
    await expect(detail.getByRole('paragraph').filter({ hasText: note })).toBeVisible();
    expect(await readFile(original, 'utf8')).toBe(note);
    await page.getByRole('button', { name: '返回书架', exact: true }).click();
    await expect(card).toBeVisible();
    await card.click();
    await expect(detail.getByRole('heading', { name: title, exact: true })).toBeVisible();
    await expect(read).toHaveCount(0);
    await expect(player).toContainText(title);

    const attached = await page.request.post(bookPath + '/ebook', {
      headers,
      multipart: {
        file: {
          name: '口述史正文.txt',
          mimeType: 'text/plain',
          buffer: Buffer.from('第一章\n这里是保留的电子书正文。'),
        },
      },
    });
    expect(attached.status()).toBe(201);
    await page.getByRole('button', { name: '返回书架', exact: true }).click();
    await card.click();
    await expect(read).toBeVisible();
    await expect(
      player.getByRole('button', { name: '展开有声书播放器', exact: true }),
    ).toBeVisible();
    await detail.getByRole('button', { name: '编辑书籍' }).click();
    await actions.getByRole('button', { name: '移除有声书' }).click();
    await answerConfirmation(page, '确认');
    await expect(page.getByRole('status').filter({ hasText: '已移除有声书。' })).toBeVisible();
    await expect(player.getByRole('button', { name: '展开有声书播放器', exact: true })).toHaveCount(
      0,
    );
    await read.click();
    await expect(page.getByRole('article')).toContainText('这里是保留的电子书正文。');
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});

test('混合返回历史依次恢复书架、设置、节目和出版方', async ({ page }, info) => {
  await login(page);
  const title = `混合历史 ${info.project.name}`;
  const { id } = await uploadReaderFixture(page, title);
  const publisher = { id: 'history-publisher', name: '历史测试出品方' };
  const show = {
    id: 'history-show',
    title: '历史测试节目',
    author: '测试',
    description: '',
    cover_url: '',
    total_episodes: 0,
    downloaded_episodes: 0,
    unplayed_episodes: 0,
    followed: true,
    publisher,
  };
  await page.route('**/api/v1/podcasts?followed=true', (route) => route.fulfill({ json: [show] }));
  await page.route('**/api/v1/podcasts/history-show/episodes?*', (route) =>
    route.fulfill({
      json: {
        podcast: show,
        episodes: [],
        total: 0,
        saved_episodes: 0,
        resume_episode: null,
        next_cursor: null,
      },
    }),
  );
  await page.route('**/api/v1/podcasts/publishers/history-publisher', (route) =>
    route.fulfill({ json: { publisher, podcasts: [show] } }),
  );

  await section(page, '书架');
  await expect(page).toHaveURL(/\/\?view=books$/);
  const book = page.locator('.bookshelf-grid').getByRole('button', { name: new RegExp(title) });
  await book.click();
  const detailUrl = new RegExp(`/\\?view=books&book=${id}$`);
  await expect(page).toHaveURL(detailUrl);
  await expect(page.getByRole('heading', { name: title })).toBeVisible();
  await page.getByRole('button', { name: '个人设置', exact: true }).click();
  await expect(page).toHaveURL(/\/\?view=books&settings=1$/);
  await expect(page.getByRole('heading', { name: '个人设置' })).toBeVisible();
  await page.goBack();
  await expect(page).toHaveURL(detailUrl);
  await expect(page.getByRole('heading', { name: title })).toBeVisible();
  await page.goBack();
  await expect(page).toHaveURL(/\/\?view=books$/);
  await expect(book).toBeVisible();

  await section(page, '播客');
  await expect(page).toHaveURL(/\/\?view=podcasts$/);
  const showCard = page.locator('.podcast-card').filter({ hasText: show.title });
  await showCard.click();
  await expect(page).toHaveURL(/\/\?view=podcasts&show=history-show$/);
  const showHeading = page
    .locator('.podcast-meta-card')
    .getByRole('heading', { name: show.title, exact: true });
  await expect(showHeading).toBeVisible();
  await page.getByRole('button', { name: publisher.name, exact: true }).click();
  await expect(page).toHaveURL(/\/\?view=podcasts&publisher=history-publisher$/);
  await expect(page.locator('.podcast-publisher-page')).toBeVisible();
  await expect(showHeading).toBeHidden();
  await page.goBack();
  await expect(page).toHaveURL(/\/\?view=podcasts&show=history-show$/);
  await expect(showHeading).toBeVisible();
  await page.goBack();
  await expect(page).toHaveURL(/\/\?view=podcasts$/);
  await expect(showCard).toBeVisible();
  await showCard.click();
  await expect(showHeading).toBeVisible();
  await section(page, '书架');
  await book.click();
  await expect(page).toHaveURL(detailUrl);
  await section(page, '播客');
  await expect(showHeading).toBeVisible();
  await section(page, '书架');
  await expect(page).toHaveURL(detailUrl);
  await expect(page.getByRole('heading', { name: title })).toBeVisible();
  await page.getByRole('button', { name: '返回书架', exact: true }).click();
  await expect(book).toBeVisible();
  await section(page, '播客');
  await expect(showHeading).toBeVisible();
  await section(page, '播客');
  await expect(showCard).toBeVisible();
  await expect(page.locator('.app-shell')).toBeVisible();
});

test('分组目录直达正文，保留续读锚点并在最后正文完成', async ({ page }) => {
  await login(page);
  const title = '夏日来信';
  const uploaded = await page.request.post('/api/v1/books', {
    headers: bookClientHeaders,
    multipart: {
      library_id: await newTestShelf(page),
      file: {
        name: title + '.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from(
          '卷首寄语\n第一季\n第一卷\n第一章 风起\n邮差穿过开满槐花的小巷。\n第二卷\n第二章 回信\n这封信终于寄到了海边。\n第三卷',
        ),
      },
    },
  });
  const { id } = await uploaded.json();
  const path = '/api/v1/books/' + id;
  const manifest = await (await page.request.get(path + '/ebook/manifest')).json();
  const target = manifest.chapters.find(
    (chapter: { title: string }) => chapter.title === '第一卷',
  ).target_spine_index;
  expect(target).toBeGreaterThan(1);
  expect(manifest.last_readable_spine_index).toBeLessThan(manifest.chapters.length - 1);
  await section(page, '书架');
  await page
    .locator('.bookshelf-grid')
    .getByRole('button', { name: new RegExp(title) })
    .first()
    .click();
  await page.getByRole('button', { name: '第一卷', exact: true }).click();
  const reader = page.getByRole('dialog', { name: title });
  const body = reader.getByRole('article');
  await expect(body).toContainText('邮差穿过');
  await reader.getByRole('button', { name: '目录', exact: true }).click();
  const toc = reader.locator('.book-chapter-list');
  await expect(toc.getByRole('button', { name: '第一卷' })).toContainText('↳');
  await captureExperience(page, 'toc');
  await toc.getByRole('button', { name: '第一季' }).click();
  await expect(body).toContainText('邮差穿过');
  await expect(reader.locator('.book-reader-progress')).toContainText('阅读位置 2 / 3');
  await captureExperience(page, 'chapter');
  const read = async () => (await page.request.get(path + '/reading-progress')).json();
  await expect.poll(read).toMatchObject({ spine_index: target, block_index: 0, char_offset: 0 });
  await reader.getByRole('button', { name: '返回书籍' }).click();
  await page.getByRole('button', { name: '继续阅读', exact: true }).click();
  await expect(body).toContainText('邮差穿过');
  await reader.getByRole('button', { name: '下一章' }).click();
  await expect(body).toContainText('终于寄到了海边');
  await reader.getByRole('button', { name: '上一章' }).click();
  await expect(body).toContainText('邮差穿过');
  await reader.getByRole('button', { name: '下一章' }).click();
  await reader.getByRole('button', { name: '完成阅读' }).click();
  await expect
    .poll(read)
    .toMatchObject({ completed: true, spine_index: manifest.last_readable_spine_index });
});

test('笔记区分加载、失败、重试后为空与权限不足', async ({ page }) => {
  await login(page);
  const title = '书签与批注重试';
  const { id } = await uploadReaderFixture(page, title);
  let release!: () => void;
  const hold = new Promise<void>((resolve) => {
    release = resolve;
  });
  const notes = '**/api/v1/books/' + id + '/annotations';
  await page.route(
    notes,
    async (route) => {
      await hold;
      await route.fulfill({ status: 503, json: { detail: 'fixture_unavailable' } });
    },
    { times: 1 },
  );
  await page.goto('/books/' + id + '/read');
  const reader = page.getByRole('dialog', { name: title });
  await expect(reader.getByRole('article')).toContainText('晨间正文。');
  const openNotes = reader.getByRole('button', { name: '笔记', exact: true });
  await openNotes.click();
  const panel = reader.locator('.book-notes-panel');
  try {
    await expect(panel).toContainText('正在加载');
    await expect(panel).not.toContainText('还没有书签或批注');
    await captureExperience(page, 'notes-loading');
  } finally {
    release();
  }
  await expect(panel.getByRole('alert')).toContainText('暂时无法同步书签和批注');
  await captureExperience(page, 'notes-error');
  await panel.getByRole('button', { name: '重试' }).click();
  await expect(panel).toContainText('还没有书签或批注');
  await captureExperience(page, 'notes-empty');
  await page.route(notes, (route) => route.fulfill({ status: 403, json: { detail: 'forbidden' } }));
  await page.reload();
  await openNotes.click();
  await expect(panel.getByRole('alert')).toContainText('请切换账号或联系书库所有者');
  await expect(panel.getByRole('button', { name: '重试' })).toHaveCount(0);
  await captureExperience(page, 'notes-denied');
});

test('PDF 保持原版并显示同步的手写笔迹，Web 只读并保存页码', async ({ page }, info) => {
  await login(page);
  const source = await page.context().newPage();
  await source.setContent(
    '<style>body{padding:50px;font:22px Georgia;color:#243842}h1{font-size:36px}section{break-before:page}</style><h1>Field Notes</h1><p>01 &nbsp; Sunlight and shadows</p><hr/><h2>Observation guide</h2><p>Observe how the direction of the light changes.</p><section><h1>Evening studies</h1></section>',
  );
  const buffer = await source.pdf({ format: 'A5', tagged: true, outline: true });
  await source.close();
  const library = await page.request.post('/api/v1/book-libraries', {
    headers: bookClientHeaders,
    data: { name: 'PDF sample' },
  });
  const { id: libraryId } = await library.json();
  const upload = await page.request.post('/api/v1/books', {
    headers: bookClientHeaders,
    multipart: {
      library_id: libraryId,
      file: { name: 'Field Notes.pdf', mimeType: 'application/pdf', buffer },
    },
  });
  expect(upload.status()).toBe(201);
  const { id } = await upload.json();
  const root = '/api/v1/books/' + id;
  const { sha256 } = await (await page.request.get(root + '/ebook/manifest')).json();
  const lines = await (await page.request.get(root + '/ebook/pdf/' + sha256 + '/0/lines')).json();
  expect(lines.some(([x, y, r, b]: number[]) => x < r && y < b && y < 0.3)).toBeTruthy();
  const ink = root + '/ebook/pdf/' + sha256 + '/0/ink';
  expect(
    (
      await page.request.put(ink, {
        headers: bookClientHeaders,
        data: {
          version: 0,
          format: 'google_ink_v1',
          strokes: [
            {
              tool: 'pen',
              family: 'pressure_pen',
              color: 0x2455ab,
              size: 4,
              epsilon: 0.05,
              opacity: 0.8,
              inputs: encodeTestInkBatch(
                [
                  [120, 340],
                  [248, 370],
                  [304, 298],
                ],
                [0.2, 0.9, 0.3],
              ),
            },
            {
              tool: 'pen',
              family: 'marker',
              color: 0x19734a,
              size: 4,
              epsilon: 0.05,
              opacity: 1,
              inputs: encodeTestInkBatch([
                [96, 206],
                [264, 216],
                [432, 196],
              ]),
            },
          ],
        },
      })
    ).ok(),
  ).toBeTruthy();
  let writes = 0;
  page.on('request', (r) => {
    if (r.url().endsWith('/ink') && r.method() === 'PUT') writes++;
  });
  await section(page, '书架');
  await openBookLibrary(page, libraryId);
  await page
    .locator('.bookshelf-grid')
    .getByRole('button', { name: /Field Notes/ })
    .click();
  await page.getByRole('button', { name: '阅读', exact: true }).click();
  const reader = page.locator('.pdf-reader');
  const stroke = reader.locator('polyline');
  const pressure = reader.locator('svg[aria-hidden="true"] path[fill="#2455ab"]');
  await expect(pressure).toHaveAttribute('fill-opacity', '0.8');
  await expect(pressure).toHaveAttribute('d', /L.+L/);
  await expect(stroke).toHaveCount(1);
  for (const width of [1360, 1024]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await captureThemes(page, reader, info, 'pdf-' + width);
  }
  await expect(stroke).toHaveAttribute('stroke', '#19734a');
  const viewport = reader.locator('.pdf-viewport');
  const settings = reader.getByRole('button', { name: '阅读设置' });
  await settings.click();
  await page.getByRole('menuitem', { name: '调整翻页热区' }).click();
  const editor = page.getByRole('dialog', { name: '调整翻页热区' });
  await waitForEntrance(editor);
  const box = (await viewport.boundingBox())!;
  expect(await editor.boundingBox()).toEqual(box);
  await editor.getByRole('button', { name: '右手单手' }).click();
  await editor.getByRole('button', { name: '完成' }).click();
  await expect(settings).toBeFocused();
  const firstPage = reader.getByRole('img', { name: '第 1 页' });
  const secondPage = reader.getByRole('img', { name: '第 2 页' });
  const tap = (fraction: number, clickCount = 1) =>
    page.mouse.click(box.x + box.width * fraction, box.y + box.height / 2, { clickCount });
  await tap(0.68, 2);
  await page.waitForTimeout(300);
  await expect(firstPage).toBeVisible();
  await tap(0.68);
  await expect(secondPage).toBeVisible();
  await tap(0.22);
  await page.waitForTimeout(300);
  await expect(secondPage).toBeVisible();
  await tap(0.1);
  await expect(firstPage).toBeVisible();
  await viewport.press('Space');
  await expect(secondPage).toBeVisible();
  await viewport.press('ArrowLeft');
  await expect(firstPage).toBeVisible();
  await reader.getByRole('button', { name: '搜索', exact: true }).click();
  const searchPane = reader.getByRole('complementary', { name: '搜索' });
  const search = searchPane.getByRole('searchbox');
  await search.fill('Sunlight');
  await search.press('Enter');
  await expect(searchPane.getByText('语义搜索不可用，仅按关键词搜索')).toBeVisible();
  await expect(searchPane.getByRole('button', { name: /Sunlight/ })).toBeVisible();
  await page.route(
    '**/ebook/pdf/*/search?*',
    (route) =>
      route.fulfill({
        json: {
          semantic_available: true,
          items: [{ page: 1, excerpt: 'Evening studies', rects: [], match_kind: 'semantic' }],
        },
      }),
    { times: 1 },
  );
  await search.fill('Dusk');
  await search.press('Enter');
  await expect(searchPane.getByText(/正文已使用关键词和语义搜索/)).toBeVisible();
  await searchPane.getByRole('button', { name: /语义匹配.*Evening studies/ }).click();
  await expect(reader.getByRole('img', { name: '第 2 页' })).toBeVisible();
  await searchPane.getByRole('button', { name: '返回第 1 页' }).click();
  await page.setViewportSize({ width: 390, height: 844 });
  const drawer = reader.getByRole('dialog', { name: '搜索' });
  await expect(drawer.getByRole('searchbox')).toHaveValue('Dusk');
  await expect(drawer.getByRole('searchbox')).toHaveCSS('font-size', '16px');
  await expect(reader.locator('.pdf-viewport')).toHaveCSS('width', '390px');
  await captureExperience(page, 'pdf-search-drawer', [390]);
  await drawer.getByRole('button', { name: /Evening studies/ }).click();
  await expect(drawer).toBeHidden();
  await expect(reader.getByRole('img', { name: '第 2 页' })).toBeVisible();
  await reader.getByRole('button', { name: '搜索', exact: true }).click();
  await drawer.getByRole('button', { name: '返回第 1 页' }).click();
  await expect(drawer).toBeHidden();
  await page.setViewportSize({ width: 1024, height: 720 });
  await expect(stroke).toHaveCount(1);
  const zoomIn = reader.getByRole('button', { name: '放大' });
  for (let i = 0; i < 4; i++) await zoomIn.click();
  const detail = reader.locator('.pdf-detail');
  await expect(detail).toBeVisible();
  await expect
    .poll(() => detail.evaluate((el) => (el as HTMLImageElement).naturalWidth))
    .toBeGreaterThan(1000);
  const first = await detail.getAttribute('src');
  await tap(0.9);
  await page.waitForTimeout(300);
  await expect(firstPage).toBeVisible();
  await viewport.press('ArrowRight');
  await expect.poll(() => viewport.evaluate((el) => el.scrollLeft)).toBeGreaterThan(0);
  await expect(firstPage).toBeVisible();
  await viewport.evaluate((el) => el.scrollTo(200, 300));
  await expect(detail).not.toHaveAttribute('src', first!);
  await expect(detail).toBeVisible();
  await captureThemes(page, reader, info, 'pdf-detail');
  await expect(stroke).toHaveCount(1);
  await reader.getByRole('button', { name: '目录', exact: true }).click();
  const panel = page.getByRole('complementary', { name: '目录' });
  await expect(panel.getByRole('button', { name: /第 1 页/ })).toHaveCount(2);
  await expect(panel.locator('button[aria-current]')).toHaveCount(0);
  await expect(panel.locator('button[data-current-page]')).toHaveCount(2);
  await captureThemes(page, reader, info, 'pdf-contents');
  await panel.getByRole('searchbox').fill('evening');
  await panel.getByRole('button', { name: /Evening studies/ }).click();
  await expect(reader.getByRole('img', { name: '第 2 页' })).toBeVisible();
  await expect(stroke).toHaveCount(0);
  await expect
    .poll(
      async () => (await (await page.request.get(root + '/reading-progress')).json()).spine_index,
    )
    .toBe(1);
  await reader.getByRole('button', { name: '返回书籍' }).click();
  await expect(reader).toHaveCount(0);
  expect(writes).toBe(0);
  await page.getByRole('button', { name: '目录', exact: true }).click();
  await expect(panel.getByRole('button', { name: /Evening studies/ })).toHaveAttribute(
    'aria-current',
    'location',
  );
  for (const width of [1024, 1360]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await captureThemes(page, panel, info, 'pdf-book-contents-' + width, { viewport: true });
  }
  await panel.getByRole('button', { name: /Observation guide/ }).click();
  await expect(reader.getByRole('img', { name: '第 1 页' })).toBeVisible();
  await expect(reader.getByRole('button', { name: '恢复页宽' })).toHaveText('200%');
  await reader.getByRole('button', { name: '恢复页宽' }).click();
  await expect(reader.getByRole('button', { name: '恢复页宽' })).toHaveText('100%');
  const text = await uploadReaderFixture(page, '翻页偏好');
  await page.goto('/books/' + text.id + '/read');
  await page.getByRole('button', { name: '排版', exact: true }).click();
  await page.getByRole('button', { name: '调整翻页热区' }).click();
  await expect(editor.locator('.reader-zone-badge')).toHaveText(['18%', '46%', '36%']);
});
