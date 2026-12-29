import { expect, type Page } from '@playwright/test';
import type { ReviewTrack } from '../src/metadata-review';
import { captureExperience, login, section, test } from './helpers';

async function fixture(
  page: Page,
  options: {
    large?: boolean;
    multiple?: boolean;
    paged?: boolean;
    fromReview?: boolean;
    mixed?: boolean;
  } = {},
) {
  const versions = [1, 1];
  const pages: { limit: number; offset: number }[] = [];
  const applied = new Set<string>();
  let coverLoaded: (() => void) | undefined;
  const submissions: Record<string, unknown>[] = [];
  let failOnce = false;
  let failRejection = false;
  const rejections: Record<string, unknown>[] = [];
  const rejected = new Set<string>();
  const rows = (): ReviewTrack[] =>
    [0, 1].map((i) => ({
      library_id: 'demo',
      track_number: null,
      disc_number: null,
      lyric_candidate_count: options.mixed && i === 0 ? 1 : 0,
      id: `review-${i}`,
      title: `摇滚测试 ${i + 1}`,
      artists: ['测试乐队'],
      album: '现场录音',
      album_id: 'review-album',
      has_cover: false,
      metadata_version: versions[i],
      current: { title: `摇滚测试 ${i + 1}`, genres: [], composers: ['人工作者'] },
      original: { title: `摇滚测试 ${i + 1}`, genres: [], composers: ['原作者'] },
      overrides: { composers: ['人工作者'] },
      suggestions: [
        {
          id: `candidate-${i}`,
          metadata_version: 1,
          provider: 'musicbrainz',
          source_url: 'https://musicbrainz.org/',
          fields:
            options.mixed && i === 0
              ? { title: '摇滚测试 1' }
              : {
                  genres: ['Rock'],
                  composers: ['建议作者'],
                  ...(options.multiple ? { album: '原始专辑', release_date: '2011-03-24' } : {}),
                  ...(options.large ? { description: '用于核对滚动的长资料。'.repeat(120) } : {}),
                },
          duplicate_count: 2,
          candidate_digest: 'a'.repeat(64),
          match: { score: 98 },
          cover_url: 'https://coverartarchive.org/test.jpg',
        },
        ...(options.multiple
          ? [
              {
                id: `alternate-${i}`,
                metadata_version: 1,
                provider: 'musicbrainz',
                source_url: 'https://musicbrainz.org/',
                fields: { album: '演唱会现场版', release_date: '2022-01-01' },
                candidate_digest: 'c'.repeat(64),
                match: { score: 0.67 },
                cover_url: null,
              },
            ]
          : []),
        {
          id: `stale-${i}`,
          metadata_version: 0,
          provider: 'lastfm',
          source_url: null,
          fields: { genres: ['Old'] },
          candidate_digest: 'b'.repeat(64),
          match: {},
          cover_url: null,
        },
      ].filter((candidate) => !rejected.has(candidate.id) && !applied.has(candidate.id)),
    }));
  await page.route('**/api/v1/agent/metadata-review**', async (route) => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith('/albums'))
      return route.fulfill({
        json: {
          items: Array.from({ length: options.large ? 60 : 1 }, (_, i) => ({
            id: i ? `album-${i}` : 'review-album',
            title: i ? `滚动专辑 ${i}` : '现场录音',
            artists: ['测试乐队'],
            count: rows().filter((row) =>
              row.suggestions.some(
                (candidate) => candidate.metadata_version === row.metadata_version,
              ),
            ).length,
          })),
          total: options.large ? 60 : 1,
        },
      });
    if (path.endsWith('/reject')) {
      const body = route.request().postDataJSON();
      rejections.push(body);
      if (failRejection) {
        failRejection = false;
        return route.abort('failed');
      }
      const ids = body.suggestion_id
        ? [body.suggestion_id]
        : rows()
            .find((row) => row.id === body.track_id)!
            .suggestions.map((candidate) => candidate.id);
      for (const id of ids) rejected.add(id);
      return route.fulfill({
        json: { status: 'ignored', ignored_count: ids.length, already_ignored: !ids.length },
      });
    }
    if (path.endsWith('/cover'))
      return route.fulfill({
        json: {
          id: 'review-cover',
          kind: 'cover',
          version: 1,
          status: 'pending',
          payload: { targets: rows().map((t) => ({ track_id: t.id, metadata_version: 1 })) },
          preview_digest: 'fixed-preview',
        },
      });
    if (path.endsWith('/accept')) {
      const body = route.request().postDataJSON();
      submissions.push(body);
      if (failOnce) {
        failOnce = false;
        return route.abort('failed');
      }
      for (const item of body.items) {
        applied.add(item.suggestion_id);
        versions[Number(item.track_id.split('-').at(-1))]++;
      }
      return route.fulfill({
        json: { status: 'applied', draft: { id: 'receipt', status: 'applied' } },
      });
    }
    const items = rows();
    if (options.mixed) {
      const row = items[0];
      items.unshift({
        ...row,
        id: 'no-op',
        title: '旧资料',
        current: { ...row.current, title: '旧资料' },
        lyric_candidate_count: 0,
        suggestions: [
          { ...row.suggestions[0], id: 'unchanged', fields: { title: '旧资料' }, cover_url: null },
        ],
      });
    }
    const params = new URL(route.request().url()).searchParams;
    const limit = Number(params.get('limit'));
    const offset = Number(params.get('offset'));
    pages.push({ limit, offset });
    if (options.paged) {
      const unchanged = Array.from({ length: 100 }, (_, i) => ({
        ...items[0],
        id: `old-${i}`,
        title: `旧曲 ${i}`,
        suggestions: [{ ...items[0].suggestions[0], fields: items[0].current, cover_url: null }],
      }));
      items.unshift(...unchanged);
    }
    return route.fulfill({
      json: {
        items: items.slice(offset, offset + limit),
        total: items.length,
        limit,
        offset,
        album_id: 'review-album',
        provider_names: { musicbrainz: 'MusicBrainz', lastfm: 'Last.fm' },
      },
    });
  });
  await page.route('**/api/v1/agent/drafts/review-cover/cover-preview?*', async (route) => {
    await new Promise<void>((resolve) => {
      coverLoaded = resolve;
    });
    return route.fulfill({
      contentType: 'image/png',
      body: Buffer.from(
        'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aF1cAAAAASUVORK5CYII=',
        'base64',
      ),
    });
  });
  await login(page);
  if (options.fromReview) {
    await section(page, '待确认');
    await expect(page.getByText('1 张专辑有待核对的资料', { exact: true })).toBeVisible();
    await page.getByRole('button', { name: '核对歌曲资料', exact: true }).click();
  } else {
    await section(page, '管理');
    await expect(page.getByRole('region', { name: '曲库概览', exact: true })).toBeVisible();
    await expect(page.getByRole('combobox', { name: '选择音乐库', exact: true })).toHaveCount(0);
    await page.getByRole('button', { name: '批量核对资料', exact: true }).click();
  }
  const dialog = page.getByRole('dialog', { name: '批量核对资料', exact: true });
  await expect(dialog.getByRole('heading', { name: '摇滚测试 1', exact: true })).toBeVisible();
  return {
    dialog,
    pages,
    submissions,
    rejections,
    failRejectNext: () => {
      failRejection = true;
    },
    failNext: () => {
      failOnce = true;
    },
    releaseCover: () => coverLoaded?.(),
  };
}

