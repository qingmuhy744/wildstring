import { expect, test, type Locator, type Page, type TestInfo } from '@playwright/test';
import { captureExperience, expectContrast, login, podcastCatalog } from './helpers';

test('登录卡片直接进入表单并保留品牌区', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible();
  await expect(page.locator('.login-card h2 + form')).toBeVisible();
  await expect(page.locator('.grooves')).toHaveCount(1);
  await captureExperience(page, 'login', [1360, 900, 390]);
});

async function setTheme(page: Page, theme: 'light' | 'dark') {
  await page.evaluate((value) => {
    localStorage.setItem('wildstring-theme', value);
    window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
  }, theme);
  await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
}

async function expectReadableText(label: Locator, minimumSize: number) {
  await expect(label).toBeVisible();
  const size = await label.evaluate((element) => parseFloat(getComputedStyle(element).fontSize));
  expect(size, `font size for ${await label.innerText()}`).toBeGreaterThanOrEqual(minimumSize);
}

async function tokenColor(target: Locator, token: string) {
  return target.evaluate((element, cssVar) => {
    const sample = document.createElement('span');
    sample.style.color = getComputedStyle(element).getPropertyValue(cssVar);
    element.append(sample);
    const resolved = getComputedStyle(sample).color;
    sample.remove();
    return resolved;
  }, token);
}

async function expectBottomPlayButton(page: Page, isMobile: boolean) {
  const play = page.locator('.player .play-button');
  await expect(play).toHaveCSS('width', '38px');
  await expect(play).toHaveCSS('height', '38px');
  await expect(play.locator('.playback-glyph')).toHaveCSS('width', '24px');
  const colors = (hover: boolean) =>
    play.evaluate((button, hovered) => {
      const computed = getComputedStyle(button);
      const sample = document.createElement('span');
      sample.style.color = computed.getPropertyValue(hovered ? '--accent-hover' : '--accent');
      sample.style.backgroundColor = computed.getPropertyValue('--on-accent');
      button.append(sample);
      const expected = getComputedStyle(sample);
      const actual = { background: computed.backgroundColor, color: computed.color };
      const tokens = { background: expected.color, color: expected.backgroundColor };
      const hoveredNow = button.matches(':hover');
      sample.remove();
      return { actual, tokens, hoveredNow };
    }, hover);
  const normal = await colors(false);
  expect(normal.actual).toEqual(normal.tokens);
  if (!isMobile) {
    await play.hover();
    await expect
      .poll(async () => {
        const { actual, tokens, hoveredNow } = await colors(true);
        return { actual, tokens, hoveredNow };
      })
      .toMatchObject({ actual: (await colors(true)).tokens, hoveredNow: true });
    await page.mouse.move(1, 1);
  }
}

async function expectEmptyPlayerControls(page: Page, isMobile: boolean, info: TestInfo) {
  const player = page.locator('.player');
  const transport = player.locator('.transport-buttons');
  const play = player.locator('.play-button');
  const mode = player.locator('.playback-mode');
  await expect(play).toBeDisabled();
  await expect(play).toHaveCSS('opacity', '0.35');
  await expect(mode.locator('.ui-icon')).toHaveCSS('width', '17px');
  await expect(player.locator('.transport-track-button svg').first()).toHaveCSS('width', '20px');

  const centers = await Promise.all([transport.boundingBox(), play.boundingBox()]);
  expect(centers[0] && centers[1]).toBeTruthy();
  const containerCenter = centers[0]!.x + centers[0]!.width / 2;
  const playCenter = centers[1]!.x + centers[1]!.width / 2;
  expect(Math.abs(playCenter - containerCenter)).toBeLessThanOrEqual(1);

  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    const accent = await tokenColor(play, '--accent');
    const onAccent = await tokenColor(play, '--on-accent');
    await expect(play).toHaveCSS('background-color', accent);
    await expect(play).toHaveCSS('color', onAccent);
    await expect(mode).toHaveCSS('color', await tokenColor(mode, '--muted'));

    if (!isMobile) {
      const box = (await play.boundingBox())!;
      await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
      await expect.poll(() => play.evaluate((el) => el.matches(':hover'))).toBe(true);
      await expect(play).toHaveCSS('background-color', accent);
      await expect(play).toHaveCSS('color', onAccent);
      await page.screenshot({
        path: info.outputPath(`player-empty-hover-${theme}.png`),
        animations: 'disabled',
      });
      await page.mouse.move(1, 1);
    } else {
      await page.screenshot({
        path: info.outputPath(`player-empty-${theme}.png`),
        animations: 'disabled',
      });
    }
  }

  await mode.click();
  await expect(mode).toHaveAttribute('data-active', 'true');
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    await expect(mode).toHaveCSS('color', await tokenColor(mode, '--accent-text'));
  }
  for (let step = 0; step < 3; step++) await mode.click();
  await expect(mode).not.toHaveAttribute('data-active', 'true');
  if (!isMobile) await page.mouse.move(1, 1);
}

