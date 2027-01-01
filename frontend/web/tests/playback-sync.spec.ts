import { expect } from '@playwright/test';
import { chooseOption, audio, login, section, test } from './helpers';

test('另一设备暂停通过账号事件提示，恢复播放撤回提示，接收端没有播放或回写', async ({ page }) => {
  const ready = page.waitForResponse((r) => r.url().endsWith('/api/v1/events') && r.ok());
  await login(page, { automaticSync: true });
  await ready;
  const path = '/api/v1/playback/state';
  const { items } = await (await page.request.get('/api/v1/tracks')).json();
  const { version } = await (await page.request.get(path)).json();
  const offer = page.getByRole('region', { name: '跨设备接续', exact: true });
  for (const [i, state] of ['paused', 'playing'].entries()) {
    const res = await page.request.put(path, {
      headers: { 'X-Wildstring-Client': 'web' },
      data: {
        version: version + i,
        device_id: 'remote-sse',
        track_ids: [items[0].id],
        index: 0,
        position_ms: 1000,
        mode: 'sequential',
        playback_state: state,
      },
    });
    expect(res.ok()).toBeTruthy();
    if (state === 'paused') await expect(offer).toBeVisible({ timeout: 4500 });
    else await expect(offer).toBeHidden({ timeout: 4500 });
  }
  expect((await (await page.request.get(path)).json()).version).toBe(version + 2);
  expect((await audio(page)).paused).toBe(true);
});

test('默认询问，确认后暂停恢复，不回写；播放后暂停自动保存', async ({ page }, info) => {
  let state = {
    version: 0,
    device_id: '',
    track_ids: [] as string[],
    index: 0,
    position_ms: 0,
    mode: 'sequential',
    updated_at: null as string | null,
    playback_state: 'unknown',
    paused_at: null as string | null,
    handoff_supported: true,
    handoff_eligible: false,
  };
  const writes: (typeof state)[] = [];
  await page.route('**/api/v1/playback/state', (route) => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON();
      writes.push(body);
      if (body.version !== state.version)
        return route.fulfill({ status: 409, json: { detail: 'playback_version_conflict' } });
      const paused = body.playback_state === 'paused';
      state = {
        ...state,
        ...body,
        version: state.version + 1,
        updated_at: new Date().toISOString(),
        paused_at: paused ? new Date().toISOString() : null,
        handoff_eligible: paused,
      };
    }
    return route.fulfill({ json: state });
  });
  await login(page, { automaticSync: true });
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  state = {
    ...state,
    version: 7,
    device_id: 'another-device',
    track_ids: tracks.map((track: { id: string }) => track.id),
    position_ms: 3000,
    playback_state: 'paused',
    paused_at: new Date().toISOString(),
    handoff_eligible: true,
  };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  const dialog = page.getByRole('region', { name: '跨设备接续', exact: true });
  await expect(dialog).toBeVisible();
  const bar = page.locator('.player');
  await expect(bar.getByRole('region', { name: '跨设备接续' })).toBeVisible();
  await expect(dialog).toContainText('其他设备 · 第 1/2 首 00:03');
  await expect(dialog.locator('.ws-progress')).toHaveCount(0);
  await expect(dialog.getByRole('button', { name: '载入进度' })).toHaveText('载入');
  await expect(bar.locator('.transport')).toBeHidden();
  for (const width of [390, 1360]) {
    await page.setViewportSize({ width, height: 844 });
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      const notice = (await dialog.boundingBox())!;
      const bounds = (await bar.boundingBox())!;
      expect(bounds.height).toBe(width === 390 ? 64 : 56);
      expect(notice.y).toBeGreaterThanOrEqual(bounds.y);
      expect(notice.y + notice.height).toBeLessThanOrEqual(bounds.y + bounds.height);
      await page.screenshot({
        path: info.outputPath(`resume-music-${width}-${theme}.png`),
        animations: 'disabled',
      });
    }
  }
  await expect(page.locator('dialog[open]')).toHaveCount(0);
  await page.getByRole('searchbox').fill('提示出现时仍能搜索');
  await expect(page.getByRole('searchbox')).toBeFocused();
  expect(writes).toHaveLength(0);
  await dialog.getByRole('button', { name: '载入进度', exact: true }).click();
  await expect(dialog).toHaveCount(0);
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(3, 1);
  expect((await audio(page)).paused).toBe(true);
  expect(writes).toHaveLength(0);
  // Dismissing a later offer restores the paused local track without reloading its media.
  const local = await audio(page);
  const title = await bar.locator('.now-playing strong').innerText();
  const original = await bar.locator('audio').elementHandle();
  state = { ...state, version: 8, index: 1, paused_at: new Date().toISOString() };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(dialog).toContainText('其他设备 · 第 2/2 首');
  await dialog.getByRole('button', { name: '关闭提示' }).click();
  await expect(bar.locator('.now-playing strong')).toHaveText(title);
  await expect(bar.locator('.play-button')).toBeVisible();
  expect(await original!.evaluate((node) => node === document.querySelector('.player audio'))).toBe(
    true,
  );
  expect(await audio(page)).toEqual(local);
  expect(writes).toHaveLength(0);
  await page.getByRole('button', { name: '播放', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await expect.poll(() => writes.length).toBeGreaterThan(0);
  await page.locator('audio').evaluate((element: HTMLAudioElement) => {
    element.currentTime = 5;
  });
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  await expect.poll(() => writes.at(-1)?.position_ms || 0).toBeGreaterThanOrEqual(4900);
  expect(writes.at(-1)?.track_ids).toEqual(state.track_ids);
  expect(writes.some((value) => value.playback_state === 'playing')).toBe(true);
  expect(writes.at(-1)?.playback_state).toBe('paused');
});

