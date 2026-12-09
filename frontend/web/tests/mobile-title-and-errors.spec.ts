import { expect, test } from '@playwright/test';
import { captureThemes, login, section } from './helpers';
import { errorCodeMessage } from '../src/api';
import { applyLanguagePreference } from '../src/i18n';

test('手机端长标题不撑宽屏幕', async ({ page }) => {
  await page.setViewportSize({ width: 412, height: 892 });
  await login(page);

  const titleStyle = await page
    .locator('.track-title strong')
    .first()
    .evaluate((el) => {
      const computed = window.getComputedStyle(el);
      return {
        display: computed.display,
        minWidth: computed.minWidth,
        overflow: computed.overflow,
        textOverflow: computed.textOverflow,
        whiteSpace: computed.whiteSpace,
      };
    });

  expect(titleStyle.display).toBe('block');
  expect(titleStyle.minWidth).toBe('0px');
  expect(titleStyle.overflow).toBe('hidden');
  expect(titleStyle.textOverflow).toBe('ellipsis');

  await page.evaluate(() => {
    const title = document.querySelector('.track-title strong');
    if (title) {
      title.textContent =
        '这是一个超级超级超级超级超级超级超级超级超级超级超级超级超级长的音乐标题用于测试移动端排版撑宽问题';
    }
  });

  const scrollWidth = await page.evaluate(() => document.documentElement.scrollWidth);
  expect(scrollWidth).toBeLessThanOrEqual(412);
});

test('前端 API 错误码映射与网络异常处理', () => {
  applyLanguagePreference('zh');
  expect(errorCodeMessage('invalid_podcast_feed_url')).toBe('播客 RSS 源地址无效或不可访问。');
  expect(errorCodeMessage('invalid_podcast_audio_url')).toBe('播客音频地址无效或不可访问。');
  expect(errorCodeMessage('podcast_feed_too_large')).toBe('播客 RSS 源文件过大。');
  expect(errorCodeMessage('podcast_audio_too_large')).toBe('播客音频文件过大。');
  expect(errorCodeMessage('podcast_audio_upstream_failed')).toContain('播客源站暂时无法连接');
  expect(errorCodeMessage('remote_url_fake_ip')).toContain('WILDSTRING_PODCAST_ALLOW_FAKE_IP');
  expect(errorCodeMessage('podcast_audio_range_not_satisfiable')).toContain('超出了文件范围');
  expect(errorCodeMessage('invalid_podcast_network_policy')).toBe('播客网络策略设置无效。');
  expect(errorCodeMessage('some_random_code_not_in_dict')).toBe('操作未完成，请重试。');
  applyLanguagePreference('en');
  expect(errorCodeMessage('podcast_audio_upstream_failed')).not.toMatch(/[\u4e00-\u9fff]/);
  expect(errorCodeMessage('some_random_code_not_in_dict')).not.toMatch(/[\u4e00-\u9fff]/);
  applyLanguagePreference('zh');
});

test('手机兜底可以打开撒野助手、发送并切换对话历史', async ({ page }, info) => {
  test.skip(info.project.name !== 'mobile', 'Mobile fallback smoke test');
  await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  await section(page, '助手');
  const assistant = page.getByRole('region', { name: '撒野助手' });
  await expect(assistant.getByRole('heading', { name: '撒野助手' })).toBeVisible();
  await assistant.getByRole('button', { name: '新对话', exact: true }).click();
  await assistant.getByRole('textbox', { name: '给助手的消息' }).fill('晴天测试曲');
  await assistant.getByRole('button', { name: '发送', exact: true }).click();
  await expect(assistant.locator('article.assistant')).toContainText('晴天测试曲');
  await assistant.getByRole('button', { name: '收起最近对话' }).click();
  await expect(assistant.getByRole('complementary', { name: '最近对话' })).toHaveCount(0);
  await assistant.getByRole('button', { name: '展开最近对话' }).click();
  await expect(assistant.getByRole('complementary', { name: '最近对话' })).toBeVisible();
  expect(
    await page.evaluate(() => ({
      width: document.documentElement.scrollWidth,
      height: document.documentElement.scrollHeight,
    })),
  ).toEqual({ width: 390, height: 844 });
});

