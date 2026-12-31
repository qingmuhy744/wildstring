import { expect, type Page } from '@playwright/test';
import { copyFile, mkdir, rm } from 'node:fs/promises';
import type { ArchiveHit, Conversation } from '../src/agent-api';
import {
  answerConfirmation,
  assertLayoutInvariants,
  captureThemes,
  inspectOptions,
  chooseOption,
  openBookLibrary,
  test,
  login,
  section,
  mockAssistantModel,
  readingModel,
  captureExperience,
  waitForEntrance,
} from './helpers';

async function chat(page: Page, ids: string[]) {
  const sent: string[] = [];
  const chat = { id: 'companion', title: '夜行', messages: [], runs: [] };
  await page.route('**/api/v1/agent/conversations', (r) => r.fulfill({ json: chat }));
  await page.route('**/api/v1/agent/conversations/companion', (r) => r.fulfill({ json: chat }));
  await page.route('**/api/v1/agent/conversations/companion/messages', (r) => {
    sent.push(r.request().postDataJSON().content);
    return r.fulfill({
      json: {
        ...chat,
        messages: [
          {
            id: 'reply',
            role: 'assistant',
            run_id: 'run',
            content: ids.length ? '为你整理了这份歌单。' : 'track_ids: ["fake-song"]',
            created_at: new Date().toISOString(),
          },
        ],
        runs: [{ id: 'run', status: 'succeeded', draft_ids: ids, tool_calls: [] }],
      },
    });
  });
  return sent;
}
const input = (page: Page) => page.getByRole('textbox', { name: '给助手的消息' });

