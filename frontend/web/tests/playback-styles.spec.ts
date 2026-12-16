import { expect, test, type Page } from '@playwright/test';
import { audio, login, personalCategory, leaveSettings } from './helpers';

async function chooseStyle(page: Page, value: string) {
  const player = page.getByRole('dialog', { name: '全屏播放', exact: true });
  if (await player.isVisible()) await player.getByRole('button', { name: '收起全屏播放' }).click();
  const navigation = page.getByLabel('浏览方式', { exact: true });
  if (await navigation.isVisible()) await navigation.selectOption('account');
  else await page.getByRole('button', { name: '个人设置', exact: true }).click();
  await personalCategory(page, 'playback');
  const settings = page.getByRole('region', { name: '个人设置', exact: true });
  await settings.getByLabel('播放样式', { exact: true }).selectOption(value);
  await leaveSettings(page);
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(player.getByLabel('播放样式', { exact: true })).toHaveCount(0);
}

test('三种样式共用音频，暂停保留进度，开关歌词不重开串流', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  let streams = 0;
  page.on('request', (request) => {
    if (request.method() === 'GET' && new URL(request.url()).pathname.endsWith('/stream'))
      streams++;
  });
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.3);
  const element = await page.locator('audio').elementHandle();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
  const visual = dialog.locator('.playback-visual');
  await expect(visual).toHaveAttribute('data-style', 'vinyl');
  await expect(dialog.getByLabel('播放样式')).toHaveCount(0);
  await dialog.getByRole('button', { name: '暂停', exact: true }).click();
  const paused = await audio(page);
  const reads = streams;
  const captureTransport = async (style: string) => {
    await expect(dialog.locator('.play-button .playback-glyph')).toHaveCSS('width', '25px');
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      if (style === 'cover') {
        await expect(dialog.locator('.play-button')).toHaveCSS('color', 'rgb(38, 32, 25)');
      }
      await page.screenshot({
        path: info.outputPath(`fullscreen-${style}-${theme}.png`),
        animations: 'disabled',
      });
    }
  };
  await captureTransport('vinyl');
  for (const value of ['vinyl', 'cassette', 'cover', 'vinyl']) {
    await chooseStyle(page, value);
    await expect(visual).toHaveAttribute('data-style', value);
    await expect(visual).toHaveAttribute('data-moving', 'false');
    expect(await audio(page)).toEqual(paused);
    if (value !== 'vinyl') await captureTransport(value);
  }
  expect(await element!.evaluate((node) => node === document.querySelector('audio'))).toBe(true);
  await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
  await page.screenshot({ path: `../../artifacts/player-vinyl-${info.project.name}.png` });
  await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
  await expect(dialog.getByRole('list', { name: '歌词', exact: true })).toBeVisible();
  expect(await audio(page)).toEqual(paused);
  expect(streams).toBe(reads);

  await dialog.getByRole('button', { name: '播放', exact: true }).click();
  await expect(visual).toHaveAttribute('data-moving', 'true');
  const phase = () =>
    dialog
      .locator('.visual-vinyl .visual-platter, .visual-cassette .tape-hub.tape-left')
      .evaluate((rotor) => getComputedStyle(rotor).transform);
  const initial = await phase();
  await expect(visual.locator('.visual-platter')).not.toHaveCSS('animation-name', 'none');
  const styleBefore = await visual.getAttribute('style');
  const sheen = visual.locator('.record-sheen');
  const lightTransform = await sheen.evaluate((node) => getComputedStyle(node).transform);
  await expect.poll(phase).not.toBe(initial);
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(paused.time + 0.35);
  expect(await visual.getAttribute('style')).toBe(styleBefore);
  expect(await sheen.evaluate((node) => getComputedStyle(node).transform)).toBe(lightTransform);
  await expect(sheen).toHaveCSS('transform', 'none');
  await chooseStyle(page, 'cassette');
  await expect(visual).toHaveAttribute('data-moving', 'true');
  await page.screenshot({ path: `../../artifacts/player-cassette-${info.project.name}.png` });
  await dialog.getByRole('button', { name: '暂停', exact: true }).click();
  await expect(visual).toHaveAttribute('data-moving', 'false');
  const stopped = await phase();
  const pack = visual.locator('.tape-pack.tape-left');
  const width = await pack.evaluate((node) => node.clientWidth);
  await dialog.locator('.timeline input').fill('9');
  await expect.poll(() => pack.evaluate((node) => node.clientWidth)).toBeLessThan(width);
  await page.waitForTimeout(150);
  expect(await phase()).toBe(stopped);
  await dialog.getByRole('button', { name: '收起全屏播放' }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(visual).toHaveAttribute('data-style', 'cassette');
  await expect.poll(phase).toBe(stopped);
  expect(streams).toBe(reads);

  await page.reload();
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  if (info.project.name === 'mobile') await page.getByLabel('浏览方式').selectOption('account');
  else await page.getByRole('button', { name: '个人设置', exact: true }).click();
  await personalCategory(page, 'playback');
  const account = page.getByRole('region', { name: '个人设置', exact: true });
  await expect(account.getByLabel('播放样式', { exact: true })).toHaveValue('cassette');
  await account.getByLabel('播放样式', { exact: true }).selectOption('cover');
  await page.reload();
  if (info.project.name === 'mobile') await page.getByLabel('浏览方式').selectOption('account');
  else await page.getByRole('button', { name: '个人设置', exact: true }).click();
  await personalCategory(page, 'playback');
  await expect(page.getByLabel('播放样式', { exact: true })).toHaveValue('cover');
});

