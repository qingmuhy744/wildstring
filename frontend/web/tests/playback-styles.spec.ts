import { expect, test } from '@playwright/test';
import { audio, captureThemes, login, section } from './helpers';

for (const reducedMotion of ['no-preference', 'reduce'] as const) {
  test(`全屏进退每帧保持不透明，收起后回到原按钮（${reducedMotion}）`, async ({ page }) => {
    await page.emulateMedia({ reducedMotion });
    await login(page);
    await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    const entry = page.getByRole('button', { name: '全屏播放', exact: true });
    await entry.focus();
    const frames = await entry.evaluate(async (button: HTMLButtonElement) => {
      const samples = [];
      button.click();
      let stable = 0;
      while (true) {
        const time = await new Promise<number>((resolve) => requestAnimationFrame(resolve));
        const panel = document.querySelector<HTMLElement>('.fullscreen-player');
        if (!panel) break;
        const { top, left, width } = panel.getBoundingClientRect();
        const { backgroundColor, opacity } = getComputedStyle(panel);
        samples.push({
          time,
          top,
          exiting: panel.inert,
          opaque: opacity === '1' && backgroundColor.startsWith('rgb('),
          covers: left === 0 && width === innerWidth && panel.offsetHeight === innerHeight,
        });
        if (top === 0 && ++stable === 3)
          panel.querySelector<HTMLButtonElement>('.collapse-player')!.click();
      }
      return samples;
    });
    expect(frames.filter((f) => !f.opaque || !f.covers)).toEqual([]);
    const entering = frames.filter((f) => !f.exiting).map((f) => f.top);
    const exiting = frames.filter((f) => f.exiting).map((f) => f.top);
    expect(entering.slice(-3)).toEqual([0, 0, 0]);
    if (reducedMotion === 'reduce') {
      expect(entering.every((top) => top === 0)).toBe(true);
      expect(exiting).toEqual([]);
    } else {
      expect(entering[0]).toBeGreaterThan(0);
      expect(entering).toEqual([...entering].sort((a, b) => b - a));
      expect(exiting.at(-1)).toBeGreaterThan(0);
      expect(exiting).toEqual([...exiting].sort((a, b) => a - b));
    }
    await expect(entry).toBeFocused();
  });
}

test('静态封面与歌词共用音频，主题和布局切换保留播放进度', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  let streams = 0;
  page.on('request', (request) => {
    if (request.method() === 'GET' && new URL(request.url()).pathname.endsWith('/stream'))
      streams++;
  });
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.3);
  const element = await page.locator('audio').elementHandle();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
  const visual = dialog.locator('.playback-visual');
  await expect(visual).toBeVisible();
  expect(await visual.evaluate((el) => el.getAnimations({ subtree: true }).length)).toBe(0);
  await dialog.getByRole('button', { name: '暂停', exact: true }).click();
  const paused = await audio(page);
  const reads = streams;
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    const cover = (await visual.boundingBox())!;
    expect(Math.abs(cover.width - cover.height)).toBeLessThan(1);
    await expect(dialog.locator('.play-button .playback-glyph')).toHaveCSS('width', '25px');
    await page.screenshot({
      path: info.outputPath('player-' + theme + '.png'),
      animations: 'disabled',
    });
  }
  expect(await element!.evaluate((node) => node === document.querySelector('audio'))).toBe(true);
  await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
  await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
  await expect(dialog.getByRole('list', { name: '歌词', exact: true })).toBeVisible();
  expect(await audio(page)).toEqual(paused);
  expect(streams).toBe(reads);

  await page.setViewportSize({ width: 900, height: 720 });
  await captureThemes(page, dialog, info, 'player-narrow');
  const credits = dialog.locator('.fullscreen-subtitles').getByRole('button');
  await expect(credits).toHaveText(['撒野测试', '客席测试', '合成测试专辑']);
  expect(
    await credits.evaluateAll((links) => links.map((el) => el.scrollWidth - el.clientWidth)),
  ).toEqual([0, 0, 0]);

  for (const viewport of [
    { width: 320, height: 640 },
    { width: 740, height: 390 },
    { width: 900, height: 410 },
  ]) {
    await page.setViewportSize(viewport);
    const controls = [
      dialog.getByRole('button', { name: '播放', exact: true }),
      dialog.getByLabel('播放进度'),
    ];
    if (
      (await dialog
        .getByRole('button', { name: '显示歌词', exact: true })
        .getAttribute('aria-pressed')) === 'true'
    )
      await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
    for (const control of controls) {
      await expect(control).toBeVisible();
      const bounds = await control.boundingBox();
      expect(bounds!.x).toBeGreaterThanOrEqual(0);
      expect(bounds!.y).toBeGreaterThanOrEqual(0);
      expect(bounds!.x + bounds!.width).toBeLessThanOrEqual(viewport.width + 1);
      expect(bounds!.y + bounds!.height).toBeLessThanOrEqual(viewport.height + 1);
    }
    if (viewport.width > viewport.height) {
      const visual = (await dialog.locator('.playback-visual').boundingBox())!;
      const transport = (await dialog.locator('.transport').boundingBox())!;
      expect(visual.width).toBeGreaterThan(viewport.height * 0.55);
      expect(visual.x + visual.width).toBeLessThan(transport.x);
      await page.screenshot({
        path: `../../artifacts/player-landscape-${info.project.name}-${viewport.width}.png`,
      });
      await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
      await expect(dialog.getByRole('list', { name: '歌词', exact: true })).toBeVisible();
      await expect(dialog.getByRole('button', { name: '播放', exact: true })).toBeVisible();
    }
  }
});