test('助手档案片段按出处播放、定位原文，返回时恢复对话', async ({ page }, info) => {
  await mockAssistantModel(page);
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const [track] = (await (await page.request.get('/api/v1/tracks')).json()).items;
  const source = info.outputPath('潮汐故事');
  await mkdir(source);
  const sample = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
  for (const file of ['01.mp3', '02.mp3']) await copyFile(sample, source + '/' + file);
  const { id: library_id } = await (
    await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: '档案定位', source_roots: [source] },
    })
  ).json();
  try {
    await page.request.post(`/api/v1/book-libraries/${library_id}/scan`, { headers });
    const [book] = (await (await page.request.get('/api/v1/books?library_id=' + library_id)).json())
      .items;
    const padding = '一阵海风吹过。\n'.repeat(40);
    const { id: textId } = await (
      await page.request.post('/api/v1/books', {
        headers,
        multipart: {
          library_id,
          file: {
            name: '海岸手记.txt',
            mimeType: 'text/plain',
            buffer: Buffer.from(
              '第一章 渔港\n夜航。\n第二章 礁石\n' +
                padding +
                '清晨退潮，沙洲露出水面。\n' +
                padding,
            ),
          },
        },
      })
    ).json();
    const {
      items: [anchor],
    } = await (await page.request.get(`/api/v1/books/${textId}/ebook/search?q=退潮`)).json();
    const pdf = await page.context().newPage();
    await pdf.setContent('<p>Morning</p><p style="break-before:page">Evening</p>');
    const { id: pdfId } = await (
      await page.request.post('/api/v1/books', {
        headers,
        multipart: {
          library_id,
          file: { name: '潮汐表.pdf', mimeType: 'application/pdf', buffer: await pdf.pdf() },
        },
      })
    ).json();
    await pdf.close();

    const episode = {
      kind: 'podcast',
      podcast_id: 'coast',
      podcast_title: '海岸线',
      episode_id: 'ebb',
      episode_title: '潮水来去',
      snippet: '退潮之后，岸边露出了礁石。',
    } as const;
    await page.route('**/podcasts/episodes/ebb', (r) =>
      r.fulfill({
        json: { ...episode, id: 'ebb', title: episode.episode_title, duration_seconds: 25 },
      }),
    );
    await page.route('**/podcasts/episodes/ebb/progress', (r) =>
      r.fulfill({
        json: { episode_id: 'ebb', version: 1, position_seconds: 1, duration_seconds: 25 },
      }),
    );
    await page.route('**/podcasts/episodes/ebb/stream*', (r) =>
      r.continue({ url: new URL(`/api/v1/tracks/${track.id}/stream`, page.url()).href }),
    );
    const archive_hits: ArchiveHit[] = [
      { ...episode, speaker: '林舟', start_sec: 5.5 },
      {
        kind: 'note',
        book_id: textId,
        book_title: '海岸手记',
        format: 'ebook',
        spine_index: anchor.spine_index,
        block_index: anchor.block_index,
        char_offset: anchor.char_offset,
        snippet: '退潮时记得来沙洲。',
      },
      {
        kind: 'lyrics',
        track_id: track.id,
        title: track.title,
        artist: track.artist_credit,
        album_id: track.album_id,
        snippet: '侧车第三行',
        start_ms: 6000,
      },
      {
        kind: 'audiobook',
        book_id: book.id,
        book_title: '潮汐故事',
        chapter_index: 1,
        chapter_title: '第二章 旧码头',
        start_sec: 8,
        snippet: '潮水退去，船停在码头边。',
      },
      {
        kind: 'ebook',
        book_id: pdfId,
        book_title: '潮汐表',
        format: 'pdf',
        page: 1,
        snippet: 'Evening',
      },
      {
        ...episode,
        episode_id: 'closed',
        episode_title:
          '从渔港走到海边，一路上听见的声音与故事，以及当地人用来判断涨潮和退潮时间的那些小窍门',
        snippet: '收录于节目简介。',
      },
    ];
    const session = { id: 'archive', title: '落潮', created_at: new Date().toISOString() };
    const path = '**/api/v1/agent/conversations';
    await page.route(path, (route) => route.fulfill({ json: session }));
    const conversation: Conversation = { ...session, messages: [] };
    await page.route(path + '/archive', (route) => route.fulfill({ json: conversation }));
    await page.route(path + '/archive/messages', (route) => {
      conversation.messages = [
        {
          id: 'u',
          role: 'user',
          content: route.request().postDataJSON().content,
          created_at: session.created_at,
        },
        {
          id: 'a',
          role: 'assistant',
          content: '找到了这些与退潮有关的片段。',
          created_at: session.created_at,
          archive_hits,
        },
      ];
      return route.fulfill({
        contentType: 'text/event-stream',
        body: 'event: run.finished\ndata: ' + JSON.stringify({ seq: 1, conversation }) + '\n\n',
      });
    });
    await section(page, 'AI 助手');
    await input(page).fill('哪里提到了退潮？');
    await input(page).press('Control+Enter');
    const hits = page.getByRole('list', { name: '档案片段' });
    await expect(hits.getByRole('listitem')).toHaveCount(6);
    await expect(hits).toContainText('海岸线 · 潮水来去 · 林舟');
    await expect(hits).toContainText('海岸手记 · 第 2 章');
    await expect(hits).toContainText('潮汐表 · 第 2 页');
    for (const width of [1360, 900]) {
      await page.setViewportSize({ width, height: 1200 });
      await captureThemes(page, hits, info, 'cards-' + width, { viewport: true });
      await assertLayoutInvariants(page);
    }
    await page.setViewportSize({ width: 1360, height: 900 });
    const button = (name: string) => hits.getByRole('button', { name, exact: true });
    const play = async (name: string, path: string, seconds: number) => {
      await button(name).click();
      const audio = page.locator(`audio[src*="${path}"]`);
      await expect(audio).toHaveJSProperty('paused', false);
      await expect
        .poll(() => audio.evaluate((a: HTMLAudioElement) => a.currentTime), { timeout: 2000 })
        .toBeGreaterThanOrEqual(seconds);
      expect(await audio.evaluate((a: HTMLAudioElement) => a.currentTime)).toBeLessThan(
        seconds + 2,
      );
    };
    await play('跳到 00:05 播', '/episodes/ebb/stream', 5.5);
    await play('播放歌曲', `/tracks/${track.id}/stream`, 6);
    await play('跳到 00:08 播', `/books/${book.id}/audiobook/files/1/stream`, 8);
    await page.route('**/podcasts/episodes/closed', (r) =>
      r.fulfill({ status: 403, json: { detail: 'permission_required' } }),
    );
    await button('播放单集').click();
    await expect(hits.getByRole('alert')).toContainText('没有访问权限');
    const saved = page.waitForRequest(
      (request) =>
        request.method() === 'PUT' &&
        request.url().endsWith('/books/' + textId + '/reading-progress'),
    );
    await button('打开这页').first().click();
    await expect(
      page.locator('.book-reader').getByText('清晨退潮，沙洲露出水面。'),
    ).toBeInViewport();
    expect((await saved).postDataJSON()).toMatchObject({
      spine_index: 1,
      block_index: anchor.block_index,
      char_offset: 2,
    });
    await page.getByRole('button', { name: '返回 AI 助手' }).click();
    await button('打开这页').last().click();
    await expect(page.locator('.pdf-reader').getByRole('img', { name: '第 2 页' })).toBeVisible();
    await page.goBack();
    await expect(hits).toBeVisible();
  } finally {
    await page.request.delete('/api/v1/book-libraries/' + library_id, { headers });
    await rm(source, { recursive: true });
  }
});

