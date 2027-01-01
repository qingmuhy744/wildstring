import { expect, test, type Locator, type Page, type TestInfo } from '@playwright/test';
import {
  chooseOption,
  captureExperience,
  assertLayoutInvariants,
  tokenColor,
  expectContrast,
  expectSidebarAligned,
  login,
  section,
  newTestShelf,
  personalSettings,
  podcastCatalog,
} from './helpers';

test('登录卡片直接进入表单并保留品牌区', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible();
  await expect(page.getByLabel('账号', { exact: true })).toBeFocused();
  await expect(page.getByLabel('密码', { exact: true })).toBeVisible();
  await expect(page.locator('.login-topbar .brand')).toBeVisible();
  const mark = page.locator('.login-topbar .brand img');
  await mark.evaluate(async (el: HTMLImageElement) => el.decode());
  const rect = await mark.boundingBox();
  expect(rect?.width).toBe(rect?.height);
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
  await expect(play).toHaveCSS('opacity', '0.48');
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

  if (isMobile) {
    await expect(mode).toBeHidden();
    return;
  }
  await mode.click();
  await expect(mode).toHaveAttribute('data-active', 'true');
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    await expect(mode).toHaveCSS('color', await tokenColor(mode, '--accent-text'));
  }
  for (let step = 0; step < 3; step++) await mode.click();
  await expect(mode).not.toHaveAttribute('data-active', 'true');
  await page.mouse.move(1, 1);
}

test('常用工具栏在宽窄窗口中保持同行对齐，异步加载不推开书架', async ({ page }) => {
  await login(page);
  const library = await newTestShelf(page);
  const created = await page.request.post('/api/v1/books', {
    headers: { 'X-Wildstring-Client': 'web' },
    multipart: {
      library_id: library,
      file: { name: '书架.txt', mimeType: 'text/plain', buffer: Buffer.from('第一章\n正文。') },
    },
  });
  expect(created.ok()).toBeTruthy();
  // A second row in the player must fit the same slot or it shifts the sidebar on resize.
  const bar = page.locator('.player');
  const barHeight = (await bar.boundingBox())!.height;
  async function inspect(group: string, selector: string) {
    const row = page.locator(group).first();
    await expect(row).toBeVisible();
    for (const width of [1440, 930]) {
      await page.setViewportSize({ width, height: 850 });
      expect((await bar.boundingBox())!.height, group + ' at ' + width).toBe(barHeight);
      const controls = await row.locator(selector).evaluateAll((nodes) =>
        nodes
          .map((node) => {
            const { x, y, height, width } = node.getBoundingClientRect();
            const { borderRadius } = getComputedStyle(node);
            return { x, y, height, width, borderRadius };
          })
          .filter((c) => c.width > 1 && c.height > 1),
      );
      await assertLayoutInvariants(page);
      expect(controls.length, group).toBeGreaterThan(1);
      for (const [index, control] of controls.entries()) {
        const where = group + ' at ' + width + ' control ' + index;
        expect(control.height, where).toBe(controls[0].height);
        expect(control.borderRadius, where).toBe(controls[0].borderRadius);
        const prev = controls[index - 1];
        if (prev && Math.abs(prev.y - control.y) < control.height / 2) {
          expect(Math.abs(prev.y - control.y), where).toBeLessThanOrEqual(1);
          expect(control.x, where).toBeGreaterThan(prev.x + prev.width);
        }
      }
    }
  }
  await inspect(
    '.library-toolbar .toolbar-actions',
    ':scope > button:not(.icon-button),.catalog-sort-control button',
  );
  await section(page, '播客');
  await inspect('.podcast-browse .podcasts-actions', '.podcasts-action-btn');
  let release!: () => void;
  const wait = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route('**/api/v1/book-libraries', async (route) => {
    await wait;
    await route.continue();
  });
  await section(page, '书架');
  const search = page.getByRole('searchbox', { name: '查找书籍' });
  await expect(page.locator('.bookshelf-batch-toggle')).toBeVisible();
  const before = await search.boundingBox();
  await expect(page.locator('#book-upload-unavailable')).toHaveCount(0);
  release();
  await expect(page.locator('.book-upload-target')).toBeVisible();
  expect(await search.boundingBox()).toEqual(before);
  await inspect('.bookshelf-heading-actions', 'button');
  await inspect('.bookshelf-filter-bar', '.ws-filter-pill');
  await inspect('.bookshelf-filter-bar', '.ws-tab');
  await section(page, '待审 AI 草案');
  await inspect('.organize-toolbar', ':scope > button');
  await personalSettings(page, 'playback');
  await inspect('.cast-settings-form', 'input,button');
});

