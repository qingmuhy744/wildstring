import { expect, type Page } from '@playwright/test';
import { mkdir } from 'node:fs/promises';
import { ebookVoiceGroups } from '../src/book-narration';
import {
  assertLayoutInvariants,
  chooseOption,
  login,
  newTestShelf,
  test,
  waitForEntrance,
} from './helpers';

const EVIDENCE_DIR = '/tmp/v014-web-evidence';

function makeSilentWav(durationMs = 250): Buffer {
  const sampleRate = 8000;
  const numSamples = Math.max(1, Math.round((sampleRate * durationMs) / 1000));
  const dataBytes = numSamples * 2;
  const buf = Buffer.alloc(44 + dataBytes);
  buf.write('RIFF', 0);
  buf.writeUInt32LE(36 + dataBytes, 4);
  buf.write('WAVE', 8);
  buf.write('fmt ', 12);
  buf.writeUInt32LE(16, 16);
  buf.writeUInt16LE(1, 20);
  buf.writeUInt16LE(1, 22);
  buf.writeUInt32LE(sampleRate, 24);
  buf.writeUInt32LE(sampleRate * 2, 28);
  buf.writeUInt16LE(2, 32);
  buf.writeUInt16LE(16, 34);
  buf.write('data', 36);
  buf.writeUInt32LE(dataBytes, 40);
  return buf;
}

const SILENT_WAV = makeSilentWav(5000);

async function setupBookAndOpenReader(page: Page, suffix: string, language: 'zh' | 'en' = 'zh') {
  const shelfId = await newTestShelf(page);
  const heading = language === 'zh' ? '第一章 潮汐' : 'Chapter 1 The Tide';
  const paragraphs = Array.from({ length: 24 }, (_, i) =>
    language === 'zh'
      ? `第${i + 1}段：清晨退潮之后，海风掠过温暖的礁石，带来远方航船的微弱汽笛声。`
      : `Paragraph ${i + 1}. As the tide receded, the wind carried a distant whistle across the rocks.`,
  ).join('\n\n');
  const uploaded = await page.request.post('/api/v1/books', {
    headers: { 'X-Wildstring-Client': 'web' },
    multipart: {
      library_id: shelfId,
      file: {
        name: `story-${suffix}.txt`,
        mimeType: 'text/plain',
        buffer: Buffer.from(`${heading}\n\n${paragraphs}\n`, 'utf8'),
      },
    },
  });
  expect(uploaded.status()).toBe(201);
  const { id } = (await uploaded.json()) as { id: string };

  await page.getByRole('button', { name: '书架', exact: true }).click();
  const card = page.locator(`[data-book-id="${id}"]`);
  await expect(card).toBeVisible();
  await card.click();
  await page
    .getByRole('button', { name: /开始阅读|阅读/ })
    .first()
    .click();
  const reader = page.locator('.book-reader');
  await expect(reader).toBeVisible();
  await expect(reader.locator('[data-block="1"]')).toBeVisible();
  return { id, shelfId, reader };
}

const chinese = {
  label: '中文音色（6）',
  ids: ['zh_male_1', 'zh_female_1', 'zh_male_2', 'zh_female_2', 'warm_narrator', 'bright_narrator'],
};
const english = {
  label: '英文音色（6）',
  ids: [
    'calm_narrator',
    'deep_narrator',
    'gentle_storyteller',
    'clear_reader',
    'lively_storyteller',
    'soft_reader',
  ],
};

test('朗读分组跳过章标题与插图，正文无法判断语言时参考书名', () => {
  const heading = { tag: 'h2', text: '第一章 潮汐与月亮的故事' };
  const paragraph = { tag: 'p', text: 'We sailed to the island at sunrise.' };
  expect(ebookVoiceGroups([heading, paragraph], '潮汐')[0].language).toBe('en');
  expect(ebookVoiceGroups([heading, { tag: 'img', text: '' }], 'The Tide')[0].language).toBe('en');
  expect(ebookVoiceGroups([{ tag: 'p', text: '123' }], '潮汐')[0].language).toBe('zh');
});

