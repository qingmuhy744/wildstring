import { expect, test, type Page } from '@playwright/test';
import { resolve } from 'node:path';
import { audio, login, podcastCatalog } from './helpers';

test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', 'Use make test-podcast-web.');
test.use({ launchOptions: { ignoreDefaultArgs: ['--hide-scrollbars'] } });

test('节目封面失效时保留图标和节目入口，可从菜单原位重试', async ({ page }) => {
  await page.setViewportSize({ width: 935, height: 746 });
  await login(page);
  const cover = '/api/v1/podcasts/missing/cover';
  await page.route('**/api/v1/podcasts?followed=true', async (route) => {
    const response = await route.fetch();
    const shows = await response.json();
    for (const show of shows) if (show.id === 'radio-test') show.cover_url = cover;
    await route.fulfill({ response, json: shows });
  });
  let attempts = 0;
  await page.route(
    (url) => url.pathname === cover,
    (route) => {
      if (++attempts <= 2) return route.fulfill({ status: 502 });
      return route.fulfill({
        path: resolve(import.meta.dirname, '../../../tests/fixtures/audio/cover.png'),
      });
    },
  );
  const failed = page.waitForResponse(
    (r) => new URL(r.url()).pathname === cover && r.status() === 502,
  );
  await podcastCatalog(page);
  await failed;
  const card = page.locator('.podcast-card').filter({ hasText: '午后广播测试' });
  const icon = card.locator('.podcast-card-cover > .ws-art-podcast');
  await expect(icon).toBeVisible();
  const trigger = card.locator('.podcast-card-menu-btn');
  const retry = async () => {
    const before = await page.evaluate(() => scrollY);
    await trigger.click();
    const menu = page.locator('.podcast-context-menu');
    await expect(menu).toBeVisible();
    const player = await page.locator('.player').boundingBox();
    expect(
      await menu.evaluate((popup) => popup.getBoundingClientRect().bottom),
    ).toBeLessThanOrEqual(player!.y);
    await menu.getByRole('menuitem', { name: '重新加载封面' }).click();
    await expect(trigger).toBeFocused();
    expect(await page.evaluate(() => scrollY)).toBe(before);
  };
  await retry();
  await expect(page.getByText(/午后广播测试.*封面仍无法加载/)).toBeVisible();
  await retry();
  const image = card.locator('.podcast-card-cover img');
  await expect(image).toBeVisible();
  await expect(image).not.toHaveJSProperty('naturalWidth', 0);
  await expect(icon).toBeHidden();
  expect(attempts).toBe(3);
  await card.click();
  await expect(page.locator('.podcast-meta-info h1')).toHaveText('午后广播测试');
});

test('有滚动条时开关节目菜单保持网格边缘和滚动位置', async ({ page }) => {
  await login(page);
  await page.route('**/api/v1/podcasts?followed=true', async (route) => {
    const response = await route.fetch();
    const [show] = await response.json();
    const shows = Array.from({ length: 24 }, (_, i) => ({
      ...show,
      id: `radio-${i}`,
      title: `测试节目 ${i}`,
      cover_url: '',
    }));
    await route.fulfill({ response, json: shows });
  });
  await podcastCatalog(page);
  const trigger = page.locator('.podcast-card-menu-btn').nth(12);
  await trigger.evaluate((button) => button.scrollIntoView({ block: 'center' }));
  expect(
    await page.evaluate(() => innerWidth - document.documentElement.clientWidth),
  ).toBeGreaterThan(0);
  const measure = () =>
    page.locator('.podcasts-grid').evaluate((grid) => {
      const { left, right } = grid.getBoundingClientRect();
      return { left, right, scrollY };
    });
  const before = await measure();
  expect(before.scrollY).toBeGreaterThan(0);
  await trigger.click();
  const menu = page.getByRole('menu', { name: '测试节目 12的节目操作' });
  await expect(menu).toBeVisible();
  expect(await measure()).toEqual(before);
  await page.keyboard.press('Escape');
  await expect(menu).toBeHidden();
  expect(await measure()).toEqual(before);
});