test('长曲名、艺人和专辑仍留在封面下方，歌词和播放控件不被挤出', async ({ page }) => {
  // Measure the track change independently of the fullscreen entrance.
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const title = 'Concert Broadcast 现场录音 第四乐章 · '.repeat(8).trim();
  await page.route('**/api/v1/tracks?*', async (route) => {
    const response = await route.fetch();
    const body = await response.json();
    Object.assign(body.items[0], {
      title,
      album: 'Historical'.repeat(20),
      artists: ['演奏者'.repeat(28), 'Chamber'.repeat(15), '合唱团', '客席测试'],
    });
    Object.assign(body.items[1], {
      artists: ['撒野测试', '客席测试'],
      album: 'Archive'.repeat(40),
    });
    await route.fulfill({ response, json: body });
  });
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await page.setViewportSize({ width: 900, height: 720 });
  const more = page.getByRole('button', { name: '查看另外 3 位艺人' });
  await more.click();
  await expect(
    page.locator('.player').getByRole('button', { name: '客席测试', exact: true }),
  ).toBeInViewport();
  await page.keyboard.press('Escape');
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const player = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await expect(player.getByRole('heading', { name: title })).toBeVisible();
  for (const [width, height] of [
    [1360, 900],
    [900, 720],
    [1050, 560],
  ]) {
    await page.setViewportSize({ width, height });
    const [meta, lyrics, controls, heading, favorite] = await Promise.all([
      player.locator('.fullscreen-metadata').boundingBox(),
      player.locator('.fullscreen-lyrics').boundingBox(),
      player.locator('.fullscreen-controls').boundingBox(),
      player.getByRole('heading', { name: title }).boundingBox(),
      player.locator('.favorite-button').boundingBox(),
    ]);
    expect(heading!.x + heading!.width).toBeLessThan(favorite!.x);
    expect(meta!.y + meta!.height).toBeLessThanOrEqual(controls!.y);
    expect(meta!.x + meta!.width).toBeLessThan(lyrics!.x);
    await expect(player.locator('.fullscreen-subtitles')).toBeInViewport({ ratio: 1 });
    expect(
      await player
        .locator('.fullscreen-metadata')
        .evaluate((el) => el.scrollWidth - el.clientWidth),
    ).toBeLessThanOrEqual(1);
  }
  await player.getByRole('button', { name: '查看另外 3 位艺人' }).click();
  await expect(player.getByRole('button', { name: '合唱团' })).toBeInViewport();
  await page.keyboard.press('Escape');
  await expect(player).toBeVisible();
  await expect(player.getByRole('button', { name: '合唱团' })).toBeHidden();

  await page.setViewportSize({ width: 1360, height: 900 });
  const cover = player.locator('.playback-visual');
  const original = await cover.boundingBox();
  await player.getByRole('button', { name: '下一首', exact: true }).click();
  await expect(player.locator('h1')).not.toHaveText(title);
  await expect(cover).toBeVisible();
  expect(await cover.boundingBox()).toEqual(original);
  await page.keyboard.press('Escape');
  await expect(player).toBeHidden();
  await page.setViewportSize({ width: 900, height: 720 });
  const links = page.locator('.player').getByRole('button', { name: /^查看(艺人|所属专辑) / });
  await expect(links).toHaveCount(3);
  const widths = await links.evaluateAll((nodes) =>
    nodes.map((el) => el.getBoundingClientRect().width),
  );
  expect(Math.min(...widths)).toBeGreaterThanOrEqual(28);
});