test('曲库和播放栏显示可辨认的功能文字与当前曲目', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 900 });
  await login(page);
  await expectEmptyPlayerControls(page, isMobile, info);
  const table = page.getByRole('table', { name: '歌曲列表' });
  const track = table.getByRole('row').nth(1);
  const title = track.locator('.track-title strong');
  await track.getByRole('button').first().click();
  await expect(track).toHaveClass(/\bcurrent\b/);
  await page.mouse.move(1, 1);

  const player = page.locator('.player');
  const selectedView = isMobile
    ? page.getByRole('combobox', { name: '浏览方式' })
    : page
        .getByRole('navigation', { name: '主导航' })
        .getByRole('button', { name: '全部歌曲', exact: true });
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    await expectBottomPlayButton(page, isMobile);
    await expect(player).toHaveCSS('background-color', await tokenColor(player, '--surface'));
    await expect(player).toHaveCSS('border-top-color', await tokenColor(player, '--border'));
    expect(await player.evaluate((bar) => bar.getBoundingClientRect().right)).toBe(
      await page.evaluate(() => document.documentElement.clientWidth),
    );
    const centers = await player.locator('.transport-buttons svg').evaluateAll((icons) =>
      icons.map((icon) => {
        const box = icon.getBoundingClientRect();
        return box.y + box.height / 2;
      }),
    );
    expect(Math.max(...centers) - Math.min(...centers)).toBeLessThanOrEqual(1);
    await expectReadableText(table.getByRole('columnheader', { name: '歌曲 / 艺人' }), 11);
    await expectReadableText(player.locator('.timeline time').first(), 11);
    await expectReadableText(player.getByRole('button', { name: '播放队列' }).locator('small'), 11);
    await expectContrast(title);
    await expectContrast(track.locator('time'));
    if (isMobile) await expect(selectedView).toHaveValue('tracks');
    else await expect(selectedView).toHaveAttribute('aria-current', 'page');
    await selectedView.hover();
    await expectContrast(selectedView);
    await page.mouse.move(1, 1);
    if (isMobile) {
      await expectReadableText(selectedView, 12);
      await expectReadableText(page.getByRole('button', { name: /刷新曲库/ }), 12);
      await expectReadableText(page.getByRole('button', { name: '播放全部', exact: true }), 12);
    } else {
      await expectReadableText(page.locator('.sidebar-group-label').first(), 11);
      await expectReadableText(track.locator('.format'), 11);
      await expectContrast(track.locator('.album-column'));
    }
    await page.screenshot({ path: info.outputPath(`music-${theme}.png`), animations: 'disabled' });
  }
  if (!isMobile) {
    await page.setViewportSize({ width: 900, height: 800 });
    await page.evaluate(() => {
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: 'system' }));
    });
    const themeToggle = page.locator('.sidebar-bottom .theme-toggle-compact');
    const logoutLink = page.locator('.sidebar-bottom .logout-link');
    await expect(themeToggle).toContainText('跟随系统');
    for (const selector of [
      '.sidebar-bottom .theme-toggle-compact',
      '.sidebar-bottom .logout-link',
    ]) {
      const box = await page.locator(selector).evaluate((el) => {
        const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
        const textLines: DOMRect[] = [];
        for (let node = walker.nextNode(); node; node = walker.nextNode()) {
          if (!node.textContent?.trim()) continue;
          const range = document.createRange();
          range.selectNodeContents(node);
          textLines.push(
            ...Array.from(range.getClientRects()).filter(
              (rect) => rect.width > 0 && rect.height > 0,
            ),
          );
        }
        const tops = new Set(textLines.map((rect) => Math.round(rect.top)));
        return { height: el.getBoundingClientRect().height, lineRows: tops.size };
      });
      expect(box.lineRows, `${selector} should stay on one text line at 900px`).toBe(1);
      expect(box.height, `${selector} height at 900px`).toBeLessThanOrEqual(28);
    }
    const [toggleRect, logoutRect] = await Promise.all([
      themeToggle.boundingBox(),
      logoutLink.boundingBox(),
    ]);
    expect(Math.abs((toggleRect?.y ?? 0) - (logoutRect?.y ?? 999))).toBeLessThanOrEqual(4);
    expect((toggleRect?.x ?? 0) + (toggleRect?.width ?? 0)).toBeLessThanOrEqual(logoutRect?.x ?? 0);
    await page.screenshot({
      path: info.outputPath('sidebar-900-narrow.png'),
      animations: 'disabled',
    });
    await page.setViewportSize({ width: 1360, height: 900 });
  }
});

