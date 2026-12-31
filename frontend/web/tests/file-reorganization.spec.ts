import { execFileSync } from 'node:child_process';
import { mkdir } from 'node:fs/promises';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { expect, type Locator } from '@playwright/test';
import {
  answerConfirmation,
  chooseOption,
  captureExperience,
  login,
  manageTab,
  section,
  test,
} from './helpers';

test('混合目录保护、恢复核对和只移动预览范围内的托管歌曲', async ({ page }, info) => {
  await login(page);
  const source = info.outputPath('source');
  await mkdir(source, { recursive: true });
  const headers = { 'X-Wildstring-Client': 'web' };
  const created = await page.request.post('/api/v1/libraries', {
    headers,
    data: { name: '文件重排测试', source_roots: [source], paused_source_roots: [source] },
  });
  expect(created.status()).toBe(201);
  const library = await created.json();
  const scoped = { ...headers, 'X-Wildstring-Library': library.id };
  try {
    const input = fileURLToPath(
      new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url),
    );
    for (const [folder, count] of [
      ['平铺', 12],
      ['待核对', 2],
    ] as const) {
      const root = join(library.managed_root, folder);
      await mkdir(root, { recursive: true });
      for (let index = 1; index <= count; index++) {
        const key = String(index).padStart(2, '0');
        execFileSync('ffmpeg', [
          '-nostdin',
          '-v',
          'error',
          '-i',
          input,
          '-map_metadata',
          '-1',
          '-c:a',
          'copy',
          '-metadata',
          `title=合成曲 ${key}`,
          '-metadata',
          `album=${index === 12 ? '' : folder + '唱片 ' + key}`,
          '-metadata',
          'artist=合成艺人',
          join(root, `歌曲 ${key}.mp3`),
        ]);
      }
    }
    const scan = await page.request.post('/api/v1/manage/library/scan', { headers: scoped });
    expect(scan.ok(), await scan.text()).toBe(true);
    await page.reload();
    const select = async () => {
      await manageTab(page, '概览');
      await chooseOption(
        page.getByRole('combobox', { name: '选择音乐库', exact: true }),
        library.id,
      );
    };
    await select();
    const panel = page.getByRole('region', { name: '按文件夹批量整理' });
    const capture = async (target: Locator, name: string) => {
      if (!process.env.WILDSTRING_EXPERIENCE_SHOTS) return;
      const initial = page.viewportSize()!;
      for (const [width, height] of [
        [1360, 900],
        [900, 720],
      ]) {
        await page.setViewportSize({ width, height });
        await target.evaluate((node) => node.scrollIntoView({ block: 'center' }));
        await captureExperience(page, name, [width]);
      }
      await page.setViewportSize(initial);
    };
    const mixed = panel.getByRole('listitem').filter({ hasText: '平铺' });
    const small = panel.getByRole('listitem').filter({ hasText: '待核对' });
    await expect(mixed).toContainText('等 11 张专辑');
    await expect(mixed).not.toContainText('平铺唱片 06');
    await expect(mixed).toContainText('混合目录');
    await expect(panel.getByRole('button', { name: '仅看问题 1' })).toBeVisible();
    let release!: () => void;
    const pending = new Promise<void>((resolve) => {
      release = resolve;
    });
    await page.route(
      '**/manage/metadata/folders?folder=*',
      async (route) => {
        await pending;
        await route.continue();
      },
      { times: 1 },
    );
    await mixed.getByText('混合目录', { exact: true }).click();
    await expect(panel.getByRole('status')).toContainText('正在读取文件夹歌曲');
    release();
    await expect(panel.getByRole('button', { name: '前往专辑页' })).toBeVisible();
    await expect(panel.getByRole('textbox', { name: '专辑', exact: true })).toHaveCount(0);
    await expect(panel.getByRole('button', { name: '应用到整组歌曲' })).toHaveCount(0);
    await capture(panel.locator('.folder-metadata-editor'), 'folder-mixed');
    await expect(small).toBeVisible();
    await panel.getByRole('button', { name: '前往专辑页' }).click();
    await expect(page.getByRole('button', { name: '打开专辑 平铺唱片 01' })).toBeVisible();
    await select();
    await small.getByRole('button').press('Enter');
    await expect(small.getByRole('button')).toHaveAttribute('aria-pressed', 'true');
    await panel.getByRole('button', { name: '标为混合目录' }).click();
    await expect(panel.getByRole('button', { name: '仅看问题 0' })).toBeVisible();
    await page.reload();
    await select();
    await expect(small).toBeVisible();
    await small.getByRole('button').click();
    await panel.getByRole('button', { name: '恢复核对' }).click();
    await expect(panel.getByRole('button', { name: '仅看问题 1' })).toBeVisible();
    await expect(panel.getByRole('button', { name: '应用到整组歌曲' })).toBeEnabled();
    await capture(panel.locator('.folder-metadata-editor'), 'folder-editor');
    const album = panel.getByRole('textbox', { name: '专辑', exact: true });
    const initial = await album.inputValue();
    await album.fill('草稿');
    await small.getByRole('button').click();
    await expect(album).toHaveValue('草稿');
    await mixed.getByRole('button').click();
    await answerConfirmation(page, '取消');
    await expect(album).toHaveValue('草稿');
    await album.fill(initial);
    await panel.getByRole('button', { name: '重排全库文件' }).click();
    const preview = page.getByRole('region', { name: '文件重排预览' });
    await expect(preview.getByRole('button', { name: '确认移动 13 首' })).toBeEnabled();
    await preview.getByRole('checkbox').uncheck();
    await expect(preview.getByRole('button', { name: '确认移动 14 首' })).toBeEnabled();
    await preview.getByRole('button', { name: '取消' }).click();
    // 清除管理范围，确保整理台跳回任务时按本次选库定位。
    const music = page.getByRole('combobox', { name: '选择音乐库', exact: true });
    await chooseOption(music, '');
    await section(page, '目录整理与补全');
    await chooseOption(music, library.id);
    await mixed.getByRole('button').click();
    await expect(panel.getByRole('button', { name: '前往专辑页' })).toBeVisible();
    await panel.getByRole('button', { name: '重排此目录文件' }).click();
    await expect(preview.getByRole('checkbox')).toBeChecked();
    const confirm = preview.getByRole('button', { name: '确认移动 11 首' });
    await expect(confirm).toBeEnabled();
    await expect(preview.getByRole('listitem').first()).toContainText('平铺/歌曲 01.mp3');
    await expect(preview.getByRole('listitem').first()).toContainText('合成艺人/平铺唱片 01/CD01/');
    await capture(preview, 'folder-preview');
    await confirm.click();
    const result = page.getByRole('region', { name: '文件重排进度' });
    await expect(result).toContainText('已移动 11', { timeout: 15000 });
    await expect(page.getByRole('tab', { name: '任务记录', selected: true })).toBeVisible();
    await expect(music).toHaveAttribute('data-value', library.id);
    await capture(result, 'folder-result');
    await chooseOption(music, '');
    await expect(page.getByRole('heading', { name: '任务记录', exact: true })).toBeVisible();
    await expect(page.getByRole('region', { name: /^(文件重排进度|导入进度)$/ })).toHaveCount(0);
    const retained = await page.request.get('/api/v1/manage/metadata/folders?folder=待核对', {
      headers: scoped,
    });
    expect((await retained.json()).track_count).toBe(2);
    const remaining = await page.request.get('/api/v1/manage/metadata/folders?folder=平铺', {
      headers: scoped,
    });
    expect((await remaining.json()).track_count).toBe(1);
  } finally {
    await page.request.delete(`/api/v1/libraries/${library.id}`, { headers });
  }
});