test('全屏上推中途收起再立即展开，沿当前位置反向，不重建舞台或移动主键', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'no-preference' });
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  const entry = page.locator('.player .playing-art');
  await entry.focus();
  const frames = await entry.evaluate(async (button: HTMLButtonElement) => {
    const samples = [];
    let phase = 0,
      pivot = 0;
    button.click();
    for (let i = 0; i < 60; i++) {
      const time = await new Promise<number>((done) => requestAnimationFrame(done));
      const panel = document.querySelector<HTMLElement>('.fullscreen-player')!;
      const { top } = panel.getBoundingClientRect();
      const play = panel.querySelector('.play-button')!.getBoundingClientRect();
      samples.push({
        time,
        phase,
        top,
        x: play.left,
        width: play.width,
        height: play.height,
        delta: play.top - top,
        unique: document.querySelectorAll('.fullscreen-player').length,
      });
      if (phase === 0 && top > 0 && top < innerHeight * 0.75) {
        pivot = top;
        phase++;
        panel.querySelector<HTMLButtonElement>('.collapse-player')!.click();
      } else if (phase === 1 && panel.inert && top > pivot) {
        phase++;
        button.click();
      } else if (phase === 2 && samples.slice(-3).every((frame) => frame.top === 0)) break;
    }
    return samples;
  });
  const opening = frames.filter((frame) => frame.phase === 0);
  const closing = frames.filter((frame) => frame.phase === 1);
  const reopening = frames.filter((frame) => frame.phase === 2);
  expect(closing.length, JSON.stringify(frames)).toBeGreaterThan(0);
  expect(reopening.length, JSON.stringify(frames)).toBeGreaterThan(2);
  expect(closing.at(-1)!.top).toBeGreaterThan(opening.at(-1)!.top);
  expect(Math.max(...reopening.map((f) => f.top))).toBeLessThan(page.viewportSize()!.height);
  expect(reopening.slice(-3).map((f) => f.top)).toEqual([0, 0, 0]);
  expect(
    frames.filter(
      (f) =>
        f.unique !== 1 ||
        Math.abs(f.width - 54) > 0.5 ||
        Math.abs(f.height - 54) > 0.5 ||
        f.x !== frames[0].x ||
        Math.abs(f.delta - frames[0].delta) > 1,
    ),
  ).toEqual([]);
  await page.keyboard.press('Escape');
  await expect(entry).toBeFocused();
});