test('专辑并排核对默认保留人工值，失败重试复用同一凭据，仅一次接受', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  const { dialog, submissions, failNext } = await fixture(page, {
    multiple: true,
    fromReview: true,
  });
  const albumHeader = dialog.locator('.review-album');
  await expect(albumHeader.getByText('2 首待核对', { exact: true })).toBeVisible();
  await expect(dialog.getByText('第 1 首 / 共 2 首', { exact: true })).toBeVisible();
  await expect(dialog.getByRole('checkbox', { name: '采用 风格', exact: true })).toBeChecked();
  await expect(dialog.getByRole('checkbox', { name: '采用 作曲', exact: true })).not.toBeChecked();
  await expect(dialog.getByRole('row').filter({ hasText: '作曲' })).toContainText('人工作者');
  for (const theme of ['light', 'dark']) {
    await page.evaluate(
      (value) =>
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value })),
      theme,
    );
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({
      path: `../../artifacts/metadata-review-progress-${info.project.name}-${theme}.png`,
    });
  }
  await expect(
    dialog.getByRole('button', { name: /摇滚测试 1.*4 个字段.*新封面/ }),
  ).toHaveAttribute('aria-current', 'true');
  await dialog.getByRole('checkbox', { name: '选择 摇滚测试 2', exact: true }).uncheck();
  await dialog.getByLabel('候选来源', { exact: true }).selectOption('stale-0');
  await expect(dialog.getByRole('button', { name: '接受选中项', exact: true })).toBeDisabled();
  await dialog.getByLabel('候选来源', { exact: true }).selectOption('candidate-0');
  await dialog.getByRole('checkbox', { name: '采用 专辑', exact: true }).uncheck();
  await dialog.getByRole('checkbox', { name: '采用 发行日期', exact: true }).uncheck();
  await dialog.getByText('文件原始值与匹配依据', { exact: true }).click();
  await expect(dialog.getByText('原作者', { exact: true })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  failNext();
  await dialog.getByRole('button', { name: '接受选中项', exact: true }).click();
  await expect(dialog.getByRole('alert')).toBeVisible();
  await dialog.getByRole('button', { name: '接受选中项', exact: true }).click();
  await expect(
    dialog.getByRole('status').filter({ hasText: '已应用 1 首的 1 个字段' }),
  ).toBeVisible();
  await expect(albumHeader.getByText('1 首待核对', { exact: true })).toBeVisible();
  await expect(dialog.getByRole('heading', { name: '摇滚测试 2', exact: true })).toBeVisible();
  await expect(dialog.getByText('第 2 首 / 共 2 首', { exact: true })).toBeVisible();
  await expect(dialog.getByRole('button', { name: '接受选中项', exact: true })).toBeDisabled();
  await expect(dialog.locator('.review-stale-notice')).toHaveCount(0);
  expect(submissions).toHaveLength(2);
  expect(submissions[0]).toEqual(submissions[1]);
  expect(submissions[0].items).toEqual([
    {
      track_id: 'review-0',
      suggestion_id: 'candidate-0',
      metadata_version: 1,
      candidate_digest: 'a'.repeat(64),
      fields: ['genres'],
    },
  ]);
  await dialog.getByRole('checkbox', { name: '采用 风格', exact: true }).check();
  await dialog.getByRole('button', { name: '接受选中项', exact: true }).click();
  await expect(albumHeader.getByText('0 首待核对', { exact: true })).toBeVisible();
  await expect(dialog.getByText('本页没有其他可核对的资料。', { exact: true })).toBeVisible();
  await expect(dialog.locator('.review-stale-notice')).toHaveCount(0);
});