for (const patch of [false, true])
  test(
    patch ? '增量只试听新增，失权不阻断，冲突后重读' : '新建歌单可折叠、播放、接队和保存',
    async ({ page }) => {
      await mockAssistantModel(page);
      await login(page);
      const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
      const ids = Array.from({ length: 6 }, (_, i) => tracks[i % tracks.length].id);
      const draft = {
        id: 'mix',
        can_apply: true,
        kind: 'playlist',
        status: 'pending',
        title: '沿着海岸听到天亮',
        version: 4,
        preview_digest: 'checked',
        before: { name: '夜行' },
        payload: patch
          ? {
              operation: 'patch',
              playlist_id: 'night',
              add_track_ids: [ids[0], 'denied', ids[1]],
              remove_track_ids: ['old'],
            }
          : { track_ids: ids, name: '海岸' },
        evidence: [{ source: '曲库', summary: '最近收藏的作品' }],
      };
      const writes: Record<string, unknown>[] = [];
      await chat(page, ['mix']);
      await page.route('**/api/v1/agent/drafts/mix', (r) => r.fulfill({ json: draft }));
      await page.route('**/api/v1/tracks/denied', (r) =>
        r.fulfill({ status: 403, json: { detail: 'permission_required' } }),
      );
      await page.route('**/api/v1/agent/drafts/mix/accept', (r) => {
        writes.push(r.request().postDataJSON());
        if (patch && writes.length === 1)
          return r.fulfill({ status: 409, json: { detail: 'draft_version_conflict' } });
        return r.fulfill({
          json: { ...draft, status: 'applied', result: { playlist_id: 'night' } },
        });
      });
      await section(page, 'AI 助手');
      await input(page).fill('整理一份歌单');
      await input(page).press('Control+Enter');
      const card = page.locator('.reply-draft');
      const button = (name: string) => card.getByRole('button', { name, exact: true });
      await expect(button(patch ? '试听新增' : '试听播放')).toBeVisible();
      if (patch) {
        await expect(card).toContainText('+3 首加入 / -1 首移除');
        await expect(card).toContainText('无权访问或不可用');
        await expect(card.locator('.reply-track')).toHaveCount(3);
      } else {
        await expect(card.locator('.reply-track')).toHaveCount(5);
        await button('查看其余 1 首').click();
        await expect(card.locator('.reply-track')).toHaveCount(6);
        await button('收起').click();
      }
      await captureExperience(page, patch ? 'playlist-patch' : 'playlist-full');
      await button(patch ? '试听新增' : '试听播放').click();
      await button('接到队尾').click();
      await expect(page.getByText('已接到队尾', { exact: true }).first()).toBeVisible();
      await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
      await expect(page.locator('.queue-panel li')).toHaveCount(patch ? 4 : 12);
      await page.keyboard.press('Escape');
      const save = button(patch ? '接受更改' : '一键保存歌单');
      await save.click();
      if (patch) {
        await expect(card.getByRole('alert')).toContainText('版本已变化');
        await button('重新加载').click();
        await save.click();
      }
      await expect(card).toContainText('已保存');
      expect(writes.at(-1)).toMatchObject({
        version: 4,
        preview_digest: 'checked',
        idempotency_key: expect.any(String),
      });
    },
  );