for (const language of ['zh', 'en'] as const) {
  test(`朗读按正文语言置顶音色组，12 款音色逐项保存并读回（${language}）`, async ({ page }) => {
    const theme = language === 'zh' ? 'light' : 'dark';
    await page.emulateMedia({ colorScheme: theme });
    await login(page);
    const { id, reader } = await setupBookAndOpenReader(page, 'voices-' + language, language);
    const path = `/api/v1/books/${id}/tts-preferences`;
    const loaded = page.waitForResponse('**' + path);
    await reader.getByTestId('reader-narration-toggle').click();
    expect((await loaded).ok()).toBeTruthy();
    const voice = reader.getByRole('combobox', { name: '音色' });
    await expect(voice).toHaveText('温暖旁白');
    const list = page.getByRole('listbox', { name: '音色' });
    const groups = list.getByRole('group');
    const expected = language === 'zh' ? [chinese, english] : [english, chinese];
    for (const width of language === 'zh' ? [390, 1360] : [1360, 390]) {
      await page.setViewportSize({ width, height: width === 390 ? 844 : 900 });
      await voice.click();
      await waitForEntrance(list);
      await expect(groups).toHaveCount(2);
      for (const [index, group] of expected.entries()) {
        await expect(groups.nth(index)).toHaveAccessibleName(group.label);
        await expect(list.getByText(group.label, { exact: true })).toBeInViewport({ ratio: 1 });
        const options = groups.nth(index).getByRole('option');
        expect(
          await options.evaluateAll((items) =>
            items.map((item) => item.getAttribute('data-value')),
          ),
        ).toEqual(group.ids);
      }
      await expect(list.getByRole('option', { name: /文学男声.*普通话.*male005/ })).toHaveCount(1);
      await assertLayoutInvariants(page);
      await page.screenshot({
        path: `/tmp/wave143-web-evidence/voices-${language}-${width}-${theme}.png`,
      });
      await page.keyboard.press('Escape');
      await expect(voice).toBeFocused();
    }

    for (const voice_id of expected.flatMap((group) => group.ids)) {
      const saved = page.waitForResponse(
        (r) => r.url().endsWith(path) && r.request().method() === 'PUT',
      );
      await chooseOption(voice, voice_id);
      const response = await saved;
      expect(response.status()).toBe(200);
      const prefs = { voice_id, speed: 1, target_lang: null };
      expect(response.request().postDataJSON()).toEqual(prefs);
      expect(await (await page.request.get(path)).json()).toEqual(prefs);
      await expect(voice).toHaveAttribute('data-value', voice_id);
    }

    // In a short window the selected last voice and the first group must both be reachable.
    await page.setViewportSize({ width: 390, height: 580 });
    await voice.click();
    await waitForEntrance(list);
    await list.hover();
    await page.mouse.wheel(0, -900);
    await expect(list.getByText(expected[0].label)).toBeInViewport({ ratio: 1 });
    await page.mouse.wheel(0, 900);
    await expect(list.getByRole('option', { selected: true })).toBeInViewport({ ratio: 1 });
    await page.keyboard.press('Escape');
    await expect(voice).toBeFocused();
  });
}

test('Option B 宽屏居中对齐、底缘渐隐遮罩及窄屏保态', async ({ page }) => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  await login(page);
  await page.getByRole('button', { name: '主页', exact: true }).click();
  await expect(page.locator('.player')).toBeVisible();

  await page.setViewportSize({ width: 1920, height: 1080 });
  const wide = await page.evaluate(() => {
    const player = document.querySelector('.player')!.getBoundingClientRect();
    const lib = document.querySelector('.library')!;
    const libStyle = getComputedStyle(lib);
    const libLeft = lib.getBoundingClientRect().left + parseFloat(libStyle.paddingLeft);
    const libRight = lib.getBoundingClientRect().right - parseFloat(libStyle.paddingRight);
    const after = getComputedStyle(document.querySelector('.app-shell')!, '::after');
    return {
      playerWidth: player.width,
      playerLeft: player.left,
      playerRight: player.right,
      libLeft,
      libRight,
      scrimPointerEvents: after.pointerEvents,
      scrimContent: after.content,
      overflow: document.documentElement.scrollWidth > innerWidth,
    };
  });
  expect(wide.overflow).toBe(false);
  expect(wide.playerWidth).toBeLessThanOrEqual(1282);
  expect(wide.playerWidth).toBeGreaterThanOrEqual(1260);
  expect(Math.abs(wide.playerLeft - wide.libLeft)).toBeLessThanOrEqual(4);
  expect(Math.abs(wide.playerRight - wide.libRight)).toBeLessThanOrEqual(4);
  expect(wide.scrimPointerEvents).toBe('none');
  expect(wide.scrimContent).not.toBe('none');

  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => (document.documentElement.dataset.theme = value), theme);
    await page.screenshot({ path: `${EVIDENCE_DIR}/widescreen-1920-${theme}.png` });
  }

  await page.setViewportSize({ width: 1440, height: 900 });
  const mid = await page.evaluate(() => ({
    playerWidth: document.querySelector('.player')!.getBoundingClientRect().width,
    overflow: document.documentElement.scrollWidth > innerWidth,
  }));
  expect(mid.overflow).toBe(false);
  expect(mid.playerWidth).toBeLessThanOrEqual(1282);

  await page.setViewportSize({ width: 390, height: 844 });
  const mobile = await page.evaluate(() => {
    const player = document.querySelector('.player')!.getBoundingClientRect();
    return {
      left: player.left,
      rightGap: innerWidth - player.right,
      overflow: document.documentElement.scrollWidth > innerWidth,
    };
  });
  expect(mobile.overflow).toBe(false);
  expect(Math.abs(mobile.left - 12)).toBeLessThanOrEqual(2);
  expect(Math.abs(mobile.rightGap - 12)).toBeLessThanOrEqual(2);
});

