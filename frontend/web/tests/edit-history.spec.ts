import { expect, type Locator, type Page, type TestInfo } from '@playwright/test';
import { audio, captureThemes, login, manageTab, section, test } from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };

async function capture(page: Page, info: TestInfo, target: Locator, name: string) {
  for (const [width, height] of [
    [1360, 900],
    [1024, 768],
  ]) {
    await page.setViewportSize({ width, height });
    await captureThemes(page, target, info, `${name}-${width}`, { viewport: true });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
    expect(
      await target
        .locator('.scroll-dialog-body, .history-values, .history-list')
        .evaluateAll((elements) =>
          elements.every((node) => node.scrollWidth <= node.clientWidth + 1),
        ),
    ).toBe(true);
  }
}

async function trackEditor(page: Page) {
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
  return page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
}

async function albumEditor(page: Page) {
  await page.locator('.album-card').first().locator('.album-card-action').click();
  await page.getByRole('menuitem', { name: '编辑专辑与封面' }).click();
  return page.getByRole('dialog', { name: '编辑专辑', exact: true });
}

async function restoreBefore(dialog: Locator) {
  dialog.page().once('dialog', (prompt) => prompt.accept());
  await dialog.getByRole('button', { name: '恢复到修改前' }).click();
}

test.beforeEach(async ({ page }) => login(page));

test('歌曲历史按开窗版本恢复，冲突时重新核对，保留播放和未保存草稿', async ({ page }, info) => {
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  const track = tracks.find((item: { title: string }) => item.title === '晴天测试曲');
  const path = `/api/v1/manage/tracks/${track.id}/metadata`;
  const read = async () => (await page.request.get(path)).json();
  const before = await read();
  async function save(overrides: object) {
    const version = (await read()).version;
    await expect(await page.request.put(path, { headers, data: { version, overrides } })).toBeOK();
  }
  try {
    for (let version = 1; version <= 10; version++) {
      await save({ ...before.overrides, label: `历史厂牌 ${version}` });
    }
    await save({ ...before.overrides, label: '旧厂牌', genres: ['民谣', '独立音乐'] });
    await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    const source = (await audio(page)).source;
    const dialog = await trackEditor(page);
    const history = dialog.getByRole('button', { name: '历史版本' });
    await dialog.getByRole('button', { name: '歌词', exact: true }).click();
    await dialog.getByLabel('歌词内容').fill('未保存的草稿');
    await history.click();
    await expect(dialog.getByRole('button', { name: '恢复到修改前' })).toBeDisabled();
    await dialog.getByRole('button', { name: '歌词', exact: true }).click();
    await expect(dialog.getByLabel('歌词内容')).toHaveValue('未保存的草稿');
    await page.keyboard.press('Escape');
    await dialog.getByRole('button', { name: '放弃修改', exact: true }).click();
    await trackEditor(page);
    await history.click();
    await dialog.getByRole('button', { name: '下一页' }).click();
    await expect(dialog.locator('.history-values')).toContainText('历史厂牌 1');
    await dialog.getByRole('button', { name: '上一页' }).click();
    await expect(dialog.locator('.history-values')).toContainText('旧厂牌');
    await save({
      ...before.overrides,
      label: '并发修改的厂牌',
      description: '0123456789'.repeat(100),
    });
    await restoreBefore(dialog);
    await expect(dialog.getByRole('alert')).toContainText('当前内容已变化');
    await captureThemes(page, dialog, info, 'history-conflict');
    await dialog.getByRole('button', { name: '重新载入编辑器' }).click();
    await history.click();
    await expect(dialog.locator('.history-values')).toContainText('并发修改的厂牌');
    await capture(page, info, dialog, 'track-history');
    await restoreBefore(dialog);
    await expect(dialog).toBeHidden();
    expect((await read()).overrides.label).toBe('旧厂牌');
    expect((await audio(page)).source).toBe(source);
    await trackEditor(page);
    await history.click();
    await expect(dialog.locator('.history-list button').first()).toContainText('恢复版本');
    await restoreBefore(dialog);
    await expect(dialog).toBeHidden();
    expect((await read()).overrides.label).toBe('并发修改的厂牌');
    await section(page, '专辑');
    await section(page, '全部歌曲');
    expect((await audio(page)).source).toBe(source);
  } finally {
    await save(before.overrides);
  }
});

