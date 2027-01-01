import { expect, type Page } from '@playwright/test';
import {
  confirmWithKeyboard,
  assertLayoutInvariants,
  login,
  personalSettings,
  test,
  waitForEntrance,
} from './helpers';

const panelName = '服务器与缓存';
const first = 'https://one.example.test';
const second = 'https://two.example.test';

async function desktop(page: Page, active: string | null, legacy = false) {
  await page.addInitScript(() => {
    window.__WILDSTRING_DESKTOP__ = 'fixture';
  });
  const state = {
    active,
    ...(legacy ? {} : { close_behavior: 'tray', tray_available: true, tray_hint_shown: false }),
    servers: active ? [{ id: active, url: active }] : [],
    cache: {
      limit_mb: 2048,
      used_bytes: 0,
      directory: '/fixture/audio',
      items: [] as { title: string; path: string; size_bytes: number }[],
    },
  };
  const themes: string[] = [];
  const reports: { title: string; playing: boolean; position: number }[] = [];
  const commands: string[] = [];
  await page.route('**/__wildstring_desktop/**', async (route) => {
    const request = route.request();
    const action = new URL(request.url()).pathname.split('/').pop();
    if (action === 'commands') {
      expect(request.headers()['x-wildstring-desktop']).toBeUndefined();
      // Let the real EventSource reconnect after each short fixture response.
      const command = commands.shift();
      return route.fulfill({
        contentType: 'text/event-stream',
        body: 'retry: 100\n\n' + (command ? 'data: ' + command + '\n\n' : ''),
      });
    }
    expect(request.headers()['x-wildstring-desktop']).toBe('fixture');
    expect(request.method()).toBe(action === 'state' ? 'GET' : 'POST');
    const body = request.postDataJSON();
    const cache = state.cache;
    switch (action) {
      case 'playback':
        reports.push(body);
        return route.fulfill({ status: 204 });
      case 'theme':
        themes.push(body.theme);
        return route.fulfill({ status: legacy ? 404 : 204 });
      case 'preferences':
        Object.assign(state, body);
        break;
      case 'test':
        return route.fulfill({ status: body.url === first ? 204 : 502 });
      case 'add':
        state.active = body.url;
        state.servers.push({ id: body.url, url: body.url });
        break;
      case 'select':
        state.active = body.id;
        break;
      case 'remove':
        state.servers = state.servers.filter((entry) => entry.id !== body.id);
        if (body.id === state.active) state.active = state.servers[0]?.id ?? null;
        break;
      case 'limit':
        cache.limit_mb = body.limit_mb;
        break;
      case 'cache':
        cache.items.push({ ...body, size_bytes: 4096 });
        break;
      case 'clear':
        cache.items = [];
        break;
      case 'evict':
        cache.items = cache.items.filter((item) => item.path !== body.path);
        break;
      case 'state':
        break;
      default:
        throw new Error('Unexpected desktop request');
    }
    cache.used_bytes = cache.items.reduce((sum, item) => sum + item.size_bytes, 0);
    return route.fulfill({ json: state });
  });
  return {
    panel: page.getByRole('dialog', { name: panelName }),
    open: page.getByRole('button', { name: panelName, exact: true }),
    command: (name: string) => commands.push(name),
    playback: () => reports.at(-1),
    reports,
    themes,
    state,
    cache: state.cache,
  };
}

