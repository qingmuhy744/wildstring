import { expect } from '@playwright/test';
import { audio, captureThemes, login, test, section } from './helpers';

test('拖动时只预览，离开滑道松手只定位一次，键盘仍直接定位', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const before = await audio(page);
  const bar = page.locator('.player .timeline');
  const slider = bar.getByRole('slider', { name: '播放进度' });
  const box = (await slider.boundingBox())!;
  const media = page.locator('audio').first();
  await media.evaluate((element) => {
    element.dataset.seeks = '0';
    element.addEventListener('seeking', () => {
      element.dataset.seeks = String(Number(element.dataset.seeks) + 1);
    });
  });
  const y = box.y + box.height / 2;
  await page.mouse.move(box.x + box.width * 0.2, y);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width * 0.7, y - 50, { steps: 12 });
  const target = Number(await slider.inputValue());
  expect(target).toBeGreaterThan(before.duration * 0.6);
  await expect(bar.locator('time').first()).toHaveText(
    `0:${String(Math.floor(target)).padStart(2, '0')}`,
  );
  expect((await audio(page)).time).toBeCloseTo(before.time, 1);
  await expect(media).toHaveAttribute('data-seeks', '0');
  const preview = bar.locator('.seek-preview');
  await expect(preview).toHaveText(await bar.locator('time').first().innerText());
  await page.mouse.up();
  await expect(preview).toHaveCount(0);
  await expect(media).toHaveAttribute('data-seeks', '1');
  expect((await audio(page)).time).toBeCloseTo(target, 1);
  expect((await audio(page)).paused).toBe(true);
  await slider.press('ArrowLeft');
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(target - 0.1, 1);
  await slider.press('Shift+ArrowLeft');
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(target - 5.1, 1);
  await slider.press('Shift+ArrowRight');
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(target - 0.1, 1);
});

test('登录、中文搜索、空结果与退出', async ({ page }) => {
  await login(page);
  await page.getByLabel('搜索曲库').fill('晴天');
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await expect(page.getByRole('button', { name: '播放 晴天测试曲', exact: true })).toBeVisible();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  await page.getByLabel('搜索曲库').fill('不存在的歌');
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await expect(page.getByText('没有找到匹配的歌曲')).toBeVisible();
  await page.getByRole('button', { name: '清除搜索' }).click();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(3);
  await page.reload();
  await expect(page.getByRole('table')).toBeVisible();
  // Desktop sidebar and mobile header both expose logout.
  await page.getByRole('button', { name: '退出登录' }).filter({ visible: true }).click();
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible();
});

test('桌面音量支持键盘和聚焦后的滚轮微调，静音跨页面和全屏恢复', async ({ page }, info) => {
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const bar = page.locator('.player');
  const slider = bar.getByRole('slider', { name: '音量', exact: true });
  await expect(slider).toHaveAttribute('aria-valuetext', '80%');
  await slider.dispatchEvent('wheel', { deltaY: 120, cancelable: true });
  await expect(slider).toHaveValue('0.8');
  await slider.focus();
  await slider.hover();
  await page.mouse.wheel(0, 120);
  await expect(slider).toHaveValue('0.79');
  await slider.dispatchEvent('wheel', { deltaY: -120, ctrlKey: true });
  await expect(slider).toHaveValue('0.79');
  await slider.press('End');
  await expect(slider).toHaveAttribute('aria-valuetext', '100%');
  await slider.press('ArrowLeft');
  await expect(slider).toHaveValue('0.99');
  await slider.fill('0.34');
  await slider.press('ArrowUp');
  await expect(bar.locator('.volume')).toContainText('35%');
  await bar.getByRole('button', { name: '静音', exact: true }).press('Enter');
  await expect.poll(async () => (await audio(page)).volume).toBe(0);
  await section(page, '专辑');
  await bar.getByRole('button', { name: '全屏播放' }).click();
  const full = page.locator('.fullscreen-controls');
  const restore = full.getByRole('button', { name: '取消静音' });
  await expect(restore).toHaveAttribute('aria-pressed', 'true');
  await restore.click();
  await expect.poll(async () => (await audio(page)).volume).toBeCloseTo(0.35);
  await page.mouse.move(0, 0);
  for (const width of [1360, 935, 761, 760, 390]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await expect(full.getByRole('slider', { name: '音量' })).toBeInViewport({ ratio: 1 });
    await expect(full).toBeInViewport({ ratio: 1 });
    await captureThemes(page, full, info, 'music-full-' + width);
  }
  await page.getByRole('button', { name: '收起全屏播放' }).click();
  for (const width of [390, 760, 761, 935, 1360]) {
    await page.setViewportSize({ width, height: width === 1360 ? 900 : 720 });
    await expect(bar.locator('.now-playing strong')).toBeInViewport({ ratio: 1 });
    const play = (await bar.locator('.play-button').boundingBox())!;
    const bounds = (await bar.boundingBox())!;
    expect(bounds.height).toBe(width <= 760 ? 64 : 56);
    expect(bounds.y + bounds.height).toBe(page.viewportSize()!.height - 10);
    if (width <= 760) {
      await expect(slider).toBeHidden();
      await expect(bar.getByRole('button', { name: '下一首' })).toBeHidden();
      await expect(bar.locator('.timeline input')).toHaveCSS('background-size', '100% 2px');
      for (const control of [
        bar.locator('.playing-art'),
        bar.getByRole('button', { name: '播放队列' }),
      ]) {
        const rect = (await control.boundingBox())!;
        expect(rect.y + rect.height / 2).toBe(play.y + play.height / 2);
      }
    } else {
      await expect(slider).toHaveValue('0.35');
      await expect(slider).toBeInViewport({ ratio: 1 });
      expect(Math.abs(play.x + play.width / 2 - (bounds.x + bounds.width / 2))).toBeLessThanOrEqual(
        1,
      );
    }
    await captureThemes(page, bar, info, 'music-bar-' + width);
  }
  await bar.getByRole('button', { name: '响度', exact: true }).click();
  await expect(page.getByRole('dialog', { name: '响度均衡与手动调整' })).toBeVisible();
});

