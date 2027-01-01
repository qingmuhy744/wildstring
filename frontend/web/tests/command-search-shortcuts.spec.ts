import {
  inspectOptions,
  openBookLibrary,
  audio,
  captureExperience,
  captureThemes,
  leaveSettings,
  login,
  personalSettings,
  section,
  test,
} from './helpers';
import { expect } from '@playwright/test';

const headers = { 'X-Wildstring-Client': 'web' };
test('从搜索框进入当前高亮歌曲并用左右键选择下一首播放', async ({ page }, info) => {
  await login(page);
  await page.locator('.track-row .track-title').first().click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  const source = (await audio(page)).source;
  await page.keyboard.press('Control+k');
  const dialog = page.getByRole('dialog', { name: '搜索音乐' });
  const input = dialog.getByRole('combobox', { name: '搜索音乐' });
  await expect(input).toBeFocused();
  await expect(dialog.getByRole('heading')).toHaveCount(0);
  await expect(dialog).toHaveCSS('transition-duration', '0s');
  const footer = dialog.locator('footer');
  await input.fill('测试');
  await expect(footer).toContainText('Tab');
  await input.press('ArrowDown');
  await expect(input).toHaveAttribute('aria-activedescendant', 'match-1');
  await input.press('ArrowLeft');
  expect(await input.evaluate((node: HTMLInputElement) => node.selectionStart)).toBe(1);
  await expect(footer).not.toContainText('← →');
  const second = dialog.locator('.command-result').nth(1);
  const title = await second.locator('strong').innerText();
  await input.press('Tab');
  await expect(second.getByRole('button').first()).toBeFocused();
  await expect(footer).toContainText('← →');
  await page.keyboard.press('ArrowRight');
  await expect(second.getByRole('button', { name: '下一首播放' })).toBeFocused();
  await expect(footer).not.toContainText('播放或打开');
  await captureThemes(page, dialog, info, 'command-row');
  await page.keyboard.press('Enter');
  await expect(dialog).toHaveCount(0);
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  await expect(page.locator('.queue-panel li').nth(1)).toContainText(title);
  expect((await audio(page)).source).toBe(source);
  await page.keyboard.press('Escape');
  await page.keyboard.press('Control+k');
  await input.fill('测试');
  await expect(dialog.getByText('合成测试专辑', { exact: true })).toBeVisible();
  const album = dialog.locator('.command-result').filter({ hasText: '合成测试专辑' });
  await album.getByRole('button').focus();
  await expect(footer).not.toContainText('Shift + Enter');
  await expect(footer).not.toContainText('← →');
});