test('首次启动先选服，测试失败保留草稿，切服清空上一站的离线状态', async ({ page }) => {
  const { panel, open, themes } = await desktop(page, null, true);
  const input = panel.getByLabel('服务器地址');
  const check = panel.getByRole('button', { name: '测试连接' });
  const add = panel.getByRole('button', { name: '添加并使用' });
  const account = page.getByLabel('账号', { exact: true });
  let authRequests = 0;
  page.on('request', (request) => {
    if (request.url().endsWith('/api/v1/auth/status')) authRequests++;
  });
  await page.goto('/');
  await waitForEntrance(panel);
  await assertLayoutInvariants(page);
  expect(authRequests).toBe(0);
  expect(themes).toContain('system');
  await expect(panel.getByRole('alert')).toHaveCount(0);
  await input.fill(second);
  await check.click();
  await expect(panel.getByRole('alert')).toBeVisible();
  await expect(input).toHaveValue(second);
  await input.fill(first);
  await check.click();
  await expect(panel.getByRole('status')).toHaveText('连接成功');
  await add.click();
  await expect(account).toBeVisible();
  await open.click();
  await expect(panel).toContainText(first);
  await expect(panel.getByText('关闭主窗口时')).toHaveCount(0);
  await page.evaluate(async () => {
    localStorage.setItem('wildstring:playback:admin', 'old');
    sessionStorage.setItem('fixture', 'old');
    await caches.open('previous');
    await new Promise<void>((resolve) => {
      const request = indexedDB.open('wildstring-offline-v1', 1);
      request.onupgradeneeded = () =>
        request.result.createObjectStore('tracks', { keyPath: 'key' });
      request.onsuccess = () => {
        const db = request.result;
        db.transaction('tracks', 'readwrite').objectStore('tracks').put({ key: 'admin:old' });
        db.close();
        resolve();
      };
    });
  });
  await input.fill(second);
  await Promise.all([page.waitForEvent('load'), add.click()]);
  await expect(account).toBeVisible();
  expect(
    await page.evaluate(async () => [
      localStorage.getItem('wildstring:playback:admin'),
      sessionStorage.getItem('fixture'),
      await caches.keys(),
      await indexedDB.databases(),
    ]),
  ).toEqual([null, null, [], []]);
  await open.click();
  await Promise.all([
    page.waitForEvent('load'),
    panel.getByRole('button', { name: '切换' }).click(),
  ]);
  await open.click();
  const remove = panel.getByRole('button', { name: '删除 ' + second });
  await remove.click();
  const confirmation = page.getByRole('dialog', { name: '确认操作' });
  await expect(confirmation).toContainText(second);
  await expect(confirmation.getByRole('button', { name: '取消' })).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(remove).toBeFocused();
  await remove.click();
  await confirmation.getByRole('button', { name: '确认', exact: true }).click();
  await expect(panel).not.toContainText(second);
  await expect(panel).toContainText(first);
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();
});

test('桌面同步主题偏好，关窗选择可回读，无托盘时解释退出行为', async ({ page }, info) => {
  const { panel, open, themes, state } = await desktop(page, first);
  await login(page);
  const theme = page.locator('.theme-toggle-compact');
  for (const value of ['dark', 'light', 'system']) {
    await theme.click();
    await expect.poll(() => themes.at(-1)).toBe(value);
  }
  await personalSettings(page, 'about');
  const tray = panel.getByRole('tab', { name: '最小化到托盘' });
  const quit = panel.getByRole('tab', { name: '直接退出' });
  await open.click();
  await waitForEntrance(panel);
  await expect(tray).toHaveAttribute('aria-selected', 'true');
  await expect(panel).toContainText('从托盘图标');
  await assertLayoutInvariants(page);
  await panel.screenshot({ path: info.outputPath('desktop-settings-light.png') });
  await quit.click();
  await expect.poll(() => state.close_behavior).toBe('quit');
  await expect(quit).toHaveAttribute('aria-selected', 'true');
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();
  await page.emulateMedia({ colorScheme: 'dark' });
  await open.click();
  await waitForEntrance(panel);
  await expect(quit).toHaveAttribute('aria-selected', 'true');
  await panel.screenshot({ path: info.outputPath('desktop-settings-dark.png') });
  await tray.click();
  await expect.poll(() => state.close_behavior).toBe('tray');
  await expect(tray).toHaveAttribute('aria-selected', 'true');
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();
  state.tray_available = false;
  await open.click();
  await expect(panel).toContainText('自动退出');
  await expect(tray).toBeDisabled();
  await expect(quit).toHaveAttribute('aria-selected', 'true');
});

