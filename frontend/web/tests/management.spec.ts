import { execFileSync } from 'node:child_process';
import { copyFile, mkdtemp, readFile, rm, utimes, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { expect, type Page } from '@playwright/test';
import {
  answerConfirmation,
  chooseOption,
  audio,
  captureExperience,
  captureThemes,
  login,
  installControlledAccountEvents,
  manageTab,
  leaveSettings,
  test,
} from './helpers';

test('管理歌曲搜索失败后原地重试，保留查询参数且权限不足时不重试', async ({ page }, info) => {
  await login(page);
  await manageTab(page, '歌曲信息');
  const query = page.getByLabel('搜索待编辑歌曲');
  const requests: string[] = [];
  await page.route('**/api/v1/manage/tracks?*', (route) => {
    const url = route.request().url();
    const term = new URL(url).searchParams.get('q');
    if (!term) return route.continue();
    requests.push(url);
    if (requests.length === 2) return route.continue();
    return route.fulfill({
      status: requests.length === 1 ? 503 : 403,
      json: { detail: 'unavailable' },
    });
  });
  await query.fill('晴天');
  const search = page.getByRole('button', { name: '搜索歌曲', exact: true });
  await search.click();
  const panel = page.locator('.management-card').filter({ has: query });
  const alert = panel.getByRole('alert');
  await expect(alert).toContainText('无法读取歌曲');
  await expect(panel.getByRole('status')).toHaveCount(0);
  await captureThemes(page, panel, info, 'management-error');
  await alert.getByRole('button', { name: '重新读取' }).click();
  await expect(panel.getByRole('button', { name: '编辑 晴天测试曲' })).toBeVisible();
  expect(requests).toEqual([requests[0], requests[0]]);
  await expect(query).toHaveValue('晴天');
  await expect(alert).toHaveCount(0);
  await expect(panel.getByRole('status')).toHaveCount(0);
  await query.fill('夜晚');
  await search.click();
  await expect(alert).toContainText('没有操作权限');
  await expect(alert.getByRole('button')).toHaveCount(0);
  await captureThemes(page, panel, info, 'management-denied');
});

const headers = { 'X-Wildstring-Client': 'web' };
async function manage(page: Page, mobile: boolean) {
  if (mobile) await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'manage');
  else await page.getByRole('button', { name: '管理中心', exact: true }).click();
  await expect(page.getByRole('heading', { name: '管理中心', exact: true })).toBeVisible();
  await manageTab(page, '概览');
  await expect(page.getByLabel('曲库概览')).toBeVisible();
}
async function tracks(page: Page) {
  return (await (await page.request.get('/api/v1/tracks')).json()).items as {
    id: string;
    title: string;
  }[];
}

test('管理直达链接遵守成员权限并可返回播放', async ({ page }) => {
  await login(page);
  await page.goto('/?manage=1');
  const heading = page.getByRole('heading', { name: '管理中心', exact: true });
  await expect(heading).toBeVisible();
  await leaveSettings(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.route('**/api/v1/auth/status', async (route) => {
    const response = await route.fetch();
    const status = await response.json();
    status.user.profile = 'user';
    await route.fulfill({ response, json: status });
  });
  await page.route('**/api/v1/sharing', (route) =>
    route.fulfill({ json: { spaces: [], submissions: [] } }),
  );
  await page.goto('/?manage=1');
  await expect(page.getByRole('button', { name: '播放全部', exact: true })).toBeVisible();
  await expect(heading).toHaveCount(0);
});

test('管理导航、播放持续、曲库命名持久化与部署设置', async ({ page }, info) => {
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
  const before = await audio(page);
  await manage(page, info.project.name === 'mobile');
  await expect(page.getByLabel('曲库概览')).toContainText('2');
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).paused).toBe(false);
  expect((await audio(page)).time).toBeGreaterThanOrEqual(before.time);
  await page.screenshot({ path: `../../artifacts/manage-overview-${info.project.name}.png` });
  await manageTab(page, '当前音乐库设置');
  const libraryHeaders = { ...headers, 'X-Wildstring-Library': 'main' };
  const original = (
    await (await page.request.get('/api/v1/manage/overview', { headers: libraryHeaders })).json()
  ).preferences;
  try {
    await page.getByLabel('曲库名称', { exact: true }).fill(`摇滚收藏 ${info.project.name}`);
    await page.getByRole('button', { name: '保存设置', exact: true }).click();
    await expect(page.getByRole('button', { name: '保存设置', exact: true })).toBeDisabled();
    await manageTab(page, '服务状态');
    await expect(page.getByText('安全 Cookie', { exact: true })).toBeVisible();
    await leaveSettings(page);
    expect((await audio(page)).source).toBe(before.source);
    await page.reload();
    await expect(page.getByRole('table')).toBeVisible();
    await manage(page, info.project.name === 'mobile');
    await expect(
      page.getByRole('heading', { name: `摇滚收藏 ${info.project.name}`, exact: true }),
    ).toBeVisible();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
  } finally {
    const current = (
      await (await page.request.get('/api/v1/manage/overview', { headers: libraryHeaders })).json()
    ).preferences;
    await page.request.put('/api/v1/manage/preferences', {
      headers: libraryHeaders,
      data: { name: original.name, version: current.version },
    });
  }
});