test('封面必须显示快照后才能随选中字段整批应用，快捷键遵守相同限制', async ({ page }) => {
  const { dialog, submissions, releaseCover } = await fixture(page);
  await dialog.getByRole('button', { name: /封面对比.*1/ }).click();
  await dialog.getByLabel('将此封面用于本页同专辑歌曲', { exact: false }).check();
  await dialog.getByRole('button', { name: '预览此封面', exact: true }).click();
  await expect(dialog.getByAltText('待应用的封面')).toBeVisible();
  await expect(dialog.getByRole('button', { name: '接受选中项', exact: true })).toBeDisabled();
  await page.keyboard.press('Control+Enter');
  expect(submissions).toHaveLength(0);
  releaseCover();
  await expect(dialog.getByRole('button', { name: '接受选中项', exact: true })).toBeEnabled();
  await dialog.getByRole('button', { name: '接受选中项', exact: true }).click();
  await expect(dialog.getByRole('status').filter({ hasText: '已应用 2 首' })).toBeVisible();
  expect(submissions).toHaveLength(1);
  expect(submissions[0].cover_draft_id).toBe('review-cover');
});

test('跳过只切换歌曲，拒绝当前候选不应用资料且失败可以安全重试', async ({ page }) => {
  const { dialog, submissions, rejections, failRejectNext } = await fixture(page, {
    multiple: true,
  });
  await dialog.getByRole('button', { name: '本次跳过 / 下一首', exact: true }).click();
  await expect(dialog.getByRole('heading', { name: '摇滚测试 2', exact: true })).toBeVisible();
  await expect(dialog.getByText('第 2 首 / 共 2 首', { exact: true })).toBeVisible();
  await expect(
    dialog.locator('.review-album').getByText('2 首待核对', { exact: true }),
  ).toBeVisible();
  expect(rejections).toHaveLength(0);
  await dialog.getByRole('button', { name: '批量核对资料的更多操作' }).click();
  await dialog.getByRole('menuitem', { name: '清空选择', exact: true }).click();
  const reject = dialog.getByRole('button', { name: '拒绝当前建议', exact: true });
  await expect(reject).toBeEnabled();
  failRejectNext();
  await reject.click();
  await expect(dialog.getByRole('alert')).toBeVisible();
  await reject.click();
  await expect(dialog.getByRole('status')).toContainText('已拒绝当前候选');
  expect(rejections).toHaveLength(2);
  expect(rejections[0]).toEqual(rejections[1]);
  expect(rejections[0]).toEqual({
    track_id: 'review-1',
    suggestion_id: 'candidate-1',
    metadata_version: 1,
    candidate_digest: 'a'.repeat(64),
  });
  expect(submissions).toHaveLength(0);
  await expect(dialog.getByLabel('候选来源', { exact: true })).toHaveValue('alternate-1');
  await expect(dialog.getByRole('button', { name: '接受选中项', exact: true })).toBeDisabled();
  await expect(dialog.getByRole('option').filter({ hasText: '演唱会现场版' })).toHaveCount(1);
  await expect(dialog.getByRole('option').filter({ hasText: '原始专辑' })).toHaveCount(0);
  await dialog.getByRole('button', { name: '本次跳过 / 下一首', exact: true }).click();
  await expect(dialog.getByRole('status')).toHaveCount(0);
});

