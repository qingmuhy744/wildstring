import { expect } from '@playwright/test';
import { answerConfirmation, captureExperience, login, personalSettings, test } from './helpers';

test('手机核对后扫码登录，浏览器获得独立会话', async ({ page, request }) => {
  const headers = { 'X-Wildstring-Client': 'android' };
  const phone = await request.post('/api/v1/auth/login', {
    headers,
    data: { username: 'admin', password: 'disposable-browser-test-password' },
  });
  expect(phone.ok()).toBe(true);
  await page.goto('/');
  const username = page.locator('input[autocomplete="username"]');
  await expect(username).toHaveAttribute('autocapitalize', 'none');
  await expect(username).toHaveAttribute('autocorrect', 'off');
  await expect(username).toHaveAttribute('spellcheck', 'false');
  const challenge = page.waitForResponse('**/api/v1/auth/qr/start');
  await page.getByRole('button', { name: '扫码登录' }).click();
  const { request_id } = await (await challenge).json();
  const inspection = await request.post('/api/v1/auth/qr/inspect', {
    headers,
    data: { request_id },
  });
  const { code } = await inspection.json();
  await expect(page.getByText(code, { exact: true })).toBeVisible();
  const qrImage = page.getByRole('img', { name: '登录二维码' });
  await expect(qrImage).toBeVisible();
  await qrImage.evaluate((image: HTMLImageElement) => image.decode());
  await expect(page.getByLabel('密码', { exact: true })).toHaveCount(0);
  await page.mouse.move(0, 0);
  await captureExperience(page, 'login-qr', [1360, 900, 390]);
  const confirm = await request.post('/api/v1/auth/qr/confirm', {
    headers,
    data: { request_id, approve: true },
  });
  expect(confirm.status()).toBe(204);
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  await personalSettings(page, 'loginDevices');
  const devices = page.getByRole('region', { name: '登录设备', exact: true });
  await expect(devices.getByText('当前设备')).toBeVisible();
  await expect(devices.getByText('Android', { exact: true }).first()).toBeVisible();
  await request.post('/api/v1/auth/logout', { headers });
  await page.reload();
  await expect(page.locator('.app-shell')).toBeVisible();
});

test('二维码按需获取，返回时撤销，拒绝、过期和掉线后可重新扫码', async ({ page }) => {
  let starts = 0;
  let polls = 0;
  let cancelled = 0;
  await page.clock.install();
  await page.route('**/api/v1/auth/qr/start', (route) => {
    starts++;
    return route.fulfill({
      json: {
        request_id: String(starts).padStart(32, '0'),
        poll_token: 'test-only',
        code: '012345',
        qr_png:
          'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=',
        expires_in: 120,
        interval: 2,
      },
    });
  });
  await page.route('**/api/v1/auth/qr/poll', (route) => {
    polls++;
    if (starts === 4) return route.abort();
    return route.fulfill({ json: { status: starts === 2 ? 'denied' : 'pending' } });
  });
  await page.route('**/api/v1/auth/qr/cancel', (route) => {
    cancelled++;
    return route.fulfill({ status: 204 });
  });
  await page.goto('/');
  const enter = page.getByRole('button', { name: '扫码登录' });
  const refresh = page.getByRole('button', { name: '刷新二维码' });
  const code = page.getByText('012345', { exact: true });
  await page.getByLabel('账号', { exact: true }).fill('guest');
  const layout = () =>
    page
      .locator('.sign-in-panel, .sign-in-landscape, .sign-in-heading button')
      .evaluateAll((nodes) =>
        nodes.map((node) => {
          const { x, y, width, height } = node.getBoundingClientRect();
          return [x, y, width, height];
        }),
      );
  // A tall fallback font for the digits used to resize the entire panel.
  await page.addStyleTag({ content: ':root { --font-mono: system-ui }' });
  const passwordLayout = await layout();
  expect(starts).toBe(0);
  await enter.press('Enter');
  await expect(code).toBeVisible();
  expect(await layout()).toEqual(passwordLayout);
  await page.keyboard.press('Escape');
  await expect(page.getByLabel('账号', { exact: true })).toHaveValue('guest');
  await expect.poll(() => cancelled).toBe(1);
  await page.clock.fastForward(3000);
  expect(polls).toBe(0);

  await enter.click();
  await expect(code).toBeVisible();
  await page.clock.fastForward(2000);
  await expect(page.getByRole('alert')).toContainText('拒绝');
  expect(await layout()).toEqual(passwordLayout);
  await refresh.click();
  await expect(code).toBeVisible();
  await page.clock.fastForward(120000);
  await expect(page.getByRole('alert')).toContainText('过期');
  await refresh.click();
  await expect(code).toBeVisible();
  await page.clock.fastForward(2000);
  await expect(page.getByRole('alert')).toContainText('连接');
  await page.getByRole('button', { name: '密码登录' }).click();
  await expect(page.getByLabel('账号', { exact: true })).toBeFocused();
  expect(await layout()).toEqual(passwordLayout);
});