test('唱片主题在桌面与手机浅深色可读', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await dialog.getByRole('button', { name: '暂停', exact: true }).click();
  for (const theme of ['light', 'dark']) {
    await page.evaluate(
      (value) =>
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value })),
      theme,
    );
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expect(dialog).toHaveAttribute('data-music-style', 'vinyl');
    await expect(dialog.locator('.player-atmosphere')).toHaveCount(0);
    await expect
      .poll(() => page.evaluate(() => document.body.scrollWidth <= innerWidth))
      .toBe(true);
    await page.screenshot({
      path: `../../artifacts/player-audit/web-vinyl-${theme}-${info.project.name}.png`,
    });
  }
});

test('减少动态、页面隐藏与缓冲会停止拟物动画，恢复后继续播放', async ({ page }) => {
  await page.addInitScript(() =>
    localStorage.setItem('wildstring-playback-style', 'invalid-old-style'),
  );
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await expect(dialog.locator('.playback-visual')).toHaveAttribute('data-style', 'vinyl');
  await chooseStyle(page, 'vinyl');
  const visual = dialog.locator('.playback-visual');
  await expect(visual).toHaveAttribute('data-moving', 'true');
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await expect(visual).toHaveAttribute('data-moving', 'false');
  expect((await audio(page)).paused).toBe(false);
  await page.emulateMedia({ reducedMotion: 'no-preference' });
  await expect(visual).toHaveAttribute('data-moving', 'true');
  await page.evaluate(() => {
    Object.defineProperty(document, 'hidden', { value: true, configurable: true });
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await expect(visual).toHaveAttribute('data-moving', 'false');
  const platter = visual.locator('.visual-platter');
  const hiddenPhase = await platter.evaluate((node) => getComputedStyle(node).transform);
  await page.waitForTimeout(150);
  await expect(platter).toHaveCSS('transform', hiddenPhase);
  await page.evaluate(() => {
    delete (document as unknown as { hidden?: boolean }).hidden;
    document.dispatchEvent(new Event('visibilitychange'));
    document.querySelector('audio')!.dispatchEvent(new Event('waiting'));
  });
  await expect(visual).toHaveAttribute('data-moving', 'false');
  const spinner = dialog.locator(".playback-glyph[data-state='buffering'] .glyph-spinner");
  await expect(spinner).toBeVisible();
  const inset = await spinner.evaluate((ring) => {
    const button = ring.closest('button')!;
    return [
      (button.clientWidth - ring.clientWidth) / 2,
      (button.clientHeight - ring.clientHeight) / 2,
    ];
  });
  expect(inset.every(Number.isInteger)).toBe(true);
  await page.evaluate(() => document.querySelector('audio')!.dispatchEvent(new Event('playing')));
  await expect(visual).toHaveAttribute('data-moving', 'true');
  expect((await audio(page)).paused).toBe(false);
});

test('拟物样式在手机、桌面和窄横屏保持视觉与控制可达', async ({ page }, info) => {
  test.setTimeout(60_000);
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '全屏播放', exact: true });
  await dialog.getByRole('button', { name: '暂停', exact: true }).click();
  await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
  for (const value of ['vinyl', 'cassette']) {
    await chooseStyle(page, value);
    await expect(dialog.locator('.playback-visual')).toBeVisible();
    if (
      (await dialog
        .getByRole('button', { name: '显示歌词', exact: true })
        .getAttribute('aria-pressed')) === 'true'
    )
      await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
    const stage = (await dialog.locator('.playback-visual').boundingBox())!;
    const cover = (await dialog.locator('.fullscreen-cover').boundingBox())!;
    expect(cover.width).toBeLessThanOrEqual(stage.width * (value === 'cassette' ? 0.16 : 0.55));
    if (value === 'vinyl') expect(cover.width).toBeGreaterThan(stage.width * 0.3);
    expect(cover.x).toBeGreaterThanOrEqual(stage.x);
    expect(cover.y).toBeGreaterThanOrEqual(stage.y);
    expect(cover.x + cover.width).toBeLessThanOrEqual(stage.x + stage.width + 1);
    await page.screenshot({ path: `../../artifacts/player-${value}-${info.project.name}.png` });
  }
  for (const viewport of [
    { width: 320, height: 640 },
    { width: 740, height: 390 },
    { width: 900, height: 410 },
  ]) {
    await page.setViewportSize(viewport);
    const controls = [
      dialog.getByRole('button', { name: '播放', exact: true }),
      dialog.getByLabel('播放进度'),
    ];
    for (const value of ['vinyl', 'cassette']) {
      await chooseStyle(page, value);
      if (
        (await dialog
          .getByRole('button', { name: '显示歌词', exact: true })
          .getAttribute('aria-pressed')) === 'true'
      )
        await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
      for (const control of controls) {
        await expect(control).toBeVisible();
        const bounds = await control.boundingBox();
        expect(bounds!.x).toBeGreaterThanOrEqual(0);
        expect(bounds!.y).toBeGreaterThanOrEqual(0);
        expect(bounds!.x + bounds!.width).toBeLessThanOrEqual(viewport.width + 1);
        expect(bounds!.y + bounds!.height).toBeLessThanOrEqual(viewport.height + 1);
      }
      if (viewport.width > viewport.height) {
        const visual = (await dialog.locator('.playback-visual').boundingBox())!;
        const transport = (await dialog.locator('.transport').boundingBox())!;
        expect(visual.width).toBeGreaterThan(viewport.height * 0.55);
        expect(visual.x + visual.width).toBeLessThan(transport.x);
        await page.screenshot({
          path: `../../artifacts/player-${value}-landscape-${info.project.name}-${viewport.width}.png`,
        });
        await dialog.getByRole('button', { name: '显示歌词', exact: true }).click();
        await expect(dialog.getByRole('list', { name: '歌词', exact: true })).toBeVisible();
        await expect(dialog.getByRole('button', { name: '播放', exact: true })).toBeVisible();
      }
    }
  }
});