test('点击音量滑杆自动聚焦，全局音量按键与全屏下可粗调、微调和静音', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const bar = page.locator('.player');
  const slider = bar.getByRole('slider', { name: '音量', exact: true });

  await slider.click();
  await expect(slider).toBeFocused();
  await slider.fill('0.5');
  await page.keyboard.press('ArrowUp');
  await expect(slider).toHaveValue('0.51');
  await page.keyboard.press('ArrowDown');
  await expect(slider).toHaveValue('0.5');
  await page.keyboard.press('Shift+ArrowUp');
  await expect(slider).toHaveValue('0.55');
  await page.keyboard.press('Shift+ArrowDown');
  await expect(slider).toHaveValue('0.5');
  await page.keyboard.press('PageUp');
  await expect(slider).toHaveValue('0.6');
  await page.keyboard.press('PageDown');
  await expect(slider).toHaveValue('0.5');
  await slider.hover();
  await page.mouse.wheel(0, 120);
  await expect(slider).toHaveValue('0.49');
  await page.keyboard.press('Home');
  await expect(slider).toHaveValue('0');
  await page.keyboard.press('End');
  await expect(slider).toHaveValue('1');

  await slider.fill('0.5');
  await slider.evaluate((el: HTMLElement) => el.blur());
  await page.keyboard.press('Shift+ArrowUp');
  await expect(bar.locator('.volume')).toContainText('55%');
  await page.keyboard.press('Alt+ArrowDown');
  await expect(bar.locator('.volume')).toContainText('54%');
  await page.keyboard.press('Alt+ArrowUp');
  await expect(bar.locator('.volume')).toContainText('55%');
  await page.keyboard.press('Shift+ArrowDown');
  await expect(bar.locator('.volume')).toContainText('50%');
  await page.keyboard.press('m');
  await expect.poll(async () => (await audio(page)).volume).toBe(0);
  await expect(slider).toHaveValue('0');
  await page.keyboard.press('m');
  await expect.poll(async () => (await audio(page)).volume).toBeCloseTo(0.5);

  await bar.getByRole('button', { name: '全屏播放', exact: true }).click();
  const full = page.locator('.fullscreen-controls');
  await expect(page.getByRole('button', { name: '收起全屏播放', exact: true })).toBeFocused();
  await page.keyboard.press('Shift+ArrowUp');
  await expect(full.locator('.volume')).toContainText('55%');
  await expect.poll(async () => (await audio(page)).volume).toBeCloseTo(0.55);
  await page.keyboard.press('Alt+ArrowDown');
  await expect(full.locator('.volume')).toContainText('54%');
  await expect.poll(async () => (await audio(page)).volume).toBeCloseTo(0.54);
  await page.keyboard.press('m');
  await expect(full.locator('.volume')).toContainText('0%');
  await expect.poll(async () => (await audio(page)).volume).toBe(0);
  await page.keyboard.press('m');
  await expect(full.locator('.volume')).toContainText('54%');
  await expect.poll(async () => (await audio(page)).volume).toBeCloseTo(0.54);
});