test('桌面播放中每五秒上报位置，暂停时停止', async ({ page }) => {
  const { reports, playback } = await desktop(page, first);
  await page.clock.install();
  await login(page);
  const title = '晴天测试曲';
  await page.getByRole('button', { name: '播放 ' + title, exact: true }).click();
  await expect.poll(playback).toMatchObject({ title, playing: true });
  const playButton = page.locator('.player .play-button');
  await expect
    .poll(() =>
      page.locator('.player audio').evaluate((audio: HTMLAudioElement) => audio.currentTime),
    )
    .toBeGreaterThan(0);
  const before = reports.length;
  await page.clock.fastForward(5000);
  await expect.poll(() => reports.length).toBe(before + 1);
  expect(playback()?.position).toBeGreaterThan(0);
  await page.clock.fastForward(5000);
  await expect.poll(() => reports.length).toBe(before + 2);
  await playButton.click();
  await expect.poll(playback).toMatchObject({ title, playing: false });
  const paused = reports.length;
  await page.clock.fastForward(10000);
  expect(reports).toHaveLength(paused);
});

test('系统按键与 Web 队列双向同步，断网重启只用缓存播放', async ({ page }, info) => {
  const { panel, open, playback, command, cache } = await desktop(page, first);
  await login(page);
  const title = '晴天测试曲';
  await page.getByRole('button', { name: '播放 ' + title, exact: true }).click();
  await expect
    .poll(playback)
    .toMatchObject({ title, playing: true, artist: '撒野测试 / 客席测试', album: '合成测试专辑' });
  expect(await page.evaluate(() => navigator.mediaSession.metadata)).toBeNull();
  command('play_pause');
  await expect.poll(playback).toMatchObject({ title, playing: false });
  await page.locator('.player').getByRole('slider', { name: '播放进度' }).fill('4');
  await expect.poll(playback).toMatchObject({ title, playing: false, position: 4 });
  command('play');
  await expect.poll(playback).toMatchObject({ title, playing: true });
  command('next');
  await expect.poll(playback).toMatchObject({ title: '夜晚测试曲', playing: true });
  command('previous');
  await expect.poll(playback).toMatchObject({ title, playing: true });
  await personalSettings(page, 'about');
  await open.click();
  const limit = panel.getByRole('spinbutton', { name: '上限（MB）' });
  await limit.fill('512');
  await panel.getByRole('button', { name: '保存上限' }).click();
  await expect.poll(() => cache.limit_mb).toBe(512);
  await panel.getByRole('button', { name: '缓存当前音频' }).click();
  await expect(panel).toContainText(title);
  await expect(panel).toContainText('4.0 KB');
  const path = cache.items[0].path;
  expect(path).toMatch(/^\/api\/v1\/tracks\/[^/]+\/stream$/);
  const bytes = await (await page.request.get(path)).body();
  cache.items.push({
    title: '缓存的有声书',
    path: '/api/v1/books/test/audiobook/files/0/stream',
    size_bytes: 1024,
  });
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();
  await open.click();
  const play = panel.getByRole('button', { name: '播放', exact: true }).first();
  const player = page.locator('.player');
  const audio = player.locator('audio');
  await play.click();
  await expect(panel).toBeHidden();
  await expect(page.locator('audio[controls]')).toHaveCount(0);
  await expect(player).toContainText('离线播放');
  const center = await player.locator('.play-button').evaluate((element) => {
    const rect = element.getBoundingClientRect();
    const bar = element.closest('.player')!.getBoundingClientRect();
    return Math.abs(rect.left + rect.width / 2 - (bar.left + bar.width / 2));
  });
  expect(center).toBeLessThanOrEqual(1);
  await expect(player.getByRole('button', { name: '播放队列' })).toContainText('2');
  await expect(audio).toHaveAttribute('src', path);
  await expect
    .poll(() => audio.evaluate((element: HTMLAudioElement) => element.currentTime))
    .toBeGreaterThan(0);
  await expect.poll(playback).toMatchObject({ title, playing: true });
  await assertLayoutInvariants(page);
  for (const colorScheme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme);
    await page.screenshot({ path: info.outputPath('desktop-offline-' + colorScheme + '.png') });
  }
  await player.getByRole('slider', { name: '播放进度' }).fill('3');
  await expect
    .poll(playback)
    .toMatchObject({ title, playing: true, position: expect.closeTo(3, 1) });
  await page.locator('.player .now-playing-text').click();
  await page.keyboard.press('Space');
  await expect.poll(playback).toMatchObject({ title, playing: false });

  await player.getByRole('button', { name: '播放队列' }).click();
  const queue = page.getByRole('dialog', { name: '播放队列' });
  await expect(queue).toContainText('缓存的有声书');
  await page.keyboard.press('Escape');
  await expect(queue).toBeHidden();
  await player.getByRole('button', { name: '结束离线播放' }).click();
  await expect(player).toContainText('撒野测试');
  await expect
    .poll(playback)
    .toMatchObject({ title, playing: false, artist: '撒野测试 / 客席测试' });

  // Only the local desktop service survives restart. The upstream API is unreachable.
  await page.route('**/api/v1/**', (route) =>
    cache.items.some((item) => item.path === new URL(route.request().url()).pathname)
      ? route.fulfill({ contentType: 'audio/mpeg', body: bytes })
      : route.fulfill({ status: 502 }),
  );
  await page.reload();
  await expect(page.getByRole('alert')).toBeVisible();
  await expect(open).toBeVisible();
  command('servers');
  await play.click();
  await expect(player).toHaveCSS('left', '12px');
  await expect.poll(playback).toMatchObject({ title, playing: true });
  await expect(panel).toBeHidden();
  await expect(audio).toHaveAttribute('src', path);
  await expect
    .poll(() => audio.evaluate((element: HTMLAudioElement) => element.currentTime))
    .toBeGreaterThan(0);
  await player.locator('.now-playing-text').click();
  await page.keyboard.press('m');
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.volume)).toBe(0);
  await page.keyboard.press('m');
  await expect
    .poll(() => audio.evaluate((element: HTMLAudioElement) => element.volume))
    .toBeGreaterThan(0);
  command('next');
  await expect.poll(playback).toMatchObject({ title: cache.items[1].title, playing: true });
  await expect(audio).toHaveAttribute('src', cache.items[1].path);
  command('previous');
  await expect.poll(playback).toMatchObject({ title, playing: true });
  command('pause');
  await expect.poll(playback).toMatchObject({ title, playing: false });
  await open.click();
  await waitForEntrance(panel);
  await page.setViewportSize({ width: 800, height: 640 });
  await panel.screenshot({ path: info.outputPath('desktop-cache.png') });
  await confirmWithKeyboard(panel.getByRole('button', { name: '删除 ' + title }));
  await expect(panel.locator('audio')).toHaveCount(0);
  await expect(panel).not.toContainText(title);
});