test('播客状态与收音机显示可辨认的操作和时间', async ({ page, isMobile }, info) => {
  test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', 'Use make test-podcast-web.');
  if (isMobile) await page.setViewportSize({ width: 390, height: 900 });
  await login(page);
  await podcastCatalog(page);
  await expect(page.getByRole('heading', { name: '播客', exact: true })).toBeVisible();
  const card = page.locator('.podcast-card').filter({ hasText: '午后广播测试' });
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    await expectReadableText(card.locator('.podcast-card-unplayed'), 12);
    await expectContrast(card.locator('.podcast-card-unplayed'));
    await page.screenshot({
      path: info.outputPath(`podcasts-${theme}.png`),
      animations: 'disabled',
    });
  }

  await card.click();
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    await expectContrast(page.locator('.podcast-meta-author'));
    const sort = page.locator('.podcast-sort-control');
    const heights = await page
      .locator(
        '.podcast-toolbar .podcast-search-input, .podcast-sort-control, .episode-filters button',
      )
      .evaluateAll((nodes) => nodes.map((node) => node.getBoundingClientRect().height));
    expect(heights).toHaveLength(5);
    expect(new Set(heights).size).toBe(1);
    const play = page.locator('.episode-play-btn').first();
    await play.hover();
    await expectContrast(play);
    const before = await sort.boundingBox();
    await page.locator('.podcast-search-input').focus();
    await expect(page.locator('.podcast-search-input')).toHaveCSS('transition-duration', '0s');
    expect(await sort.boundingBox()).toEqual(before);
    await expectContrast(page.locator('.podcast-available'));
    await expectContrast(page.locator('.ep-download-badge').first());
    await expectContrast(page.getByRole('button', { name: '全部', exact: true }));
    await page.screenshot({
      path: info.outputPath(`podcast-detail-${theme}.png`),
      animations: 'disabled',
    });
  }

  await page.locator('.episode-play-btn').first().click();
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    const playing = page.locator('.episode-queue-btn.active');
    await expect(playing).toBeDisabled();
    await expect(playing).toHaveCSS('opacity', '1');
    await expectContrast(playing);
    await expectBottomPlayButton(page, isMobile);
    await page.screenshot({
      path: info.outputPath(`podcast-transport-${theme}.png`),
      animations: 'disabled',
    });
  }
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.locator('.retro-radio')).toHaveAttribute('data-live', 'true');
  await page.getByRole('button', { name: '收音机暂停', exact: true }).click();
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    await expectReadableText(page.getByText('已暂停', { exact: true }), 12);
    await expectReadableText(page.locator('.retro-time small'), 11);
    await expectReadableText(page.locator('.retro-tuner-label').getByText('MHz'), 11);
    const radioPlay = page.locator('.fullscreen-controls .play-button');
    await expect(radioPlay).toHaveCSS('background-color', await tokenColor(radioPlay, '--accent'));
    await expectReadableText(page.locator('.retro-volume .retro-caption').last(), 11);
    await expectReadableText(page.getByText('跳过已听完', { exact: true }), 12);
    await expectReadableText(page.locator('.newspaper-edition time'), 12);
    await expectReadableText(page.locator('.newspaper-byline span').first(), 12);
    // Measure the text itself. The show button has a taller hit area than its label.
    const [showY, durationY] = await page
      .locator('.newspaper-byline > :is(button, span)')
      .evaluateAll((items) =>
        items.map((item) => {
          const range = document.createRange();
          range.selectNodeContents(item);
          return range.getBoundingClientRect().top;
        }),
      );
    expect(Math.abs(showY - durationY)).toBeLessThanOrEqual(1);
    await expectReadableText(page.locator('.newspaper-modes button').first(), 12);
    await page.locator('.retro-radio').scrollIntoViewIfNeeded();
    await page.screenshot({
      path: info.outputPath(`podcast-radio-${theme}.png`),
      animations: 'disabled',
    });
    if (isMobile) {
      await page.locator('.newspaper-reader').scrollIntoViewIfNeeded();
      await page.screenshot({
        path: info.outputPath(`podcast-journal-${theme}.png`),
        animations: 'disabled',
      });
    }
  }
  if (!isMobile) {
    await page.setViewportSize({ width: 680, height: 450 });
    const stage = (await page.locator('.podcast-stage').boundingBox())!;
    const transport = (await page.locator('.fullscreen-controls').boundingBox())!;
    expect(stage.x).toBeCloseTo(transport.x);
    expect(stage.width).toBeCloseTo(transport.width);
  }
});
