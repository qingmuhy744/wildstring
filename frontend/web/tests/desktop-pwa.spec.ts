import { expect } from '@playwright/test';
import { login, personalSettings, test } from './helpers';

test('桌面应用清单和本机图标完整，缓存仅包含页面资源', async ({ page }) => {
  await page.goto('/');
  const manifest = await page.locator('link[rel=manifest]').getAttribute('href');
  const response = await page.request.get(manifest!);
  expect(response.headers()['content-type']).toContain('application/manifest+json');
  const data = await response.json();
  expect(data).toMatchObject({
    id: '/',
    scope: '/',
    start_url: '/',
    display: 'standalone',
    name: '撒野 WildString',
  });
  expect(data.icons).toEqual(
    expect.arrayContaining([
      expect.objectContaining({ sizes: '192x192' }),
      expect.objectContaining({ sizes: '512x512' }),
      expect.objectContaining({ purpose: 'maskable' }),
    ]),
  );
  const touch = await page.locator('link[rel=apple-touch-icon]').getAttribute('href');
  const icons = [...data.icons, { src: touch, sizes: '180x180' }];
  const sizes = await page.evaluate(
    async (urls: string[]) =>
      Promise.all(
        urls.map(async (url) => {
          const image = new Image();
          image.src = url;
          await image.decode();
          return image.naturalWidth + 'x' + image.naturalHeight;
        }),
      ),
    icons.map((icon) => icon.src),
  );
  expect(sizes).toEqual(icons.map((icon) => icon.sizes));
  const cached = await page.evaluate(async () => {
    await navigator.serviceWorker.ready;
    const key = (await caches.keys()).find((name) => name.startsWith('wildstring-shell-'))!;
    return (await (await caches.open(key)).keys()).map((request) => new URL(request.url).pathname);
  });
  expect(cached).toEqual(expect.arrayContaining([manifest, ...icons.map((icon) => icon.src)]));
  expect(cached.some((path) => path.startsWith('/api/') || path.startsWith('/oauth/'))).toBe(false);
});

test('安装操作需要用户点击，取消后可再试，安装完成后隐藏按钮', async ({ page }) => {
  await login(page);
  async function offer(outcome: string) {
    return page.evaluate((outcome) => {
      const event = Object.assign(new Event('beforeinstallprompt', { cancelable: true }), {
        prompt: async () => {
          document.body.dataset.prompted = outcome;
        },
        userChoice: Promise.resolve({ outcome }),
      });
      window.dispatchEvent(event);
      return event.defaultPrevented;
    }, outcome);
  }
  expect(await offer('dismissed')).toBe(true);
  await personalSettings(page, 'about');
  const install = page.getByRole('button', { name: '安装撒野' });
  await expect(install).toBeVisible();
  expect(await page.locator('body').getAttribute('data-prompted')).toBeNull();
  await install.click();
  await expect(page.locator('body')).toHaveAttribute('data-prompted', 'dismissed');
  await expect(install).toBeHidden();
  await offer('accepted');
  await install.click();
  await expect(page.locator('body')).toHaveAttribute('data-prompted', 'accepted');
  await expect(install).toBeHidden();
  await expect(page.getByRole('region', { name: '桌面应用' })).toContainText('已安装');
});