test('拒绝整首建议后前进，已处理歌曲不能再次拒绝', async ({ page }) => {
  const { dialog, rejections } = await fixture(page, { multiple: true });
  const albumHeader = dialog.locator('.review-album');
  const more = dialog.getByRole('button', { name: '批量核对资料的更多操作' });
  const reject = dialog.getByRole('menuitem', { name: '拒绝此歌曲建议', exact: true });
  await more.click();
  await reject.click();
  await expect(albumHeader.getByText('1 首待核对', { exact: true })).toBeVisible();
  await expect(dialog.getByRole('heading', { name: '摇滚测试 2', exact: true })).toBeVisible();
  await expect(dialog.getByRole('button', { name: /摇滚测试 1/ })).toHaveCount(0);
  const all = dialog.getByRole('checkbox', { name: '全部歌曲' });
  await all.check();
  await dialog.getByRole('button', { name: /摇滚测试 1.*无有效候选/ }).click();
  await more.click();
  await expect(reject).toHaveAttribute('aria-disabled', 'true');
  await page.keyboard.press('Escape');
  await all.uncheck();
  await expect(dialog.getByRole('heading', { name: '摇滚测试 2' })).toBeVisible();
  await more.click();
  await reject.click();
  await expect(albumHeader.getByText('0 首待核对', { exact: true })).toBeVisible();
  await expect(dialog.getByText('本页没有其他可核对的资料。', { exact: true })).toBeVisible();
  expect(rejections).toEqual([{ track_id: 'review-0' }, { track_id: 'review-1' }]);
});

test('候选标注专辑日期匹配度，左右滚动保持标题操作区和背景位置', async ({ page }, info) => {
  const { dialog } = await fixture(page, { large: true, multiple: true });
  const main = dialog.locator('.review-layout main');
  const aside = dialog.locator('.review-layout aside ul');
  const heading = dialog.locator('.dialog-title-bar');
  const footer = dialog.locator('.review-actions');
  const headerBefore = await heading.boundingBox();
  const footerBefore = await footer.boundingBox();
  const pageBefore = await page.evaluate(() => scrollY);
  await expect(
    dialog.getByRole('option').filter({ hasText: '原始专辑 · 2011-03-24 · 匹配度 98%' }),
  ).toHaveCount(1);
  await expect(
    dialog.getByRole('option').filter({ hasText: '演唱会现场版 · 2022-01-01 · 匹配度 67%' }),
  ).toHaveCount(1);
  await expect(dialog.getByText('已合并 2 条相同候选记录；不同发行版本仍分别保留。')).toBeVisible();
  await expect(dialog.getByRole('checkbox', { name: '全部歌曲' })).not.toBeChecked();
  await page.screenshot({
    path: `../../artifacts/metadata-review-candidates-${info.project.name}.png`,
  });
  await main.hover();
  await page.mouse.wheel(0, 1200);
  await expect.poll(() => main.evaluate((node) => node.scrollTop)).toBeGreaterThan(50);
  const mainPosition = await main.evaluate((node) => node.scrollTop);
  if (info.project.name === 'desktop') {
    await aside.hover();
    await page.mouse.wheel(0, 1000);
    await expect.poll(() => aside.evaluate((node) => node.scrollTop)).toBeGreaterThan(50);
    expect(await main.evaluate((node) => node.scrollTop)).toBe(mainPosition);
  }
  expect(await dialog.evaluate((node) => node.scrollTop)).toBe(0);
  expect(await page.evaluate(() => scrollY)).toBe(pageBefore);
  const headerAfter = await heading.boundingBox();
  const footerAfter = await footer.boundingBox();
  expect(Math.abs(headerAfter!.y - headerBefore!.y)).toBeLessThan(1);
  expect(Math.abs(footerAfter!.y - footerBefore!.y)).toBeLessThan(1);
  await expect(dialog.getByRole('button', { name: '关闭批量核对' })).toBeInViewport();
  await expect(dialog.getByRole('button', { name: '拒绝当前建议', exact: true })).toBeInViewport();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({
    path: `../../artifacts/metadata-review-scroll-${info.project.name}.png`,
    fullPage: false,
  });
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.screenshot({
    path: `../../artifacts/metadata-review-scroll-dark-${info.project.name}.png`,
    fullPage: false,
  });
  await dialog.getByRole('button', { name: '关闭批量核对' }).click();
  await expect(dialog).not.toBeVisible();
  await expect(page.locator('html')).not.toHaveCSS('overflow-y', 'hidden');
});

