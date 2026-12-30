import { expect, type Page } from '@playwright/test';
import { readFileSync } from 'node:fs';
import type { ReviewTrack } from '../src/metadata-review';
import { waitForEntrance, chooseOption, captureExperience, login, section, test } from './helpers';

const image = readFileSync('../../tests/fixtures/audio/cover.png');
const hash = 'c'.repeat(64);
async function fixture(
  page: Page,
  options: {
    large?: boolean;
    paged?: boolean;
    coverOnly?: boolean;
    fromReview?: boolean;
    delay?: boolean;
    lyrics?: boolean;
    unavailable?: boolean;
  } = {},
) {
  const submissions: Record<string, unknown>[] = [];
  const rejections: Record<string, unknown>[] = [];
  const undos: string[] = [];
  let hidden: string[] = [];
  let fail = false;
  let retryCover = options.unavailable;
  let release!: () => void;
  const gate = new Promise<void>((resolve) => (release = resolve));
  const tracks = Array.from({ length: options.paged ? 102 : 2 }, (_, n): ReviewTrack => {
    const first = options.coverOnly && n === 0;
    const proposal = (
      id: string,
      provider: string,
      fields: Record<string, unknown>,
      fill: string[],
    ) => ({
      id,
      provider,
      metadata_version: 1,
      source_url: 'https://example.org/',
      cover_url: n === 0 ? 'https://example.org/' + id : null,
      candidate_digest: (provider === 'musicbrainz' ? 'a' : 'b').repeat(64),
      match: { score: 0.85 },
      fields,
      fill_fields: fill,
      field_keys: Object.fromEntries(
        Object.entries(fields).map(([k, v]) => [k, JSON.stringify(v)]),
      ),
    });
    return {
      id: 'song-' + n,
      library_id: 'demo',
      title: '摇滚测试 ' + (n + 1),
      artists: ['测试乐队'],
      album: '现场录音',
      album_id: 'review-album',
      album_track_count: 120,
      has_cover: false,
      metadata_version: 1,
      lyric_candidate_count: options.lyrics && n === 0 ? 1 : 0,
      lyric_file_version: 'online-file',
      disc_number: 1,
      track_number: n + 1,
      original: { composers: ['原作者'] },
      overrides: { composers: ['人工作者'] },
      current: { composers: ['人工作者'], genres: [], label: '' },
      suggestions: [
        proposal(
          'first-' + n,
          'musicbrainz',
          first
            ? {}
            : {
                composers: ['作者甲'],
                genres: ['Rock'],
                ...(options.large ? { description: '跨行核对。'.repeat(305) } : {}),
              },
          first ? [] : ['genres'],
        ),
        proposal(
          'second-' + n,
          'netease',
          first ? {} : { composers: ['作者乙'], genres: ['Rock'], label: '合成唱片' },
          first ? [] : ['genres', 'label'],
        ),
      ],
    };
  });
  await page.route('**/api/v1/manage/providers/suggestions/*/cover-preview*', async (route) => {
    if (options.delay) await gate;
    if (retryCover)
      return route.fulfill({ status: 502, json: { detail: 'image_download_failed' } });
    return route.fulfill({
      body: image,
      contentType: 'image/png',
      headers: { 'X-Cover-SHA256': hash },
    });
  });
  await page.route('**/api/v1/agent/metadata-review**', async (route) => {
    const url = new URL(route.request().url());
    const items = tracks.filter((t) => !hidden.includes(t.id));
    if (url.pathname.endsWith('/albums')) {
      const albums = Array.from(
        { length: items.length ? (options.large ? 60 : 1) : 0 },
        (_, i) => ({
          id: i ? 'album-' + i : 'review-album',
          title: i ? '专辑 ' + i : '现场录音',
          artists: ['测试乐队'],
          count: items.length,
        }),
      );
      return route.fulfill({ json: { items: albums, total: albums.length } });
    }
    if (url.pathname.endsWith('/undo')) {
      undos.push(route.request().postDataJSON().undo_id);
      hidden = [];
      return route.fulfill({ json: { status: 'undone' } });
    }
    if (route.request().method() === 'POST') {
      const body = route.request().postDataJSON();
      const accept = url.pathname.endsWith('/accept');
      (accept ? submissions : rejections).push(body);
      if (fail) {
        fail = false;
        return route.abort('failed');
      }
      hidden.push(
        ...(accept
          ? body.items.map((i: { track_id: string }) => i.track_id)
          : (body.track_ids ?? items.map((i) => i.id))),
      );
      return route.fulfill({
        json: { status: accept ? 'applied' : 'ignored', undo_id: 'reversible' },
      });
    }
    const offset = Number(url.searchParams.get('offset')),
      limit = Number(url.searchParams.get('limit'));
    return route.fulfill({
      json: {
        items: items.slice(offset, offset + limit),
        total: items.length,
        offset,
        limit,
        album_id: 'review-album',
        provider_names: { musicbrainz: 'MusicBrainz', netease: '网易云音乐' },
      },
    });
  });
  await login(page);
  if (options.fromReview) {
    await section(page, '待核对资料');
    await page.getByRole('button', { name: '核对歌曲资料', exact: true }).click();
  } else {
    await section(page, '管理');
    await page.getByRole('button', { name: '批量核对资料', exact: true }).click();
  }
  const dialog = page.getByRole('dialog', { name: '批量核对资料', exact: true });
  const button = (name: string) => dialog.getByRole('button', { name, exact: true });
  const heading = (n: number) =>
    dialog.getByRole('heading', { name: '摇滚测试 ' + n, exact: true });
  await expect(heading(1)).toBeVisible();
  return {
    dialog,
    button,
    heading,
    submissions,
    rejections,
    undos,
    release,
    failNext: () => {
      fail = true;
    },
    restoreCover: () => {
      retryCover = false;
    },
  };
}