test('全局搜索四类授权结果、回焦、空态与失败重试', async ({ page }) => {
  await login(page);
  const list = await (
    await page.request.post('/api/v1/playlists', {
      headers,
      data: { name: '测试清单', kind: 'manual' },
    })
  ).json();
  try {
    await page.reload();
    await page.locator('.track-row .track-title').first().click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    const source = (await audio(page)).source;
    const filter = page.locator('#search');
    await filter.fill('晴天');
    await filter.press('Enter');
    await expect(page.locator('.track-row')).toHaveCount(1);
    await filter.focus();
    const before = await page.evaluate(() => scrollY);
    await page.keyboard.press('Control+k');
    const dialog = page.getByRole('dialog', { name: '搜索音乐' });
    const input = dialog.getByRole('combobox', { name: '搜索音乐' });
    await expect(input).toBeFocused();
    await input.fill('测试');
    for (const label of ['歌曲', '艺人', '专辑', '歌单'])
      await expect(dialog.getByRole('columnheader', { name: label, exact: true })).toBeVisible();
    await expect(dialog.getByText('合成测试专辑', { exact: true })).toBeVisible();
    const picker = dialog.getByRole('combobox', { name: /^将 .+ 加入歌单$/ }).first();
    await inspectOptions(picker, async (options) => {
      await expect(options.filter({ hasText: list.name })).toHaveCount(1);
      await expect(options.filter({ hasText: '我喜欢' })).toHaveCount(0);
    });
    await captureExperience(page, 'music-results');
    expect((await audio(page)).source).toBe(source);
    await input.press('ArrowUp');
    await expect(dialog.locator('.command-result').last()).toHaveAttribute('aria-selected', 'true');
    await input.press('ArrowDown');
    await expect(input).toHaveAttribute('aria-activedescendant', 'match-0');
    const rows = dialog.getByRole('row').filter({ has: page.getByRole('gridcell') });
    const first = rows.first().getByRole('button').first();
    await first.press('Tab');
    await expect(rows.nth(1).getByRole('button').first()).toBeFocused();
    await expect(rows.nth(1)).toHaveAttribute('aria-selected', 'true');
    await page.keyboard.press('Shift+Tab');
    await expect(first).toBeFocused();
    await page.keyboard.press('ArrowRight');
    await expect(rows.first().getByRole('button', { name: '下一首播放' })).toBeFocused();
    await page.keyboard.press('ArrowRight');
    await expect(picker).toBeFocused();
    await page.keyboard.press('ArrowLeft');
    await page.keyboard.press('ArrowLeft');
    await expect(first).toBeFocused();
    await input.fill('没有匹配的关键词000');
    await expect(dialog.getByRole('status')).toContainText('没有匹配');
    await captureExperience(page, 'music-empty');
    await page.route('**/api/v1/artists?*', (route) => route.abort(), { times: 1 });
    await input.fill('测试');
    await expect(dialog.getByRole('alert')).toContainText('搜索失败');
    await expect(dialog.getByRole('columnheader', { name: '歌曲', exact: true })).toBeVisible();
    await captureExperience(page, 'music-error');
    await dialog.getByRole('button', { name: '重试加载' }).click();
    await expect(dialog.locator('.command-result').first()).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(filter).toBeFocused();
    await expect(filter).toHaveValue('晴天');
    await expect(page.locator('.track-row')).toHaveCount(1);
    expect(await page.evaluate(() => scrollY)).toBe(before);
    const trigger = page.locator('.command-trigger');
    await trigger.click();
    await page.mouse.click(8, 8);
    await expect(trigger).toBeFocused();
    await page.keyboard.press('Meta+k');
    await input.fill('测试清单');
    await expect(dialog.locator('.command-result')).toHaveCount(1);
    await input.press('Enter');
    await expect(page.getByRole('heading', { name: list.name })).toBeVisible();
  } finally {
    await page.request.delete('/api/v1/playlists/' + list.id + '?version=' + list.version, {
      headers,
    });
  }
});

test('浏览键、播放控制、下一首与快捷键帮助，输入和组合态不接管', async ({ page }) => {
  await login(page);
  const filter = page.locator('#search');
  await filter.pressSequentially('jk ?');
  await expect(filter).toHaveValue('jk ?');
  await filter.fill('');
  await filter.blur();
  for (const init of [{ isComposing: true }, { keyCode: 229 }]) {
    for (const key of ['j', 'k', 'Enter', ' ', '?'])
      await page.locator('body').dispatchEvent('keydown', { key, ...init });
  }
  await expect(page.locator('[data-key-selected],dialog[open]')).toHaveCount(0);
  const rows = page.locator('.track-row');
  await page.keyboard.press('j');
  await page.keyboard.press('j');
  await expect(rows.nth(1)).toHaveAttribute('data-key-selected', '');
  await page.keyboard.press('k');
  await expect(rows.first()).toHaveAttribute('data-key-selected', '');
  await page.keyboard.press('Enter');
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.keyboard.press('Space');
  await expect.poll(async () => (await audio(page)).paused).toBe(true);
  const source = (await audio(page)).source;
  await page.keyboard.press('j');
  await page.keyboard.press('Shift+Enter');
  await page.keyboard.press('?');
  await expect(page.getByRole('dialog', { name: '键盘快捷键' })).toBeVisible();
  await captureExperience(page, 'shortcuts');
  await page.keyboard.press('?');
  await expect(page.getByTestId('continuous-list')).toBeFocused();
  await page.keyboard.press('Control+k');
  const search = page
    .locator('.command-search')
    .getByRole('combobox', { name: '搜索音乐', exact: true });
  await search.fill('晴天');
  await expect(page.locator('.command-result').first()).toBeVisible();
  await search.press('Shift+Enter');
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  await expect(page.locator('.queue-panel li')).toHaveCount(4);
  await expect(page.locator('.queue-panel li').nth(1)).toContainText('晴天测试曲');
  expect((await audio(page)).source).toBe(source);
  await page.keyboard.press('Escape');
  await expect(page.locator('.queue-panel')).toHaveCount(0);

  await page.evaluate(() => {
    window.dispatchEvent(
      new KeyboardEvent('keydown', {
        key: '˚',
        code: 'KeyK',
        metaKey: true,
        bubbles: true,
        cancelable: true,
      }),
    );
  });
  await expect(page.getByRole('dialog', { name: '搜索音乐' })).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog', { name: '搜索音乐' })).toHaveCount(0);

  await page.locator('.notification-entry').click();
  await expect(page.locator('#notification-popover')).toBeVisible();
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  await expect(page.locator('.notification-popover-wrap')).toBeHidden();
  await expect(page.locator('#notification-popover')).toHaveCount(0);
  await page.keyboard.press('Escape');
  await expect(page.locator('.queue-panel')).toHaveCount(0);
  await expect(page.locator('#notification-popover')).toHaveCount(0);
});