test('重排预览失败后可重试，无可移动文件和失去权限时均不可提交', async ({ page }) => {
  await login(page);
  await manageTab(page, '概览');
  const path = '**/manage/reorganize-files/preview';
  const open = page.getByRole('button', { name: '重排全库文件' });
  const preview = page.getByRole('region', { name: '文件重排预览' });
  await page.route(
    path,
    (route) => route.fulfill({ status: 503, json: { detail: 'library_storage_unavailable' } }),
    { times: 1 },
  );
  await open.click();
  await expect(preview.getByRole('alert')).toBeVisible();
  await page.route(
    path,
    (route) =>
      route.fulfill({
        json: {
          counts: { organized: 2, movable: 0, conflicts: 0, missing_metadata: 0, errors: 0 },
          samples: [],
          preview_token: 'empty',
        },
      }),
    { times: 1 },
  );
  await preview.getByRole('button', { name: '重新预览' }).click();
  await expect(preview.getByRole('status')).toContainText('没有可移动的歌曲');
  await expect(preview.getByRole('button', { name: /确认移动/ })).toHaveCount(0);
  await page.route(
    path,
    (route) => route.fulfill({ status: 403, json: { detail: 'library_access_required' } }),
    { times: 1 },
  );
  await preview.getByRole('checkbox').uncheck();
  await expect(preview.getByRole('alert')).toContainText('仅音乐库管理员');
  await expect(preview.getByRole('button', { name: /确认移动|重新预览/ })).toHaveCount(0);
});

test('Google Drive 音乐库隐藏全库和单目录文件重排入口', async ({ page }) => {
  await page.route('**/api/v1/sharing', async (route) => {
    const response = await route.fetch();
    const data = await response.json();
    for (const space of data.spaces) if (space.kind === 'music') space.storage_backend = 'gdrive';
    await route.fulfill({ response, json: data });
  });
  await login(page);
  await manageTab(page, '概览');
  const panel = page.getByRole('region', { name: '按文件夹批量整理' });
  await panel.getByRole('list', { name: '文件夹分组' }).getByRole('button').first().click();
  await expect(panel.getByRole('button', { name: '标为混合目录' })).toBeVisible();
  await expect(panel.getByRole('button', { name: /重排.*文件/ })).toHaveCount(0);
});