test('歌曲上下文只填空输入，移除后纯文本不产生播放动作', async ({ page }) => {
  await mockAssistantModel(page);
  await login(page);
  const sent = await chat(page, []);
  await section(page, '歌曲');
  await page
    .getByRole('button', { name: /^歌曲操作 / })
    .first()
    .click();
  await page.getByRole('button', { name: '问 AI 助手' }).click();
  await expect(page.getByRole('button', { name: '移除上下文' })).toBeVisible();
  await captureExperience(page, 'music-context');
  await page.getByText('推荐相似曲目', { exact: true }).click();
  await expect(input(page)).toHaveValue('推荐相似曲目');
  await expect(page.getByText('介绍这首歌的风格', { exact: true })).toBeDisabled();
  expect(sent).toHaveLength(0);
  await page.getByRole('button', { name: '移除上下文' }).click();
  await input(page).press('Control+Enter');
  await expect(page.locator('article.assistant')).toContainText('fake-song');
  expect(sent).toEqual(['推荐相似曲目']);
  await expect(page.locator('article.assistant button')).toHaveCount(0);
});
test('阅读器只附带当次选段，书籍助手只发送确认的批注', async ({ page }) => {
  await mockAssistantModel(page);
  await login(page);
  const sent = await chat(page, []);
  const headers = { 'X-Wildstring-Client': 'web' };
  const { id: library_id } = await (
    await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: '阅读测试' + Date.now() },
    })
  ).json();
  try {
    const { id } = await (
      await page.request.post('/api/v1/books', {
        headers,
        multipart: {
          library_id,
          file: {
            name: '海边来信.txt',
            mimeType: 'text/plain',
            buffer: Buffer.from('第一章\n秘密正文。\n海上的月亮。'),
          },
        },
      })
    ).json();
    await page.goto('/books/' + id + '/read');
    const reader = page.locator('.book-reader');
    const chatSide = reader.getByRole('complementary', { name: '问 AI 助手' });
    const excerpt = reader.getByRole('article').getByText('海上的月亮。', { exact: true });
    const toggle = reader.getByRole('button', { name: '阅读助手' });
    const pin = chatSide.getByRole('button', { name: '固定到右侧' });
    const positions = () => Promise.all([toggle.boundingBox(), excerpt.boundingBox()]);
    await expect(excerpt).toBeVisible();
    await waitForEntrance(page.locator('dialog.book-reader-layout'));
    const original = await positions();
    await excerpt.evaluate((node) => {
      const range = document.createRange();
      range.selectNodeContents(node);
      const selected = window.getSelection()!;
      selected.removeAllRanges();
      selected.addRange(range);
      node.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
    });
    await reader.getByRole('button', { name: '问 AI', exact: true }).click();
    await expect(input(page)).toBeFocused();
    expect(await positions()).toEqual(original);
    await chatSide.getByRole('button', { name: '解释这段话' }).click();
    await page.keyboard.press('Escape');
    await expect(chatSide).not.toBeVisible();
    expect(await positions()).toEqual(original);
    await toggle.click();
    await pin.click();
    await expect(pin).toHaveAttribute('aria-pressed', 'true');
    const [tools, text] = await positions();
    const panel = (await chatSide.boundingBox())!;
    expect(tools!.x).toBeLessThan(original[0]!.x);
    expect(text!.x + text!.width).toBeLessThanOrEqual(panel.x);
    await pin.click();
    expect(await positions()).toEqual(original);
    await expect(input(page)).toHaveValue('解释这段话');
    expect(sent).toHaveLength(0);
    const request = page.waitForRequest('**/api/v1/agent/conversations/companion/messages');
    await input(page).press('Control+Enter');
    await expect.poll(() => sent.length).toBe(1);
    const body = (await request).postDataJSON();
    expect(body.reader).toMatchObject({
      book_id: id,
      mode: 'safe',
      start: { char_offset: 0 },
      end: { char_offset: 6 },
    });
    expect(sent[0]).toBe('解释这段话');
    expect(sent[0]).not.toMatch(/秘密正文/);
    await input(page).fill('再简短些');
    await input(page).press('Control+Enter');
    await expect.poll(() => sent[1]).toBe('再简短些');
    sent.length = 0;
    await page.goto('/');
    await page.route('**/api/v1/books/' + id + '/annotations', (r) =>
      r.fulfill({
        json: {
          items: [
            { id: 'one', spine_index: 0, note: '潮声与归途', selected_text: '未选择的原文' },
            { id: 'two', spine_index: 1, note: '私密批注', selected_text: '信封' },
            { id: 'three', spine_index: 1, selected_text: '海风吹起船帆' },
          ],
        },
      }),
    );
    await section(page, '书架');
    await openBookLibrary(page, library_id);
    await page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: /海边来信/ })
      .click();
    const quick = page.getByRole('region', { name: 'AI 快捷' });
    for (const task of ['全书导览', '阅读计划']) {
      const request = page.waitForRequest('**/agent/conversations/companion/messages');
      await quick.getByRole('button', { name: task }).click();
      const body = (await request).postDataJSON();
      expect(body.model_role).toBe('deep');
      expect(body.connection_id).toBeUndefined();
      expect(body.content).toContain('book_id=' + id);
      expect(body.content).not.toMatch(/秘密正文|私密批注|未选择的原文/);
      await expect(quick).toContainText('fake-song');
    }
    sent.length = 0;
    const choose = page.getByRole('button', { name: '选择批注', exact: true });
    await expect(choose).toHaveCount(0);
    await page.getByRole('button', { name: /问 AI 助手/ }).click();
    await choose.click();
    const dialog = page.getByRole('dialog', { name: '选择批注' });
    const search = dialog.getByRole('searchbox');
    await expect(search).toBeFocused();
    await search.fill('原文');
    await dialog.getByLabel('潮声与归途').check();
    await search.fill('');
    await chooseOption(dialog.getByRole('combobox'), '1');
    await expect(dialog.getByLabel('潮声与归途')).toHaveCount(0);
    await dialog.getByLabel('海风吹起船帆').check();
    await dialog.getByRole('button', { name: '只看已选' }).click();
    await expect(dialog.getByRole('checkbox')).toHaveCount(2);
    await expect(dialog.getByLabel('潮声与归途')).toBeChecked();
    await dialog.getByRole('button', { name: '完成' }).click();
    await choose.click();
    await dialog.getByRole('button', { name: '清空选择' }).click();
    await page.keyboard.press('Escape');
    await expect(choose).toBeFocused();
    await expect(
      page.getByRole('button', { name: '移除上下文' }).filter({ hasText: '海边来信' }),
    ).toContainText('已选 2 条批注');
    await captureExperience(page, 'book-context');
    await input(page).fill('问'.repeat(8000));
    await input(page).press('Control+Enter');
    await expect(page.getByRole('alert').filter({ hasText: '超过' })).toBeVisible();
    await input(page).clear();
    await page.getByText('整理选中批注', { exact: true }).click();
    expect(sent).toHaveLength(0);
    await input(page).press('Control+Enter');
    await expect.poll(() => sent.length).toBe(1);
    expect(sent[0]).toContain('潮声与归途');
    expect(sent[0]).toContain('海风吹起船帆');
    expect(sent[0]).not.toMatch(/秘密正文|私密批注|未选择的原文/);
    expect(sent[0]).not.toContain(id);
    await expect(choose).toHaveCount(0);
    await expect(page.getByRole('button', { name: '移除上下文' })).toHaveCount(0);
  } finally {
    await page.request.delete('/api/v1/book-libraries/' + library_id, { headers });
  }
});