test('书架支持 MOBI/AZW3 选择与 A-Z 拼音排序跳转', async ({ page }) => {
  await login(page);
  const shelfId = await newTestShelf(page);
  await page.request.post('/api/v1/books', {
    headers: { 'X-Wildstring-Client': 'web' },
    multipart: {
      library_id: shelfId,
      file: {
        name: 'santi.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章 科学边界\n\n正文内容。\n', 'utf8'),
      },
    },
  });
  await page.getByRole('button', { name: '书架', exact: true }).click();
  const accept = await page
    .locator('input[type="file"][accept*=".epub"]')
    .first()
    .getAttribute('accept');
  expect(accept).toContain('.mobi');
  expect(accept).toContain('.azw3');

  let indexCalled = false;
  let sortTitleCalled = false;
  await page.route('**/api/v1/books/index*', async (route) => {
    indexCalled = true;
    await route.fulfill({
      json: {
        kind: 'books',
        total: 1,
        groups: Array.from({ length: 27 }, (_, i) => ({
          key: i < 26 ? String.fromCharCode(65 + i) : '#',
          offset: i === 18 ? 0 : null,
          count: i === 18 ? 1 : 0,
        })),
      },
    });
  });
  await page.route('**/api/v1/books?*', async (route) => {
    if (route.request().url().includes('sort=title')) sortTitleCalled = true;
    await route.continue();
  });
  await page.getByRole('combobox', { name: '排序' }).click();
  await page.getByRole('option', { name: '标题 A–Z' }).click();
  await expect.poll(() => sortTitleCalled).toBe(true);
  await expect.poll(() => indexCalled).toBe(true);
  await expect(page.locator('.alphabet-rail')).toBeVisible();
});