async function show(page: Page) {
  await login(page);
  const path = '/api/v1/podcasts/episodes/radio-6/progress';
  const old = await (await page.request.get(path)).json();
  const saved = await page.request.put(path, {
    headers: { 'X-Wildstring-Client': 'web' },
    data: {
      session_id: crypto.randomUUID(),
      device_id: 'presentation-fixture',
      base_version: old.version,
      sequence: 1,
      position_seconds: 0,
      duration_seconds: 25,
      event: 'play',
      intent: 'restart',
    },
  });
  expect(saved.ok()).toBeTruthy();
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
}

test('待播三态保留单集与下一行的边界', async ({ page }, info) => {
  await show(page);
  for (const dark of [false, true]) {
    await page.evaluate((value) => {
      document.documentElement.dataset.theme = value ? 'dark' : 'light';
    }, dark);
    const row = page.locator('.podcast-episode-row').first();
    await row.scrollIntoViewIfNeeded();
    const button = row.locator('.episode-queue-btn');
    const before = await row.boundingBox();
    const following = await page.locator('.podcast-episode-row').nth(1).boundingBox();
    for (let state = 0; state < 3; state++) {
      if (state === 1) await button.click();
      if (state === 2) {
        await row.locator('.episode-play-btn').click();
        await expect.poll(async () => (await audio(page)).paused).toBe(false);
        await expect(button).toBeDisabled();
      }
      const bounds = await row.boundingBox();
      const next = await page.locator('.podcast-episode-row').nth(1).boundingBox();
      expect(bounds?.height).toBeCloseTo(before!.height, 1);
      expect(next!.y - bounds!.y).toBeCloseTo(following!.y - before!.y, 1);
      await page.screenshot({ path: info.outputPath(`queue-${dark}-${state}.png`) });
    }
    await page.getByRole('button', { name: '暂停', exact: true }).click();
    // Reopen the page with a fresh player for the second theme, without changing the account's data.
    if (!dark) {
      await page.reload();
      await podcastCatalog(page);
      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    }
  }
});

for (const reduced of [false, true]) {
  test(`播放按钮逐帧稳定并遵守减少动态效果 ${reduced}`, async ({ page }, info) => {
    await page.emulateMedia({ reducedMotion: reduced ? 'reduce' : 'no-preference' });
    await show(page);
    await page.locator('.episode-play-btn').first().click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    const button = page.getByRole('button', { name: '暂停', exact: true });
    await expect
      .poll(() =>
        button.locator('.glyph-pause').evaluate((node) => Number(getComputedStyle(node).opacity)),
      )
      .toBe(1);
    await expect(button.locator('.playback-glyph .ws-spinner')).toHaveCSS('animation-name', 'none');
    const samples = await button.evaluate(async (element) => {
      const glyph = element.querySelector('.playback-glyph')!;
      const frames: {
        time: number;
        edges: number[];
        play: number;
        pause: number;
        state: string;
      }[] = [];
      const started = performance.now();
      (element as HTMLButtonElement).click();
      await new Promise<void>((resolve) => {
        function sample(now: number) {
          const r = element.getBoundingClientRect();
          frames.push({
            time: now - started,
            edges: [r.left, r.top, r.right, r.bottom],
            play: Number(getComputedStyle(glyph.querySelector('.glyph-play')!).opacity),
            pause: Number(getComputedStyle(glyph.querySelector('.glyph-pause')!).opacity),
            state: glyph.getAttribute('data-state')!,
          });
          if (now - started < 500) requestAnimationFrame(sample);
          else resolve();
        }
        requestAnimationFrame(sample);
      });
      return frames;
    });
    expect(samples.length).toBeGreaterThan(5);
    for (const frame of samples) expect(frame.edges).toEqual(samples[0].edges);
    const target = samples.filter((frame) => frame.state === 'play');
    expect(target.length).toBeGreaterThan(0);
    if (reduced) expect(target.every((frame) => frame.play === 1 && frame.pause === 0)).toBe(true);
    else
      expect(target.filter((frame) => frame.play > 0 && frame.play < 1).length).toBeGreaterThan(3);
    expect(
      samples
        .filter((frame) => frame.time > 350)
        .every((frame) => frame.play === 1 && frame.pause === 0),
    ).toBe(true);
    await info.attach('transport-frames', {
      body: JSON.stringify(samples),
      contentType: 'application/json',
    });
    await page.screenshot({ path: info.outputPath(`transport-reduced-${reduced}.png`) });
  });
}