test('专辑快捷操作用真实歌单草案试听、保存、撤销，简介仅交给整理台', async ({ page }) => {
  await mockAssistantModel(page);
  await login(page);
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  const title = '快捷试听' + Date.now();
  const created = await page.request.post('/api/v1/agent/drafts', {
    headers: { 'X-Wildstring-Client': 'web' },
    data: {
      kind: 'playlist',
      title,
      payload: { name: title, track_ids: tracks.map((item: { id: string }) => item.id) },
    },
  });
  expect(created.ok()).toBe(true);
  const playlist = await created.json();
  const status = async () =>
    (await (await page.request.get('/api/v1/agent/drafts/' + playlist.id)).json()).status;
  const summary = { ...playlist, id: 'summary', title: '合成专辑介绍', kind: 'album_metadata' };
  await page.route('**/api/v1/agent/drafts/summary', (r) => r.fulfill({ json: summary }));
  const session = {
    id: 'quick',
    title: '快捷试听',
    runs: [] as unknown[],
    messages: [] as unknown[],
  };
  await page.route('**/api/v1/agent/conversations', (r) => r.fulfill({ json: session }));
  await page.route('**/api/v1/agent/conversations/quick', (r) => r.fulfill({ json: session }));
  const requests: Record<string, string>[] = [];
  await page.route('**/api/v1/agent/conversations/quick/messages', (r) => {
    const data = r.request().postDataJSON();
    requests.push(data);
    const draft = data.model_role === 'chat' ? playlist : summary;
    session.runs = [
      { id: 'r', status: 'succeeded', connection_id: 'fixture', draft_ids: [draft.id] },
    ];
    session.messages = [
      {
        id: 'a',
        role: 'assistant',
        content: '请查看' + draft.title,
        run_id: 'r',
        created_at: new Date().toISOString(),
      },
    ];
    return r.fulfill({
      json: { ...session, model_role: data.model_role, connection_id: 'fixture' },
    });
  });
  await section(page, '专辑');
  await page.getByRole('button', { name: '打开专辑 合成测试专辑', exact: true }).click();
  const quick = page.getByRole('region', { name: 'AI 快捷' });
  const click = (name: string) => quick.getByRole('button', { name, exact: true }).click();
  await click('相似歌单');
  await expect(quick).toContainText(title);
  expect(requests[0]).toMatchObject({
    model_role: 'chat',
    content: expect.stringContaining('album_id=' + tracks[0].album_id),
  });
  expect(requests[0].connection_id).toBeUndefined();
  await click('试听播放');
  expect(await status()).toBe('pending');
  await click('一键保存歌单');
  await expect(quick).toContainText('已保存');
  expect(await status()).toBe('applied');
  await captureExperience(page, 'quick-album');
  await click('撤销');
  await expect(quick).toContainText('已撤销');
  expect(await status()).toBe('reverted');
  await click('补全专辑简介草案');
  await expect(quick.getByRole('button', { name: '去整理台核对' })).toBeVisible();
  expect(requests[1]).toMatchObject({
    model_role: 'deep',
    content: expect.stringContaining('album_metadata'),
  });
  await expect(quick.getByRole('button', { name: /保存|接受|撤销/ })).toHaveCount(0);
  await click('在助手中继续聊');
  await expect(page.locator('article.assistant')).toContainText('请查看合成专辑介绍');
  await expect(page.getByRole('combobox', { name: '助手模型' })).toHaveAttribute(
    'data-value',
    'auto',
  );
});