test('窄窗口切换音乐与播客时通知位置稳定，搜索框不越界', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const bell = page.locator('.notification-entry');
  await expect(bell).toBeInViewport({ ratio: 1 });
  await expect(page.getByRole('search')).toBeInViewport({ ratio: 1 });
  const toolbar = page.locator('.library-toolbar');
  const actions = toolbar.locator('.toolbar-actions');
  const modes = (await toolbar.locator('.music-modes').boundingBox())!;
  const play = (await actions.locator('.collection-play').boundingBox())!;
  const refresh = (await toolbar.locator('.library-refresh').boundingBox())!;
  expect(play.y).toBeGreaterThanOrEqual(modes.y + modes.height);
  expect(play.x + play.width).toBeLessThan(refresh.x);
  expect(await actions.evaluate((node) => node.scrollWidth)).toBeLessThanOrEqual(
    await actions.evaluate((node) => node.clientWidth),
  );
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
  const anchor = await bell.boundingBox();
  await chooseOption(page.locator('.ws-select.mobile-section'), 'podcasts');
  await expect(page.locator('.podcasts-page')).toBeVisible();
  expect(await bell.boundingBox()).toEqual(anchor);
});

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
        .getByRole('button', { name: '音乐', exact: true });
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    await expectBottomPlayButton(page, isMobile);
    const surface = await player.evaluate((bar) => {
      const style = getComputedStyle(bar, '::before');
      return {
        color: style.backgroundColor,
        border: style.borderTopColor,
        widths: [
          style.borderTopWidth,
          style.borderRightWidth,
          style.borderBottomWidth,
          style.borderLeftWidth,
        ],
        radius: style.borderRadius,
        filter: style.backdropFilter,
        inset: [style.left, style.right, style.bottom].map(parseFloat),
      };
    });
    expect(surface.color).toBe(await tokenColor(player, '--player-glass'));
    expect(surface.border).toBe(await tokenColor(player, '--player-rim'));
    expect(surface.widths).toEqual(Array(4).fill('1px'));
    expect(surface.radius).toBe('16px');
    expect(surface.filter).toBe('blur(20px)');
    expect(surface.inset).toEqual([0, 0, 0]);
    if (isMobile) {
      await expect(player).toHaveCSS('height', '64px');
      await expect(player.locator('.transport-buttons button:visible')).toHaveCount(1);
      await expect(player.locator('.timeline time').first()).toBeHidden();
    } else {
      await expectSidebarAligned(page);
      await expectReadableText(player.locator('.timeline time').first(), 11);
      await expectContrast(player.locator('.timeline time').first(), theme);
    }
    const centers = await player.locator('.transport-buttons svg:visible').evaluateAll((icons) =>
      icons.map((icon) => {
        const box = icon.getBoundingClientRect();
        return box.y + box.height / 2;
      }),
    );
    expect(Math.max(...centers) - Math.min(...centers)).toBeLessThanOrEqual(1);
    await expectReadableText(table.getByRole('columnheader', { name: '歌曲 / 艺人' }), 11);
    await expectContrast(player.locator('.player-meta-link').first(), theme);
    await expectReadableText(player.getByRole('button', { name: '播放队列' }).locator('small'), 11);
    await expectContrast(title);
    await expectContrast(track.locator('time'));
    if (isMobile) await expect(selectedView).toHaveAttribute('data-value', 'music');
    else await expect(selectedView).toHaveAttribute('aria-current', 'page');
    await selectedView.hover();
    await expectContrast(selectedView);
    await page.mouse.move(1, 1);
    if (isMobile) {
      await expectReadableText(selectedView, 12);
      await expectReadableText(page.getByRole('button', { name: /刷新曲库/ }), 12);
      await expectReadableText(page.getByRole('button', { name: '播放全部', exact: true }), 12);
    } else {
      await expectReadableText(page.locator('.sidebar-group .nav-label').first(), 12);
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
    await expectSidebarAligned(page);
    const start = (await themeToggle.boundingBox())!;
    const logout = (await logoutLink.boundingBox())!;
    expect(Math.abs(start.y + start.height / 2 - logout.y - logout.height / 2)).toBeLessThanOrEqual(
      1,
    );
    expect(start.x + start.width).toBeLessThanOrEqual(logout.x);
    for (const name of ['跟随系统', '深色', '浅色']) {
      await expect(themeToggle).toHaveAccessibleName(`外观：${name}`);
      await expect(themeToggle.locator('svg')).toBeVisible();
      expect(await themeToggle.boundingBox()).toEqual(start);
      expect(await logoutLink.boundingBox()).toEqual(logout);
      await themeToggle.press('Enter');
    }
    await page.screenshot({
      path: info.outputPath('sidebar-900-narrow.png'),
      animations: 'disabled',
    });
    await page.setViewportSize({ width: 1360, height: 900 });
  }
});

