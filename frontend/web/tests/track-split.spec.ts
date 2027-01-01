import { expect } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import {
  answerConfirmation,
  assertLayoutInvariants,
  audio,
  captureThemes,
  chooseOption,
  login,
  manageTab,
  test,
  waitForEntrance,
} from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };
const splitTitle = '拆分隐藏曲与串烧';
const reencode = '开启淡入/淡出将对该段重编码，0 秒保持无损直切';

test('有损母带分段独立设置淡入淡出，按毫秒提交并在失败后保留选择', async ({ page }, info) => {
  await login(page);
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: splitTitle }).click();
  const dialog = page.getByRole('dialog', { name: splitTitle });
  await dialog.getByRole('button', { name: '平分第 1 段' }).click();
  const fadeIn = dialog.getByRole('tablist', { name: '第 1 段淡入' });
  const fadeOut = dialog.getByRole('tablist', { name: '第 1 段淡出' });
  const secondOut = dialog.getByRole('tablist', { name: '第 2 段淡出' });
  await expect(fadeIn.getByRole('tab')).toHaveText(['无', '1s', '2s', '3s']);
  await expect(fadeOut.getByRole('tab')).toHaveText(['无', '1.5s', '3s', '5s']);
  await expect(dialog.getByRole('tab', { name: '无', selected: true })).toHaveCount(4);
  const notice = dialog.getByText(reencode);
  await expect(notice).toHaveCount(0);
  await fadeIn.getByRole('tab', { name: '2s' }).click();
  await expect(notice).toBeVisible();
  await fadeIn.getByRole('tab', { name: '无' }).click();
  await expect(notice).toHaveCount(0);
  await secondOut.getByRole('tab', { name: '5s', exact: true }).click();
  await expect(notice).toBeVisible();
  await fadeIn.getByRole('tab', { name: '2s' }).click();
  await fadeOut.getByRole('tab', { name: '5s', exact: true }).click();
  const generate = dialog.getByRole('button', { name: '生成独立分轨' });
  await expect(dialog.getByRole('status')).toContainText('第 1 段的淡入和淡出总时长不能超过段长');
  await expect(generate).toBeDisabled();
  await fadeOut.getByRole('tab', { name: '1.5s' }).click();
  await expect(generate).toBeEnabled();
  await dialog.getByRole('heading').click();
  await waitForEntrance(fadeOut.locator('.ws-indicator'));
  await assertLayoutInvariants(page);
  await captureThemes(page, dialog, info, 'split-fades');
  await page.route('**/manage/tracks/*/split', (route) =>
    route.fulfill({ status: 422, json: { detail: 'invalid_split_fade' } }),
  );
  const submit = page.waitForRequest('**/manage/tracks/*/split');
  await generate.click();
  const { segments } = (await submit).postDataJSON();
  expect(segments).toMatchObject([{ fade_in_ms: 2000, fade_out_ms: 1500 }, { fade_out_ms: 5000 }]);
  expect(segments[1]).not.toHaveProperty('fade_in_ms');
  await expect(dialog.getByRole('alert')).toContainText('淡入和淡出');
  await expect(fadeOut.getByRole('tab', { selected: true })).toHaveText('1.5s');
});

test('M4A 根据音频编码区分有损和无损母带', async ({ page }) => {
  await page.route('**/api/v1/tracks?*', async (route) => {
    const response = await route.fetch();
    const tracks = await response.json();
    for (const track of tracks.items) track.format = 'm4a';
    await route.fulfill({ response, json: tracks });
  });
  await login(page);
  for (const lossless of [true, false]) {
    await page.route(
      '**/tracks/*/playback',
      (route) => route.fulfill({ json: { source: { lossless } } }),
      { times: 1 },
    );
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
    await page.getByRole('button', { name: splitTitle }).click();
    const dialog = page.getByRole('dialog', { name: splitTitle });
    await dialog.getByRole('button', { name: '平分第 1 段' }).click();
    const fade = dialog.getByRole('tablist', { name: '第 1 段淡入' });
    await fade.getByRole('tab', { name: '1s' }).click();
    await expect(dialog.getByText(reencode)).toHaveCount(lossless ? 0 : 1);
    await page.keyboard.press('Escape');
    await answerConfirmation(page, '确认');
    await expect(dialog).toHaveCount(0);
  }
});