test('真实播放、暂停、Range 跳转、切歌与队列', async ({ page }, testInfo) => {
  await login(page);
  const range = page.waitForResponse(
    (response) => response.url().includes('/stream') && response.status() === 206,
  );
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await range;
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  expect((await audio(page)).paused).toBe(true);
  await page.getByLabel('播放进度').focus();
  await page.getByLabel('播放进度').press('Home');
  for (let step = 0; step < 50; step += 1) await page.getByLabel('播放进度').press('ArrowRight');
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThanOrEqual(4.8);
  if (testInfo.project.name === 'desktop') {
    await page.getByLabel('音量', { exact: true }).focus();
    await page.getByLabel('音量', { exact: true }).press('Home');
    for (let step = 0; step < 30; step += 1)
      await page.getByLabel('音量', { exact: true }).press('ArrowRight');
    expect((await audio(page)).volume).toBeCloseTo(0.3);
  }
  const previous = (await audio(page)).source;
  await page.getByRole('button', { name: '下一首', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).not.toBe(previous);
  await page.getByRole('button', { name: '上一首', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toBe(previous);
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '将 晴天测试曲 加入队列', exact: true }).click();
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  await expect(
    page.getByRole('complementary', { name: '播放队列' }).getByRole('listitem'),
  ).toHaveCount(3);
  await page.getByRole('button', { name: '移除队列第 3 首', exact: true }).click();
  await expect(
    page.getByRole('complementary', { name: '播放队列' }).getByRole('listitem'),
  ).toHaveCount(2);
  await page.getByRole('button', { name: '关闭队列' }).click();
  await page.getByLabel('播放进度').focus();
  await page.getByLabel('播放进度').press('End');
  await expect.poll(async () => (await audio(page)).source).not.toBe(previous);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({
    path: `../../artifacts/playback-${testInfo.project.name}.png`,
    fullPage: true,
  });
});

test('不支持的音频明确提示并可重试', async ({ page }) => {
  await login(page);
  await page.route('**/tracks/*/stream', async (route) => {
    if (route.request().method() === 'HEAD') await route.continue();
    else
      await route.fulfill({
        status: 200,
        contentType: 'audio/mpeg',
        body: 'invalid audio fixture',
      });
  });
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect(page.getByRole('alert')).toContainText(
    '无法解码原始音频。无损曲目可切换到 AAC 音质重试。',
  );
  const bar = page.locator('.player');
  await expect
    .poll(() =>
      bar.evaluate((node) => {
        const bounds = node.getBoundingClientRect();
        const warning = node.querySelector('.player-error')!.getBoundingClientRect();
        const measured = parseFloat(
          document.documentElement.style.getPropertyValue('--player-bar-height'),
        );
        return (
          warning.top >= 0 &&
          warning.bottom <= bounds.top &&
          Math.abs(measured - (innerHeight - bounds.top)) < 1
        );
      }),
    )
    .toBe(true);
  await page.unroute('**/tracks/*/stream');
  await page.getByRole('button', { name: '重试', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
  await expect(page.getByRole('alert')).toHaveCount(0);
});

test('串流遇到会话失效会返回登录页', async ({ page }) => {
  await login(page);
  await page.route('**/tracks/*/stream', (route) =>
    route.fulfill({
      status: 401,
      contentType: 'application/json',
      body: '{"detail":"authentication_required"}',
    }),
  );
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible();
  await expect(page.locator('audio')).toHaveCount(0);
});

test('歌曲与专辑切换、真实封面和专辑曲号顺序', async ({ page }) => {
  await login(page);
  const cover = page.getByRole('table').locator('img').first();
  await expect
    .poll(() => cover.evaluate((image: HTMLImageElement) => image.naturalWidth))
    .toBeGreaterThan(0);
  await section(page, '专辑');
  const album = page.getByRole('button', { name: '打开专辑 合成测试专辑', exact: true });
  await expect(album).toBeVisible();
  await expect(album).toContainText('2 首');
  await expect
    .poll(() => album.locator('img').evaluate((image: HTMLImageElement) => image.naturalWidth))
    .toBeGreaterThan(0);
  await album.click();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('晴天测试曲');
  await page.getByRole('button', { name: '播放专辑', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
  await expect(page.getByRole('region', { name: '音乐播放器' })).toContainText('晴天测试曲');
  await page.getByRole('button', { name: '返回专辑', exact: false }).click();
  await section(page, '歌曲');
  await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('晴天测试曲');
  expect((await audio(page)).paused).toBe(false);
});

test('播放页艺人入口和专辑加载反馈可用', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const player = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await expect(player.getByRole('button', { name: '撒野测试', exact: true })).toBeVisible();
  await player.getByRole('button', { name: '撒野测试', exact: true }).click();
  await expect(page.getByRole('heading', { name: '撒野测试', exact: true })).toBeVisible();

  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await page.clock.install({ time: new Date(2026, 0, 1) });
  await page.clock.pauseAt(new Date(2026, 0, 1, 0, 0, 1));
  let release!: () => void;
  const pending = new Promise<void>((resolve) => (release = resolve));
  await page.route('**/api/v1/albums/*', async (route) => {
    await pending;
    await route.continue();
  });
  await page
    .getByRole('dialog', { name: '全屏播放', exact: true })
    .getByRole('button', { name: '查看所属专辑 合成测试专辑', exact: true })
    .click();
  const skeleton = page.getByRole('status', { name: '正在加载专辑', exact: true });
  await expect(skeleton).toBeAttached();
  const reserved = await skeleton.boundingBox();
  await page.clock.runFor(249);
  await expect(skeleton).toHaveCSS('opacity', '0');
  await page.clock.runFor(1);
  await expect(skeleton).toHaveCSS('opacity', '1');
  expect(await skeleton.boundingBox()).toEqual(reserved);
  release();
  await expect(skeleton).toBeHidden();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(3);
});

test('同名 LRC、歌词点击跳转、跟随高亮与切歌后的内嵌歌词', async ({ page }, testInfo) => {
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '显示歌词', exact: true }).click();
  const panel = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await expect(panel.locator('.lyrics-toolbar .lyrics-source')).toHaveText('同名 LRC');
  await expect(panel.locator('[aria-current="true"]')).toHaveText('侧车第一行');
  if (!(await audio(page)).paused)
    await panel.getByRole('button', { name: '暂停', exact: true }).click();
  if (testInfo.project.name === 'mobile') {
    const viewport = panel.locator('.lyric-scroll');
    const bounds = (await viewport.boundingBox())!;
    const session = await page.context().newCDPSession(page);
    const x = bounds.x + bounds.width * 0.5;
    const y = bounds.y + bounds.height * 0.8;
    await session.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x, y }] });
    for (let step = 1; step <= 8; step++)
      await session.send('Input.dispatchTouchEvent', {
        type: 'touchMove',
        touchPoints: [{ x, y: y - (bounds.height * 0.65 * step) / 8 }],
      });
    await session.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
    await session.detach();
    const confirm = panel.getByRole('group', { name: '歌词跳转预览' }).getByRole('button');
    await expect(confirm).toBeVisible();
    await confirm.click();
  } else {
    const viewport = panel.locator('.lyric-scroll');
    const bounds = (await viewport.boundingBox())!;
    await page.mouse.move(bounds.x + bounds.width / 2, bounds.y + bounds.height * 0.75);
    await page.mouse.down();
    await page.mouse.move(bounds.x + bounds.width / 2, bounds.y + bounds.height * 0.45, {
      steps: 5,
    });
    await page.mouse.up();
    // A fine pointer seeks by clicking a line; the touch-only confirm must stay hidden.
    await expect(panel.getByRole('group', { name: '歌词跳转预览' })).toHaveCount(0);
    await panel.getByRole('button', { name: /^跳转到.*侧车第三行/ }).click();
  }
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThanOrEqual(5.9);
  if (!(await audio(page)).paused)
    await panel.getByRole('button', { name: '暂停', exact: true }).click();
  await expect(panel.locator('[aria-current="true"]')).toHaveText(/侧车第[三四]行/);
  await panel.locator('.lyric-scroll').hover();
  await page.mouse.wheel(0, 120);
  await expect(panel.getByRole('button', { name: '跟随播放', exact: true })).toBeEnabled();
  await panel.getByRole('button', { name: '跟随播放', exact: true }).click();
  await expect(panel.getByRole('button', { name: '跟随播放', exact: true })).toBeDisabled();
  await page.screenshot({ path: `../../artifacts/lyrics-${testInfo.project.name}.png` });
  await panel.getByRole('button', { name: '收起全屏播放' }).click();
  await page.getByRole('button', { name: '播放 夜晚测试曲', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(panel.locator('.lyrics-toolbar .lyrics-source')).toHaveText('内嵌歌词');
  await expect(panel.locator('[aria-current="true"]')).toHaveText('内嵌第一行');
  await expect(panel).not.toContainText('侧车第一行');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('纯文本和缺失歌词不阻断播放', async ({ page }) => {
  await login(page);
  await page.route('**/tracks/*/lyrics', (route) =>
    route.fulfill({
      contentType: 'application/json',
      body: JSON.stringify({
        kind: 'plain',
        source: 'embedded',
        lines: [{ time_ms: null, text: '纯文本没有虚构时间轴' }],
      }),
    }),
  );
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await page.getByRole('button', { name: '显示歌词', exact: true }).click();
  const panel = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await expect(panel.locator('.lyrics-toolbar .lyrics-source')).toHaveText('内嵌歌词');
  await expect(panel).toContainText('纯文本没有虚构时间轴');
  await expect(panel.locator('[aria-current="true"]')).toHaveCount(0);
  await page.unroute('**/tracks/*/lyrics');
  await page.route('**/tracks/*/lyrics', (route) =>
    route.fulfill({
      contentType: 'application/json',
      body: '{"kind":"none","source":null,"lines":[]}',
    }),
  );
  await panel.getByRole('button', { name: '重新读取歌词' }).click();
  await expect(panel).toContainText('暂无本地歌词');
  await expect(panel.getByRole('button', { name: '跟随播放' })).toHaveCount(0);
  const reload = panel.getByRole('button', { name: '重新读取歌词' });
  for (const status of [500, 403]) {
    await page.route('**/tracks/*/lyrics', (route) => route.fulfill({ status, json: {} }), {
      times: 1,
    });
    await reload.click();
    await expect(panel.getByRole('alert')).toContainText(status === 403 ? '权限' : '读取失败');
  }
  await expect(reload).toHaveCount(0);
  expect((await audio(page)).paused).toBe(false);
});

test('全屏展开收起连续播放、切歌、焦点边界与 Esc 返回', async ({ page }, testInfo) => {
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.3);
  const before = await audio(page);
  const element = await page.locator('audio').elementHandle();
  const entry = page.getByRole('button', { name: '全屏播放', exact: true });
  await entry.click();
  const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await expect(dialog).toBeVisible();
  await expect
    .poll(async () => {
      const box = await dialog.boundingBox();
      const viewport = page.viewportSize()!;
      return (
        !!box &&
        Math.abs(box.x) < 1 &&
        Math.abs(box.y) < 1 &&
        Math.abs(box.width - viewport.width) < 1 &&
        Math.abs(box.height - viewport.height) < 1
      );
    })
    .toBe(true);
  await expect(dialog.getByRole('button', { name: '收起全屏播放' })).toBeFocused();
  expect(await element!.evaluate((node) => node === document.querySelector('audio'))).toBe(true);
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).time).toBeGreaterThanOrEqual(before.time);
  expect((await audio(page)).paused).toBe(false);
  await dialog.getByRole('button', { name: '暂停', exact: true }).click();
  const paused = await audio(page);
  const queueToggle = dialog.getByRole('button', { name: '显示播放队列', exact: true });
  const lyricsToggle = dialog.getByRole('button', { name: '显示歌词', exact: true });
  await expect(lyricsToggle).toHaveAttribute('aria-pressed', 'true');
  await queueToggle.click();
  await expect(queueToggle).toHaveAttribute('aria-pressed', 'true');
  // The queue floats over the stage: lyrics stay on and the layout behind it does not move.
  await expect(lyricsToggle).toHaveAttribute('aria-pressed', 'true');
  await expect(dialog.locator('.fullscreen-content')).not.toHaveClass(/is-cover-only/);
  const fullQueue = dialog.getByRole('complementary', { name: '播放队列', exact: true });
  await expect(fullQueue.getByRole('button', { name: '关闭队列' })).toBeFocused();
  await expect
    .poll(async () => {
      const queue = (await fullQueue.boundingBox())!;
      const controls = (await dialog.locator('.fullscreen-controls').boundingBox())!;
      return queue.y + queue.height - controls.y;
    })
    .toBeLessThanOrEqual(1);
  await expect(fullQueue.getByRole('listitem')).toHaveCount(2);
  const titles = fullQueue.locator('.track-title');
  await titles.first().press('ArrowDown');
  await expect(titles.last()).toBeFocused();
  await titles.last().press('Home');
  await expect(titles.first()).toBeFocused();
  expect(await audio(page)).toEqual(paused);
  await fullQueue.getByRole('button', { name: '下移队列第 1 首', exact: true }).click();
  await expect(fullQueue.getByRole('listitem').last()).toHaveClass(/selected/);
  await fullQueue.getByRole('button', { name: '上移队列第 2 首', exact: true }).click();
  await expect(fullQueue.getByRole('listitem').first()).toHaveClass(/selected/);
  await page.screenshot({ path: `../../artifacts/fullscreen-queue-${testInfo.project.name}.png` });
  expect(await audio(page)).toEqual(paused);
  await fullQueue.getByRole('button', { name: '关闭队列', exact: true }).click();
  await expect(queueToggle).toHaveAttribute('aria-pressed', 'false');
  await expect(queueToggle).toBeFocused();
  await queueToggle.click();
  await expect(fullQueue).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(fullQueue).toHaveCount(0);
  await expect(dialog).toBeVisible();
  await queueToggle.click();
  if (testInfo.project.name === 'mobile') {
    await fullQueue.getByRole('button', { name: '关闭队列' }).click();
  } else {
    await dialog
      .getByRole('button', { name: '关闭播放队列', exact: true })
      .click({ position: { x: 24, y: 120 } });
  }
  await expect(fullQueue).toHaveCount(0);
  await lyricsToggle.click();
  await expect(lyricsToggle).toHaveAttribute('aria-pressed', 'false');
  await expect(dialog.locator('.fullscreen-content')).toHaveClass(/is-cover-only/);
  await page.screenshot({ path: `../../artifacts/fullscreen-cover-${testInfo.project.name}.png` });
  await lyricsToggle.click();
  await expect(lyricsToggle).toHaveAttribute('aria-pressed', 'true');
  expect(await audio(page)).toEqual(paused);
  const viewport = page.viewportSize()!;
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(dialog.getByRole('button', { name: '收起全屏播放' })).toBeInViewport();
  // IntersectionObserver rounds the scaled cover's area. Require the entire hit target
  // in the viewport, and check all four painted edges against that larger target.
  const slot = dialog.locator('.playback-visual');
  await expect(slot).toBeInViewport({ ratio: 1 });
  const cover = slot.locator('.fullscreen-cover');
  await expect(cover).toBeVisible();
  const frame = (await slot.boundingBox())!;
  const art = (await cover.boundingBox())!;
  expect(art.x).toBeGreaterThanOrEqual(frame.x);
  expect(art.y).toBeGreaterThanOrEqual(frame.y);
  expect(art.x + art.width).toBeLessThanOrEqual(frame.x + frame.width);
  expect(art.y + art.height).toBeLessThanOrEqual(frame.y + frame.height);
  expect(art.width / frame.width).toBeCloseTo(0.94, 4);
  expect(art.height / frame.height).toBeCloseTo(0.94, 4);
  expect(await dialog.evaluate((node) => node.scrollLeft === 0 && node.scrollTop === 0)).toBe(true);
  await page.setViewportSize(viewport);
  await dialog.getByRole('button', { name: '收起全屏播放' }).click();
  await expect(dialog).toHaveCount(0);
  await expect(entry).toBeFocused();
  expect((await audio(page)).time).toBeCloseTo(paused.time, 1);
  expect((await audio(page)).paused).toBe(true);
  await entry.click();
  await page.keyboard.press('Shift+Tab');
  expect(await page.evaluate(() => !!document.activeElement?.closest('[role="dialog"]'))).toBe(
    true,
  );
  await page.keyboard.press('Tab');
  await expect(dialog.getByRole('button', { name: '收起全屏播放' })).toBeFocused();
  await dialog.getByRole('button', { name: '下一首', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).not.toBe(before.source);
  expect(await page.evaluate(() => !!document.activeElement?.closest('[role="dialog"]'))).toBe(
    true,
  );
  await expect(dialog.locator('.lyrics-toolbar .lyrics-source')).toHaveText('内嵌歌词');
  await dialog.getByRole('button', { name: '暂停', exact: true }).click();
  await dialog.getByLabel('播放进度').focus();
  await dialog.getByLabel('播放进度').press('Home');
  for (let step = 0; step < 20; step += 1) await dialog.getByLabel('播放进度').press('ArrowRight');
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThanOrEqual(1.9);
  const changed = await audio(page);
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  expect((await audio(page)).source).toBe(changed.source);
  expect((await audio(page)).time).toBeCloseTo(changed.time, 1);
  await expect(entry).toBeFocused();
  expect(await page.evaluate(() => document.body.style.overflow)).toBe('');
  if (testInfo.project.name === 'mobile') {
    await entry.click();
    await page.setViewportSize({ width: 667, height: 375 });
    await expect(dialog.getByRole('button', { name: '收起全屏播放' })).toBeInViewport();
    await expect(dialog.getByRole('button', { name: '播放', exact: true })).toBeInViewport();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
  }
});

