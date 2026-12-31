import { expect, test } from '@playwright/test';
import { login } from './helpers';

test('全屏播放控件对齐、模式图标易点击，空白点击不收起歌词', async ({ page }, info) => {
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const player = page.getByRole('dialog', { name: '全屏播放', exact: true });
  const mode = player.getByRole('button', { name: /播放模式：/ });
  await mode.click();
  await mode.click();
  await mode.click();
  await expect(mode).toHaveAttribute('aria-label', '播放模式：随机播放');
  const bounds = (await mode.boundingBox())!;
  expect(bounds.width).toBeGreaterThanOrEqual(44);
  expect(bounds.height).toBeGreaterThanOrEqual(44);
  const icon = (await mode.locator('svg').boundingBox())!;
  expect(icon.width).toBeGreaterThanOrEqual(20);
  expect(icon.height).toBeGreaterThanOrEqual(20);
  expect(icon.width).toBeLessThanOrEqual(22);
  expect(icon.height).toBeLessThanOrEqual(22);
  const blank = (await player.locator('.lyric-scroll').boundingBox())!;
  await page.mouse.click(blank.x + 2, blank.y + 2);
  await expect(player.getByRole('list', { name: '歌词', exact: true })).toBeVisible();
  await page.mouse.move(1, 1);
  await page.screenshot({ path: `../../artifacts/fullscreen-controls-${info.project.name}.png` });
});

test('进度条只在拖动期间变粗，浮标跟手，取消不改变进度', async ({ page }, info) => {
  await login(page);
  await page.route('**/api/v1/tracks/*/lyrics', (route) =>
    route.fulfill({
      json: {
        kind: 'synced',
        source: 'fixture',
        lines: [
          {
            time_ms: 0,
            text: '海岸线在远处亮起',
            translation: 'The coastline lights up in the distance',
          },
          {
            time_ms: 3000,
            text: '我们听见松林的回声',
            translation: 'An echo rolls through the pines',
          },
          {
            time_ms: 6000,
            text: '把晚风收进一封信',
            translation: 'Fold the evening breeze into a letter',
          },
          {
            time_ms: 9000,
            text: '寄给山另一侧的你',
            translation: 'And send it across the mountain',
          },
        ],
      },
    }),
  );
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const player = page.locator('.fullscreen-player');
  await player.getByRole('button', { name: '暂停', exact: true }).click();
  const seek = player.locator('.seek-track input');
  await expect(seek).toHaveCSS('background-size', '100% 5px');
  const lines = player.locator('.lyric-line');
  await lines.first().hover();
  await expect(lines.first()).toHaveCSS('opacity', '1');
  await expect(lines.nth(1)).toHaveCSS('opacity', '0.72');
  await expect(lines.nth(2)).toHaveCSS('opacity', '0.5');
  await expect(lines.first()).toHaveCSS('transform', 'matrix(1.06, 0, 0, 1.06, 0, 0)');
  await expect(player.locator('.fullscreen-cover')).toHaveCSS(
    'transform',
    'matrix(0.94, 0, 0, 0.94, 0, 0)',
  );
  await expect(page.locator('[data-sonner-toast]')).toHaveCount(0);
  const position = await seek.inputValue();
  for (const width of [1360, 840]) {
    await page.setViewportSize({ width, height: 900 });
    const bounds = (await seek.boundingBox())!;
    const x = bounds.x + bounds.width * 0.7;
    await page.mouse.move(x, bounds.y + bounds.height / 2);
    await page.mouse.down();
    await expect(seek).toHaveCSS('background-size', '100% 11px');
    const preview = player.locator('.seek-preview');
    const label = (await preview.boundingBox())!;
    expect(Math.abs(label.x + label.width / 2 - x)).toBeLessThan(6);
    for (const colorScheme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme);
      await page.screenshot({
        path: info.outputPath(`lyrics-${width}-${colorScheme}.png`),
        animations: 'disabled',
      });
    }
    await seek.dispatchEvent('pointercancel');
    await page.mouse.up();
    await expect(preview).toHaveCount(0);
    await expect(seek).toHaveValue(position);
    await expect(seek).toHaveCSS('background-size', '100% 5px');
  }
});

test('窄桌面队列遮住侧栏，删除时后排连续上移，标题和播放键不动', async ({ page }) => {
  await page.setViewportSize({ width: 820, height: 720 });
  await page.emulateMedia({ reducedMotion: 'no-preference' });
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await page.locator('.player').getByRole('button', { name: '暂停', exact: true }).click();
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '将 晴天测试曲 加入队列', exact: true }).click();
  await page.locator('.player').getByRole('button', { name: '播放队列', exact: true }).click();
  const panel = page.locator('.queue-panel');
  await expect(panel).toBeInViewport({ ratio: 1 });
  expect(
    await page.evaluate(() =>
      document.elementFromPoint(50, 100)?.classList.contains('queue-dismiss-scrim'),
    ),
  ).toBe(true);
  const samples = await panel.evaluate(async (node) => {
    const moved = node.querySelector('li:last-child')!;
    const title = node.querySelector('.queue-heading')!;
    const play = document.querySelector('.player .play-button')!;
    const sample = () => ({
      top: moved.getBoundingClientRect().top,
      title: title.getBoundingClientRect().top,
      play: play.getBoundingClientRect().top,
    });
    const frames = [sample()];
    node.querySelector<HTMLButtonElement>('li:nth-child(2)>button:last-child')!.click();
    for (let i = 0; i < 20; i++) {
      await new Promise(requestAnimationFrame);
      frames.push(sample());
    }
    return frames;
  });
  const positions = samples.map((f) => f.top);
  expect(new Set(positions).size, JSON.stringify(samples)).toBeGreaterThan(2);
  expect(positions).toEqual([...positions].sort((a, b) => b - a));
  expect(new Set(positions.slice(-3)).size).toBe(1);
  expect(samples.every((f) => f.title === samples[0].title && f.play === samples[0].play)).toBe(
    true,
  );
  await page.mouse.click(50, 100);
  await expect(panel).toHaveCount(0);
});

test('390px 播放栏完整显示两位短署名，保留独立点击区域', async ({ page }) => {
  await login(page);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  const names = page.locator('.player .player-artists button');
  await expect(names).toHaveText(['撒野测试', '客席测试']);
  const widths = await names.evaluateAll((nodes) =>
    nodes.map((el) => [el.clientWidth, el.scrollWidth]),
  );
  for (const [visible, content] of widths) {
    expect(visible).toBeGreaterThanOrEqual(28);
    expect(visible).toBeGreaterThanOrEqual(content);
  }
});