test('阅读器朗读四态、无 speechSynthesis、无 engine_mode、D10A 热区与跟读暂停', async ({
  page,
}) => {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  await page.addInitScript(() => {
    (window as unknown as { __speechCalls: number }).__speechCalls = 0;
    if ('speechSynthesis' in window) {
      window.speechSynthesis.speak = () => {
        (window as unknown as { __speechCalls: number }).__speechCalls += 1;
      };
    }
  });
  await login(page);
  const { id, reader } = await setupBookAndOpenReader(page, 'states');

  const putBodies: Record<string, unknown>[] = [];
  let mode: '503' | 'cache' | 'queued' | '403' = '503';
  let queuedPolls = 0;

  await page.route(`**/api/v1/books/${id}/tts-preferences`, async (route) => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON() as Record<string, unknown>;
      putBodies.push(body);
      await route.fulfill({ json: body });
      return;
    }
    await route.fulfill({ json: { voice_id: 'warm_narrator', speed: 1, target_lang: null } });
  });
  await page.route(`**/api/v1/books/${id}/ebook/tts`, async (route) => {
    if (mode === '503') {
      await route.fulfill({ status: 503, json: { error: { code: 'tts_worker_unavailable' } } });
      return;
    }
    if (mode === '403') {
      await route.fulfill({ status: 403, json: { error: { code: 'permission_denied' } } });
      return;
    }
    if (mode === 'queued' && queuedPolls++ < 1) {
      await route.fulfill({ status: 202, json: { status: 'queued', job_id: 'job-1' } });
      return;
    }
    await route.fulfill({
      json: {
        status: 'ready',
        cache_key: 'ck-1',
        audio_url: `/api/v1/books/${id}/ebook/tts/audio/ck-1`,
        duration_ms: 400,
        format: 'wav',
        source: mode === 'cache' ? 'cache' : 'worker',
      },
    });
  });
  await page.route(`**/api/v1/books/${id}/ebook/tts/audio/ck-1`, async (route) => {
    await route.fulfill({ status: 200, contentType: 'audio/wav', body: SILENT_WAV });
  });
  await page.route(`**/api/v1/books/${id}/ebook/translate`, async (route) => {
    await route.fulfill({
      json: {
        status: 'ready',
        translation: 'A morning tide recedes.',
        source: 'worker',
        model: 'hy',
      },
    });
  });

  await reader.getByTestId('reader-narration-toggle').click();
  await expect(reader.getByTestId('book-narration-bar')).toBeVisible();

  // State 1: 503 no worker
  await reader.getByTestId('narrate-block-1').click();
  await expect(reader.getByTestId('narration-status')).toContainText('暂无可用算力节点');

  // State 2: 200 cached
  mode = 'cache';
  await reader.getByTestId('narrate-block-1').click();
  await expect(reader.getByTestId('narration-status')).toContainText('已缓存');

  // D10A: keep [data-block] pure prose (no button inside [data-block])
  expect(await reader.locator('[data-block="1"] button').count()).toBe(0);

  // Manual scroll pauses follow mode and exposes compact floating restore pill
  await page.waitForTimeout(220);
  const viewport = reader.locator('.book-reader-viewport');
  await viewport.evaluate((el) => {
    el.scrollTop = 420;
    el.dispatchEvent(new Event('scroll'));
  });
  const followBtn = reader.getByTestId('narration-follow-btn');
  await expect(followBtn).toBeVisible();
  const followBox = (await followBtn.boundingBox())!;
  expect(followBox.width).toBeLessThan(240);
  await page.screenshot({ path: `${EVIDENCE_DIR}/reader-narration-follow-light.png` });
  await followBtn.click();
  await expect(followBtn).toHaveCount(0);

  // Inline translation & 3-field PUT (no engine_mode)
  await reader.getByTestId('narration-translate-toggle').click();
  await expect(reader.locator('.book-block-translation')).toContainText('A morning tide recedes.');
  await expect.poll(() => putBodies.length).toBeGreaterThanOrEqual(1);
  for (const body of putBodies) {
    expect(Object.keys(body).sort()).toEqual(['speed', 'target_lang', 'voice_id']);
    expect(body).not.toHaveProperty('engine_mode');
  }

  // Ensure active block & inline translation are visible in screenshot
  await reader.locator('[data-block="1"]').scrollIntoViewIfNeeded();
  await expect(reader.locator('[data-block="1"]')).toBeInViewport();
  await page.screenshot({ path: `${EVIDENCE_DIR}/reader-narration-light.png` });

  // State 3: 202 queued -> 200 worker
  mode = 'queued';
  queuedPolls = 0;
  await reader.getByTestId('narrate-block-2').click();
  await expect(reader.getByTestId('narration-status')).toContainText(/排队合成中|节点合成/);
  await expect(reader.getByTestId('narration-status')).toContainText('节点合成');

  // State 4: 403 viewer cache-only
  mode = '403';
  await reader.getByTestId('narrate-block-3').click();
  await expect(reader.getByTestId('narration-status')).toContainText('只读成员');

  // Mobile single <audio> reuse check across consecutive paragraphs
  await page.setViewportSize({ width: 390, height: 844 });
  expect(await reader.locator('audio').count()).toBe(1);
  const speechCalls = await page.evaluate(
    () => (window as unknown as { __speechCalls: number }).__speechCalls,
  );
  expect(speechCalls).toBe(0);
});

test('D5A 朗读起播会暂停音乐播放器并复用同一 audio 元素', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '主页', exact: true }).click();
  await page.getByRole('button', { name: '播放 晴天测试曲' }).first().click();
  await expect(page.locator('.player .play-button')).toHaveAttribute('aria-pressed', 'true');

  const { id, reader } = await setupBookAndOpenReader(page, 'focus');
  await page.route(`**/api/v1/books/${id}/tts-preferences`, async (route) => {
    await route.fulfill({ json: { voice_id: 'warm_narrator', speed: 1, target_lang: null } });
  });
  await page.route(`**/api/v1/books/${id}/ebook/tts`, async (route) => {
    const body = route.request().postDataJSON() as { block_index: number };
    await route.fulfill({
      json: {
        status: 'ready',
        cache_key: `ck-${body.block_index}`,
        audio_url: `/api/v1/books/${id}/ebook/tts/audio/ck-${body.block_index}`,
        duration_ms: 400,
        format: 'wav',
        source: 'cache',
      },
    });
  });
  await page.route(`**/api/v1/books/${id}/ebook/tts/audio/*`, async (route) => {
    await route.fulfill({ status: 200, contentType: 'audio/wav', body: SILENT_WAV });
  });

  await reader.getByTestId('reader-narration-toggle').click();
  await reader.getByTestId('narrate-block-1').click();
  await expect(reader.getByTestId('narration-status')).toContainText('已缓存');
  const firstHandle = await reader.locator('audio').evaluateHandle((el) => el);
  await reader.getByTestId('narrate-block-2').click();
  await expect(reader.getByTestId('narration-status')).toContainText('已缓存');
  const sameEl = await reader.locator('audio').evaluate((el, prev) => el === prev, firstHandle);
  expect(sameEl).toBe(true);
  await expect(page.locator('.player .play-button')).toHaveAttribute('aria-pressed', 'false');
});