test('播客列表与全屏播放显示可辨认的操作和时间', async ({ page, isMobile }, info) => {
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
  const scope = page.locator('.podcast-episode-scope');
  await expect(scope.getByRole('button', { name: /服务器已有/ })).toHaveAttribute(
    'aria-pressed',
    'true',
  );
  await expect(page.locator('.episode-title-button').first()).toBeVisible();
  await expect(page.locator('.ep-download-badge')).toHaveCount(0);
  await scope.getByRole('button', { name: /全部单集/ }).click();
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
  await expect(page.locator('.episode-artwork')).toBeVisible();
  await page
    .locator('.fullscreen-controls')
    .getByRole('button', { name: '暂停', exact: true })
    .click();
  await page.mouse.move(1, 1);
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    await expectReadableText(page.locator('.fullscreen-controls .timeline time').first(), 11);
    const playButton = page.locator('.fullscreen-controls .play-button');
    await expect(playButton).toHaveCSS(
      'background-color',
      await tokenColor(playButton, '--accent'),
    );
    await expectReadableText(page.getByText('跳过已听完', { exact: true }), 12);
    await expectReadableText(page.locator('.episode-notes-edition time'), 12);
    await expectReadableText(page.locator('.episode-notes-byline span').first(), 12);
    // Measure the text itself. The show button has a taller hit area than its label.
    const [showY, durationY] = await page
      .locator('.episode-notes-byline > :is(button, span)')
      .evaluateAll((items) =>
        items.map((item) => {
          const range = document.createRange();
          range.selectNodeContents(item);
          return range.getBoundingClientRect().top;
        }),
      );
    expect(Math.abs(showY - durationY)).toBeLessThanOrEqual(1);
    await expectReadableText(page.locator('.episode-notes-modes button').first(), 12);
    await page.locator('.episode-artwork').scrollIntoViewIfNeeded();
    await page.screenshot({
      path: info.outputPath(`podcast-radio-${theme}.png`),
      animations: 'disabled',
    });
    if (isMobile) {
      await page.locator('.episode-notes-reader').scrollIntoViewIfNeeded();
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