test('长缓存列表独立滚动，清空前可取消', async ({ page }, info) => {
  const { panel, open, cache } = await desktop(page, first);
  cache.items = Array.from({ length: 30 }, (_, index) => ({
    title: '音频' + index + ' · ' + '长标题'.repeat(15),
    path: '/api/v1/tracks/' + index + '/stream',
    size_bytes: 2048,
  }));
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.setViewportSize({ width: 740, height: 480 });
  await page.goto('/');
  await expect(page.getByLabel('账号', { exact: true })).toBeVisible();
  await open.click();
  await waitForEntrance(panel);
  await expect(panel).toContainText('音频29');
  await assertLayoutInvariants(page);
  const body = panel.locator('.ws-modal-body');
  const title = panel.locator('.dialog-title-bar');
  const anchor = await title.boundingBox();
  await body.hover();
  await page.mouse.wheel(0, 8000);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
  await expect(panel.getByText(/^音频29/)).toBeInViewport();
  expect(await title.boundingBox()).toEqual(anchor);
  await page.mouse.wheel(0, -8000);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBe(0);
  await panel.screenshot({ path: info.outputPath('desktop-long-list.png') });
  const clear = panel.getByRole('button', { name: '清空缓存' });
  await clear.click();
  const confirm = page.getByRole('dialog', { name: '确认操作' });
  await expect(confirm).toContainText('全部音频');
  await expect(confirm.getByRole('button', { name: '取消' })).toBeFocused();
  await confirm.getByRole('button', { name: '取消' }).click();
  await expect(clear).toBeFocused();
  await clear.click();
  await confirm.getByRole('button', { name: '确认', exact: true }).click();
  await expect(panel).not.toContainText('音频29');
  await expect(clear).toBeDisabled();
});