test('接续可关闭或自动恢复，同一版本不重复提示', async ({ page }, info) => {
  let state = {
    version: 0,
    device_id: 'another',
    track_ids: [] as string[],
    index: 0,
    position_ms: 1000,
    mode: 'repeat_all',
    updated_at: null as string | null,
    playback_state: 'paused',
    paused_at: new Date().toISOString(),
    handoff_supported: true,
    handoff_eligible: true,
  };
  await page.route('**/api/v1/playback/state', (route) => route.fulfill({ json: state }));
  await login(page, { automaticSync: true });
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  state = { ...state, version: 20, track_ids: tracks.map((track: { id: string }) => track.id) };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  const dialog = page.getByRole('region', { name: '跨设备接续', exact: true });
  await expect(dialog).toBeVisible();
  await dialog.getByRole('button', { name: '关闭提示', exact: true }).click();
  await page.clock.install();
  state = { ...state, version: 21, position_ms: 1500, paused_at: new Date().toISOString() };
  await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect(dialog).toBeVisible();
  // The progress line is gone, but the eight-second timer still pauses for pointer and keyboard.
  await dialog.hover();
  await page.clock.fastForward(8100);
  await expect(dialog).toBeVisible();
  await dialog.getByRole('button', { name: '关闭提示' }).focus();
  await page.mouse.move(0, 0);
  await page.clock.fastForward(8100);
  await expect(dialog).toBeVisible();
  await page.getByRole('searchbox').focus();
  await page.clock.fastForward(8100);
  await expect(dialog).toBeHidden();
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(dialog).toHaveCount(0);
  await section(page, '跨设备继续');
  const mode = page.getByRole('combobox', { name: '跨设备接续方式', exact: true });
  await expect(mode).toHaveAttribute('data-value', 'ask');
  await chooseOption(mode, 'off');
  state = { ...state, version: 22, position_ms: 2000, paused_at: new Date().toISOString() };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(dialog).toHaveCount(0);
  await chooseOption(mode, 'auto');
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(2, 1);
  expect((await audio(page)).paused).toBe(true);
  await expect(dialog).toHaveCount(0);
});

test('只提示近期暂停，同一次暂停跨刷新不重复；播放中、过期和旧协议不提示', async ({ page }) => {
  let state: any = {
    version: 0,
    device_id: 'peer',
    track_ids: [],
    index: 0,
    position_ms: 1000,
    mode: 'sequential',
    updated_at: null,
    playback_state: 'unknown',
    paused_at: null,
    handoff_supported: true,
    handoff_eligible: false,
  };
  await page.route('**/api/v1/playback/state', (route) => route.fulfill({ json: state }));
  await login(page, { automaticSync: true });
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  const ids = tracks.map((track: { id: string }) => track.id);
  const notice = page.getByRole('region', { name: '跨设备接续', exact: true });
  const check = async () => {
    const response = page.waitForResponse((r) => r.url().endsWith('/api/v1/playback/state'));
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await response;
    await page.waitForTimeout(100);
  };
  for (const change of [
    { playback_state: 'playing', handoff_eligible: false },
    { playback_state: 'ended', handoff_eligible: false },
    { playback_state: 'paused', handoff_eligible: false, paused_at: '2000-01-01T00:00:00Z' },
    { playback_state: 'unknown', handoff_eligible: false, paused_at: null },
  ]) {
    state = { ...state, ...change, track_ids: ids, version: state.version + 1 };
    await check();
    await expect(notice).toHaveCount(0);
  }
  state = {
    ...state,
    version: 20,
    playback_state: 'paused',
    paused_at: new Date().toISOString(),
    handoff_eligible: true,
  };
  await check();
  await expect(notice).toBeVisible();
  // Seeing the offer is persisted, so reopening the app does not ask again.
  await page.reload();
  await check();
  await expect(notice).toHaveCount(0);
  state = { ...state, version: 21, position_ms: 1500 };
  await check();
  await expect(notice).toHaveCount(0);
});