test('逐行打点保留 Space', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '歌曲操作 夜晚测试曲' }).click();
  await page.getByRole('button', { name: '编辑歌曲信息' }).click();
  const dialog = page.getByRole('dialog', { name: '编辑歌曲信息' });
  await dialog.getByRole('button', { name: '歌词', exact: true }).click();
  await dialog.getByLabel('歌词内容', { exact: true }).fill('第一句\n第二句');
  await dialog.getByRole('button', { name: '逐行打点', exact: true }).click();
  await dialog.getByRole('button', { name: '播放打点歌曲' }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await expect(dialog.getByRole('button', { name: '下一句（空格）', exact: true })).toBeEnabled();
  await dialog.getByLabel('逐行打点工作区').press('Space');
  await expect(dialog.getByLabel('第 1 句时间（秒）')).not.toHaveValue('');
  expect((await audio(page)).paused).toBe(false);
});

test('阅读器内不触发音乐快捷键', async ({ page }) => {
  await login(page);
  const title = '键盘阅读' + Date.now();
  const { id } = await (
    await page.request.post('/api/v1/book-libraries', { headers, data: { name: title } })
  ).json();
  const uploaded = await page.request.post('/api/v1/books', {
    headers,
    multipart: {
      library_id: id,
      file: {
        name: title + '.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n键盘测试正文。'),
      },
    },
  });
  expect(uploaded.status()).toBe(201);
  await section(page, '书架');
  await openBookLibrary(page, id);
  await page
    .locator('.bookshelf-grid')
    .getByRole('button', { name: new RegExp(title) })
    .click();
  await page.getByRole('button', { name: '阅读', exact: true }).click();
  const reader = page.locator('.book-reader');
  await expect(reader).toBeVisible();
  for (const key of ['j', 'k', '?', ' ', 'Enter']) await reader.dispatchEvent('keydown', { key });
  await expect(page.locator('.desktop-dialog,[data-key-selected]')).toHaveCount(0);
  await expect(reader).toBeVisible();
});

test('长列表滚动位置、迟到的请求、失权与全屏打开专辑', async ({ page }) => {
  await login(page);
  const [song] = (await (await page.request.get('/api/v1/tracks')).json()).items;
  await page.route('**/api/v1/tracks?*', (route) => {
    const params = new URL(route.request().url()).searchParams;
    if (params.get('q') !== '长列表') return route.continue();
    return route.fulfill({
      json: {
        offset: 0,
        total: 30,
        limit: 50,
        items: Array.from({ length: 30 }, (_, i) => ({ ...song, id: 'row-' + i })),
      },
    });
  });
  await page.locator('#search').fill('长列表');
  await page.locator('#search').press('Enter');
  await expect(page.locator('.track-row')).toHaveCount(30);
  const trigger = page.locator('.track-row .track-title').nth(21);
  await trigger.focus();
  const y = await page.evaluate(() => scrollY);
  expect(y).toBeGreaterThan(0);
  await page.keyboard.press('Control+k');
  const input = page
    .locator('.command-search')
    .getByRole('combobox', { name: '搜索音乐', exact: true });
  let release!: () => void;
  const pending = new Promise<void>((resolve) => (release = resolve));
  await page.route(
    '**/api/v1/artists?*',
    async (route) => {
      await pending;
      await route.fulfill({ json: { items: [{ id: 'stale', name: '过期结果', track_count: 1 }] } });
    },
    { times: 1 },
  );
  const requested = page.waitForRequest('**/api/v1/artists?*');
  await input.fill('延迟');
  await requested;
  await expect(page.locator('.command-search [role=status]')).toHaveText('正在加载…');
  await input.fill('夜晚');
  await expect(page.locator('.command-result').first()).toContainText('夜晚测试曲');
  release();
  await page.mouse.move(4, 4);
  await page.mouse.wheel(0, 300);
  await page.route(
    '**/api/v1/albums?*',
    (route) => route.fulfill({ status: 403, json: { detail: 'forbidden' } }),
    { times: 1 },
  );
  await input.fill('测试');
  await expect(page.locator('.command-search [role=alert]')).toContainText('无权搜索');
  await expect(page.locator('.command-search')).not.toContainText('过期结果');
  await input.press('Escape');
  await expect(trigger).toBeFocused();
  expect(await page.evaluate(() => scrollY)).toBe(y);
  await page.keyboard.press('Control+k');
  await input.fill('夜晚');
  await expect(page.locator('.command-result').first()).toContainText('夜晚测试曲');
  await page.locator('.command-open').first().press('Enter');
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.locator('.fullscreen-player')).toBeVisible();
  await page.keyboard.press('Control+k');
  await input.fill('合成测试专辑');
  await page.locator('.command-open').getByText('合成测试专辑', { exact: true }).click();
  await expect(page.locator('.fullscreen-player')).toBeHidden();
  await expect(page.getByRole('heading', { name: '合成测试专辑', exact: true })).toBeVisible();
});