test('专辑上下文只用于首问，歌单提示不覆盖已有输入', async ({ page }) => {
  await mockAssistantModel(page);
  await login(page);
  const sent = await chat(page, []);
  await section(page, '专辑');
  await page.getByRole('button', { name: '打开专辑 合成测试专辑', exact: true }).click();
  await page.getByRole('button', { name: '问 AI 助手' }).click();
  await page.getByText('检查专辑缺漏', { exact: true }).click();
  await input(page).press('Control+Enter');
  await expect(page.locator('article.assistant')).toContainText('fake-song');
  expect(sent[0]).toContain('专辑《合成测试专辑》');
  await expect(page.getByRole('button', { name: '移除上下文' })).toHaveCount(0);
  await section(page, '歌单');
  await page.getByRole('button', { name: '打开歌单 我喜欢', exact: true }).click();
  await page.getByLabel('集合更多操作').click();
  await page.getByRole('button', { name: '问 AI 助手' }).click();
  await input(page).fill('还没写完');
  await expect(page.getByText('顺延这份歌单', { exact: true })).toBeDisabled();
  await page.getByRole('button', { name: '新对话', exact: true }).click();
  await expect(page.getByRole('button', { name: '移除上下文' })).toHaveCount(0);
  await expect(input(page)).toHaveValue('还没写完');
  expect(sent).toHaveLength(1);
});
test('草案失权与重试，纯移除不提供试听，切换会话取消在途请求', async ({ page }) => {
  await mockAssistantModel(page);
  await login(page);
  await chat(page, ['retry']);
  let attempt = 0;
  await page.route('**/api/v1/agent/drafts/retry', (r) => {
    attempt++;
    if (attempt === 1) return r.fulfill({ status: 403, json: { detail: 'permission_required' } });
    return r.fulfill({
      json: {
        id: 'retry',
        can_apply: true,
        kind: 'playlist',
        title: '修订歌单',
        status: 'pending',
        version: 2,
        payload: { operation: 'patch', playlist_id: 'evening', remove_track_ids: ['old'] },
        before: { name: '夜行' },
        evidence: [],
      },
    });
  });
  await section(page, 'AI 助手');
  await input(page).fill('清理歌单');
  await input(page).press('Control+Enter');
  const card = page.locator('.reply-draft');
  await expect(card.getByRole('alert')).toContainText('没有访问权限');
  await card.getByText('重新加载').click();
  await expect(card).toContainText('+0 首加入 / -1 首移除');
  await expect(card.getByRole('button', { name: /播放|队尾|试听/ })).toHaveCount(0);
  await expect(card.getByText('接受更改')).toBeEnabled();
  await page.getByRole('button', { name: '新对话', exact: true }).click();
  let release!: () => void;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route('**/api/v1/agent/drafts/retry', async (r) => {
    await gate;
    await r.fulfill({ status: 404, json: { detail: 'draft_not_found' } });
  });
  await input(page).fill('重新检查');
  const requested = page.waitForRequest('**/api/v1/agent/drafts/retry');
  await input(page).press('Control+Enter');
  const req = await requested;
  const aborted = page.waitForEvent('requestfailed', (r) => r === req);
  try {
    await page.getByRole('button', { name: '新对话', exact: true }).click();
    await aborted;
    await expect(card).toHaveCount(0);
  } finally {
    release();
  }
});