for (const reducedMotion of ['no-preference', 'reduce'] as const) {
  test(`歌词开合只平移播放列，中断后回到原位（${reducedMotion}）`, async ({ page }) => {
    await page.emulateMedia({ reducedMotion });
    await login(page);
    await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    await page.getByRole('button', { name: '全屏播放', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
    const toggle = dialog.getByRole('button', { name: '显示歌词', exact: true });
    await toggle.focus();
    await expect.poll(async () => (await dialog.boundingBox())?.y).toBe(0);
    const frames = await toggle.evaluate(async (button: HTMLButtonElement, reduced) => {
      const cover = document.querySelector('.playback-visual')!;
      const play = document.querySelector('.fullscreen-controls .play-button')!;
      const sample = () => {
        const lyrics = document.querySelector('.fullscreen-lyrics');
        const { left, top, width, height } = cover.getBoundingClientRect();
        const { x, y } = play.getBoundingClientRect();
        return {
          time: performance.now(),
          left,
          top,
          width,
          height,
          x,
          y,
          opacity: lyrics ? Number(getComputedStyle(lyrics).opacity) : null,
          lyricsX: lyrics?.getBoundingClientRect().left,
        };
      };
      const initial = sample();
      async function toggle(interrupt = false) {
        const samples = [];
        button.click();
        let start = performance.now();
        while (performance.now() - start < 400 || samples.length < 3) {
          await new Promise(requestAnimationFrame);
          const frame = sample();
          samples.push(frame);
          if (interrupt && frame.left > initial.left + 10) {
            interrupt = false;
            button.click();
            start = performance.now();
          }
        }
        return samples;
      }
      const close = await toggle();
      const open = await toggle();
      const reverse = reduced ? [] : await toggle(true);
      return { initial, close, open, reverse };
    }, reducedMotion === 'reduce');
    const { initial, close, open, reverse } = frames;
    const all = [...close, ...open, ...reverse];
    expect(
      all.filter((frame) =>
        (['top', 'width', 'height', 'x', 'y'] as const).some(
          (key) => Math.abs(frame[key] - initial[key]) > 0.5,
        ),
      ),
    ).toEqual([]);
    const center = close.at(-1)!.left;
    expect(center + initial.width / 2).toBeCloseTo(page.viewportSize()!.width / 2);
    expect(close.slice(-3).every((f) => f.left === center && f.opacity === null)).toBe(true);
    expect(open.slice(-3).every((f) => f.left === initial.left && f.opacity === 1)).toBe(true);
    if (reducedMotion === 'reduce') {
      expect(close.every((f) => f.left === center && f.opacity === null)).toBe(true);
      expect(open.every((f) => f.left === initial.left && f.opacity === 1)).toBe(true);
    } else {
      for (const samples of [close, open]) {
        expect(
          samples.some((f) => f.left > initial.left && f.left < center),
          JSON.stringify(samples),
        ).toBe(true);
        expect(samples.some((f) => f.opacity && f.opacity < 1)).toBe(true);
        const direction = samples === close ? 1 : -1;
        expect(
          samples.filter((f, i) => i && direction * (f.left - samples[i - 1].left) < -0.5),
        ).toEqual([]);
      }
      expect(open[0].lyricsX! - initial.lyricsX!).toBeCloseTo(16, 0);
      const peak = Math.max(...reverse.map((f) => f.left));
      expect(peak).toBeGreaterThan(initial.left);
      expect(peak).toBeLessThan(center);
      expect(reverse.slice(-3).every((f) => f.left === initial.left && f.opacity === 1)).toBe(true);
    }
    await expect(toggle).toBeFocused();
  });

  test(`切歌时两处封面等新图解码后再替换（${reducedMotion}）`, async ({ page }) => {
    await page.emulateMedia({ reducedMotion });
    await page.route('**/api/v1/tracks?*', async (route) => {
      const response = await route.fetch();
      const json = await response.json();
      json.items[1].cover_id = 'next-cover';
      await route.fulfill({ response, json });
    });
    await page.route('**/covers/next-cover?size=*', (route) =>
      route.fulfill({
        contentType: 'image/svg+xml',
        body: '<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64"><rect width="64" height="64" fill="blue"/></svg>',
      }),
    );
    await login(page);
    await page.getByRole('button', { name: '播放全部', exact: true }).click();
    await page.getByRole('button', { name: '全屏播放', exact: true }).click();
    const slots = page.locator('.playing-art .ws-art, .fullscreen-cover .ws-art');
    const backdrop = page.locator('canvas.artwork-backdrop');
    const pixel = () =>
      backdrop.evaluate((canvas: HTMLCanvasElement) => [
        ...canvas.getContext('2d')!.getImageData(24, 24, 1, 1).data,
      ]);
    await expect(slots.locator('img')).toHaveCount(2);
    await expect(slots).toHaveClass([/ws-art-loaded/, /ws-art-loaded/]);
    const initialPixel = await pixel();
    expect(initialPixel[3]).toBe(255);
    await page.evaluate(() => {
      const decode = HTMLImageElement.prototype.decode;
      HTMLImageElement.prototype.decode = async function () {
        await decode.call(this);
        this.dataset.decoded = '';
        await new Promise((resolve) =>
          window.addEventListener('release-decode', resolve, { once: true }),
        );
      };
    });
    await page.getByRole('dialog').getByRole('button', { name: '下一首', exact: true }).click();
    await expect(slots.locator('img[data-decoded]')).toHaveCount(2, { timeout: 3000 });
    expect(await pixel()).toEqual(initialPixel);
    const frames = await slots.evaluateAll(async (slots) => {
      const sample = () =>
        slots.map((slot) =>
          [...slot.querySelectorAll('img')].map((image) => Number(getComputedStyle(image).opacity)),
        );
      const frames = [sample()];
      window.dispatchEvent(new Event('release-decode'));
      const start = performance.now();
      while (performance.now() - start < 300) {
        await new Promise(requestAnimationFrame);
        frames.push(sample());
      }
      return frames;
    });
    expect(frames[0]).toEqual([
      [1, 0],
      [1, 0],
    ]);
    expect(frames.at(-1)).toEqual([[1], [1]]);
    for (const i of [0, 1]) {
      const layers = frames.map((frame) => frame[i]);
      expect(layers.every(([base]) => base === 1)).toBe(true);
      expect(layers.some(([, top]) => top > 0 && top < 1)).toBe(reducedMotion !== 'reduce');
    }
    await expect(slots.locator('img[src*="next-cover"]')).toHaveCount(2);

    // Interrupt a pending decode. Its late completion must not replace the active image.
    const player = page.getByRole('dialog', { name: '全屏播放', exact: true });
    await player.getByRole('button', { name: '上一首', exact: true }).click();
    await expect(slots.locator('img[data-decoded]')).toHaveCount(4);
    await player.getByRole('button', { name: '下一首', exact: true }).click();
    await expect(slots.locator('img')).toHaveCount(2);
    await page.evaluate(() => window.dispatchEvent(new Event('release-decode')));
    await expect(slots.locator('img[src*="next-cover"]')).toHaveCount(2);
    expect(await pixel()).toEqual([0, 0, 255, 255]);
  });
}

test('专辑封面首次加载淡入，已有图片直接显示', async ({ page }) => {
  await login(page);
  let release!: () => void;
  const pending = new Promise<void>((resolve) => (release = resolve));
  await page.route('**/covers/*?size=320', async (route) => {
    await pending;
    await route.continue();
  });
  await section(page, '专辑');
  const image = page.locator('.album-card .ws-art img').first();
  await expect(image).toHaveCSS('opacity', '0');
  await expect(image).toHaveCSS('transition-duration', '0.16s');
  release();
  await expect(image).toHaveCSS('opacity', '1');
  await page.unroute('**/covers/*?size=320');
  await image.evaluate((node) => {
    // Keep the decoded resource alive across navigation.
    const copy = node.cloneNode() as HTMLImageElement;
    copy.hidden = true;
    document.body.append(copy);
    return copy.decode();
  });
  await section(page, '歌曲');
  await section(page, '专辑');
  await expect(image).toHaveCSS('opacity', '1');
  await expect(image).toHaveCSS('transition-duration', '0s');
});
