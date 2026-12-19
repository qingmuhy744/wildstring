import { expect, type Page } from '@playwright/test';
export async function evidence(page: Page, name: string) {
  if (!process.env.ALPHA20_EVIDENCE) return;
  for (const [width, height] of [
    [1360, 900],
    [900, 720],
  ]) {
    await page.setViewportSize({ width, height });
    for (const colorScheme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme);
      await page.evaluate(() => document.fonts.ready);
      await page.screenshot({
        path: '../../artifacts/alpha20/web/' + name + '-' + width + '-' + colorScheme + '.png',
        animations: 'disabled',
      });
      expect(
        await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
      ).toBeTruthy();
    }
  }
}
