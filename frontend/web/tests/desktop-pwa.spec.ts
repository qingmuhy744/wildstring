import { expect } from '@playwright/test';
import { login, personalSettings, section, test } from './helpers';

test('桌面应用清单和本机图标完整，缓存仅包含页面资源', async ({ page }) => {
  // Simulate a previous install without starting this build's service worker.
  await page.goto('/manifest.webmanifest');
  const previous = await page.evaluate(async () => {
    const html = await (await fetch('/')).text();
    const doc = new DOMParser().parseFromString(html, 'text/html');
    const path = doc.querySelector('script[src^="/assets/"]')!.getAttribute('src')!;
    const response = await fetch(path);
    const headers = new Headers(response.headers);
    headers.set('X-Test-Shell', 'previous');
    const old = await caches.open('wildstring-shell-fixture');
    await old.put(path, new Response(await response.arrayBuffer(), { headers }));
    await old.put('/index.html', new Response('stale shell'));
    return path;
  });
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
  // The old shell is removed during activation, just before the worker claims the page.
  await page.waitForFunction(() => navigator.serviceWorker.controller !== null);
  const cached = await page.evaluate(async () => {
    const keys = (await caches.keys()).filter((name) => name.startsWith('wildstring-shell-'));
    const shell = await caches.open(keys[0]);
    return {
      keys,
      paths: (await shell.keys()).map((request) => new URL(request.url).pathname),
    };
  });
  expect(cached.keys).toHaveLength(1);
  expect(cached.keys).not.toContain('wildstring-shell-fixture');
  expect(cached.paths).toEqual(
    expect.arrayContaining([manifest, ...icons.map((icon) => icon.src)]),
  );
  expect(cached.paths.some((path) => path.startsWith('/api/') || path.startsWith('/oauth/'))).toBe(
    false,
  );
  expect(
    await page.evaluate(
      async ({ path, key }) => {
        const shell = await caches.open(key);
        return [
          (await shell.match(path))?.headers.get('X-Test-Shell'),
          (await (await shell.match('/index.html'))?.text())?.includes(path),
        ];
      },
      { path: previous, key: cached.keys[0] },
    ),
  ).toEqual(['previous', true]);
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

test('深色与浅色主题同步更新所有 theme-color 标签', async ({ page }) => {
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.goto('/');
  const colors = () =>
    page
      .locator('meta[name="theme-color"]')
      .evaluateAll((els) =>
        els.map((el) => ({ media: el.getAttribute('media'), content: el.getAttribute('content') })),
      );
  await expect.poll(colors).toEqual([
    { media: '(prefers-color-scheme: light)', content: '#181614' },
    { media: '(prefers-color-scheme: dark)', content: '#181614' },
  ]);
  await login(page);
  const appearance = await personalSettings(page, 'appearance');
  const themeSelect = appearance.getByRole('combobox', { name: '外观模式' });
  await themeSelect.selectOption('light');
  await expect.poll(colors).toEqual([
    { media: '(prefers-color-scheme: light)', content: '#f6f3ed' },
    { media: '(prefers-color-scheme: dark)', content: '#f6f3ed' },
  ]);
  await page.emulateMedia({ colorScheme: 'light' });
  await themeSelect.selectOption('dark');
  await expect.poll(colors).toEqual([
    { media: '(prefers-color-scheme: light)', content: '#181614' },
    { media: '(prefers-color-scheme: dark)', content: '#181614' },
  ]);
});

test('离线保存按需申请持久化存储，失败或拒绝不阻塞下载', async ({ browser, page }) => {
  await page.addInitScript(() => {
    const win = window as unknown as { __persistCalls?: number };
    win.__persistCalls = 0;
    if (typeof StorageManager !== 'undefined') {
      StorageManager.prototype.persisted = async () => false;
      StorageManager.prototype.persist = async () => {
        win.__persistCalls = (win.__persistCalls || 0) + 1;
        return false;
      };
    }
  });
  await login(page);
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '保存离线', exact: true }).click();
  await page.getByRole('button', { name: '歌曲操作 夜晚测试曲', exact: true }).click();
  await page.getByRole('button', { name: '保存离线', exact: true }).click();
  await section(page, '离线音乐');
  const offline = page.getByLabel('离线音乐', { exact: true });
  await expect(offline.getByText('已离线保存')).toHaveCount(2);
  expect(
    await page.evaluate(() => (window as unknown as { __persistCalls?: number }).__persistCalls),
  ).toBe(1);

  const rejectedContext = await browser.newContext();
  try {
    const rejectedPage = await rejectedContext.newPage();
    await rejectedPage.addInitScript(() => {
      if (typeof StorageManager !== 'undefined') {
        StorageManager.prototype.persisted = async () => {
          throw new Error('denied');
        };
        StorageManager.prototype.persist = async () => {
          throw new Error('denied');
        };
      }
    });
    await login(rejectedPage);
    await rejectedPage.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
    await rejectedPage.getByRole('button', { name: '保存离线', exact: true }).click();
    await section(rejectedPage, '离线音乐');
    await expect(rejectedPage.getByLabel('离线音乐', { exact: true })).toContainText('已离线保存');
  } finally {
    await rejectedContext.close();
  }
});