test('逐首融合只默认补缺，异源同值合并，失败重试复用凭据，应用可撤销', async ({ page }) => {
  const { dialog, button, heading, submissions, undos, failNext, release } = await fixture(page, {
    fromReview: true,
    delay: true,
  });
  await expect(dialog.getByText('待核对第 1 / 2 首')).toBeVisible();
  const genre = dialog.getByRole('row').filter({ hasText: '风格' });
  await expect(genre.getByRole('checkbox')).toBeChecked();
  await expect(genre.getByRole('link')).toHaveCount(2);
  await expect(genre.getByRole('combobox')).toHaveCount(0);
  const row = dialog.getByRole('row').filter({ hasText: '人工作者' });
  await expect(row.getByRole('checkbox')).not.toBeChecked();
  await chooseOption(row.getByRole('combobox'), 'second-0');
  await expect(row.getByRole('link')).toHaveText('网易云音乐');
  await row.getByRole('checkbox').check();
  await expect(button('应用更改')).toBeEnabled();
  release();
  await expect(dialog.getByRole('radio', { name: '保留当前' })).toBeChecked();
  await expect(dialog.getByRole('radio')).toHaveCount(2);
  await captureExperience(page, 'review-fused');
  failNext();
  await button('应用更改').click();
  await expect(dialog.getByRole('alert')).toBeVisible();
  await button('应用更改').click();
  await expect(heading(2)).toBeVisible();
  expect(submissions).toHaveLength(2);
  expect(submissions[1]).toEqual(submissions[0]);
  expect(submissions[0].items).toEqual([
    {
      track_id: 'song-0',
      metadata_version: 1,
      fields: expect.arrayContaining([
        { field: 'composers', suggestion_id: 'second-0', candidate_digest: 'b'.repeat(64) },
        { field: 'genres', suggestion_id: 'first-0', candidate_digest: 'a'.repeat(64) },
        { field: 'label', suggestion_id: 'second-0', candidate_digest: 'b'.repeat(64) },
      ]),
    },
  ]);
  await button('撤销').click();
  await expect(heading(1)).toBeVisible();
  expect(undos).toEqual(['reversible']);
});

