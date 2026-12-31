import { chromium, expect } from '@playwright/test';
import { expectSidebarAligned, login, personalSettings, section, test } from './helpers';

test('桌面应用清单和本机图标完整，缓存仅包含页面资源', async ({ page }) => {
  const desktopRequests: string[] = [];
  page.on('request', (request) => {
    if (/\/(__wildstring_desktop\/|assets\/desktop-bridge-)/.test(request.url()))
      desktopRequests.push(request.url());
  });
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
    await old.put('/', new Response('stale shell'));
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
          const canvas = document.createElement('canvas');
          canvas.width = canvas.height = 64;
          const ctx = canvas.getContext('2d')!;
          ctx.drawImage(image, 0, 0, 64, 64);
          const pixel = (x: number, y: number) => ctx.getImageData(x, y, 1, 1).data;
          const start = pixel(0, 0),
            end = pixel(63, 63),
            sun = pixel(32, 24);
          if (start[3] !== 255 || end[3] !== 255 || start[1] <= end[1] || sun[1] <= start[1])
            throw new Error('Missing full-bleed gradient or horizon on ' + url);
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
  expect(desktopRequests).toEqual([]);
  expect(cached.paths.some((path) => path.includes('desktop-bridge-'))).toBe(false);
  await expect(page.getByRole('button', { name: '服务器与缓存' })).toHaveCount(0);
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
          (await (await shell.match('/'))?.text())?.includes(path),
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
  await expect(page.getByRole('button', { name: '服务器与缓存' })).toHaveCount(0);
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
    { media: '(prefers-color-scheme: light)', content: '#141311' },
    { media: '(prefers-color-scheme: dark)', content: '#141311' },
  ]);
  await login(page);
  const appearance = await personalSettings(page, 'appearance');
  await appearance.getByRole('radio', { name: '浅色' }).check();
  await expect.poll(colors).toEqual([
    { media: '(prefers-color-scheme: light)', content: '#f8f6f2' },
    { media: '(prefers-color-scheme: dark)', content: '#f8f6f2' },
  ]);
  await page.emulateMedia({ colorScheme: 'light' });
  await appearance.getByRole('radio', { name: '深色' }).check();
  await expect.poll(colors).toEqual([
    { media: '(prefers-color-scheme: light)', content: '#141311' },
    { media: '(prefers-color-scheme: dark)', content: '#141311' },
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
  await section(page, '离线保存');
  const offline = page.getByLabel('离线保存', { exact: true });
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
    await section(rejectedPage, '离线保存');
    await expect(rejectedPage.getByLabel('离线保存', { exact: true })).toContainText('已离线保存');
  } finally {
    await rejectedContext.close();
  }
});

test('播放中就绪的新版本保留当前音频，暂停后由用户刷新', async ({ page }) => {
  await login(page);
  await page.waitForFunction(() => navigator.serviceWorker.controller !== null);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  const audio = page.locator('.player audio');
  await expect
    .poll(() => audio.evaluate((el: HTMLAudioElement) => el.currentTime))
    .toBeGreaterThan(0);
  const previous = await audio.elementHandle();
  await page.evaluate(async () => {
    await navigator.serviceWorker.register('/sw.js?fixture-update', { updateViaCache: 'none' });
  });
  await expect(page.getByRole('button', { name: '暂停播放后更新' })).toBeDisabled();
  expect(await previous!.evaluate((el) => el === document.querySelector('.player audio'))).toBe(
    true,
  );
  await expect.poll(() => audio.evaluate((el: HTMLAudioElement) => el.paused)).toBe(false);
  await page.locator('.player').getByRole('button', { name: '暂停', exact: true }).click();
  await Promise.all([
    page.waitForEvent('load'),
    page.getByRole('button', { name: '刷新并更新' }).click(),
  ]);
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  expect(await page.evaluate(() => navigator.serviceWorker.controller?.scriptURL)).toContain(
    'fixture-update',
  );
});

test('独立窗口保留系统安全区域，并隐藏重复安装入口', async ({ baseURL }, info) => {
  // The headless shell ignores display-mode emulation. Install in an isolated Chromium profile.
  const home = info.outputPath('home');
  const context = await chromium.launchPersistentContext('', {
    channel: 'chromium',
    baseURL,
    locale: 'zh-CN',
    env: {
      ...process.env,
      HOME: home,
      XDG_DATA_HOME: home,
      XDG_CONFIG_HOME: home,
      XDG_CACHE_HOME: home,
    },
  });
  try {
    const tab = context.pages()[0];
    await tab.goto('/');
    await tab.waitForFunction(() => navigator.serviceWorker.controller !== null);
    const browser = await context.newCDPSession(tab);
    const manifestId = tab.url();
    expect((await browser.send('Page.getInstallabilityErrors')).installabilityErrors).toEqual([]);
    await browser.send('PWA.install', { manifestId });
    try {
      await browser.send('PWA.changeAppUserSettings', { manifestId, displayMode: 'standalone' });
      const [page] = await Promise.all([
        context.waitForEvent('page'),
        browser.send('PWA.launch', { manifestId }),
      ]);
      await page.waitForURL(manifestId);
      const app = await context.newCDPSession(page);
      await app.send('Emulation.setSafeAreaInsetsOverride', { insets: { top: 16, bottom: 28 } });
      await login(page);
      await personalSettings(page, 'about');
      const status = page.getByRole('region', { name: '桌面应用' });
      await expect(status).toContainText('独立窗口');
      await expect(page.getByRole('button', { name: '安装撒野' })).toHaveCount(0);
      const sidebar = page.locator('.sidebar');
      const player = page.locator('.player');
      for (const [width, height, top] of [
        [1360, 900, 34],
        [900, 720, 28],
      ]) {
        await page.setViewportSize({ width, height });
        await expect(sidebar).toHaveCSS('padding-top', top + 'px');
        const safeArea = await player.evaluate((bar) => {
          const style = getComputedStyle(bar);
          const inset = parseFloat(getComputedStyle(bar, '::before').bottom);
          return parseFloat(style.paddingBottom) - parseFloat(style.paddingTop) - inset;
        });
        expect(safeArea).toBe(28);
        await expectSidebarAligned(page);
        await page.screenshot({
          path: info.outputPath(`standalone-${width}.png`),
          animations: 'disabled',
        });
      }
    } finally {
      await browser.send('PWA.uninstall', { manifestId });
    }
  } finally {
    await context.close();
  }
});