test('真实托管副本分轨，切点试听不替换队列、进度与上报，管理中心可撤销整组', async ({
  page,
}, info) => {
  test.setTimeout(65000);
  await page.addInitScript(() => {
    const session = navigator.mediaSession;
    const register = session.setActionHandler.bind(session);
    session.setActionHandler = (name, handler) => {
      if (name === 'play') Object.assign(window, { playFromSystem: handler });
      register(name, handler);
    };
  });
  const playFromSystem = () =>
    page.evaluate(() =>
      (window as Window & { playFromSystem?: MediaSessionActionHandler }).playFromSystem!({
        action: 'play',
      }),
    );
  await login(page);
  const title = '潮汐 + 小径 + 归航';
  const source = await mkdtemp(join(tmpdir(), 'wildstring-split-'));
  const file = join(source, 'night.flac');
  const created = await page.request.post('/api/v1/libraries', {
    headers,
    data: { name: '分轨测试库', source_roots: [], storage_mode: 'copy' },
  });
  await expect(created).toBeOK();
  const { id: library } = await created.json();
  try {
    // Vary the amplitude so both silent gaps and the RMS envelope are visible.
    execFileSync('ffmpeg', [
      '-v',
      'error',
      '-f',
      'lavfi',
      '-i',
      "aevalsrc='sin(2*PI*330*t)*(0.16+0.08*sin(1.7*t)+0.04*sin(7*t))*(1-between(t,12,16)-between(t,29,34))':s=44100:d=48",
      '-metadata',
      'title=' + title,
      '-metadata',
      'album=沿岸录音',
      '-metadata',
      'artist=潮汐档案馆',
      '-metadata',
      'track=9',
      file,
    ]);
    const uploaded = await page.request.post(
      '/api/v1/manage/library/upload?library_id=' + library,
      {
        headers: { ...headers, 'X-Wildstring-Library': library },
        multipart: {
          file: { name: 'night.flac', mimeType: 'audio/flac', buffer: await readFile(file) },
        },
      },
    );
    await expect(uploaded).toBeOK();
    const { id } = await uploaded.json();
    const path = '/api/v1/manage/tracks/' + id;
    await page.reload();
    const open = page.getByRole('button', { name: '歌曲操作 ' + title, exact: true });
    await expect(open).toBeVisible();
    await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
    const main = await page.locator('audio').elementHandle();
    const sourceUrl = (await audio(page)).source;
    const queue = () =>
      page.evaluate(() => {
        const key = Object.keys(localStorage).find((k) => k.startsWith('wildstring:playback:'))!;
        return JSON.parse(localStorage.getItem(key)!).tracks.map((t: { id: string }) => t.id);
      });
    const before = await queue();
    const reported: string[] = [];
    page.on('request', (r) => {
      if (r.url().endsWith('/api/v1/listening') && r.method() === 'POST')
        reported.push(r.postDataJSON().track_id);
    });
    await open.click();
    await page.getByRole('button', { name: splitTitle }).click();
    const dialog = page.getByRole('dialog', { name: splitTitle });
    await expect(dialog.getByText('已自动剔除 2 段长静音')).toBeVisible();
    await expect(dialog.locator('.split-bar')).toHaveCount(120);
    await expect(dialog.locator('.split-region')).toHaveCount(3);
    await expect(dialog.getByRole('tab', { name: '顺延曲号 09, 10' })).toHaveAttribute(
      'aria-selected',
      'true',
    );
    await chooseOption(dialog.getByRole('combobox', { name: '期望段数' }), '3');
    const request = page.waitForRequest((r) => r.url().endsWith(path + '/split/analyze'));
    await dialog.getByRole('button', { name: '重新分析' }).click();
    const analysis = await request;
    expect(analysis.postDataJSON()).toEqual({ expected_parts: 3 });
    expect(analysis.headers()['x-wildstring-library']).toBe(library);
    const handle = dialog.getByRole('slider', { name: /第 2 段开始/ });
    const start = dialog.getByLabel('第 2 段开始（秒）', { exact: true });
    await expect(handle).toHaveAttribute('aria-disabled', 'false');
    const wave = (await dialog.locator('.split-wave svg').boundingBox())!;
    const grip = (await handle.boundingBox())!;
    const touch = await page.context().newCDPSession(page);
    const finger = { x: grip.x + grip.width / 2, y: grip.y + grip.height - 8 };
    await touch.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [finger] });
    await touch.send('Input.dispatchTouchEvent', {
      type: 'touchMove',
      touchPoints: [{ ...finger, x: finger.x + wave.width / 16 }],
    });
    await touch.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
    await touch.detach();
    await expect.poll(async () => Number(await start.inputValue())).toBeCloseTo(19, 1);
    await page.keyboard.press('Escape');
    expect(await answerConfirmation(page, '取消')).toContain('放弃');
    expect(Number(await start.inputValue())).toBeCloseTo(19, 1);
    const second = await start.elementHandle();
    await dialog.getByRole('button', { name: '平分第 1 段' }).click();
    expect(await second!.evaluate((input) => input.getAttribute('aria-label'))).toContain(
      '第 3 段',
    );
    await dialog.getByRole('button', { name: '移除第 2 段' }).click();
    const end = dialog.getByLabel('第 1 段结束（秒）', { exact: true });
    await end.fill('12');
    await dialog.getByRole('tab', { name: '子曲号 01.1' }).click();
    const firstTitle = dialog.getByLabel('第 1 段曲名');
    await firstTitle.fill('潮汐');
    const version = dialog.getByLabel('第 1 段版本说明');
    await version.fill('音'.repeat(81));
    await expect(dialog.getByRole('status')).toContainText('版本说明最多 80 字');
    await version.fill('人工纯享版');
    const generate = dialog.getByRole('button', { name: '生成独立分轨' });
    await start.fill('10');
    await expect(generate).toBeDisabled();
    await start.fill('26');
    await expect(generate).toBeDisabled();
    await start.fill('16.5');
    await expect(generate).toBeEnabled();
    await expect(handle).toHaveAttribute('aria-valuenow', '16.5');
    const box = (await handle.boundingBox())!;
    const x = box.x + box.width / 2;
    const y = box.y + box.height / 2;
    expect(x).toBeCloseTo(wave.x + (16.5 / 48) * wave.width, 0);
    await page.mouse.move(x, y);
    await page.mouse.down();
    // Closing a gap mid-drag must allow a reversal without releasing the pointer.
    await page.mouse.move(wave.x, y);
    await expect(start).toHaveValue('12');
    await page.mouse.move(x + wave.width / 16, y, { steps: 5 });
    await expect.poll(async () => Number(await start.inputValue())).toBeCloseTo(19.5, 1);
    await captureThemes(page, dialog, info, 'split-drag');
    await page.mouse.up();
    await handle.press('ArrowRight');
    expect(Number(await start.inputValue())).toBeCloseTo(19.6, 1);
    await handle.press('Shift+ArrowLeft');
    expect(Number(await start.inputValue())).toBeCloseTo(18.6, 1);
    await handle.press('Home');
    await expect(start).toHaveValue('12');
    await expect(dialog.getByRole('slider', { name: /第 1 段结束/ })).toBeFocused();
    await page.keyboard.press('ArrowRight');
    await expect(start).toHaveValue('12.1');
    await expect(end).toHaveValue('12.1');
    await end.fill('12');
    // Both grips must remain reachable even when only 0.1s separates the cuts.
    const left = dialog.getByRole('slider', { name: /第 1 段结束/ });
    for (const [grip, y] of [
      [left, wave.y],
      [handle, wave.y + wave.height],
    ] as const) {
      expect(
        await grip.evaluate((element, y) => {
          const { x, width } = element.getBoundingClientRect();
          return document.elementFromPoint(x + width / 2, y) === element;
        }, y),
      ).toBe(true);
    }
    await start.fill('16.5');
    await firstTitle.fill('  ');
    await expect(generate).toBeDisabled();
    await firstTitle.fill('潮汐');
    const fade = dialog.getByRole('tablist', { name: '第 1 段淡入' });
    await fade.getByRole('tab', { name: '1s' }).click();
    await expect(dialog.getByText(reencode)).toHaveCount(0);
    await fade.getByRole('tab', { name: '无' }).click();
    await dialog.getByRole('heading').click();
    await waitForEntrance(dialog.locator('.split-numbering .ws-indicator'));
    await assertLayoutInvariants(page);
    await captureThemes(page, dialog, info, 'split-waveform');
    const preview = dialog.getByRole('button', { name: /试听切点.*第 2 段开始/ });
    await preview.click();
    const sample = dialog.locator('audio');
    await expect
      .poll(() => sample.evaluate((a: HTMLAudioElement) => a.currentTime))
      .toBeGreaterThan(13.5);
    expect(await sample.evaluate((a: HTMLAudioElement) => a.currentTime)).toBeLessThan(16.5);
    expect(await main!.evaluate((a: HTMLAudioElement) => a.paused)).toBe(true);
    const position = await main!.evaluate((a: HTMLAudioElement) => a.currentTime);
    await playFromSystem();
    const playhead = dialog.locator('.split-playhead');
    const headX = (await playhead.boundingBox())!.x;
    await expect.poll(async () => (await playhead.boundingBox())!.x).toBeGreaterThan(headX + 4);
    expect(
      await dialog
        .locator('.ws-modal-body')
        .evaluate((body) => body.scrollWidth - body.clientWidth),
    ).toBe(0);
    await captureThemes(page, dialog, info, 'split-preview');
    expect(await main!.evaluate((a: HTMLAudioElement) => a.paused)).toBe(true);
    expect(await sample.evaluate((a: HTMLAudioElement) => a.paused)).toBe(false);
    const previous = await sample.elementHandle();
    await dialog.getByRole('button', { name: /试听切点.*第 1 段结束/ }).click();
    expect(
      await previous!.evaluate(
        (a: HTMLAudioElement) => !a.isConnected && a.paused && !a.hasAttribute('src'),
      ),
    ).toBe(true);
    await expect
      .poll(() => sample.evaluate((a: HTMLAudioElement) => a.currentTime))
      .toBeGreaterThan(9);
    await expect(sample).toHaveCount(0, { timeout: 8000 });
    await expect(playhead).toHaveCount(0);
    expect(await audio(page)).toMatchObject({ source: sourceUrl, paused: true, time: position });
    expect(reported).not.toContain(id);
    expect(await queue()).toEqual(before);
    await playFromSystem();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(position);
    const submit = page.waitForResponse((r) => r.url().endsWith(path + '/split'));
    await generate.click();
    const response = await submit;
    expect(response.ok(), await response.text()).toBe(true);
    for (const segment of response.request().postDataJSON().segments) {
      expect(segment).not.toHaveProperty('fade_in_ms');
      expect(segment).not.toHaveProperty('fade_out_ms');
    }
    expect(response.request().postDataJSON()).toMatchObject({
      numbering: 'subtrack',
      segments: [{ title: '潮汐', version: '人工纯享版' }, { start_ms: 16500 }, { title: '归航' }],
    });
    await expect(dialog).toHaveCount(0);
    await expect(page.getByRole('button', { name: '歌曲操作 潮汐', exact: true })).toBeVisible();
    await manageTab(page, '歌曲信息');
    await chooseOption(page.getByRole('combobox', { name: '选择音乐库' }), library);
    const list = page.locator('.track-admin-rows');
    const child = list
      .getByRole('listitem')
      .filter({ hasText: '归航' })
      .filter({ hasNotText: '小径' });
    const undo = child.getByRole('button', { name: '撤销分轨' });
    await undo.click();
    expect(await answerConfirmation(page, '取消')).toContain('原长母带');
    await expect(undo).toBeVisible();
    await undo.click();
    await answerConfirmation(page, '确认');
    await expect(list.getByRole('listitem')).toHaveCount(1);
    await expect(list.getByRole('button', { name: splitTitle })).toBeVisible();
    await expect(list.getByText(title)).toBeVisible();
  } finally {
    await page.request.delete('/api/v1/libraries/' + library, { headers });
    await rm(source, { recursive: true, force: true });
  }
});