test('歌词历史恢复使用文件签名并重新读取歌词编辑器', async ({ page }, info) => {
  const track = (await (await page.request.get('/api/v1/tracks')).json()).items.find(
    (item: { title: string }) => item.title === '晴天测试曲',
  );
  const path = `/api/v1/manage/tracks/${track.id}/lyrics`;
  const read = async () => (await page.request.get(path)).json();
  const before = await read();
  const text = Array.from({ length: 60 }, (_, index) => `合成歌词第 ${index + 1} 行`).join('\n');
  try {
    await expect(
      await page.request.put(path, {
        headers,
        data: { version: before.version, file_version: before.file_version, text },
      }),
    ).toBeOK();
    const dialog = await trackEditor(page);
    await dialog.getByRole('button', { name: '歌词', exact: true }).click();
    await expect(dialog.getByLabel('歌词内容')).toHaveValue(text);
    await dialog.getByRole('button', { name: '历史版本' }).click();
    await expect(dialog.locator('.history-values')).toContainText(text);
    await capture(page, info, dialog, 'lyrics-history');
    await restoreBefore(dialog);
    await expect(dialog.getByLabel('歌词内容')).toHaveValue(before.text);
    expect((await read()).override).toBe(before.override);
  } finally {
    const latest = await read();
    if (latest.override !== before.override)
      await page.request.put(path, {
        headers,
        data: { version: latest.version, file_version: latest.file_version, text: before.override },
      });
  }
});

test('专辑简介和封面历史可以分别查看并恢复', async ({ page }, info) => {
  const album = (await (await page.request.get('/api/v1/albums')).json()).items[0];
  const path = '/api/v1/manage/metadata/albums';
  const read = async () => (await page.request.get(`${path}?album_id=${album.id}`)).json();
  const before = await read();
  const coverPath = `/api/v1/manage/albums/${album.id}/cover`;
  const cover = await page.request.get(`/api/v1/tracks/${before.cover_track_id}/cover`);
  const save = async (description: string) => {
    const record = await read();
    await expect(
      await page.request.put(path, {
        headers,
        data: {
          album_id: album.id,
          album_description: description,
          album_metadata_version: record.album_metadata_version,
        },
      }),
    ).toBeOK();
  };
  const description = '录制于初冬的清晨。\n' + 'a'.repeat(500);
  try {
    await save(description);
    await section(page, '专辑');
    const dialog = await albumEditor(page);
    await dialog.locator('input[type=file]').setInputFiles({
      name: 'cover.png',
      mimeType: cover.headers()['content-type'],
      buffer: await cover.body(),
    });
    await dialog.getByRole('button', { name: '历史版本' }).click();
    await expect(dialog.getByRole('button', { name: '恢复到修改前' })).toBeDisabled();
    await dialog.getByRole('button', { name: '专辑信息与封面' }).click();
    await dialog.getByRole('button', { name: '保存专辑' }).click();
    await expect(dialog).toBeHidden();
    await albumEditor(page);
    const history = dialog.getByRole('button', { name: '历史版本' });
    await history.click();
    const image = dialog.getByRole('img', { name: '专辑封面' }).last();
    await expect
      .poll(() => image.evaluate((el: HTMLImageElement) => el.naturalWidth))
      .toBeGreaterThan(0);
    await capture(page, info, dialog, 'cover-history');
    await restoreBefore(dialog);
    await expect(dialog).toBeHidden();
    expect(await read()).toMatchObject({ has_custom_cover: before.has_custom_cover, description });
    await albumEditor(page);
    await history.click();
    await dialog
      .locator('.history-list')
      .getByRole('button', { name: /专辑简介/ })
      .first()
      .click();
    await expect(dialog.locator('.history-values')).toContainText(description);
    await capture(page, info, dialog, 'description-history');
    await restoreBefore(dialog);
    await expect(dialog).toBeHidden();
    expect((await read()).description).toBe(before.description);
  } finally {
    const current = await read();
    if (current.description !== before.description) await save(before.description);
    if (!before.has_custom_cover && current.has_custom_cover)
      await page.request.delete(coverPath, { headers });
  }
});