test('仅封面时未选不能提交，自动加载、同图去重、放大、键盘提交和专辑范围', async ({ page }) => {
  const { dialog, button, submissions, release, heading } = await fixture(page, {
    coverOnly: true,
    delay: true,
  });
  await expect(dialog.getByRole('table')).toHaveCount(0);
  await expect(button('应用更改')).toBeDisabled();
  await page.keyboard.press('Control+Enter');
  expect(submissions).toHaveLength(0);
  release();
  const other = dialog.getByRole('radio', { name: /MusicBrainz.*网易云音乐/ });
  await expect(other).toBeVisible();
  await expect(dialog.getByText(/同时应用到/)).toHaveCount(0);
  await button('放大查看封面').click();
  const modal = dialog.locator('dialog');
  await expect(modal.getByRole('img')).toBeVisible();
  await page.mouse.wheel(0, 800);
  await page.keyboard.press('Escape');
  await expect(modal).toHaveCount(0);
  await expect(dialog).toBeVisible();
  await other.check();
  await dialog.getByRole('checkbox', { name: /同时应用到/ }).check();
  await button('应用更改').focus();
  await page.keyboard.press('Control+Enter');
  await expect(heading(2)).toBeVisible();
  expect(submissions[0].items).toEqual([
    {
      track_id: 'song-0',
      metadata_version: 1,
      fields: [],
      cover_suggestion_id: 'first-0',
      cover_digest: 'a'.repeat(64),
      cover_sha256: hash,
      apply_cover_to_album: true,
    },
  ]);
});

test('跳过只移焦，忽略整曲失败可重试，撤销恢复，末曲进入空态', async ({ page }) => {
  const { dialog, button, heading, rejections, failNext } = await fixture(page);
  await button('跳过').click();
  await expect(heading(2)).toBeVisible();
  expect(rejections).toHaveLength(0);
  failNext();
  await button('忽略建议').click();
  await expect(dialog.getByRole('alert')).toBeVisible();
  await button('忽略建议').click();
  await expect(heading(1)).toBeVisible();
  expect(rejections).toEqual([{ track_ids: ['song-1'] }, { track_ids: ['song-1'] }]);
  await button('撤销').click();
  await expect(heading(2)).toBeVisible();
  await expect(
    dialog.locator('[aria-current="true"]').filter({ hasText: '摇滚测试 2' }),
  ).toBeVisible();
  await button('多选').click();
  for (const n of [1, 2]) await dialog.getByLabel('选择 摇滚测试 ' + n).check();
  await button('批量忽略建议').click();
  await expect(button('应用更改')).toBeDisabled();
  await expect(dialog.locator('.review-empty')).toBeVisible();
  expect(rejections.at(-1)).toEqual({ track_ids: ['song-0', 'song-1'] });
  await button('撤销').click();
  await expect(heading(1)).toBeVisible();
});

test('多选只提交勾选歌曲的补缺，不带冲突字段、新封面或单曲草稿', async ({ page }) => {
  const { dialog, button, submissions } = await fixture(page);
  await dialog.getByRole('checkbox', { name: '采用 作曲' }).check();
  await dialog.getByRole('radio', { name: /MusicBrainz/ }).check();
  await button('多选').click();
  await expect(button('批量应用补缺')).toBeDisabled();
  for (const n of [1, 2]) await dialog.getByLabel('选择 摇滚测试 ' + n).check();
  await button('批量应用补缺').click();
  await expect.poll(() => submissions.length).toBe(1);
  expect(submissions[0]).toMatchObject({ fill_only: true });
  expect(submissions[0].items).toEqual(
    [0, 1].map((n) => ({
      track_id: 'song-' + n,
      metadata_version: 1,
      fields: expect.arrayContaining([
        { field: 'genres', suggestion_id: 'first-' + n, candidate_digest: 'a'.repeat(64) },
        { field: 'label', suggestion_id: 'second-' + n, candidate_digest: 'b'.repeat(64) },
      ]),
    })),
  );
  expect(JSON.stringify(submissions[0])).not.toContain('composers');
});