test('侧栏与关于页打开键盘快捷键，中文问号与输入态保护正确', async ({ page }, info) => {
  await login(page);
  const helpEntry = page.locator('.sidebar-bottom .shortcut-help-entry');
  const helpDialog = page.getByRole('dialog', { name: '键盘快捷键' });

  await helpEntry.click();
  await expect(helpDialog).toBeVisible();
  await expect(helpDialog).toContainText('播放与导航');
  await expect(helpDialog).toContainText('全局音量');
  await expect(helpDialog).toContainText('聚焦音量滑杆后');
  await expect(helpDialog).toContainText('Shift + ↑ / ↓');
  await expect(helpDialog).toContainText(/Option \+ ↑ \/ ↓|Alt \+ ↑ \/ ↓/);
  await expect(helpDialog).toContainText('M');
  await expect(helpDialog).toContainText('PageUp / PageDown');
  await expect(helpDialog).toContainText('Home / End');
  await expect
    .poll(() =>
      helpDialog
        .locator('.shortcut-help-body')
        .evaluate((el) => el.scrollHeight <= el.clientHeight),
    )
    .toBe(true);
  await expect(helpDialog.getByText('调至静音或最大')).toBeInViewport({ ratio: 1 });
  await captureThemes(page, helpDialog, info, 'shortcut-help');
  await page.keyboard.press('Escape');
  await expect(helpDialog).toHaveCount(0);
  await expect(helpEntry).toBeFocused();

  await helpEntry.evaluate((el: HTMLElement) => el.blur());
  const dispatchChineseQuestion = () =>
    page.evaluate(() => {
      window.dispatchEvent(
        new KeyboardEvent('keydown', {
          key: '？',
          code: 'Slash',
          shiftKey: true,
          bubbles: true,
          cancelable: true,
        }),
      );
    });
  await dispatchChineseQuestion();
  await expect(helpDialog).toBeVisible();
  await dispatchChineseQuestion();
  await expect(helpDialog).toHaveCount(0);

  const filter = page.locator('#search');
  await filter.focus();
  await filter.press('Shift+ArrowUp');
  await filter.press('Alt+ArrowUp');
  await filter.pressSequentially('m？');
  await expect(filter).toHaveValue('m？');
  await expect(page.locator('.player .volume')).toContainText('80%');
  await expect(helpDialog).toHaveCount(0);
  await filter.fill('');
  await filter.blur();

  await page.evaluate(() => {
    for (const init of [
      { key: 'ArrowUp', shiftKey: true },
      { key: 'ArrowUp', altKey: true },
      { key: 'm' },
      { key: '？', code: 'Slash', shiftKey: true },
    ]) {
      window.dispatchEvent(
        new KeyboardEvent('keydown', {
          ...init,
          isComposing: true,
          bubbles: true,
          cancelable: true,
        }),
      );
    }
  });
  await expect(page.locator('.player .volume')).toContainText('80%');
  await expect(helpDialog).toHaveCount(0);

  const about = await personalSettings(page, 'about');
  const shortcutsCard = about.locator('.about-shortcuts');
  await expect(shortcutsCard).toContainText('键盘快捷键');
  await captureThemes(page, about, info, 'about-shortcuts');
  const openBtn = shortcutsCard.getByRole('button', { name: '查看快捷键', exact: true });
  await openBtn.click();
  await expect(helpDialog).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(helpDialog).toHaveCount(0);
  await expect(openBtn).toBeFocused();

  const defaultViewport = page.viewportSize()!;
  await page.setViewportSize({ width: 1024, height: 768 });
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
  const shortcutsBox = (await shortcutsCard.boundingBox())!;
  const playerBox = (await page.locator('.player').boundingBox())!;
  expect(shortcutsBox.y + shortcutsBox.height).toBeLessThan(playerBox.y);
  await page.setViewportSize(defaultViewport);

  await leaveSettings(page);
  await section(page, '歌曲');
  await captureThemes(page, page.locator('.sidebar'), info, 'sidebar-shortcuts');
  await page.setViewportSize({ width: 900, height: 800 });
  await captureThemes(page, page.locator('.sidebar'), info, 'sidebar-shortcuts-900');
});