test('元数据预览、版本冲突、重扫保留、撤销与当前音频连续', async ({ page }, info) => {
  await login(page);
  const track = (await tracks(page)).find((t) => t.title === '夜晚测试曲')!;
  const endpoint = `/api/v1/manage/tracks/${track.id}/metadata`;
  const original = await (await page.request.get(endpoint)).json();
  const edited = `夜晚 · 整理验证 ${info.project.name}`;
  try {
    await page.getByRole('button', { name: '播放 夜晚测试曲', exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
    await page.getByRole('button', { name: '暂停', exact: true }).click();
    const before = await audio(page);
    await page.getByRole('button', { name: '歌曲操作 夜晚测试曲', exact: true }).click();
    await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
    await captureExperience(page, 'metadata-editor');
    await dialog.getByLabel('歌名', { exact: true }).fill(edited);
    await dialog.getByLabel('歌曲艺人', { exact: true }).fill('AC/DC\n撒野整理测试');
    await dialog.getByLabel('曲号', { exact: true }).fill('12');
    await dialog.getByRole('button', { name: '预览修改', exact: true }).click();
    await expect(dialog.getByLabel('元数据修改预览')).toContainText(edited);
    await page.screenshot({ path: `../../artifacts/manage-edit-${info.project.name}.png` });
    await dialog.getByRole('button', { name: '保存修改', exact: true }).click();
    await expect(dialog).not.toBeVisible();
    await expect(page.getByRole('table')).toContainText(edited);
    expect(await audio(page)).toEqual(before);
    // A concurrent edit must not be silently overwritten by an older form.
    await page.getByRole('button', { name: `歌曲操作 ${edited}`, exact: true }).click();
    await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
    await expect(dialog.getByLabel('歌名', { exact: true })).toHaveValue(edited);
    const saved = await (await page.request.get(endpoint)).json();
    expect(saved.effective.artists).toEqual(['AC/DC', '撒野整理测试']);
    await page.request.put(endpoint, {
      headers,
      data: { version: saved.version, overrides: { ...saved.overrides, title: '服务器的新标题' } },
    });
    await dialog.getByLabel('歌名', { exact: true }).fill('过期页面的修改');
    await dialog.getByRole('button', { name: '预览修改', exact: true }).click();
    await dialog.getByRole('button', { name: '保存修改', exact: true }).click();
    await expect(dialog.getByRole('alert')).toContainText('服务器上的信息已变化');
    await expect(dialog.getByText('服务器的新标题', { exact: true })).toBeVisible();
    await dialog.getByRole('button', { name: '放弃草稿载入最新', exact: true }).click();
    await answerConfirmation(page, '确认');
    await expect(dialog.getByRole('textbox', { name: '歌名', exact: true })).toHaveValue(
      '服务器的新标题',
    );
    await dialog.getByRole('button', { name: '关闭歌曲编辑', exact: true }).click();
    const newer = await (await page.request.get(endpoint)).json();
    await page.request.put(endpoint, {
      headers,
      data: { version: newer.version, overrides: saved.overrides },
    });
    await manage(page, info.project.name === 'mobile');
    await page.getByLabel('重新读取全部标签').check();
    await page.getByRole('button', { name: '扫描曲库', exact: true }).click();
    const job = page.locator('.management-job').first();
    await expect(job.locator('.job-status')).toHaveText('已完成');
    await job.locator('summary').click();
    await expect(job).toContainText('更新');
    const after = await (await page.request.get(endpoint)).json();
    expect(after.effective.title).toBe(edited);
    expect(after.observed.title).toBe('夜晚测试曲');
    expect(await audio(page)).toEqual(before);
    await manageTab(page, '歌曲信息');
    await page.getByLabel('搜索待编辑歌曲').fill(edited);
    await page.getByRole('button', { name: '搜索歌曲', exact: true }).click();
    await page.getByRole('button', { name: `编辑 ${edited}`, exact: true }).click();
    await dialog.getByRole('button', { name: '更多操作', exact: true }).click();
    await dialog.getByRole('menuitem', { name: '全部使用文件值', exact: true }).click();
    await dialog.getByRole('button', { name: '恢复全部', exact: true }).click();
    await dialog.getByRole('button', { name: '预览修改', exact: true }).click();
    await dialog.getByRole('button', { name: '保存修改', exact: true }).click();
    await expect(dialog).not.toBeVisible();
    expect((await (await page.request.get(endpoint)).json()).overrides).toEqual({});
    expect((await tracks(page)).find((t) => t.id === track.id)?.title).toBe('夜晚测试曲');
    expect(await audio(page)).toEqual(before);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
  } finally {
    const current = await (await page.request.get(endpoint)).json();
    await page.request.put(endpoint, {
      headers,
      data: { version: current.version, overrides: original.overrides },
    });
  }
});

test('直传跳过 WAV 并提示从来源目录导入', async ({ page, isMobile }, info) => {
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const libraryOverview = page.waitForResponse((response) => {
    const library = response.request().headers()['x-wildstring-library'];
    return response.url().endsWith('/api/v1/manage/overview') && response.ok() && !!library;
  });
  await manageTab(page, '导入与整理');
  await libraryOverview;
  const uploader = page.getByRole('region', { name: '上传音乐工作台' });
  await expect(uploader.getByText('WAV 请通过来源目录导入。', { exact: false })).toBeVisible();
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await uploader.screenshot({
      animations: 'disabled',
      scale: 'css',
      path: info.outputPath(`direct-upload-${theme}.png`),
    });
  }
  const files = uploader.locator('input[accept]');
  await expect(files).toHaveAttribute('accept', '.mp3,.flac,.m4a,.lrc,.lryc,.txt');
  await files.setInputFiles([
    { name: 'skip.wav', mimeType: 'audio/wav', buffer: Buffer.from('fixture') },
    { name: 'keep.flac', mimeType: 'audio/flac', buffer: Buffer.from('fixture') },
  ]);
  await expect(uploader.getByText('keep.flac', { exact: true })).toBeVisible();
  await expect(uploader.getByText('skip.wav', { exact: true })).toHaveCount(0);
});

test('托管副本标签写回须预览后确认，范围和资料变更使旧预览失效', async ({ page }, info) => {
  test.setTimeout(60000);
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'wildstring-tag-source-'));
  const target = join(source, '1.flac');
  let libraryId: string | undefined;
  try {
    const fixture = new URL('../../../tests/fixtures/audio/', import.meta.url);
    for (const [index, title] of ['原始歌名', '同专辑歌曲', '另一张专辑的歌曲'].entries()) {
      execFileSync('ffmpeg', [
        '-nostdin',
        '-v',
        'error',
        '-i',
        fileURLToPath(new URL('silence.flac', fixture)),
        '-map_metadata',
        '-1',
        '-c:a',
        'copy',
        '-metadata',
        'artist=合成艺人',
        '-metadata',
        'album=' + (index < 2 ? '写回测试专辑' : '其他专辑'),
        '-metadata',
        'title=' + title,
        join(source, index + 1 + '.flac'),
      ]);
    }
    await copyFile(new URL('cover.png', fixture), join(source, 'cover.png'));
    await writeFile(join(source, '1.lrc'), '[00:00.01]合成歌词');
    const original = await readFile(target);
    const created = await page.request.post('/api/v1/libraries', {
      headers,
      data: {
        name: '标签写回测试库',
        storage_mode: 'copy',
        source_roots: [source],
        paused_source_roots: [source],
      },
    });
    expect(created.status(), await created.text()).toBe(201);
    const library = await created.json();
    libraryId = library.id;
    const scoped = { ...headers, 'X-Wildstring-Library': library.id };
    const get = async (path: string) =>
      (await page.request.get('/api/v1/' + path, { headers: scoped })).json();
    const imported = await page.request.post('/api/v1/manage/jobs', {
      headers: scoped,
      data: { kind: 'import', source_id: library.sources[0].id },
    });
    expect(imported.status()).toBe(202);
    const jobId = (await imported.json()).id;
    await expect.poll(async () => (await get('manage/jobs/' + jobId)).status).toBe('completed');
    const { items } = await get('manage/tracks');
    expect(items).toHaveLength(3);
    const files = await Promise.all(
      items.map(async (item: { id: string; title: string }) => {
        const path = (await get('tracks/' + item.id + '/file-info')).absolute_path;
        return { ...item, path, bytes: await readFile(path) };
      }),
    );
    const first = files.find((file) => file.title === '原始歌名')!;
    const conflict = files.find((file) => file.title === '另一张专辑的歌曲')!;
    await utimes(conflict.path, 1, 1);
    const metadata = 'manage/tracks/' + first.id + '/metadata';
    const edition = { version: '现场版', part_number: 3 };
    async function edit(title: string) {
      const { version } = await get(metadata);
      const saved = await page.request.put('/api/v1/' + metadata, {
        headers: scoped,
        data: { version, overrides: { title, ...edition } },
      });
      expect(saved.ok(), await saved.text()).toBe(true);
    }
    await edit('修改后的歌名');
    await page.reload();
    await manageTab(page, '歌曲信息');
    const select = page.getByRole('combobox', { name: '选择音乐库' });
    await expect(select).toHaveAttribute('data-value', '');
    await expect(page.getByRole('button', { name: '写回全库标签', exact: true })).toHaveCount(0);
    await chooseOption(select, library.id);
    const all = page.getByRole('button', { name: '写回全库标签' });
    const dialog = page.getByRole('dialog', { name: '写回音频标签' });
    const preview = dialog.getByRole('button', { name: '预览写回' });
    const confirm = dialog.getByRole('button', { name: /确认写回/ });
    const cancel = dialog.getByRole('button', { name: '取消' });
    const cover = dialog.getByRole('switch', { name: '嵌入当前封面' });
    const lyrics = dialog.getByRole('switch', { name: '嵌入当前歌词' });
    const rows = dialog.getByRole('listitem');
    const viewport = page.viewportSize()!;
    await page.setViewportSize({ width: 880, height: 450 });
    await all.click();
    const body = dialog.locator('.ws-modal-body');
    const top = await page.evaluate(() => scrollY);
    await body.hover();
    await page.mouse.wheel(0, 800);
    expect(await body.evaluate((el) => el.scrollTop)).toBe(0);
    await preview.click();
    await expect(rows).toHaveCount(3);
    await expect(rows.filter({ hasText: conflict.title })).toContainText('文件已变化');
    await body.hover();
    await page.mouse.wheel(0, 1000);
    await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
    for (const zone of [
      dialog.locator('header'),
      dialog.locator('.dialog-close'),
      dialog.locator('footer'),
      body,
    ]) {
      await zone.hover();
      await page.mouse.wheel(0, 450);
    }
    await page.mouse.move(5, 5);
    await page.mouse.wheel(0, 450);
    await expect(confirm).toBeInViewport({ ratio: 1 });
    expect(await page.evaluate(() => scrollY)).toBe(top);
    await cancel.click();
    await expect(all).toBeFocused();
    await page.setViewportSize(viewport);
    const second = page.getByRole('checkbox', { name: '选择 同专辑歌曲' });
    await page.getByRole('checkbox', { name: '选择 修改后的歌名' }).check();
    await second.check();
    await page.getByRole('button', { name: '写回标签 · 已选 2 首' }).click();
    await preview.click();
    await expect(rows).toHaveCount(2);
    await expect(dialog).not.toContainText('另一张专辑的歌曲');
    await cancel.click();
    await second.uncheck();
    const one = page.getByRole('button', { name: '写回标签 · 已选 1 首' });
    await one.click();
    const scope = dialog.getByRole('combobox', { name: '写回范围' });
    await chooseOption(scope, 'album');
    await preview.click();
    await expect(rows).toHaveCount(2);
    await chooseOption(scope, 'tracks');
    await expect(confirm).toHaveCount(0);
    await preview.click();
    await expect(rows).toHaveCount(1);
    await expect(rows).toContainText(/待写回.*歌名/);
    await expect(rows).toContainText('版本说明');
    await expect(rows).toContainText('子曲号');
    await expect(rows).not.toContainText(/封面|歌词/);
    await cover.click();
    await expect(confirm).toHaveCount(0);
    await preview.click();
    await expect(rows).toContainText('封面');
    await expect(rows).not.toContainText('歌词');
    await lyrics.click();
    await expect(confirm).toHaveCount(0);
    await preview.click();
    await expect(rows).toContainText('歌词');
    await expect(confirm).toHaveText('确认写回 1 首');
    await captureThemes(page, dialog, info, 'tag-preview');
    await page.keyboard.press('Escape');
    await expect(one).toBeFocused();
    expect((await get('manage/jobs')).total).toBe(1);
    expect(await readFile(first.path)).toEqual(first.bytes);
    await one.click();
    await expect(cover).not.toBeChecked();
    await expect(lyrics).not.toBeChecked();
    await cover.click();
    await lyrics.click();
    await preview.click();
    await expect(confirm).toBeEnabled();
    await edit('最终歌名');
    await confirm.click();
    await expect(dialog.getByRole('alert')).toContainText('请重新预览');
    await expect(confirm).toHaveCount(0);
    expect(await readFile(first.path)).toEqual(first.bytes);
    await preview.click();
    await expect(rows).toContainText('最终歌名');
    const submitted = page.waitForResponse(
      (r) => r.url().endsWith('/manage/jobs') && r.request().method() === 'POST',
    );
    await confirm.click();
    const response = await submitted;
    expect(response.status()).toBe(202);
    expect(response.request().headers()['x-wildstring-library']).toBe(library.id);
    const progress = page.getByRole('region', { name: '标签写回进度' });
    await expect(progress.locator('.job-status')).toHaveText('已完成');
    await expect(progress.getByRole('status')).toContainText('已写回 1');
    await expect(progress.getByRole('listitem')).toContainText('最终歌名');
    await captureThemes(page, progress, info, 'tag-written');
    const observed = await get(metadata);
    expect(observed.observed).toMatchObject(edition);
    expect(observed.observed.title).toBe('最终歌名');
    expect(observed.overrides.title).toBe('最终歌名');
    const probe = execFileSync(
      'ffprobe',
      ['-v', 'error', '-show_format', '-show_streams', '-of', 'json', first.path],
      { encoding: 'utf8' },
    );
    expect(probe).toContain('最终歌名');
    expect(probe).toContain('合成歌词');
    expect(JSON.parse(probe).streams).toContainEqual(
      expect.objectContaining({ codec_type: 'video' }),
    );
    await manageTab(page, '歌曲信息');
    await page.getByRole('checkbox', { name: '选择 最终歌名' }).check();
    await one.click();
    await cover.click();
    await lyrics.click();
    await preview.click();
    await expect(rows).toContainText('未变化');
    await expect(confirm).toHaveCount(0);
    await page.keyboard.press('Escape');
    expect(await readFile(target)).toEqual(original);
    for (const file of files) {
      if (file.id !== first.id) expect(await readFile(file.path)).toEqual(file.bytes);
    }
  } finally {
    if (libraryId) {
      await expect
        .poll(async () =>
          (await page.request.delete('/api/v1/libraries/' + libraryId, { headers })).status(),
        )
        .toBe(204);
    }
    await rm(source, { recursive: true, force: true });
  }
});