test('手动分段与分析失败重试，关窗释放试听，取消重新分析保留草稿', async ({ page }, info) => {
  await login(page);
  const open = page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true });
  await open.click();
  await page.route(
    '**/manage/tracks/*/split/analyze',
    (r) => r.fulfill({ status: 409, json: { detail: 'split_analysis_failed' } }),
    { times: 1 },
  );
  await page.getByRole('button', { name: splitTitle }).click();
  const dialog = page.getByRole('dialog', { name: splitTitle });
  await expect(dialog.getByRole('alert')).toContainText('音频分析失败');
  await dialog.getByRole('button', { name: '重新分析' }).click();
  await dialog.getByRole('button', { name: '平分第 1 段' }).click();
  await expect(dialog.getByRole('listitem')).toHaveCount(2);
  const cut = dialog.getByRole('slider', { name: /第 1 段结束/ });
  const end = dialog.getByRole('spinbutton', { name: /第 1 段结束/ });
  const start = dialog.getByRole('spinbutton', { name: /第 2 段开始/ });
  const initial = Number(await end.inputValue());
  await cut.press('ArrowLeft');
  expect(Number(await end.inputValue())).toBeCloseTo(initial - 0.1, 3);
  await expect(start).toHaveValue(await end.inputValue());
  await page.keyboard.press('Escape');
  expect(await answerConfirmation(page, '取消')).toContain('放弃');
  await expect(cut).toBeFocused();
  await expect(start).toHaveValue(await end.inputValue());
  await dialog.getByRole('button', { name: '重新分析' }).click();
  await answerConfirmation(page, '取消');
  await expect(dialog.getByRole('listitem')).toHaveCount(2);
  await dialog.getByRole('tab', { name: '顺延曲号 09, 10' }).click();
  await dialog.getByRole('button', { name: '生成独立分轨' }).click();
  await expect(dialog.getByRole('alert')).toContainText('后续曲号已被占用');
  await page.setViewportSize({ width: 390, height: 560 });
  const body = dialog.locator('.ws-modal-body');
  await body.hover();
  await page.mouse.wheel(0, 650);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
  await expect(dialog.getByRole('heading')).toBeInViewport({ ratio: 1 });
  await expect(dialog.getByRole('button', { name: '生成独立分轨' })).toBeInViewport({ ratio: 1 });
  await page.mouse.wheel(0, -650);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBe(0);
  await page.setViewportSize({ width: 390, height: 844 });
  expect(await body.evaluate((el) => el.scrollWidth - el.clientWidth)).toBe(0);
  expect(
    await dialog
      .getByRole('tablist', { name: /淡入|淡出/ })
      .evaluateAll((groups) => groups.every((group) => group.scrollWidth <= group.clientWidth)),
  ).toBe(true);
  await captureThemes(page, dialog, info, 'split-manual-390');
  await dialog
    .getByRole('button', { name: /试听切点/ })
    .first()
    .click();
  const sample = await dialog.locator('audio').elementHandle();
  await page.keyboard.press('Escape');
  await answerConfirmation(page, '确认');
  await expect(dialog).toHaveCount(0);
  expect(
    await sample!.evaluate(
      (a: HTMLAudioElement) => a.paused && !a.hasAttribute('src') && !a.isConnected,
    ),
  ).toBe(true);
  await expect(open).toBeFocused();
});

