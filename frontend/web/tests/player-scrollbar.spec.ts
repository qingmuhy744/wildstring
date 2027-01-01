import { expect, test } from '@playwright/test';
import { login } from './helpers';

test.use({ launchOptions: { ignoreDefaultArgs: ['--hide-scrollbars'] } });

test('滚动条出现和消失时目录不跳动，浮条保持正文区边距', async ({ page }, info) => {
  await login(page);
  const measure = () =>
    page.evaluate(() => {
      const table = document.querySelector('.track-row')!.getBoundingClientRect();
      const bar = document.querySelector('.player')!.getBoundingClientRect();
      const play = document.querySelector('.player .play-button')!.getBoundingClientRect();
      return {
        width: table.width,
        right: bar.right,
        left: bar.left,
        play: play.x + play.width / 2,
        gutter: innerWidth - document.documentElement.clientWidth,
      };
    });
  const short = await measure();
  expect(short.right).toBe(page.viewportSize()!.width - 12);
  expect(Math.abs(short.play - (short.left + short.right) / 2)).toBeLessThanOrEqual(1);
  await page.evaluate(() => {
    document.body.style.minHeight = '200vh';
  });
  const long = await measure();
  expect(long.right).toBe(short.right - long.gutter);
  expect(long.width).toBeCloseTo(short.width);
  expect(long.play).toBeCloseTo(short.play);
  await page.keyboard.press('Control+k');
  const search = page.getByRole('dialog', { name: '搜索音乐' });
  await expect(search).toBeVisible();
  const locked = await measure();
  expect(locked.width).toBeCloseTo(long.width);
  expect(locked.play).toBeCloseTo(long.play);
  await page.keyboard.press('Escape');
  await expect(search).toBeHidden();
  expect(await measure()).toEqual(long);
  await page.evaluate(() => {
    document.body.style.minHeight = '';
  });
  expect(await measure()).toEqual(short);
  await page.emulateMedia({ colorScheme: 'light' });
  await page.screenshot({ path: info.outputPath('classic-scrollbar-light.png') });
  await page.keyboard.press('Control+k');
  await expect(page.getByRole('dialog', { name: '搜索音乐' })).toBeVisible();
  await page.screenshot({ path: info.outputPath('classic-backdrop-light.png') });
});