test('账号设置保留当前设备，确认后可退出指定设备或其他所有设备', async ({ page }) => {
  const removals: string[] = [];
  const items = [
    { id: 'here', device: 'Chrome · macOS', current: true },
    { id: 'phone', device: 'Android', current: false },
    { id: 'tablet', device: 'Safari · iPadOS', current: false },
  ].map((item) => ({
    ...item,
    transport: 'https',
    created_at: '2026-12-24T10:15:00Z',
    last_seen_at: '2026-12-26T17:25:00Z',
    expires_at: '2026-12-31T10:15:00Z',
  }));
  await page.route('**/api/v1/auth/devices**', (route) => {
    if (route.request().method() === 'GET') return route.fulfill({ json: { items } });
    expect(route.request().method()).toBe('DELETE');
    removals.push(new URL(route.request().url()).pathname);
    return route.fulfill({ status: 204 });
  });
  await login(page);
  const settings = await personalSettings(page, 'appearance');
  const shortcut = settings.getByRole('button', { name: '登录设备', exact: true });
  await expect(shortcut).toBeInViewport({ ratio: 1 });
  await shortcut.click();
  await expect(shortcut).toHaveAttribute('aria-current', 'page');
  const devices = page.getByRole('region', { name: '登录设备', exact: true });
  await expect(devices.getByRole('listitem')).toHaveCount(3);
  const current = devices.getByRole('listitem').filter({ hasText: '当前设备' });
  await expect(current).toContainText('Chrome');
  await expect(current.getByRole('button')).toHaveCount(0);
  await page.mouse.move(0, 0);
  await captureExperience(page, 'login-devices');
  const phone = devices.getByRole('button', { name: '退出 Android' });
  await phone.click();
  await answerConfirmation(page, '取消');
  expect(removals).toEqual([]);
  await phone.click();
  await answerConfirmation(page, '确认');
  await expect(phone).toHaveCount(0);
  expect(removals).toEqual(['/api/v1/auth/devices/phone']);
  await devices.getByRole('button', { name: '退出其他设备' }).click();
  await answerConfirmation(page, '确认');
  await expect(devices.getByRole('listitem')).toHaveCount(1);
  await expect(current).toBeVisible();
  expect(removals.at(-1)).toBe('/api/v1/auth/devices');

  const refresh = devices.getByRole('button', { name: '刷新' });
  await page.route('**/api/v1/auth/devices', (route) => route.fulfill({ status: 403, json: {} }), {
    times: 1,
  });
  await refresh.click();
  await expect(devices.getByRole('alert')).toContainText('权限');
  await expect(devices.getByRole('listitem')).toHaveCount(0);
  await refresh.click();
  await expect(devices.getByRole('listitem')).toHaveCount(3);
});