for (const action of [
  '网页播放',
  '系统播放',
  '播放后暂停',
  '下一首',
  '保持暂停',
  '曲目失权',
] as const) {
  test(`冷启动恢复请求未返回时：${action}`, async ({ page }) => {
    if (action === '系统播放') {
      await page.addInitScript(() => {
        const session = navigator.mediaSession;
        const register = session.setActionHandler.bind(session);
        session.setActionHandler = (name, handler) => {
          if (name === 'play') Object.assign(window, { playFromSystem: handler });
          register(name, handler);
        };
      });
    }
    await login(page);
    const bar = page.locator('.player');
    const button = (name: string) => bar.getByRole('button', { name, exact: true });
    await page.getByRole('button', { name: '播放全部', exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
    await button('暂停').click();
    await bar.getByRole('slider', { name: '播放进度' }).fill('4');
    await expect.poll(async () => (await audio(page)).time).toBeCloseTo(4, 1);
    const original = (await audio(page)).source;
    const detail = original.split('/stream')[0];
    let release!: () => void;
    const gate = new Promise<void>((resolve) => (release = resolve));
    let reads = 0;
    await page.route(detail, async (route) => {
      reads++;
      await gate;
      if (action === '曲目失权')
        await route.fulfill({ status: 404, json: { detail: 'track_not_found' } });
      else await route.continue();
    });
    await Promise.all([page.waitForRequest(detail), page.reload()]);
    const media = page.locator('audio');
    await media.evaluate((element) => {
      element.dataset.loads = '0';
      element.addEventListener('loadstart', () => {
        element.dataset.loads = String(Number(element.dataset.loads) + 1);
      });
    });
    try {
      if (action === '系统播放') {
        await page.evaluate(() => {
          const play = (window as unknown as { playFromSystem: MediaSessionActionHandler })
            .playFromSystem;
          play({ action: 'play' });
          play({ action: 'play' });
        });
      } else if (action === '下一首') {
        await button('下一首').click();
      } else if (action !== '保持暂停') {
        await button('播放').click();
        if (action === '播放后暂停') {
          await expect(button('暂停')).toHaveAttribute('aria-busy', 'true');
          await button('暂停').click();
          await expect(button('播放')).toHaveAttribute('aria-busy', 'false');
        }
      }
    } finally {
      release();
    }
    if (action === '曲目失权') {
      await expect(page.getByRole('alert')).toContainText('未能恢复上次播放');
      await expect(button('播放')).toHaveAttribute('aria-busy', 'false');
      await expect(media).toHaveAttribute('data-loads', '0');
      return;
    }
    await expect.poll(async () => (await audio(page)).duration).toBeGreaterThan(0);
    if (action === '保持暂停' || action === '播放后暂停') {
      await expect.poll(async () => (await audio(page)).time).toBeCloseTo(4, 1);
      expect((await audio(page)).paused).toBe(true);
    } else {
      const start = action === '下一首' ? 0 : 4;
      await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(start + 0.2);
      expect((await audio(page)).paused).toBe(false);
      await button('暂停').click();
      await expect.poll(async () => (await audio(page)).paused).toBe(true);
    }
    expect((await audio(page)).source === original).toBe(action !== '下一首');
    await expect(media).toHaveAttribute('data-loads', '1');
    expect(reads).toBe(1);
  });
}
