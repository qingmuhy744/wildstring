import { expect, type Page } from '@playwright/test';
import { chooseOption, audio, test, section } from './helpers';

test.skip(process.env.WILDSTRING_TEST_LARGE_LIBRARY !== '1', '独立的大曲库夹具');

async function savedQueue(page: Page) {
  return page.evaluate(() => {
    const key = Object.keys(localStorage).find((item) => item.startsWith('wildstring:playback:'));
    return key ? JSON.parse(localStorage.getItem(key)!) : null;
  });
}

async function loginLargeLibrary(page: Page, sync = false) {
  if (!sync)
    await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
  await page.goto('/');
  await page.getByLabel('账号', { exact: true }).fill('admin');
  await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
  await page.getByRole('button', { name: '进入曲库' }).click();
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(51);
}

async function holdMusicWindow(page: Page) {
  const requests: number[] = [];
  let release!: () => void;
  const blocked = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route('**/api/v1/tracks?*', async (route) => {
    const query = new URL(route.request().url()).searchParams;
    if (query.get('limit') === '100') {
      requests.push(Number(query.get('offset')));
      await blocked;
    }
    await route.continue();
  });
  return { requests, release };
}

test('百首队列未返回就能听歌，连续点歌和切歌后补齐保留暂停位置', async ({ page }) => {
  await loginLargeLibrary(page, true);
  const rows = page.locator('.track-row');
  const ids = await rows.evaluateAll((items) =>
    items.map((row) => row.getAttribute('data-browse-id')!),
  );
  const { requests, release } = await holdMusicWindow(page);
  const shared = async () => (await page.request.get('/api/v1/playback/state')).json();
  try {
    await rows.nth(5).locator('.track-title').click();
    await expect.poll(() => requests).toEqual([0]);
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
    expect((await audio(page)).source).toContain(ids[5]);
    await page.getByRole('button', { name: '上一首', exact: true }).click();
    await expect.poll(async () => (await audio(page)).source).toContain(ids[4]);
    await rows.nth(3).locator('.track-title').click();
    await expect.poll(() => requests).toEqual([0, 0]);
    await expect.poll(async () => (await audio(page)).source).toContain(ids[3]);
    await page.getByRole('button', { name: '下一首', exact: true }).click();
    await expect.poll(async () => (await audio(page)).source).toContain(ids[4]);
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
    await page.getByRole('button', { name: '暂停', exact: true }).click();
    await expect.poll(shared).toMatchObject({ playback_state: 'paused', index: 4 });
  } finally {
    release();
  }
  const paused = await audio(page);
  await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(100);
  const saved = await savedQueue(page);
  expect(saved.index).toBe(4);
  expect(saved.tracks.slice(0, 6).map((track: { id: string }) => track.id)).toEqual(
    ids.slice(0, 6),
  );
  expect(await audio(page)).toEqual(paused);
  await expect.poll(shared).toMatchObject({
    playback_state: 'paused',
    index: 4,
    track_ids: saved.tracks.map((track: { id: string }) => track.id),
    position_ms: Math.round(paused.time * 1000),
  });
});

