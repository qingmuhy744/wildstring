import { expect } from '@playwright/test';
import { test, login, podcastCatalog, section } from './helpers';

declare global {
  interface Window {
    bench: { frames: number; duplicateWrites: number; longTasks: number };
  }
}

test('playback and large lists', async ({ page }, info) => {
  page.setDefaultTimeout(10000);
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('Performance.enable');
  const metrics = async () =>
    Object.fromEntries(
      (await cdp.send('Performance.getMetrics')).metrics.map((m) => [m.name, m.value]),
    );
  await page.addInitScript(() => {
    window.bench = { frames: 0, duplicateWrites: 0, longTasks: 0 };
    const raf = window.requestAnimationFrame;
    window.requestAnimationFrame = (callback) => {
      window.bench.frames++;
      return raf(callback);
    };
    const save = Storage.prototype.setItem;
    Storage.prototype.setItem = function (key, value) {
      if (this.getItem(key) === value) window.bench.duplicateWrites++;
      save.call(this, key, value);
    };
    new PerformanceObserver((entries) => {
      window.bench.longTasks += entries.getEntries().length;
    }).observe({ type: 'longtask' });
  });
  let requests = 0,
    reports = 0;
  page.on('request', (req) => {
    if (req.url().includes('/api/')) requests++;
    if (req.url().endsWith('/listening')) reports++;
  });
  const results: object[] = [];
  async function sample(scene: string, ms = 2900) {
    await page.waitForTimeout(800);
    await page.evaluate(() => {
      window.bench = { frames: 0, duplicateWrites: 0, longTasks: 0 };
    });
    requests = reports = 0;
    const start = await metrics();
    await page.waitForTimeout(ms);
    const end = await metrics();
    const delta = (name: string) => Math.round((end[name] - start[name]) * 10000) / 10;
    const result = {
      scene,
      ms,
      taskMs: delta('TaskDuration'),
      scriptMs: delta('ScriptDuration'),
      styleMs: delta('RecalcStyleDuration'),
      layoutMs: delta('LayoutDuration'),
      requests,
      reports,
      ...(await page.evaluate(() => ({
        ...window.bench,
        dom: document.getElementsByTagName('*').length,
        transcriptRows: document.querySelectorAll('.transcript-lines:not(.notes-timeline) li')
          .length,
        episodeRows: document.querySelectorAll('.podcast-episode-row').length,
      }))),
    };
    console.log(JSON.stringify(result));
    results.push(result);
    return result;
  }
  const button = (name: string) => page.getByRole('button', { name, exact: true });
  await login(page);
  await sample('idle');
  await button('播放 晴天测试曲').click();
  await sample('mini');
  await button('全屏播放').click();
  const fullscreen = page.getByRole('dialog', { name: '全屏播放' });
  const pause = fullscreen
    .locator('.fullscreen-controls')
    .getByRole('button', { name: '暂停', exact: true });
  await pause.waitFor();
  await sample('music-fullscreen', 3500);
  await pause.click();
  const paused = await sample('paused', 5600);
  expect.soft(paused.duplicateWrites).toBe(0);
  expect.soft(paused.reports).toBe(0);
  await button('收起全屏播放').click();
  await podcastCatalog(page);
  const show = page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).first();
  await show.click();
  await page.locator('.episode-play-btn').first().click();
  await button('全屏播放').click();
  await pause.waitFor();
  await sample('podcast-fullscreen');
  await fullscreen.getByRole('button', { name: '逐字稿', exact: true }).click();
  const lines = Array.from({ length: 2000 }, (_, start) => ({
    start,
    end: start + 1,
    speaker: 'S01',
    text: '欢迎收听合成节目。',
  }));
  await fullscreen.locator('input[type=file]').setInputFiles({
    name: 'segments.json',
    mimeType: 'application/json',
    buffer: Buffer.from(JSON.stringify(lines)),
  });
  await fullscreen.locator('.transcript-lines li').first().waitFor({ state: 'attached' });
  await sample('transcript-2000');
  await pause.click();
  await button('收起全屏播放').click();
  await section(page, '书架');
  await page
    .getByRole('button', { name: /雨夜电台故事集/ })
    .first()
    .click();
  await page
    .getByRole('button', { name: /^(收听|继续收听|继续听)$/ })
    .first()
    .click();
  const book = page.locator('audio[src*="audiobook"]');
  await book.waitFor({ state: 'attached' });
  await book.evaluate(async (el: HTMLAudioElement) => {
    el.currentTime = 0;
    await el.play();
  });
  const detail = await (await page.request.get('/api/v1/podcasts/radio-test/episodes')).json();
  const episodes = Array.from({ length: 500 }, (_, index) => ({
    ...detail.episodes[0],
    id: 'bench-' + index,
    title: '第 ' + index + ' 集',
    episode_number: index,
  }));
  await page.route('**/api/v1/podcasts/radio-test/episodes?*', (route) =>
    route.fulfill({
      json: {
        ...detail,
        total: episodes.length,
        podcast: { ...detail.podcast, total_episodes: episodes.length },
        episodes,
      },
    }),
  );
  // Returning to the tab reopens the show. Wait for its refreshed 500-episode fixture.
  const populated = page.waitForResponse('**/api/v1/podcasts/radio-test/episodes?*');
  await section(page, '播客');
  await populated;
  await expect(page).toHaveURL(/show=radio-test/);
  await page.locator('.podcast-episode-row').first().waitFor();
  const time = () => book.evaluate((el: HTMLAudioElement) => el.currentTime);
  const before = await time();
  await sample('audiobook-list-500');
  expect(await time()).toBeGreaterThan(before + 2);
  expect(await page.locator('.podcast-episode-row').count()).toBeLessThan(500);
  const lastBlock = page.locator('.podcast-episodes-list [data-track-block]').last();
  await lastBlock.scrollIntoViewIfNeeded();
  await expect(lastBlock.locator('.podcast-episode-row').last()).toBeAttached();
  await sample('list-after-scroll', 1200);
  await info.attach('metrics.json', {
    body: JSON.stringify(results, null, 2),
    contentType: 'application/json',
  });
});