test('歌词独立校对和采用，资料草稿不丢失', async ({ page }) => {
  const { dialog, button, submissions } = await fixture(page, { lyrics: true });
  await page.route('**/manage/tracks/song-0/lyrics', (r) =>
    r.fulfill({
      json: {
        version: 5,
        file_version: 'editor-file',
        effective: { lines: [{ text: '原来的文字' }] },
      },
    }),
  );
  await page.route('**/manage/tracks/song-0/online-lyrics', (r) =>
    r.fulfill({
      json: {
        sources: [],
        items: [
          {
            id: 'independent',
            lyrics_version: 5,
            file_version: 'online-file',
            plugin_id: 'demo',
            match: { title: 'Title', artists: [] },
            normalized: { lines: [{ text: '建议的文字' }] },
          },
        ],
      },
    }),
  );
  let lyrics;
  await page.route('**/lyric-candidates/independent/apply', (r) => {
    lyrics = r.request().postDataJSON();
    return r.fulfill({ json: {} });
  });
  const changed = dialog.getByRole('checkbox', { name: '采用 作曲' });
  await changed.check();
  await button('展开对照').click();
  await expect(dialog.getByText('原来的文字')).toBeVisible();
  await expect(dialog.getByText('建议的文字')).toBeVisible();
  await button('仅采用此歌词').click();
  await expect(button('仅采用此歌词')).toHaveCount(0);
  expect(lyrics).toMatchObject({ version: 5, file_version: 'online-file' });
  await expect(changed).toBeChecked();
  expect(submissions).toHaveLength(0);
});

test('封面暂时失败可重试，快速切歌时高亮跟随详情', async ({ page }) => {
  const { dialog, heading, restoreCover } = await fixture(page, { unavailable: true });
  const first = dialog.getByRole('button', { name: /摇滚测试 1/ });
  const second = dialog.getByRole('button', { name: /摇滚测试 2/ });
  const retry = dialog.locator('.review-covers').getByRole('button', { name: /重试/ }).first();
  await expect(retry).toBeVisible();
  restoreCover();
  await retry.click();
  await expect(dialog.getByRole('radio', { name: /MusicBrainz|网易云/ })).toBeVisible();
  await second.click();
  await first.click();
  await second.click();
  await expect(heading(2)).toBeVisible();
  await expect(second).toHaveAttribute('aria-current', 'true');
  await expect(dialog.getByRole('radiogroup')).toHaveCount(0);
});

test('跨页只显示待核对进度，返回仍保留本曲的选择', async ({ page }) => {
  const { dialog, button, heading } = await fixture(page, { paged: true });
  const toggle = dialog.getByRole('checkbox', { name: '采用 作曲' });
  await toggle.check();
  await button('下一页').click();
  await expect(heading(101)).toBeVisible();
  await expect(dialog.getByText('待核对第 101 / 102 首')).toBeVisible();
  await expect(toggle).not.toBeChecked();
  await button('上一页').click();
  await expect(heading(1)).toBeVisible();
  await expect(toggle).toBeChecked();
});

test('长资料与专辑独立滚动，背景、标题、底栏不动，关闭后解除锁定', async ({ page }) => {
  const { dialog } = await fixture(page, { large: true });
  const main = dialog.locator('.review-layout main');
  const aside = dialog.locator('.review-layout aside ul');
  const title = dialog.locator('.dialog-title-bar');
  const footer = dialog.locator('.review-actions');
  await waitForEntrance(dialog);
  const headerBefore = await title.boundingBox();
  const footerBefore = await footer.boundingBox();
  const background = await page.evaluate(() => scrollY);
  await main.hover();
  await page.mouse.wheel(0, 1800);
  await expect.poll(() => main.evaluate((n) => n.scrollTop)).toBeGreaterThan(50);
  const position = await main.evaluate((n) => n.scrollTop);
  await aside.hover();
  await page.mouse.wheel(0, 1200);
  await expect.poll(() => aside.evaluate((n) => n.scrollTop)).toBeGreaterThan(50);
  expect(await main.evaluate((n) => n.scrollTop)).toBe(position);
  for (const area of [title, footer, main]) {
    await area.hover();
    await page.mouse.wheel(0, 2600);
  }
  await page.mouse.move(4, 4);
  await page.mouse.wheel(0, 1200);
  expect(await title.boundingBox()).toEqual(headerBefore);
  expect(await footer.boundingBox()).toEqual(footerBefore);
  expect(await page.evaluate(() => scrollY)).toBe(background);
  await page.keyboard.press('Escape');
  await expect(dialog).not.toBeVisible();
  await expect(page.locator('html')).not.toHaveCSS('overflow-y', 'hidden');
});