test('慢歌单不阻塞歌曲，提前回车只插播一次，上一首和下一首衔接原队列', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  const source = (await audio(page)).source;
  let release!: () => void;
  const held = new Promise<void>((resolve) => (release = resolve));
  // Album search can match the same text. For the early Enter, make the song arrive first.
  await page.route(/\/api\/v1\/(playlists|albums|artists)\?.*limit=6/, async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname.endsWith('/playlists') || url.searchParams.get('q') === '夜晚') await held;
    await route.continue();
  });
  await page.keyboard.press('Control+k');
  const input = page.locator('.command-search input[data-initial-focus]');
  try {
    await input.fill('晴天');
    await expect(page.locator('.command-open').first()).toContainText('晴天测试曲');
    await input.fill('夜晚');
    await input.press('Enter');
    await expect(input).toHaveCount(0);
    await expect.poll(async () => (await audio(page)).source).not.toBe(source);
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
    const rows = page.locator('.queue-panel li');
    await expect(rows).toHaveCount(3);
    await expect(rows.nth(1)).toContainText('夜晚测试曲');
    await page.keyboard.press('Escape');
    await page.getByRole('button', { name: '上一首', exact: true }).click();
    await expect.poll(async () => (await audio(page)).source).toBe(source);
    await page.getByRole('button', { name: '下一首', exact: true }).click();
    await expect.poll(async () => (await audio(page)).source).not.toBe(source);
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    // play() can clear paused before the new source has loaded its metadata.
    await expect.poll(async () => (await audio(page)).duration).toBeGreaterThan(0);
    await page
      .locator('audio')
      .evaluate((el: HTMLAudioElement) => (el.currentTime = el.duration - 0.1));
    await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
    await expect(rows.nth(2)).toHaveAttribute('aria-current', 'true');
    // A mode explicitly chosen on the inserted song supersedes the one-off return.
    await rows.nth(1).locator('.track-title').click();
    await page.keyboard.press('Escape');
    await page.getByRole('button', { name: '播放模式：顺序播放' }).click();
    await page.getByRole('button', { name: '播放模式：列表循环' }).click();
    await expect.poll(async () => (await audio(page)).duration).toBeGreaterThan(0);
    await page.locator('audio').evaluate(async (el: HTMLAudioElement) => {
      const ended = new Promise((done) => el.addEventListener('ended', done, { once: true }));
      el.currentTime = el.duration - 0.1;
      await ended;
    });
    await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
    await expect(rows.nth(1)).toHaveAttribute('aria-current', 'true');
  } finally {
    release();
  }
});

test('提前回车跟随本次输入，改词、组词和关闭取消，Shift+Enter 只排下一首', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  const source = (await audio(page)).source;
  const input = page.locator('.command-search input[data-initial-focus]');
  const first = page.locator('.command-open').first();
  await page.keyboard.press('Control+k');
  await input.fill('晴天');
  await input.press('Enter');
  await input.fill('夜晚');
  await expect(first).toContainText('夜晚测试曲');
  await input.fill('晴天');
  await input.press('Enter');
  await input.dispatchEvent('compositionstart');
  await input.dispatchEvent('keydown', { key: 'Enter', isComposing: true });
  await input.dispatchEvent('compositionend');
  await expect(first).toContainText('晴天测试曲');
  await input.fill('夜晚');
  await input.press('Enter');
  await input.press('Escape');
  await expect(input).toHaveCount(0);
  await page.keyboard.press('Control+k');
  await input.fill('晴天');
  await expect(first).toContainText('晴天测试曲');
  await input.fill('夜晚');
  await input.press('Shift+Enter');
  await expect(input).toHaveCount(0);
  await page.getByRole('button', { name: '播放队列', exact: true }).last().click();
  await expect(page.locator('.queue-panel li')).toHaveCount(3);
  await expect(page.locator('.queue-panel li').nth(1)).toContainText('夜晚测试曲');
  expect((await audio(page)).source).toBe(source);
});