test('分析与生成失败时中英文都显示分轨的具体失败原因并保留草稿', async ({ page }) => {
  await login(page);
  for (const english of [false, true]) {
    if (english) {
      await page.route('**/api/v1/auth/status', async (route) => {
        const response = await route.fetch();
        const status = await response.json();
        status.user.language = 'en';
        await route.fulfill({ response, json: status });
      });
      await page.reload();
    }
    const name = english ? 'Split hidden tracks and medleys' : splitTitle;
    await page
      .getByRole('button', {
        name: english ? 'Track actions for 晴天测试曲' : '歌曲操作 晴天测试曲',
      })
      .click();
    await page.route(
      '**/manage/tracks/*/split/analyze',
      (route) => route.fulfill({ status: 422, json: { detail: 'invalid_expected_parts' } }),
      { times: 1 },
    );
    await page.getByRole('button', { name }).click();
    const dialog = page.getByRole('dialog', { name });
    const alert = dialog.getByRole('alert');
    await expect(alert).toContainText(english ? '2 to 8' : '2 到 8');
    await dialog.getByRole('button', { name: english ? 'Analyze again' : '重新分析' }).click();
    await dialog
      .getByRole('button', { name: english ? 'Divide segment 1 in half' : '平分第 1 段' })
      .click();
    for (const [detail, zh, en] of [
      ['invalid_split', '2 到 12', '2 to 12'],
      ['invalid_split_segment', '分段信息', 'segment details'],
      ['invalid_split_fade', '淡入和淡出', 'fade-in and fade-out'],
      ['invalid_split_number', '母带曲号', 'original track number'],
      ['split_encode_failed', '编码失败', 'encode'],
      ['split_tags_failed', '写入子轨标签失败', 'write tags'],
      ['split_verification_failed', '校验失败', 'verification'],
    ]) {
      await page.route(
        '**/manage/tracks/*/split',
        (route) =>
          route.fulfill({ status: detail.startsWith('invalid') ? 422 : 409, json: { detail } }),
        { times: 1 },
      );
      await dialog
        .getByRole('button', { name: english ? 'Create tracks' : '生成独立分轨' })
        .click();
      await expect(alert).toContainText(english ? en : zh);
      await expect(dialog.getByRole('listitem')).toHaveCount(2);
    }
  }
});

test('本地编辑者与网盘管理员都不能从歌曲菜单发起分轨', async ({ page }) => {
  await login(page);
  for (const role of ['editor', 'manager']) {
    await page.route('**/api/v1/sharing', async (route) => {
      const response = await route.fetch();
      const sharing = await response.json();
      for (const space of sharing.spaces) {
        if (space.kind === 'music') {
          space.role = role;
          space.storage_backend = role === 'manager' ? 'gdrive' : 'local';
        }
      }
      await route.fulfill({ response, json: sharing });
    });
    await page.reload();
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
    await expect(page.getByRole('button', { name: '编辑歌曲信息', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: splitTitle })).toHaveCount(0);
    await page.unroute('**/api/v1/sharing');
  }
});