test('整窗中下一首播放和追加保留当前、手动条目及重选时的模式', async ({ page }) => {
  await loginLargeLibrary(page);
  const rows = page.locator('.track-row');
  await rows.nth(5).locator('.track-title').click();
  await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(100);
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const paused = await audio(page);
  const original = (await savedQueue(page)).tracks;
  await rows
    .nth(2)
    .getByRole('button', { name: /^歌曲操作 / })
    .click();
  await page.getByRole('button', { name: /^将 .+ 加入队列/ }).click();
  await rows
    .nth(1)
    .getByRole('button', { name: /^歌曲操作 / })
    .click();
  await page.getByRole('button', { name: '下一首播放', exact: true }).click();
  const saved = await savedQueue(page);
  expect(saved.tracks).toEqual([
    ...original.slice(0, 6),
    original[1],
    ...original.slice(6, 98),
    original[2],
  ]);
  expect(saved.index).toBe(5);
  expect(await audio(page)).toEqual(paused);
  await page.reload();
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(paused.time, 1);
  await rows
    .nth(3)
    .getByRole('button', { name: /^歌曲操作 / })
    .click();
  await page.getByRole('button', { name: /^将 .+ 加入队列/ }).click();
  const restored = await savedQueue(page);
  expect(restored.tracks.slice(-2)).toEqual([original[2], original[3]]);
  await page.getByRole('button', { name: '下一首', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(original[1].id);
  await page.getByRole('button', { name: '播放模式：顺序播放', exact: true }).click();
  await page.getByRole('button', { name: '播放模式：列表循环', exact: true }).click();
  await rows.nth(3).locator('.track-title').click();
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(3);
  expect((await savedQueue(page)).mode).toBe('repeat_one');
  await page.getByRole('button', { name: '播放模式：单曲循环', exact: true }).click();
  await rows.nth(4).locator('.track-title').click();
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(4);
  expect((await savedQueue(page)).mode).toBe('shuffle');
});

test('窗口两端补齐保留当前和暂停进度，迟到的末尾继续原列表', async ({ page }) => {
  await loginLargeLibrary(page);
  await page.getByRole('button', { name: '从头播放', exact: true }).click();
  await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(100);
  const first = (await savedQueue(page)).tracks;
  let cachedReads = 0;
  await page.route('**/api/v1/recommendations/daily/cached', (route) => {
    cachedReads++;
    return route.fulfill({ status: 204 });
  });
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  const rows = page.locator('.queue-panel li .track-title');
  const tail = await holdMusicWindow(page);
  try {
    await rows.nth(95).click();
    await expect.poll(() => tail.requests).toEqual([70]);
    await rows.last().click();
    await expect.poll(async () => (await audio(page)).source).toContain(first[99].id);
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
    await page.locator('audio').evaluate((a: HTMLAudioElement) => {
      a.currentTime = a.duration - 0.1;
    });
    await expect.poll(async () => (await audio(page)).ended).toBe(true);
  } finally {
    tail.release();
  }
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(30);
  const second = (await savedQueue(page)).tracks;
  expect(second).toHaveLength(100);
  expect(second.slice(0, 30)).toEqual(first.slice(70));
  await expect.poll(async () => (await audio(page)).source).toContain(second[30].id);
  expect(cachedReads).toBe(0);
  const head = await holdMusicWindow(page);
  try {
    await rows.first().click();
    await expect.poll(() => head.requests).toEqual([0]);
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
    await page.keyboard.press('Escape');
    await page.getByRole('button', { name: '暂停', exact: true }).click();
  } finally {
    head.release();
  }
  const paused = await audio(page);
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(70);
  expect((await savedQueue(page)).tracks).toEqual(first);
  expect(await audio(page)).toEqual(paused);
});

test('向前快切取消旧滑窗，补齐失败后下一首重试且保留手动插歌', async ({ page }) => {
  await loginLargeLibrary(page);
  await page.getByRole('button', { name: '从头播放', exact: true }).click();
  await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(100);
  const first = (await savedQueue(page)).tracks;
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  const rows = page.locator('.queue-panel li .track-title');
  const pending = await holdMusicWindow(page);
  try {
    await rows.last().click();
    await expect.poll(() => pending.requests).toEqual([74]);
    const aborted = page.waitForEvent('requestfailed', (req) => req.url().includes('offset=74'));
    await rows.first().click();
    await aborted;
    expect((await savedQueue(page)).index).toBe(0);
  } finally {
    pending.release();
  }
  await page.keyboard.press('Escape');
  await page
    .locator('.track-row')
    .nth(4)
    .getByRole('button', { name: /^歌曲操作 / })
    .click();
  await page.getByRole('button', { name: '下一首播放', exact: true }).click();
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  let attempts = 0;
  await page.route('**/api/v1/tracks?*', (route) => {
    const query = new URL(route.request().url()).searchParams;
    if (query.get('limit') === '99' && ++attempts === 1)
      return route.fulfill({ status: 503, json: {} });
    return route.continue();
  });
  await rows.last().click();
  await page.keyboard.press('Escape');
  await expect(page.locator('.player')).toContainText('请求未完成');
  expect((await savedQueue(page)).tracks[1]).toEqual(first[4]);
  await page.getByRole('button', { name: '下一首', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(first[99].id);
  const retried = await savedQueue(page);
  expect(retried.tracks).toHaveLength(100);
  expect(retried.tracks[0]).toEqual(first[4]);
  expect(attempts).toBe(2);
});

test('手动改队列取消未完成的补齐，保留插播顺序', async ({ page }) => {
  await loginLargeLibrary(page);
  const rows = page.locator('.track-row');
  const first = await rows.first().getAttribute('data-browse-id');
  const inserted = await rows.nth(3).getAttribute('data-browse-id');
  const { requests, release } = await holdMusicWindow(page);
  try {
    await rows.first().locator('.track-title').click();
    await expect.poll(() => requests).toEqual([0]);
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
    const aborted = page.waitForEvent('requestfailed', (req) => req.url().includes('limit=100'));
    await rows
      .nth(3)
      .getByRole('button', { name: /^歌曲操作 / })
      .click();
    await page.getByRole('button', { name: '下一首播放', exact: true }).click();
    await aborted;
  } finally {
    release();
  }
  const saved = await savedQueue(page);
  expect(saved.tracks).toHaveLength(51);
  expect(saved.tracks[0].id).toBe(first);
  expect(saved.tracks[1].id).toBe(inserted);
  await page.getByRole('button', { name: '下一首', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(inserted);
});

test('当前页末曲在补齐前结束，列表循环仍优先播放下一页', async ({ page }) => {
  await loginLargeLibrary(page);
  const { requests, release } = await holdMusicWindow(page);
  const audioElement = page.locator('audio');
  try {
    // Avoid scrolling, which would also prefetch the next browse page.
    await page.locator('.track-row .track-title').nth(49).dispatchEvent('click');
    await expect.poll(() => requests).toEqual([24]);
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
    expect((await savedQueue(page)).tracks).toHaveLength(26);
    await page.getByRole('button', { name: '播放模式：顺序播放', exact: true }).click();
    await audioElement.evaluate((element: HTMLAudioElement) => {
      element.currentTime = element.duration - 0.1;
    });
    await expect.poll(async () => (await audio(page)).ended).toBe(true);
  } finally {
    release();
  }
  await expect.poll(async () => (await savedQueue(page)).index).toBe(26);
  const saved = await savedQueue(page);
  expect(saved.tracks).toHaveLength(100);
  expect(saved.mode).toBe('repeat_all');
  await expect.poll(async () => (await audio(page)).source).toContain(saved.tracks[26].id);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
});

test('真实257首专辑：第201首前后保留整窗，播完使用已有推荐', async ({ page }, info) => {
  await loginLargeLibrary(page);
  const firstWindow = page.waitForRequest((req) => {
    const url = new URL(req.url());
    return (
      url.pathname.endsWith('/tracks') &&
      url.searchParams.get('limit') === '100' &&
      url.searchParams.get('offset') === '0'
    );
  });
  await page.getByRole('button', { name: '从头播放', exact: true }).click();
  await firstWindow;
  await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(100);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: '暂停', exact: true }).click();

  const browse = page.getByRole('combobox', { name: '浏览方式', exact: true });
  if (await browse.isVisible()) await chooseOption(browse, { label: '专辑' });
  else await section(page, '专辑');
  await page.getByRole('button', { name: '打开专辑 跨页连续专辑', exact: true }).click();
  await expect(page.locator('.pagination')).toHaveCount(0);
  const table = page.getByRole('table', { name: '歌曲列表' });
  const lastBlock = table.locator('[data-track-offset]').last();
  for (let attempt = 0; attempt < 6; attempt++) {
    const lastOffset = await lastBlock.getAttribute('data-track-offset');
    if (lastOffset === '250') break;
    await page.locator('.browse-boundary').last().scrollIntoViewIfNeeded();
    await expect(lastBlock).not.toHaveAttribute('data-track-offset', lastOffset!);
  }
  await expect(lastBlock).toHaveAttribute('data-track-offset', '250');
  await expect(table).toHaveAttribute('aria-rowcount', '258');
  await table.locator('[data-track-offset="200"]').scrollIntoViewIfNeeded();
  const endOfBlock = table.getByRole('row').filter({ hasText: '跨页测试曲 225' });
  await endOfBlock.getByRole('button').last().focus();
  await page.keyboard.press('Tab');
  await expect(
    table.getByRole('button', { name: '播放 跨页测试曲 226', exact: true }),
  ).toBeFocused();
  await expect.poll(() => table.locator('.track-row').count()).toBeLessThan(125);
  const requests: number[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (/\/albums\/[^/]+\/tracks$/.test(url.pathname) && url.searchParams.get('limit') === '100')
      requests.push(Number(url.searchParams.get('offset')));
  });
  await page.getByRole('button', { name: '播放 跨页测试曲 201', exact: true }).click();
  await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(100);
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(43);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  expect(requests).toEqual([]); // The whole window is already in the displayed album.
  const tracks = (await savedQueue(page)).tracks;
  expect(new Set(tracks.map((track: { id: string }) => track.id)).size).toBe(100);
  expect(tracks[43].title).toBe('跨页测试曲 201');
  await page.locator('audio').evaluate((element) => element.dispatchEvent(new Event('ended')));
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(44);
  await expect.poll(async () => (await audio(page)).source).toContain(tracks[44].id);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  const queue = page.getByRole('complementary', { name: '播放队列', exact: true });
  await expect(queue.getByRole('heading')).toContainText('播完进入心动模式');
  const source = await (await page.request.get('/api/v1/tracks?limit=2')).json();
  let cachedReads = 0;
  const generationCalls: string[] = [];
  page.on('request', (req) => {
    if (/\/recommendations\/daily(?:\/refresh)?$/.test(new URL(req.url()).pathname))
      generationCalls.push(req.url());
  });
  await page.route('**/api/v1/recommendations/daily/cached', (route) => {
    cachedReads++;
    return cachedReads === 1
      ? route.fulfill({
          json: {
            date: '2020-01-01',
            items: source.items.map((track: { id: string }) => ({ track })),
          },
        })
      : route.fulfill({ status: 204 });
  });
  await queue.locator('li .track-title').last().click();
  await expect.poll(async () => (await audio(page)).source).toContain(tracks[99].id);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.locator('audio').evaluate((element) => element.dispatchEvent(new Event('ended')));
  await expect(queue.getByRole('heading')).toHaveText(/心动模式\s*2$/);
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    const path = info.outputPath(`heart-queue-${theme}.png`);
    await page.screenshot({ path });
    await info.attach(`heart-queue-${theme}`, { path, contentType: 'image/png' });
  }
  await queue.locator('li .track-title').last().click();
  await expect.poll(async () => (await savedQueue(page))?.index).toBe(1);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  const finalTrack = (await savedQueue(page)).tracks[1];
  await expect.poll(async () => (await audio(page)).source).toContain(finalTrack.id);
  await expect
    .poll(() =>
      page
        .locator('audio')
        .evaluate((a: HTMLAudioElement) => Number.isFinite(a.duration) && a.readyState >= 2),
    )
    .toBe(true);
  // Let the final audio element actually finish so the empty response leaves it stopped.
  await page.locator('audio').evaluate((a: HTMLAudioElement) => {
    a.currentTime = a.duration - 0.1;
  });
  await expect.poll(() => cachedReads).toBe(2);
  await expect.poll(async () => (await audio(page)).paused).toBe(true);
  expect((await savedQueue(page)).tracks.length).toBe(2);
  expect(generationCalls).toEqual([]);
});

test('普通歌单跨页置顶、整单复制并去重，重新读取全部 257 个真实 ID', async ({ page }) => {
  await loginLargeLibrary(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  async function ids(path: string) {
    const result: string[] = [];
    for (const offset of [0, 200]) {
      const response = await page.request.get(path, { params: { limit: 200, offset } });
      expect(response.ok()).toBeTruthy();
      const { items } = await response.json();
      result.push(...items.map((track: { id: string }) => track.id));
    }
    return result;
  }
  const tracks = await ids('/api/v1/tracks?q=跨页测试曲');
  expect(tracks).toHaveLength(257);
  const created = await page.request.post('/api/v1/playlists', {
    headers,
    data: { name: '跨页整理', kind: 'manual' },
  });
  expect(created.ok()).toBeTruthy();
  const { id, version } = await created.json();
  const base = '/api/v1/playlists/' + id;
  let copyBase = '';
  try {
    const appended = await page.request.post(base + '/tracks', {
      headers,
      data: { version, track_ids: tracks },
    });
    expect(appended.ok()).toBeTruthy();
    await section(page, '歌单');
    await page.getByRole('button', { name: '打开歌单 跨页整理' }).click();
    await page.getByLabel('集合更多操作').click();
    await page.getByRole('button', { name: '整理顺序', exact: true }).click();
    const editor = page.getByRole('dialog', { name: '整理顺序' });
    const boxes = editor.getByRole('checkbox');
    await expect(boxes).toHaveCount(257);
    await boxes.last().check();
    await editor.getByRole('button', { name: '置顶' }).click();
    await expect(boxes.first()).toBeChecked();
    await editor.getByRole('button', { name: '保存顺序' }).click();
    await expect(editor).toHaveCount(0);
    const expected = [tracks.at(-1), ...tracks.slice(0, -1)];
    expect(await ids(base + '/tracks')).toEqual(expected);
    await page.locator('#search').fill('跨页测试曲 001');
    await page.locator('#search').press('Enter');
    await expect(page.locator('.track-row')).toHaveCount(1);
    const copy = async () => {
      await page.getByLabel('集合更多操作').click();
      await page.getByRole('button', { name: '添加到其他歌单' }).click();
      const dialog = page.getByRole('dialog', { name: '添加到其他歌单' });
      await expect(dialog.getByRole('button', { name: '跨页整理', exact: true })).toHaveCount(0);
      return dialog;
    };
    const dialog = await copy();
    await dialog.getByRole('button', { name: /新建歌单/ }).click();
    await dialog.getByLabel('歌单名称').fill('跨页副本');
    const creating = page.waitForResponse(
      (response) =>
        response.url().endsWith('/api/v1/playlists') && response.request().method() === 'POST',
    );
    await dialog.getByRole('button', { name: '创建并添加' }).click();
    const saved = await creating;
    copyBase = '/api/v1/playlists/' + (await saved.json()).id;
    expect(saved.request().postDataJSON()).toMatchObject({ source_playlist_id: id });
    expect(await ids(copyBase + '/tracks')).toEqual(expected);
    const append = page.waitForResponse(
      (response) =>
        new URL(response.url()).pathname === copyBase + '/tracks' &&
        response.request().method() === 'POST',
    );
    await (await copy()).getByRole('button', { name: '跨页副本' }).click();
    const appendedCopy = await append;
    expect(appendedCopy.ok()).toBeTruthy();
    expect(appendedCopy.request().postDataJSON()).toMatchObject({ source_playlist_id: id });
    expect(await ids(copyBase + '/tracks')).toEqual(expected);
  } finally {
    if (copyBase) {
      const current = await (await page.request.get(copyBase)).json();
      await page.request.delete(copyBase + '?version=' + current.version, { headers });
    }
    const current = await (await page.request.get(base)).json();
    await page.request.delete(base + '?version=' + current.version, { headers });
  }
});

test('同专辑首屏共享一次封面传输，滚动按需显示，单曲覆盖独立刷新', async ({ page }) => {
  const transfers = () =>
    page.evaluate(
      () =>
        (performance.getEntriesByType('resource') as PerformanceResourceTiming[]).filter(
          (entry) => {
            const url = new URL(entry.name);
            return (
              entry.transferSize > 0 &&
              url.searchParams.get('size') === '96' &&
              /^\/api\/v1\/(covers\/[^/]+|tracks\/[^/]+\/cover)$/.test(url.pathname)
            );
          },
        ).length,
    );
  await loginLargeLibrary(page);
  const rows = page.locator('.track-row');
  const images = rows.locator('.cover .ws-art-loaded img');
  await expect(images.nth(2)).toBeVisible();
  expect(await transfers()).toBe(1);
  const original = await images.first().getAttribute('src');
  await expect(images.nth(1)).toHaveAttribute('src', original!);
  const visible = await rows.evaluateAll(
    (items) => items.filter((row) => row.getBoundingClientRect().top < innerHeight).length,
  );
  expect(await rows.locator('.cover img').count()).toBeLessThanOrEqual(visible + 4);
  const far = rows.nth(39);
  await expect(far.locator('img')).toHaveCount(0);
  await far.scrollIntoViewIfNeeded();
  await expect(far.locator('.ws-art-loaded img')).toHaveAttribute('src', original!);
  await expect(rows.first().locator('.cover img')).toHaveCount(0);
  expect(await transfers()).toBe(1);

  const headers = { 'X-Wildstring-Client': 'web' };
  const track = await far.getAttribute('data-browse-id');
  const png = await page.evaluate(() => {
    const image = document.createElement('canvas');
    image.width = 96;
    image.height = 48;
    image.getContext('2d')!.fillRect(0, 0, 96, 48);
    return image.toDataURL().split(',')[1];
  });
  const upload = await page.request.post('/api/v1/agent/uploads/cover', {
    headers,
    multipart: {
      file: { name: 'test.png', mimeType: 'image/png', buffer: Buffer.from(png, 'base64') },
    },
  });
  expect(upload.ok()).toBe(true);
  const created = await page.request.post('/api/v1/agent/drafts', {
    headers,
    data: {
      kind: 'cover',
      title: '单曲封面',
      payload: { track_id: track, upload_asset_id: (await upload.json()).asset_id },
    },
  });
  expect(created.ok()).toBe(true);
  const { id, version, preview_digest } = await created.json();
  const draft = '/api/v1/agent/drafts/' + id;
  const applied = await page.request.post(draft + '/accept', {
    headers,
    data: { version, preview_digest, idempotency_key: id },
  });
  expect(applied.ok()).toBe(true);
  try {
    await page.reload();
    await expect(rows).toHaveCount(50);
    await expect(far).toHaveAttribute('data-browse-id', track!);
    await far.scrollIntoViewIfNeeded();
    const custom = far.locator('.ws-art-loaded img');
    await expect(custom).toHaveJSProperty('naturalHeight', 48);
    await expect(custom).not.toHaveAttribute('src', original!);
    const neighbor = rows.nth(38).locator('.ws-art-loaded img');
    await expect(neighbor).toHaveAttribute('src', original!);
    await expect(neighbor).toHaveJSProperty('naturalHeight', 96);
  } finally {
    const reverted = await page.request.post(draft + '/revert', { headers, data: { version } });
    expect(reverted.ok()).toBe(true);
  }
});

test('折叠专辑从首屏补齐百首时保留用户切换的版本', async ({ page }) => {
  await loginLargeLibrary(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const { items } = await (await page.request.get('/api/v1/tracks?q=跨页测试曲&limit=2')).json();
  const [original, copy] = items;
  const edit = `/api/v1/manage/tracks/${copy.id}/metadata`;
  const before = await (await page.request.get(edit)).json();
  const updated = await page.request.put(edit, {
    headers,
    data: {
      version: before.version,
      overrides: { title: original.title, track_number: original.track_number, version: '剪辑版' },
    },
  });
  expect(updated.ok(), await updated.text()).toBeTruthy();
  try {
    await section(page, '专辑');
    await page.getByRole('button', { name: '打开专辑 跨页连续专辑', exact: true }).click();
    const table = page.getByRole('table', { name: '歌曲列表' });
    await expect(table).toHaveAttribute('aria-rowcount', '257');
    const refill = page.waitForRequest((request) => {
      const url = new URL(request.url());
      return (
        url.pathname.endsWith(`/albums/${copy.album_id}/tracks`) &&
        url.searchParams.get('limit') === '100'
      );
    });
    await table.getByRole('button', { name: /剪辑版/ }).click();
    await page.getByRole('menuitem', { name: /原版/ }).click();
    expect(new URL((await refill).url()).searchParams.get('fold_editions')).toBe('1');
    await expect.poll(async () => (await savedQueue(page))?.tracks.length).toBe(100);
    const saved = await savedQueue(page);
    expect(saved.tracks[0].id).toBe(original.id);
    expect(saved.tracks[1].title).toBe('跨页测试曲 003');
    expect(saved.tracks[99].title).toBe('跨页测试曲 101');
    await expect.poll(async () => (await audio(page)).source).toContain(original.id);
  } finally {
    const latest = await (await page.request.get(edit)).json();
    const restored = await page.request.put(edit, {
      headers,
      data: { version: latest.version, overrides: before.overrides },
    });
    expect(restored.ok()).toBeTruthy();
  }
});