test('仅封面变化也优先定位，快速切换与全部歌曲共用当前歌曲', async ({ page }, info) => {
  await page.setViewportSize({ width: 900, height: 720 });
  const { dialog } = await fixture(page, { mixed: true });
  const first = dialog.getByRole('button', { name: /摇滚测试 1.*新封面/ });
  const second = dialog.getByRole('button', { name: /摇滚测试 2.*个字段/ });
  const unchanged = dialog.getByRole('button', { name: /旧资料/ });
  await expect(unchanged).toHaveCount(0);
  await expect(first).toHaveAttribute('aria-current', 'true');
  await expect(dialog.getByRole('button', { name: /歌词预览.*1/ })).toBeVisible();
  await expect(dialog.getByRole('table')).toHaveCount(0);
  await dialog.getByRole('button', { name: '查看新封面' }).click();
  await expect(dialog.getByRole('button', { name: '预览此封面' })).toBeVisible();
  await second.click();
  await first.click();
  await second.click();
  await expect(second).toHaveAttribute('aria-current', 'true');
  await expect(dialog.getByRole('heading', { name: '摇滚测试 2' })).toBeVisible();
  await expect(dialog.getByLabel('候选来源')).toHaveValue('candidate-1');
  await expect(dialog.getByRole('checkbox', { name: '采用 风格' })).toBeChecked();
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({ path: info.outputPath(`review-narrow-${theme}.png`) });
  }
  await dialog.getByRole('checkbox', { name: '全部歌曲' }).check();
  await unchanged.click();
  await expect(dialog.getByRole('button', { name: '拒绝这条无变化的建议' })).toBeVisible();
  await expect(dialog.getByRole('table')).toHaveCount(0);
});

test('跨页定位首个有效候选，返回时保留歌曲、来源与选择，提交仅包含本页', async ({ page }) => {
  const { dialog, pages, submissions } = await fixture(page, { paged: true, multiple: true });
  await expect(dialog.getByText('第 101 首 / 共 102 首')).toBeVisible();
  await expect(dialog.getByText('本页 2 首待核对')).toBeVisible();
  await captureExperience(page, 'review-paged');
  expect(pages).toEqual([
    { limit: 100, offset: 0 },
    { limit: 100, offset: 100 },
  ]);
  const second = dialog.getByRole('button', { name: /摇滚测试 2.*个字段/ });
  await second.click();
  await dialog.getByLabel('候选来源').selectOption('alternate-1');
  await dialog.getByRole('checkbox', { name: '采用 专辑', exact: true }).uncheck();
  await dialog.getByRole('checkbox', { name: '选择 摇滚测试 1' }).uncheck();
  await dialog.getByRole('button', { name: '上一页' }).click();
  await expect(dialog.getByText('本页没有其他可核对的资料。')).toBeVisible();
  await expect(dialog.getByRole('button', { name: '接受选中项' })).toBeDisabled();
  await dialog.getByRole('checkbox', { name: '全部歌曲' }).check();
  await expect(dialog.getByRole('heading', { name: '旧曲 0' })).toBeVisible();
  await captureExperience(page, 'review-whole-page');
  await page.route('**/api/v1/agent/metadata-review?*', (route) => route.abort('failed'), {
    times: 1,
  });
  await dialog.getByRole('button', { name: '下一页' }).click();
  await dialog.getByRole('alert').getByRole('button', { name: '重新读取候选' }).click();
  await expect(second).toHaveAttribute('aria-current', 'true');
  await expect(dialog.getByLabel('候选来源')).toHaveValue('alternate-1');
  await expect(dialog.getByRole('checkbox', { name: '采用 专辑', exact: true })).not.toBeChecked();
  await dialog.getByRole('button', { name: '接受选中项' }).click();
  await expect.poll(() => submissions.length).toBe(1);
  expect(submissions[0].items).toEqual([
    expect.objectContaining({
      track_id: 'review-1',
      suggestion_id: 'alternate-1',
      fields: ['release_date'],
    }),
  ]);
});