test('其他设备恢复播放后撤回提示，过时的载入操作不覆盖本机队列', async ({ page }) => {
  let state: any = {
    version: 0,
    device_id: 'peer',
    track_ids: [],
    index: 0,
    position_ms: 1000,
    mode: 'sequential',
    updated_at: null,
    playback_state: 'unknown',
    paused_at: null,
    handoff_supported: true,
    handoff_eligible: false,
  };
  let writes = 0;
  await page.route('**/api/v1/playback/state', (route) => {
    if (route.request().method() === 'PUT') writes++;
    return route.fulfill({ json: state });
  });
  await login(page, { automaticSync: true });
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  state = {
    ...state,
    version: 10,
    track_ids: tracks.map((track: { id: string }) => track.id),
    playback_state: 'paused',
    paused_at: new Date().toISOString(),
    handoff_eligible: true,
  };
  const notice = page.getByRole('region', { name: '跨设备接续', exact: true });
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(notice).toBeVisible();
  state = {
    ...state,
    version: 11,
    playback_state: 'playing',
    handoff_eligible: false,
    paused_at: null,
  };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(notice).toHaveCount(0);
  state = {
    ...state,
    version: 12,
    playback_state: 'paused',
    handoff_eligible: true,
    paused_at: new Date().toISOString(),
  };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(notice).toBeVisible();
  state = {
    ...state,
    version: 13,
    playback_state: 'playing',
    handoff_eligible: false,
    paused_at: null,
  };
  await notice.getByRole('button', { name: '载入进度', exact: true }).click();
  await expect(notice).toHaveCount(0);
  expect((await audio(page)).paused).toBe(true);
  expect(writes).toBe(0);
});

test('旧服务端不误弹，仍能手动载入并使用旧协议保存暂停进度', async ({ page }) => {
  let state: any = {
    version: 0,
    device_id: 'legacy-peer',
    track_ids: [],
    index: 0,
    position_ms: 3000,
    mode: 'sequential',
    updated_at: '2000-01-01T00:00:00Z',
  };
  const writes: any[] = [];
  let upgraded = false;
  await page.route('**/api/v1/playback/state', (route) => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON();
      writes.push(body);
      if (upgraded) expect(body.playback_state).toBe('paused');
      else expect(body).not.toHaveProperty('playback_state');
      state = { ...body, version: state.version + 1, updated_at: new Date().toISOString() };
    }
    return route.fulfill({ json: state });
  });
  await login(page, { automaticSync: true });
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  state = { ...state, version: 8, track_ids: tracks.map((track: { id: string }) => track.id) };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await expect(page.getByRole('region', { name: '跨设备接续', exact: true })).toHaveCount(0);
  await section(page, '跨设备继续');
  await page.getByRole('button', { name: '在本设备继续', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(3, 1);
  expect((await audio(page)).paused).toBe(true);
  await page.getByRole('button', { name: '播放', exact: true }).click();
  await expect.poll(() => writes.length).toBeGreaterThan(0);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  await expect.poll(() => writes.length).toBeGreaterThan(1);
  expect(writes.every((body) => !('playback_state' in body))).toBe(true);
  upgraded = true;
  state = { ...state, handoff_supported: true };
  await page.getByRole('button', { name: '读取最新进度', exact: true }).click();
  await expect(page.getByRole('button', { name: '共享当前播放进度', exact: true })).toBeEnabled();
  await page.getByRole('button', { name: '共享当前播放进度', exact: true }).click();
  await expect.poll(() => writes.at(-1)?.playback_state).toBe('paused');
});