test('防剧透按选段末尾截断，原文回查可跳转返回，全书讨论需确认', async ({ page }, info) => {
  await login(page);
  const removeModel = await readingModel(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const { id: library_id } = await (
    await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: '前文测试' + Date.now() },
    })
  ).json();
  try {
    const { id } = await (
      await page.request.post('/api/v1/books', {
        headers,
        multipart: {
          library_id,
          file: {
            name: '风铃巷.txt',
            mimeType: 'text/plain',
            buffer: Buffer.from(
              '第一章 码头\n海宁坐船到了车站。\n第二章 信件\n刚才海宁解释了不该提前出现的真相。',
            ),
          },
        },
      })
    ).json();
    await page.goto('/books/' + id + '/read');
    const reader = page.locator('.book-reader');
    const panel = reader.getByRole('complementary', { name: '问 AI 助手' });
    await reader.getByRole('button', { name: '下一章', exact: true }).click();
    const line = reader.getByRole('article').getByText(/刚才海宁/);
    await expect(line).toBeVisible();
    await line.evaluate((node) => {
      const selection = getSelection()!;
      const range = document.createRange();
      range.setStart(node.firstChild!, 2);
      range.setEnd(node.firstChild!, 4);
      selection.removeAllRanges();
      selection.addRange(range);
      node.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
    });
    await reader.getByRole('button', { name: '问 AI', exact: true }).click();
    const mode = panel.getByRole('combobox', { name: '讨论范围' });
    await expect(mode).toHaveAttribute('data-value', 'safe');
    await expect(panel).toContainText('截至第 2 章');
    await expect(panel.getByText('人物关系', { exact: true })).toBeVisible();
    const shot = async (name: string) => {
      for (const dark of [false, true]) {
        if (
          (await reader.evaluate((node) => node.classList.contains('book-reader-dark'))) !== dark
        ) {
          await reader.getByRole('button', { name: '阅读助手' }).click();
          await reader.getByRole('button', { name: '排版', exact: true }).click();
          await reader.getByRole('button', { name: '深色阅读' }).click();
          await reader
            .getByRole('group', { name: '排版' })
            .getByRole('button', { name: '关闭' })
            .click();
          await reader.getByRole('button', { name: '阅读助手' }).click();
        }
        expect(await panel.evaluate((n) => n.scrollWidth <= n.clientWidth + 1)).toBeTruthy();
        await panel.screenshot({
          path: info.outputPath(name + (dark ? '-dark' : '-light') + '.png'),
          animations: 'disabled',
        });
      }
    };
    await shot('reader-guard');
    await inspectOptions(mode, async (options) => {
      await expect(options.and(page.locator('[data-value="source"]'))).toHaveCount(0);
    });
    await panel.getByText('之前做过什么？', { exact: true }).click();
    await input(page).press('Control+Enter');
    const reply = panel.locator('.workspace-message.assistant');
    await expect(reply).toContainText('海宁坐船到了车站');
    await expect(reply).not.toContainText('不该提前出现');
    for (const width of [1360, 960]) {
      await page.setViewportSize({ width, height: 810 });
      await shot('reader-evidence-' + width);
    }
    await panel.getByRole('button', { name: /\[1\].*第 1 章/ }).click();
    await expect(reader.getByRole('article')).toContainText('海宁坐船到了车站');
    await reader.getByRole('button', { name: '阅读助手' }).click();
    await expect(mode).toBeVisible();
    await expect(reply).toHaveCount(0);
    await reader.getByRole('button', { name: '阅读助手' }).click();
    await reader.getByRole('button', { name: '返回刚才的位置' }).click();
    await expect(line).toBeVisible();
    await reader.getByRole('button', { name: '阅读助手' }).click();
    await input(page).fill('完全没有出现的名字');
    await input(page).press('Control+Enter');
    await expect(reply.last()).toContainText('还没找到相符的原文');
    await input(page).fill('别丢我的草稿');
    await chooseOption(mode, 'full');
    await answerConfirmation(page, '取消');
    await expect(mode).toHaveAttribute('data-value', 'safe');
    await chooseOption(mode, 'full');
    await answerConfirmation(page, '确认');
    await expect(mode).toHaveAttribute('data-value', 'full');
    await expect(reply).toHaveCount(0);
    await expect(input(page)).toHaveValue('别丢我的草稿');
    await input(page).fill('');
    await chooseOption(mode, 'safe');
    await page.route('**/api/v1/agent/conversations/*/messages', async (route) => {
      const { reader: scope } = route.request().postDataJSON();
      expect(scope.card).toBe(true);
      expect(scope.subject).toBe('海宁');
      const response = await route.fetch({
        headers: { ...route.request().headers(), accept: 'application/json' },
      });
      const conversation = await response.json();
      conversation.messages.at(-1).card = {
        identity: [{ text: '乘船来的旅客', source: 1 }],
        events: [{ text: '海宁坐船抵达车站。', source: 1 }],
      };
      await route.fulfill({ json: conversation });
    });
    await line.evaluate((node) => {
      const range = document.createRange();
      range.setStart(node.firstChild!, 2);
      range.setEnd(node.firstChild!, 4);
      getSelection()!.removeAllRanges();
      getSelection()!.addRange(range);
      node.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
    });
    await reader.getByRole('button', { name: '问 AI', exact: true }).click();
    await panel.getByText('人物关系', { exact: true }).click();
    await input(page).press('Control+Enter');
    await expect(panel.getByText(/乘船来的旅客/)).toBeVisible();
    await shot('reader-card');
    await panel
      .getByRole('button', { name: /\[1\].*第 1 章/ })
      .first()
      .click();
    await expect(reader.getByRole('article')).toContainText('海宁坐船到了车站');
  } finally {
    await removeModel();
    await page.request.delete('/api/v1/book-libraries/' + library_id, { headers });
  }
});