test('主页面共用页头基准，窄屏可浏览且通知弹层完整', async ({ page, isMobile }, info) => {
  test.setTimeout(90_000);
  const sizes = isMobile
    ? [{ width: 390, height: 844 }]
    : [
        { width: 1360, height: 900 },
        { width: 1024, height: 720 },
        { width: 1060, height: 720 },
        { width: 761, height: 720 },
        { width: 1920, height: 900 },
      ];
  await page.setViewportSize(sizes[0]);
  await page.route('**/api/v1/agent/notifications?*', (route) =>
    route.fulfill({
      json: {
        items: [
          {
            id: 'header-notice',
            event_id: 'header-event',
            event_type: 'draft.created',
            title: '歌单草案已准备好',
            summary: '',
            severity: 'info',
            task_id: null,
            draft_id: null,
            trace_id: null,
            created_at: '2026-12-08T08:00:00Z',
            read_at: null,
            version: 1,
            detail_route: null,
          },
        ],
        total: 1,
        next_cursor: null,
        unread_count: 1,
        high_watermark: 1,
      },
    }),
  );
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const title = `页头验收书目 ${info.project.name}`;
  const library = await page.request.post('/api/v1/book-libraries', {
    headers,
    data: { name: title },
  });
  expect(library.status()).toBe(201);
  const { id: libraryId } = await library.json();
  const book = await page.request.post('/api/v1/books/upload', {
    headers,
    multipart: {
      library_id: libraryId,
      file: {
        name: `${title}.txt`,
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n合成书目正文。'),
      },
    },
  });
  expect(book.status()).toBe(201);
  const bell = page.getByRole('button', { name: '通知中心', exact: true });
  await expect(bell.locator('.notification-corner-count')).toHaveText('1');
  const main = page.locator('main.library');
  const heading1 = main.locator('h1');
  // The default fixture has one library, so expose a second choice to exercise the switcher's layout.
  const libraries = await (await page.request.get('/api/v1/libraries')).json();
  await page.route('**/api/v1/libraries', (route) =>
    route.fulfill({
      json: [...libraries, { ...libraries[0], id: 'header-fixture', name: '页头验收音乐库' }],
    }),
  );
  const popover = page.getByRole('region', { name: '通知中心', exact: true });

  for (const size of sizes) {
    await page.setViewportSize(size);
    const capture = size.width === 1360 || size.width === 1024 || isMobile;
    let bellOrigin: { x: number; y: number } | undefined;
    let titleOrigin: { x: number; y: number } | undefined;
    for (const [view, heading, key] of [
      ['助手', '.assistant-page .workspace-heading', 'assistant'],
      ['整理', '.organize-heading', 'organize'],
      ['书架', '.bookshelf-heading', 'books'],
      ['书架', '.book-detail-topbar', 'book-detail'],
      ['播客', '.podcasts-header', 'podcasts'],
      ['推荐', '.discovery-hero', 'discover'],
      ['离线音乐', '.offline-heading', 'offline'],
      ['全部歌曲', '.topbar-music-overview', 'tracks'],
      ['专辑', '.topbar-music-overview', 'albums'],
      ['艺人', '.topbar-music-overview', 'artists'],
      ['歌单', '.topbar-music-overview', 'playlists'],
      ['我喜欢', '.topbar-music-overview', 'favorites'],
      ['收听记录', '.topbar-music-overview', 'listening'],
    ]) {
      if (!capture && size.width < 1360 && key !== 'tracks' && key !== 'podcasts') continue;
      await test.step(`${key} at ${size.width}`, async () => {
        await section(page, view);
        if (key === 'book-detail') {
          await page.getByLabel('书库', { exact: true }).selectOption(libraryId);
          await page
            .locator('.bookshelf-grid')
            .getByRole('button', { name: new RegExp(title) })
            .click();
        }
        const header = page.locator(heading);
        await expect(header).toBeVisible();
        const prefix = `page-header-${size.width}-${key}`;
        const music = heading === '.topbar-music-overview';
        if (key !== 'book-detail') {
          await expect(heading1).toHaveCount(1);
          await expect(heading1).toBeVisible();
        }
        if (isMobile) {
          await expect(main.locator('select.mobile-section')).toBeVisible();
        } else {
          if (music) await expect(header.getByLabel('选择音乐库')).toBeVisible();
          const bellBox = (await bell.boundingBox())!;
          const headerBox = (await header.boundingBox())!;
          const center = bellBox.y + bellBox.height / 2;
          bellOrigin ??= bellBox;
          expect(Math.abs(bellBox.x - bellOrigin.x)).toBeLessThanOrEqual(2);
          expect(Math.abs(bellBox.y - bellOrigin.y)).toBeLessThanOrEqual(2);
          expect(bellBox.y).toBe(20);
          expect(bellBox.height).toBe(44);
          expect(headerBox.y).toBe(20);
          const titleBox = key === 'book-detail' ? null : (await heading1.boundingBox())!;
          if (titleBox) {
            const titleRight = titleBox.x + titleBox.width;
            expect(titleRight).toBeLessThan(bellBox.x);
            titleOrigin ??= titleBox;
            await expect(heading1).toHaveCSS('font-size', '28px');
            expect(Math.abs(titleBox.x - titleOrigin.x)).toBeLessThanOrEqual(2);
            expect(Math.abs(titleBox.y - titleOrigin.y)).toBeLessThanOrEqual(2);
            expect(Math.abs(titleBox.y + titleBox.height / 2 - center)).toBeLessThanOrEqual(2);
          }
          const actions = music
            ? header.locator('.music-library-switcher-browse, form.search')
            : header.locator('button:visible, select:visible');
          if (music) await expect(actions).toHaveCount(2);
          const actionBoxes = await actions.evaluateAll((elements) =>
            elements.map((element) => element.getBoundingClientRect().toJSON()),
          );
          for (const box of actionBoxes) {
            if (music && size.width < 1060) {
              expect(box.y).toBeGreaterThanOrEqual(bellBox.y + bellBox.height);
              expect(box.right).toBeLessThanOrEqual(bellBox.x + bellBox.width);
            } else {
              expect(Math.abs(box.y + box.height / 2 - center)).toBeLessThanOrEqual(2);
              expect(box.right).toBeLessThanOrEqual(bellBox.x - 10);
              if (titleBox) expect(box.left).toBeGreaterThan(titleBox.x + titleBox.width);
            }
          }
          if (actionBoxes.length === 2 && music) {
            expect(actionBoxes[0].right).toBeLessThan(actionBoxes[1].left);
          }
          if (key === 'assistant' && size.width === 1360) {
            const messages = page.locator('.assistant-messages');
            await expect(messages).toBeVisible();
            expect((await messages.boundingBox())!.height).toBeGreaterThanOrEqual(520);
            expect(await page.evaluate(() => document.documentElement.scrollHeight)).toBe(900);
          }
        }
        expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(
          size.width,
        );
        if (capture) await captureThemes(page, header, info, prefix, { viewport: true });
        await bell.click();
        await expect(popover).toBeVisible();
        await expect(popover).toHaveCSS('z-index', '50');
        expect(
          await popover.evaluate((node) => {
            const { left, top, right, bottom, width, height } = node.getBoundingClientRect();
            return (
              left >= 0 &&
              top >= 0 &&
              right <= innerWidth &&
              bottom <= innerHeight &&
              [
                [left + 12, top + 12],
                [right - 12, bottom - 12],
                [left + width / 2, top + height / 2],
              ].every(([x, y]) => node.contains(document.elementFromPoint(x, y)))
            );
          }),
        ).toBe(true);
        expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(
          size.width,
        );
        if (key === 'assistant' && capture)
          await captureThemes(page, popover, info, `${prefix}-notifications`, { viewport: true });
        await page.keyboard.press('Escape');
        await expect(popover).toBeHidden();
        await expect(bell).toBeFocused();
        if (key === 'tracks' && size.width === 1060) {
          const search = header.getByRole('searchbox');
          await search.fill('每个关键词都不应该挤占页头操作空间'.repeat(12));
          await search.press('Enter');
          await expect(heading1).toHaveText('搜索结果');
          expect((await bell.boundingBox())?.y).toBe(20);
          expect((await header.boundingBox())?.height).toBe(44);
          await search.fill('');
          await search.press('Enter');
          await expect(heading1).toHaveText('歌曲');
        }
        if (key === 'book-detail') {
          await header.getByRole('button', { name: '返回书架' }).click();
          await expect(page.locator('.bookshelf-heading')).toBeVisible();
        }
        if (key === 'albums') {
          await page.locator('.album-card-main').first().click();
          const detail = main.locator('.album-heading');
          await expect(detail).toBeVisible();
          await expect(heading1).toHaveCount(1);
          await expect(detail.getByRole('heading', { level: 1 })).toBeVisible();
          if (bellOrigin) {
            const box = (await bell.boundingBox())!;
            expect(Math.abs(box.x - bellOrigin.x)).toBeLessThanOrEqual(2);
            expect(Math.abs(box.y - bellOrigin.y)).toBeLessThanOrEqual(2);
          }
          expect(
            await page.evaluate(() => document.documentElement.scrollWidth),
          ).toBeLessThanOrEqual(size.width);
          if (capture)
            await captureThemes(page, detail, info, `${prefix}-detail`, { viewport: true });
          await detail.getByRole('button', { name: '返回专辑' }).click();
          await expect(header).toBeVisible();
        }
      });
    }
  }
});