test('导入任务关闭页面继续处理、持久历史与逐文件错误', async ({ page }, info) => {
  await login(page);
  await manage(page, info.project.name === 'mobile');
  await manageTab(page, '导入与整理');
  const source = page.getByRole('region', { name: '导入来源工作台', exact: true });
  const submitted = page.waitForResponse(
    (response) =>
      response.url().endsWith('/api/v1/manage/library/import') &&
      response.request().method() === 'POST',
  );
  await source.getByRole('button', { name: '导入所选文件夹', exact: true }).click();
  const response = await submitted;
  expect(response.ok()).toBe(true);
  const { id } = await response.json();
  await source.getByRole('button', { name: '查看进度', exact: true }).click();
  await expect(
    page
      .getByRole('region', { name: '导入进度', exact: true })
      .locator(`details[data-job-id="${id}"]`),
  ).toHaveAttribute('open', '');
  await page.reload();
  await expect(page.locator('.management')).toBeVisible();
  await leaveSettings(page);
  await expect(page.getByRole('table')).toBeVisible();
  await manage(page, info.project.name === 'mobile');
  await manageTab(page, '任务记录');
  const job = page.locator(`.management-job[data-job-id="${id}"]`);
  await expect(job.locator('.job-status')).toHaveText('部分失败');
  await job.locator('summary').click();
  await expect(job).toContainText('broken.flac');
  await expect(job).toContainText('文件导入失败');
  await page.screenshot({ path: `../../artifacts/manage-jobs-${info.project.name}.png` });
  expect((await tracks(page)).length).toBe(2);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('自动导入设置、待整理快照、冲突反馈与手机布局', async ({ page }, info) => {
  await login(page);
  const scoped = { ...headers, 'X-Wildstring-Library': 'main' };
  const submitted = await (
    await page.request.post('/api/v1/manage/jobs', {
      headers: scoped,
      data: { kind: 'import' },
    })
  ).json();
  await expect
    .poll(
      async () =>
        (await (await page.request.get(`/api/v1/manage/jobs/${submitted.id}`)).json()).status,
    )
    .not.toMatch(/^(queued|running)$/);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.2);
  await page.getByRole('button', { name: '暂停', exact: true }).click();
  const before = await audio(page);
  await manage(page, info.project.name === 'mobile');
  await manageTab(page, '导入与整理');
  const original = await (
    await page.request.get('/api/v1/manage/intake/settings', { headers: scoped })
  ).json();
  try {
    await page.getByLabel('自动导入新音乐', { exact: true }).check();
    await expect(page.getByRole('group', { name: '检查间隔与下载规则' })).toBeVisible();
    await page.getByLabel('检查间隔（秒）', { exact: true }).fill('15');
    await page.getByLabel('等待文件稳定（秒）', { exact: true }).fill('5');
    await page.getByLabel('同专辑有下载标记时整张等待（含 CD / Disc 子目录）').uncheck();
    await page.getByLabel('下载中文件／目录后缀（空格或逗号分隔）').fill('.part, .uploading');
    await page.getByRole('button', { name: '保存自动导入设置', exact: true }).click();
    await expect(page.getByText('自动导入设置已保存。', { exact: true })).toBeVisible();
    const policy = (
      await (await page.request.get('/api/v1/manage/intake/settings', { headers: scoped })).json()
    ).download_policy;
    expect(policy).toEqual({ wait_for_album: false, partial_suffixes: ['.part', '.uploading'] });
    const response = await (
      await page.request.get('/api/v1/manage/intake/items?limit=100', { headers: scoped })
    ).json();
    const item = response.items.find(
      (value: { source_path: string }) => value.source_path === `待整理-${info.project.name}.mp3`,
    );
    expect(item.can_approve).toBe(true);
    const row = page.locator('.intake-list > li').filter({ hasText: item.source_path });
    await row.getByRole('button', { name: '补充信息', exact: true }).click();
    const form = row.getByRole('form', { name: '补充导入信息', exact: true });
    await form.getByLabel('歌名', { exact: true }).fill('补充后的歌名');
    await form.getByLabel('歌曲艺人（每行一位）', { exact: true }).fill('撒野测试');
    await form.getByLabel('专辑', { exact: true }).fill('补充后的专辑');
    await page.screenshot({ path: `../../artifacts/intake-review-${info.project.name}.png` });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
    // Hold the old view while another session invalidates it; the real approval API must reject it.
    await page.route('**/api/v1/manage/intake/items?*', (route) =>
      route.fulfill({ json: { ...response, limit: 20, offset: 0 } }),
    );
    const ignored = await page.request.post(`/api/v1/manage/intake/items/${item.id}/ignore`, {
      headers: scoped,
      data: { version: item.version },
    });
    expect(ignored.ok()).toBe(true);
    await form.getByRole('button', { name: '确认信息并继续导入', exact: true }).click();
    await expect(page.getByRole('alert')).toBeVisible();
    expect(await audio(page)).toEqual(before);
    expect((await tracks(page)).length).toBe(2);
    await page.unroute('**/api/v1/manage/intake/items?*');
  } finally {
    const current = await (
      await page.request.get('/api/v1/manage/intake/settings', { headers: scoped })
    ).json();
    await page.request.put('/api/v1/manage/intake/settings', {
      headers: scoped,
      data: { ...original, version: current.version },
    });
  }
});

test('服务器名称的页面覆盖可以保存并恢复环境配置', async ({ page }, info) => {
  await login(page);
  await manage(page, info.project.name === 'mobile');
  await manageTab(page, '访问设置');
  const form = page.getByRole('form', { name: '服务器名称与连接安全' });
  const value = `本机测试音乐库 ${info.project.name}`;
  await form.getByLabel('服务器名称', { exact: true }).fill(value);
  await form.getByRole('button', { name: '保存服务器设置', exact: true }).click();
  await expect(form.getByRole('status')).toContainText('设置已保存');
  expect((await (await page.request.get('/api/v1/server')).json()).name).toBe(value);
  await form.getByRole('button', { name: '名称恢复使用环境配置' }).click();
  await expect(form.getByLabel('服务器名称', { exact: true })).toHaveValue('撒野');
  expect((await (await page.request.get('/api/v1/manage/server')).json()).sources.name).toBe(
    'default',
  );
});

async function setHidden(page: Page, hidden: boolean) {
  await page.evaluate((value) => {
    Object.defineProperty(document, 'hidden', { configurable: true, value });
    document.dispatchEvent(new Event('visibilitychange'));
  }, hidden);
}

test('管理页空闲停查，恢复可见和启动任务后读取进度，完成后停查', async ({ page }) => {
  const stream = await installControlledAccountEvents(page);
  await login(page);
  await stream('open');
  await page.clock.install();
  const reads = { overview: 0, jobs: 0, intake: 0, downloads: 0 };
  let active = false;
  let denied = false;
  let downloads = 0;
  const job = { id: 'test-scan', kind: 'scan', status: 'queued', finished_at: null };
  await page.route('**/api/v1/manage/overview', async (route) => {
    reads.overview++;
    if (denied) return route.fulfill({ status: 403, json: { detail: 'permission_required' } });
    const response = await route.fetch();
    await route.fulfill({
      response,
      json: { ...(await response.json()), active_job: active ? job.id : null },
    });
  });
  await page.route('**/api/v1/manage/intake/items?*', (route) => {
    reads.intake++;
    return route.continue();
  });
  await page.route('**/api/v1/manage/jobs**', (route) => {
    if (route.request().method() === 'POST') return route.fulfill({ status: 202, json: job });
    reads.jobs++;
    return route.fulfill({ json: { total: 1, items: [job], limit: 10, offset: 0 } });
  });
  await page.route('**/api/v1/podcasts/downloads/queue', (route) => {
    reads.downloads++;
    return route.fulfill({ json: { total_pending: downloads, failed_count: 0 } });
  });
  await manageTab(page, '导入与整理');
  await expect.poll(() => reads.intake).toBeGreaterThan(0);
  await captureExperience(page, 'poll-intake');
  const idle = { ...reads };
  await page.clock.fastForward(13000);
  await setHidden(page, true);
  await page.clock.fastForward(13000);
  expect(reads).toEqual(idle);
  active = true;
  await setHidden(page, false);
  await expect.poll(() => reads.overview).toBe(idle.overview + 1);
  await manageTab(page, '概览');
  const scan = page.getByRole('button', { name: '扫描曲库', exact: true });
  await expect(scan).toBeDisabled();
  await scan.evaluate((element) => element.scrollIntoView({ block: 'center' }));
  await captureExperience(page, 'poll-overview');
  const watching = { ...reads };
  active = false;
  await page.clock.fastForward(13000);
  expect(reads).toEqual(watching);
  await stream('job.updated', { kind: 'music' });
  await expect(scan).toBeEnabled();
  await scan.click();
  const status = page.locator('.management-job .job-status');
  await expect(status).toHaveText('排队中');
  job.status = 'running';
  await stream('drop');
  await page.clock.fastForward(2100);
  await expect(status).toHaveText('执行中');
  await status.evaluate((element) => element.scrollIntoView({ block: 'center' }));
  await captureExperience(page, 'poll-jobs');
  const offline = reads.jobs;
  await stream('open');
  await expect.poll(() => reads.jobs).toBeGreaterThan(offline);
  await setHidden(page, true);
  const running = { ...reads };
  await page.clock.fastForward(13000);
  await stream('job.updated', { kind: 'music' });
  expect(reads).toEqual(running);
  job.status = 'completed';
  await setHidden(page, false);
  await expect(status).toHaveText('已完成');
  const done = { ...reads };
  await page.clock.fastForward(13000);
  await expect(status).toHaveText('已完成');
  expect(reads).toEqual(done);
  // 任务记录返回媒体库时先进入音乐概览，切到播客前只读取一次。
  await manageTab(page, '概览');
  await expect(scan).toBeEnabled();
  await manageTab(page, '节目管理');
  expect(reads).toEqual({ ...done, overview: done.overview + 1 });
  downloads = 1;
  await page.clock.fastForward(13000);
  expect(reads.downloads).toBe(done.downloads);
  await stream('podcast_download.updated');
  await expect(page.getByRole('tab', { name: '下载管理 (1)' })).toBeVisible();
  await captureExperience(page, 'poll-podcasts');
  await manageTab(page, '概览');
  await expect(scan).toBeEnabled();
  downloads = 0;
  await page.clock.fastForward(5100);
  expect(reads.downloads).toBe(done.downloads + 1);
  await stream('podcast_download.updated');
  await expect.poll(() => reads.downloads).toBe(done.downloads + 2);
  await page.clock.fastForward(13000);
  await manageTab(page, '节目管理');
  await expect(page.getByRole('tab', { name: '下载管理', exact: true })).toBeVisible();
  expect(reads.downloads).toBe(done.downloads + 2);

  active = true;
  await manageTab(page, '概览');
  await expect(scan).toBeDisabled();
  denied = true;
  await stream('job.updated', { kind: 'music' });
  const alert = page.locator('.management').getByRole('alert');
  await expect(alert).toContainText('没有操作权限');
  await expect(alert.getByRole('button')).toHaveCount(0);
  await expect(scan).toHaveCount(0);
  const restricted = reads.overview;
  await page.clock.fastForward(4100);
  await manageTab(page, '任务记录');
  expect(reads.overview).toBe(restricted);
});

test('书库迁移提交期间更新进度，隐藏和完成后均不轮询', async ({ page }) => {
  await login(page);
  const name = '迁移测试 ' + crypto.randomUUID();
  const library = await page.request.post('/api/v1/book-libraries', { headers, data: { name } });
  expect(library.status()).toBe(201);
  const { id, managed_root } = await library.json();
  const reads = { migrations: 0, scans: 0 };
  const migration = {
    id: 'test',
    status: 'running',
    target_root: managed_root,
    copied_bytes: 30,
    total_bytes: 100,
    relinked_files: 0,
    reclaimed_bytes: 0,
    kept_standalone_files: 0,
    sidecars_written: 0,
  };
  await page.clock.install();
  let release!: () => void;
  const pending = new Promise<void>((resolve) => (release = resolve));
  let started = false;
  await page.route(`**/api/v1/book-libraries/${id}/migrations`, async (route) => {
    if (route.request().method() === 'POST') {
      started = true;
      await pending;
      migration.status = 'completed';
      return route.fulfill({ status: 202, json: migration });
    }
    reads.migrations++;
    return route.fulfill({ json: { items: started ? [migration] : [] } });
  });
  await page.route(`**/api/v1/book-libraries/${id}/scans`, (route) => {
    reads.scans++;
    return route.continue();
  });
  await manageTab(page, '书库与存储');
  const panel = page.getByRole('region', { name: '书库与存储配置' });
  await panel.getByRole('button', { name, exact: true }).click();
  await expect.poll(() => reads).toEqual({ migrations: 1, scans: 1 });
  await page.clock.fastForward(5100);
  await chooseOption(panel.getByRole('combobox', { name: '目标存储模式' }), 'hardlink');
  const progress = panel.locator('.library-migration-status');
  try {
    await panel.getByRole('button', { name: '迁移书库存储' }).click();
    await expect.poll(() => started).toBe(true);
    await page.clock.fastForward(2600);
    await expect(progress).toContainText('迁移中');
    await setHidden(page, true);
    await page.clock.fastForward(5100);
    expect(reads).toEqual({ migrations: 2, scans: 1 });
  } finally {
    release();
  }
  await setHidden(page, false);
  await expect(progress).toContainText('已完成');
  await progress.evaluate((node) => node.scrollIntoView({ block: 'center' }));
  await captureExperience(page, 'poll-migration');
  const done = { ...reads };
  await page.clock.fastForward(5100);
  await panel.getByRole('button', { name: '返回库列表' }).click();
  expect(reads).toEqual(done);
});