test('阅读问 AI 分书历史隔离全局助手且临时通道不落库', async ({ page }, info) => {
  await login(page);
  const removeModel = await readingModel(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const globalTitle = '全局对话 ' + Date.now();
  const globalChat = await page.request.post('/api/v1/agent/conversations', {
    headers,
    data: { title: globalTitle },
  });
  expect(globalChat.ok()).toBeTruthy();
  const { id: globalId } = await globalChat.json();
  const { id: library_id } = await (
    await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: '分书历史测试' + Date.now() },
    })
  ).json();
  try {
    const { id } = await (
      await page.request.post('/api/v1/books', {
        headers,
        multipart: {
          library_id,
          file: {
            name: '潮汐笔记.txt',
            mimeType: 'text/plain',
            buffer: Buffer.from('第一章 渡口\n林川在渡口等到了晚班船。\n'),
          },
        },
      })
    ).json();
    let askHits = 0;
    let createHits = 0;
    await page.route('**/api/v1/agent/conversations', async (route) => {
      if (route.request().method() === 'POST') createHits++;
      await route.continue();
    });
    await page.route('**/api/v1/agent/reader/ask', async (route) => {
      askHits++;
      await route.fulfill({
        json: {
          content: '临时回答：林川在渡口等船。',
          passages: [{ spine_index: 0, block_index: 1, char_offset: 0 }],
          card: null,
        },
      });
    });
    await page.goto('/books/' + id + '/read');
    const reader = page.locator('.book-reader');
    const panel = reader.getByRole('complementary', { name: '问 AI 助手' });
    await reader.getByRole('button', { name: '阅读助手' }).click();
    await input(page).fill('记录一条本书对话');
    await input(page).press('Control+Enter');
    await expect(panel.locator('.workspace-message.assistant')).toBeVisible();
    expect(createHits).toBe(1);

    // Wait for the global history to load before checking the book is absent.
    await page.goto('/');
    await section(page, 'AI 助手');
    const history = page.getByRole('complementary', { name: '最近对话' });
    await expect(history.getByRole('button', { name: globalTitle, exact: true })).toBeVisible();
    await expect(history).not.toContainText('记录一条本书对话');

    // Reopening the book auto-resumes the saved book conversation and exposes the history drawer.
    await page.goto('/books/' + id + '/read');
    await reader.getByRole('button', { name: '阅读助手' }).click();
    await expect(panel.locator('.workspace-message.user')).toContainText('记录一条本书对话');
    await panel.getByRole('button', { name: '历史', exact: true }).click();
    const bookHistory = panel.locator('.reader-history-drawer');
    await expect(bookHistory).toContainText('记录一条本书对话');
    await expect(bookHistory).not.toContainText(globalTitle);
    await panel.screenshot({
      path: info.outputPath('reader-history-light.png'),
      animations: 'disabled',
    });
    await panel.getByRole('button', { name: '历史', exact: true }).click();

    // Ephemeral mode routes to /agent/reader/ask and creates zero conversations.
    await panel.getByRole('button', { name: '临时', exact: true }).click();
    await expect(panel.getByText(/临时通道/)).toBeVisible();
    await input(page).fill('随手问一句不留痕');
    await input(page).press('Control+Enter');
    await expect(panel.getByText('临时回答：林川在渡口等船。')).toBeVisible();
    expect(askHits).toBe(1);
    expect(createHits).toBe(1);
    await panel.screenshot({
      path: info.outputPath('reader-ephemeral-light.png'),
      animations: 'disabled',
    });
    // Closing reader panel discards ephemeral mode and messages.
    await panel.getByRole('button', { name: '关闭', exact: true }).click();
    await reader.getByRole('button', { name: '阅读助手' }).click();
    await expect(panel.getByText('临时回答：林川在渡口等船。')).toHaveCount(0);
    await expect(panel.locator('.workspace-message.user')).toContainText('记录一条本书对话');
  } finally {
    await page.request.delete('/api/v1/agent/conversations/' + globalId, { headers });
    await removeModel();
    await page.request.delete('/api/v1/book-libraries/' + library_id, { headers });
  }
});