test('听书自动接续保留章节、位置和倍速，保持暂停且不回写', async ({ page }) => {
  const { copyFile, mkdtemp, rm } = await import('node:fs/promises');
  const { join } = await import('node:path');
  const { tmpdir } = await import('node:os');
  const source = await mkdtemp(join(tmpdir(), 'ws-handoff-'));
  const headers = { 'X-Wildstring-Client': 'web' };
  await login(page, { automaticSync: true });
  try {
    const sample = new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url);
    await copyFile(sample, join(source, '01.mp3'));
    await copyFile(sample, join(source, '02.mp3'));
    const lib = await (
      await page.request.post('/api/v1/book-libraries', {
        headers,
        data: { name: '听书接续', source_roots: [source] },
      })
    ).json();
    await page.request.post(`/api/v1/book-libraries/${lib.id}/scan`, { headers });
    const book = (await (await page.request.get('/api/v1/books?library_id=' + lib.id)).json())
      .items[0];
    const path = '/api/v1/books/' + book.id + '/listening-progress';
    // Restore an old podcast and its local seek while the new handoff is being read.
    await page.goto('/health/ready');
    const pause = await page.request.put(path, {
      headers: { ...headers, 'X-Wildstring-Handoff': 'paused' },
      data: {
        session_id: crypto.randomUUID(),
        device_id: 'other-reader',
        base_version: 0,
        sequence: 1,
        chapter_index: 1,
        chapter_position_ms: 3000,
        playback_rate: 1.5,
      },
    });
    expect(pause.ok()).toBeTruthy();
    await page.evaluate(() => {
      localStorage.setItem('wildstring:playback-sync:admin', 'auto');
      localStorage.setItem(
        'wildstring:playback:admin',
        JSON.stringify({
          index: 0,
          position: 6,
          volume: 0.8,
          tracks: [
            {
              id: 'podcast_ep_saved',
              podcast_id: 'saved',
              title: '旧节目',
              format: 'mp3',
              status: 'available',
              album: '节目',
              artists: [],
              duration_ms: 12000,
            },
          ],
        }),
      );
    });
    await page.route('**/podcasts/episodes/saved/stream*', (route) =>
      route.continue({
        url: new URL('/api/v1/books/' + book.id + '/audiobook/files/0/stream', page.url()).href,
      }),
    );
    await page.route(
      '**/api/v1/playback/state',
      async (route) => {
        await page.waitForFunction(() => {
          const el = document.querySelector<HTMLAudioElement>('.player audio');
          return el && !el.seeking && el.currentTime >= 6;
        });
        await route.continue();
      },
      { times: 1 },
    );
    await page.goto('/');
    const audio = page.locator('audio[src*="/audiobook/files/1/stream"]');
    await expect(audio).toHaveJSProperty('currentTime', 3);
    await expect(audio).toHaveJSProperty('playbackRate', 1.5);
    await expect(audio).toHaveJSProperty('paused', true);
    expect((await (await page.request.get(path)).json()).version).toBe(1);
    const bar = page.locator('.book-player-bar');
    // The bookshelf bundle hasn't been loaded. The chapter panel must work across views.
    const width = await page
      .locator('main.library')
      .first()
      .evaluate((el) => el.clientWidth);
    await bar.getByRole('button', { name: '章节', exact: true }).click();
    const drawer = page.getByRole('complementary', { name: '章节', exact: true });
    const row = drawer.locator('button[aria-current=true]');
    await expect(row).toBeVisible();
    expect(
      await page
        .locator('main.library')
        .first()
        .evaluate((el) => el.clientWidth),
    ).toBe(width);
    expect((await row.boundingBox())!.width).toBeGreaterThan(
      (await drawer.boundingBox())!.width * 0.8,
    );
    await section(page, '歌曲');
    await expect(drawer).toBeHidden();
    await bar.locator('.play-button').click();
    await expect(audio).toHaveJSProperty('paused', false);
    await expect(page.locator('.player audio')).toHaveJSProperty('paused', true);
    await expect
      .poll(() => page.evaluate(() => navigator.mediaSession.metadata?.album))
      .toBe(book.title);
    await expect
      .poll(async () => (await (await page.request.get(path)).json()).version)
      .toBeGreaterThan(1);
    await audio.evaluate((el: HTMLAudioElement) => el.pause());
    await expect
      .poll(async () => (await (await page.request.get('/api/v1/playback/state')).json()).long_form)
      .toMatchObject({
        kind: 'audiobook',
        chapter_index: 1,
        playback_rate: 1.5,
        device_id: await page.evaluate(() => localStorage.getItem('wildstring:book-device')),
      });
    await page.request.delete('/api/v1/books/' + book.id + '/progress', { headers });
  } finally {
    await rm(source, { recursive: true, force: true });
  }
});