test('历史版本列表覆盖加载、权限不足、刷新和空状态', async ({ page }, info) => {
  let release!: () => void;
  const gate = new Promise<void>((done) => {
    release = done;
  });
  await page.route(
    '**/manage/tracks/*/history?*',
    async (route) => {
      await gate;
      await route.fulfill({ status: 403, json: { detail: 'permission_required' } });
    },
    { times: 1 },
  );
  const dialog = await trackEditor(page);
  await dialog.getByRole('button', { name: '历史版本' }).click();
  await expect(dialog.getByRole('status')).toContainText('正在读取历史版本');
  await captureThemes(page, dialog, info, 'history-loading');
  release();
  await expect(dialog.getByRole('alert')).toContainText('没有操作权限');
  await captureThemes(page, dialog, info, 'history-denied');
  await page.route(
    '**/manage/tracks/*/history?*',
    (route) => route.fulfill({ json: { items: [], total: 0, limit: 10, offset: 0 } }),
    { times: 1 },
  );
  await dialog.getByRole('button', { name: '刷新', exact: true }).click();
  await expect(dialog.getByRole('status')).toContainText('暂无历史版本');
  await captureThemes(page, dialog, info, 'history-empty');
});

test('所有者先预览全服清理，确认后才提交执行请求', async ({ page }, info) => {
  await manageTab(page, '服务状态');
  const panel = page.getByRole('region', { name: '历史记录与空间清理' });
  const preview = panel.getByRole('button', { name: '预览清理' });
  const execute = panel.getByRole('button', { name: '执行清理' });
  await expect(execute).toHaveCount(0);
  const path = '**/api/v1/manage/history/cleanup';
  const runs: boolean[] = [];
  await page.route(path, async (route) => {
    const { preview } = route.request().postDataJSON();
    runs.push(preview);
    const response = await route.fetch();
    expect(response.ok()).toBeTruthy();
    const report = await response.json();
    expect(report.preview).toBe(preview);
    // New libraries may have no expired items. Provide preview counts to exercise confirmation.
    if (preview) {
      report.counts.edit_history = 12;
      report.counts.artwork = 3;
      report.artwork_bytes = 3 * 1024 * 1024;
    }
    await route.fulfill({ response, json: report });
  });
  await preview.click();
  await expect(panel).toContainText('3.0 MB');
  await capture(page, info, panel, 'cleanup');
  page.once('dialog', (prompt) => prompt.dismiss());
  await execute.click();
  expect(runs).toEqual([true]);
  page.once('dialog', (prompt) => prompt.accept());
  await execute.click();
  await expect(panel.getByRole('status')).toContainText('清理完成');
  await expect(execute).toHaveCount(0);
  expect(runs).toEqual([true, false]);
  await page.route(
    path,
    (route) => route.fulfill({ status: 409, json: { detail: 'history_cleanup_busy' } }),
    { times: 1 },
  );
  await preview.click();
  await expect(panel.getByRole('alert')).toContainText('已有清理任务');
  await captureThemes(page, panel, info, 'cleanup-busy');
  await page.route(
    path,
    (route) => route.fulfill({ json: { preview: true, counts: { artwork: 0 }, artwork_bytes: 0 } }),
    { times: 1 },
  );
  await preview.click();
  await expect(panel.getByRole('status')).toContainText('暂无需要清理的记录');
  await captureThemes(page, panel, info, 'cleanup-empty');
  await expect(execute).toHaveCount(0);
});

test('音乐库管理者不能访问服务器状态和全服历史清理', async ({ page }) => {
  await page.route('**/api/v1/auth/status', async (route) => {
    const response = await route.fetch();
    const status = await response.json();
    status.user.profile = 'user';
    await route.fulfill({ response, json: status });
  });
  await page.goto('/?manage=1');
  await manageTab(page, '任务记录');
  await expect(page.getByRole('button', { name: '服务状态', exact: true })).toHaveCount(0);
  await expect(page.getByRole('region', { name: '历史记录与空间清理' })).toHaveCount(0);
});
