import {
  answerConfirmation,
  captureThemes,
  newTestShelf,
  captureExperience,
  login,
  manageTab,
  section,
  test,
} from './helpers';
import { expect, type Locator, type Page, type Route, type TestInfo } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { basename, dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { AlbumMetadataRecord } from '../src/api';

const headers = { 'X-Wildstring-Client': 'web' };

function gate() {
  let resolve!: () => void;
  const promise = new Promise<void>((release) => {
    resolve = release;
  });
  return { promise, resolve };
}

async function snapshot(page: Page, info: TestInfo, state: string, target: Locator) {
  await target.evaluate((node) =>
    node.scrollIntoView({
      block: node.closest('dialog') ? 'nearest' : 'end',
      behavior: 'instant',
    }),
  );
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
    const layout = await target.evaluate((node) => {
      const buttons = node.matches('.edit-recovery, .album-cover-scope')
        ? [...node.querySelectorAll('button')]
        : [];
      const playerTop = node.closest('dialog')
        ? Infinity
        : (document.querySelector('.player')?.getBoundingClientRect().top ?? innerHeight);
      return {
        overflows: node.scrollWidth > node.clientWidth + 1,
        shortButtons: buttons
          .filter((button) => button.getBoundingClientRect().height < 44)
          .map((button) => button.textContent),
        overlappedButtons: buttons
          .filter((button) => button.getBoundingClientRect().bottom > playerTop + 1)
          .map((button) => button.textContent),
      };
    });
    expect(layout.overflows).toBe(false);
    expect(layout.shortButtons).toEqual([]);
    expect(layout.overlappedButtons).toEqual([]);
    await page.screenshot({
      path: `../../artifacts/manual-edit-conflict/${state}-${info.project.name}-${theme}.png`,
      scale: 'css',
    });
  }
}

test.beforeEach(async ({ page, isMobile }) => {
  await page.setViewportSize(isMobile ? { width: 390, height: 844 } : { width: 1360, height: 900 });
  await login(page);
});

async function trackEditor(page: Page, title = '晴天测试曲') {
  const track = (await (await page.request.get('/api/v1/tracks')).json()).items.find(
    (item: { title: string }) => item.title === title,
  );
  expect(track).toBeTruthy();
  await page.getByRole('button', { name: `歌曲操作 ${title}`, exact: true }).click();
  await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
  await expect(dialog.getByLabel('歌名', { exact: true })).toHaveValue(title);
  return { dialog, path: `/api/v1/manage/tracks/${track.id}/metadata`, id: track.id };
}

async function saveTrack(dialog: Locator) {
  await dialog.getByRole('button', { name: '预览修改', exact: true }).click();
  await dialog.getByRole('button', { name: '保存修改', exact: true }).click();
}

async function loseWrite(route: Route) {
  const committed = await route.fetch();
  expect(committed.ok()).toBe(true);
  await route.abort('timedout');
}

test('单曲版本说明与子曲号校验后独立合并，留空明确清空并保留其他覆盖', async ({ page }, info) => {
  const { dialog, path } = await trackEditor(page);
  const read = async () => (await page.request.get(path)).json();
  const base = await read();
  const version = dialog.getByRole('textbox', { name: '版本说明' });
  const part = dialog.getByRole('spinbutton', { name: '子曲号' });
  const preview = dialog.getByRole('button', { name: '预览修改' });
  const edition = '演'.repeat(79) + String.fromCodePoint(0x20000);
  const other = {
    ...base.overrides,
    label: '新厂牌',
    track_total: 12,
    disc_total: 2,
    external_ids: { custom: ['A', 'B'] },
  };
  try {
    await version.fill(edition + '版');
    await preview.click();
    await expect(dialog.getByRole('alert')).toContainText('80');
    await version.fill(edition);
    for (const invalid of ['0', '1.5', '1000']) {
      await part.fill(invalid);
      await preview.click();
      await expect(dialog.getByRole('alert')).toContainText('1–999');
    }
    await part.fill('999');
    await part.press('End');
    await part.press('e');
    await preview.click();
    await expect(dialog.getByRole('alert')).toContainText('1–999');
    await version.fill('夏日音乐会现场版');
    await part.fill('999');
    await captureThemes(page, dialog, info, 'track-edition');
    await captureExperience(page, 'track-edition');
    await version.fill(edition);
    const remote = await page.request.put(path, {
      headers,
      data: { version: base.version, overrides: other },
    });
    expect(remote.ok()).toBe(true);
    await saveTrack(dialog);
    await expect(dialog).toBeHidden();
    const saved = await read();
    expect(saved.version).toBe(base.version + 2);
    expect(saved.overrides).toEqual({ ...other, version: edition, part_number: 999 });

    await trackEditor(page);
    await expect(version).toHaveValue(edition);
    await expect(part).toHaveValue('999');
    await version.fill('');
    await part.fill('');
    await saveTrack(dialog);
    await expect(dialog).toBeHidden();
    expect((await read()).overrides).toEqual({ ...other, version: null, part_number: null });
  } finally {
    await page.request.put(path, {
      headers,
      data: { version: (await read()).version, overrides: base.overrides },
    });
  }
});

test('单曲响应丢失且首次核对失败，重新检查后只写一次', async ({ page }, info) => {
  const { dialog, path } = await trackEditor(page);
  const base = await (await page.request.get(path)).json();
  let writes = 0;
  let checks = 0;
  await page.route(`**${path}`, async (route) => {
    if (route.request().method() === 'PUT') {
      writes++;
      return loseWrite(route);
    }
    if (++checks === 1) return route.abort('failed');
    return route.continue();
  });
  try {
    await dialog.getByLabel('曲号', { exact: true }).fill('15');
    await saveTrack(dialog);
    await expect(dialog.getByRole('alert')).toHaveText(/暂时无法确认/);
    await expect(dialog.getByLabel('元数据修改预览')).toContainText('15');
    await snapshot(page, info, 'track-unchecked', dialog.locator('.edit-recovery'));
    await dialog.getByRole('button', { name: '重新检查' }).click();
    await expect(dialog).toBeHidden();
    expect(writes).toBe(1);
    expect(await (await page.request.get(path)).json()).toMatchObject({
      version: base.version + 1,
      overrides: { track_number: 15 },
    });
  } finally {
    const current = await (await page.request.get(path)).json();
    await page.request.put(path, {
      headers,
      data: { version: current.version, overrides: base.overrides },
    });
  }
});

test('单曲采用服务器歌名，仍保存独立修改和表单之外的覆盖', async ({ page }, info) => {
  const { dialog, path } = await trackEditor(page);
  const base = await (await page.request.get(path)).json();
  try {
    await dialog.getByLabel('歌名', { exact: true }).fill('我改的歌名');
    await dialog.getByLabel('曲号', { exact: true }).fill('13');
    const concurrent = await page.request.put(path, {
      headers,
      data: {
        version: base.version,
        overrides: { ...base.overrides, title: '服务器保留的歌名', label: '窗口未展示的唱片厂牌' },
      },
    });
    expect(concurrent.ok()).toBe(true);
    await saveTrack(dialog);
    await expect(dialog.locator('.edit-recovery')).toContainText('服务器保留的歌名');
    await snapshot(page, info, 'track-conflict', dialog.locator('.edit-recovery'));
    await dialog.getByRole('button', { name: '采用服务器歌名', exact: true }).click();
    await dialog.getByRole('button', { name: '保存所选修改' }).click();
    await expect(dialog).toBeHidden();
    expect(await (await page.request.get(path)).json()).toMatchObject({
      version: base.version + 2,
      overrides: { title: '服务器保留的歌名', track_number: 13, label: '窗口未展示的唱片厂牌' },
    });
  } finally {
    const current = await (await page.request.get(path)).json();
    await page.request.put(path, {
      headers,
      data: { version: current.version, overrides: base.overrides },
    });
  }
});

test('专辑归属和碟号联动组各自确认，曲号独立保留', async ({ page }) => {
  const { dialog, path } = await trackEditor(page);
  const base = await (await page.request.get(path)).json();
  try {
    await dialog.getByLabel('专辑', { exact: true }).fill('我的专辑');
    await dialog.getByLabel('碟号', { exact: true }).fill('2');
    await dialog.getByLabel('曲号', { exact: true }).fill('16');
    const concurrent = await page.request.put(path, {
      headers,
      data: {
        version: base.version,
        overrides: {
          ...base.overrides,
          album: '我的专辑',
          album_artists: ['并发专辑艺人'],
          disc_number: 2,
          disc_total: 3,
          track_number: 16,
        },
      },
    });
    expect(concurrent.ok()).toBe(true);
    await saveTrack(dialog);
    const album = dialog.getByRole('group', { name: '专辑 / 专辑艺人', exact: true });
    const disc = dialog.getByRole('group', { name: '碟号 / 总碟数', exact: true });
    await album.getByRole('button', { name: /^采用服务器/ }).click();
    await disc.getByRole('button', { name: /^采用服务器/ }).click();
    await dialog.getByRole('button', { name: '保存所选修改' }).click();
    await expect(dialog).toBeHidden();
    const saved = await (await page.request.get(path)).json();
    expect(saved.overrides).toEqual({
      ...base.overrides,
      album: '我的专辑',
      album_artists: ['并发专辑艺人'],
      disc_number: 2,
      disc_total: 3,
      track_number: 16,
    });
  } finally {
    const current = await (await page.request.get(path)).json();
    await page.request.put(path, {
      headers,
      data: { version: current.version, overrides: base.overrides },
    });
  }
});

test('单曲自动合并再次撞上并发版本时停止并请求确认', async ({ page }) => {
  const { dialog, path } = await trackEditor(page);
  const base = await (await page.request.get(path)).json();
  let writes = 0;
  await page.route(`**${path}`, async (route) => {
    if (route.request().method() !== 'PUT') return route.continue();
    if (++writes <= 2) {
      const current = await (await page.request.get(path)).json();
      const concurrent = await page.request.put(path, {
        headers,
        data: {
          version: current.version,
          overrides: { ...current.overrides, label: `服务器改动 ${writes}` },
        },
      });
      expect(concurrent.ok()).toBe(true);
    }
    await route.continue();
  });
  try {
    await dialog.getByLabel('曲号', { exact: true }).fill('17');
    await saveTrack(dialog);
    const comparison = dialog.locator('.edit-recovery');
    await expect(comparison.getByRole('alert')).toContainText('服务器上的信息已变化');
    expect(writes).toBe(2);
    await comparison.getByRole('button', { name: '保存所选修改' }).click();
    await expect(dialog).toBeHidden();
    expect(writes).toBe(3);
    expect(await (await page.request.get(path)).json()).toMatchObject({
      version: base.version + 3,
      overrides: { label: '服务器改动 2', track_number: 17 },
    });
  } finally {
    const current = await (await page.request.get(path)).json();
    await page.request.put(path, {
      headers,
      data: { version: current.version, overrides: base.overrides },
    });
  }
});

test('手填同值安全合并，文件观测值变化后恢复文件值须确认', async ({ page }) => {
  const { dialog, path } = await trackEditor(page);
  const base = await (await page.request.get(path)).json();
  const { library } = await (
    await page.request.get('/api/v1/manage/overview', {
      headers: { 'X-Wildstring-Library': 'main' },
    })
  ).json();
  expect(basename(dirname(library.path))).toMatch(/^TestBrowserFixture\d+$/);
  const audio = join(library.path, base.path);
  const original = await readFile(audio);
  const rescanned = async () => {
    const pending = await page.request.post('/api/v1/manage/jobs', {
      headers: { ...headers, 'X-Wildstring-Library': 'main' },
      data: { kind: 'scan', full: true },
    });
    expect(pending.status()).toBe(202);
    const { id } = await pending.json();
    await expect
      .poll(async () => (await (await page.request.get(`/api/v1/manage/jobs/${id}`)).json()).status)
      .toBe('completed');
  };
  let modifiedFile = false;
  try {
    const input = dialog.getByLabel('歌名', { exact: true });
    await input.fill('暂填歌名');
    await input.fill(base.observed.title);
    await page.request.put(path, {
      headers,
      data: {
        version: base.version,
        overrides: { ...base.overrides, label: '服务器厂牌' },
      },
    });
    await saveTrack(dialog);
    await expect(dialog).toBeHidden();
    const saved = await (await page.request.get(path)).json();
    expect(saved).toMatchObject({
      version: base.version + 2,
      overrides: { title: base.observed.title, label: '服务器厂牌' },
    });
    const reopened = await trackEditor(page);
    await reopened.dialog.getByRole('button', { name: '使用文件值 · 歌名', exact: true }).click();
    const bytes = Buffer.from(original);
    const source = Buffer.from(base.observed.title);
    const changed = Buffer.from('文件当前值');
    const offset = bytes.indexOf(source);
    expect(offset).toBeGreaterThan(0);
    expect(source.length).toBe(changed.length);
    changed.copy(bytes, offset);
    await writeFile(audio, bytes);
    modifiedFile = true;
    await rescanned();
    await expect
      .poll(async () => (await (await page.request.get(path)).json()).observed.title)
      .toBe('文件当前值');
    await saveTrack(reopened.dialog);
    await expect(reopened.dialog.locator('.edit-recovery')).toContainText(
      '当前文件值为 文件当前值',
    );
    await reopened.dialog.getByRole('button', { name: '保留我的歌名', exact: true }).click();
    await reopened.dialog.getByRole('button', { name: '保存所选修改' }).click();
    await expect(reopened.dialog).toBeHidden();
    const restored = await (await page.request.get(path)).json();
    expect(restored.overrides).not.toHaveProperty('title');
    expect(restored.effective.title).toBe('文件当前值');
  } finally {
    if (modifiedFile) {
      await writeFile(audio, original);
      await rescanned();
    }
    const current = await (await page.request.get(path)).json();
    await page.request.put(path, {
      headers,
      data: { version: current.version, overrides: base.overrides },
    });
  }
});

test('打轴遇服务器改词，预览返回保留时间、选中行与撤销', async ({ page }, info) => {
  const { dialog, id } = await trackEditor(page);
  const path = `/api/v1/manage/tracks/${id}/lyrics`;
  const base = await (await page.request.get(path)).json();
  try {
    await dialog.getByRole('button', { name: '歌词', exact: true }).click();
    const editor = dialog.getByRole('region', { name: '歌词编辑器' });
    await editor
      .getByLabel('歌词内容', { exact: true })
      .fill('[00:01.000]我的第一句\n[00:03.000]我的第二句');
    await editor.getByRole('button', { name: '逐行打点', exact: true }).click();
    const time = editor.getByLabel('第 1 句时间（秒）');
    const selected = editor.getByRole('button', { name: '选择第 2 句：我的第二句' });
    await selected.click();
    await time.fill('2');
    const concurrent = await page.request.put(path, {
      headers,
      data: {
        version: base.version,
        file_version: base.file_version,
        text: '[00:00.500]服务器歌词',
      },
    });
    expect(concurrent.ok()).toBe(true);
    await editor.getByRole('button', { name: '预览修改', exact: true }).click();
    await editor.getByRole('button', { name: '保存歌词', exact: true }).click();
    await expect(editor.getByRole('alert')).toHaveText('歌词已在其他设备修改。');
    await editor.getByRole('button', { name: '查看服务器歌词' }).click();
    await expect(editor.getByLabel('服务器当前值')).toContainText('服务器歌词');
    await snapshot(page, info, 'lyrics-server-preview', editor.locator('.edit-recovery'));
    await editor.getByRole('button', { name: '返回我的歌词' }).click();
    await expect(time).toHaveValue('2');
    await expect(selected).toHaveAttribute('aria-current', 'step');
    await snapshot(page, info, 'lyrics-timing', editor.getByLabel('逐行打点工作区'));
    await editor.getByRole('button', { name: '撤销打点' }).click();
    await expect(time).toHaveValue('1');
    await expect(selected).toHaveAttribute('aria-current', 'step');
    await page.route(`**${path}`, async (route) => {
      if (route.request().method() === 'PUT') return loseWrite(route);
      return route.continue();
    });
    await editor.getByRole('button', { name: '保存我的歌词' }).click();
    await expect(editor.getByRole('status', { name: '歌词编辑状态' })).toHaveText('歌词已保存。');
    expect(await (await page.request.get(path)).json()).toMatchObject({
      version: base.version + 2,
      override: '[00:01.000]我的第一句\n[00:03.000]我的第二句',
    });
  } finally {
    const current = await (await page.request.get(path)).json();
    await page.request.put(path, {
      headers,
      data: {
        version: current.version,
        file_version: current.file_version,
        text: base.override,
      },
    });
  }
});

async function albumEditor(page: Page, title?: string) {
  await section(page, '专辑');
  const cards = page.locator('.album-card');
  const card = title
    ? cards.filter({
        has: page.getByRole('button', { name: `打开专辑 ${title}`, exact: true }),
      })
    : cards.first();
  await card.locator('.album-card-action').click();
  await page.getByRole('menuitem', { name: '编辑专辑与封面' }).click();
  const dialog = page.getByRole('dialog', { name: '编辑专辑', exact: true });
  await expect(dialog.getByLabel('专辑名称 (ALBUM)', { exact: true })).toBeVisible();
  return dialog;
}

test('仅换专辑封面不写元数据，重传后专辑和播放条立即更新', async ({ page }) => {
  const album = (await (await page.request.get('/api/v1/albums')).json()).items[0];
  const path = '/api/v1/manage/metadata/albums';
  const base = await (await page.request.get(`${path}?album_id=${album.id}`)).json();
  const cover = await page.request.get(`/api/v1/tracks/${base.cover_track_id}/cover`);
  expect(cover.ok()).toBe(true);
  await page.getByRole('button', { name: `播放 ${base.tracks[0].title}`, exact: true }).click();
  const playing = page.locator('.playing-art .ws-art-loaded img');
  await expect(playing).toHaveAttribute('src', `/api/v1/covers/${album.cover_id}?size=96`);
  let writes = 0;
  await page.route(`**${path}`, async (route) => {
    if (route.request().method() === 'PUT') writes++;
    await route.continue();
  });
  try {
    let previous = album.cover_id;
    for (let i = 0; i < 2; i++) {
      const dialog = await albumEditor(page);
      await dialog.locator('input[type=file]').setInputFiles({
        name: 'cover.png',
        mimeType: cover.headers()['content-type'],
        buffer: await cover.body(),
      });
      await dialog.getByRole('button', { name: '保存专辑' }).click();
      await expect(dialog).toBeHidden();
      const updated = await (await page.request.get(`/api/v1/albums/${album.id}`)).json();
      expect(updated.cover_id).not.toBe(previous);
      const url = `/api/v1/covers/${updated.cover_id}`;
      await expect(page.locator('.album-card .ws-art-loaded img').first()).toHaveAttribute(
        'src',
        url + '?size=320',
      );
      await expect(playing).toHaveAttribute('src', url + '?size=96');
      previous = updated.cover_id;
    }
    await page.getByRole('button', { name: '下一首', exact: true }).click();
    await expect(page.locator('.now-playing-text')).toContainText(base.tracks[1].title);
    await expect(playing).toHaveAttribute('src', `/api/v1/covers/${previous}?size=96`);
    expect(writes).toBe(0);
  } finally {
    await page.request.delete(`/api/v1/manage/albums/${album.id}/cover`, { headers });
  }
});

test('专辑冲突保留草稿，改名响应丢失后封面失败只重试新 ID 的封面', async ({ page }, info) => {
  const path = '/api/v1/manage/metadata/albums';
  const album = (await (await page.request.get('/api/v1/albums')).json()).items[0];
  const base = await (await page.request.get(`${path}?album_id=${album.id}`)).json();
  const dialog = await albumEditor(page);
  const newTitle = '新名字的合成测试专辑';
  const track = base.tracks[0];
  const single = `/api/v1/manage/tracks/${track.track_id}/metadata`;
  let writes = 0;
  const coverPaths: string[] = [];
  try {
    await dialog.getByLabel('专辑名称 (ALBUM)', { exact: true }).fill(newTitle);
    const cover = await page.request.get(`/api/v1/tracks/${base.cover_track_id}/cover`);
    expect(cover.ok()).toBe(true);
    await dialog.locator('input[type=file]').setInputFiles({
      name: 'cover.png',
      mimeType: cover.headers()['content-type'],
      buffer: await cover.body(),
    });
    expect(
      (
        await page.request.put(single, {
          headers,
          data: {
            version: track.metadata_version,
            overrides: { ...track.overrides, label: '并发修改的唱片厂牌' },
          },
        })
      ).ok(),
    ).toBe(true);
    await page.route(`**${path}`, async (route) => {
      if (route.request().method() !== 'PUT') return route.continue();
      const body = route.request().postDataJSON();
      expect(body.overrides).toEqual({ album: newTitle });
      expect(body.tracks).toHaveLength(base.tracks.length);
      if (++writes === 1) {
        expect(body.tracks[0].version).toBe(track.metadata_version);
        return route.continue();
      }
      return loseWrite(route);
    });
    await page.route('**/api/v1/manage/albums/*/cover', async (route) => {
      coverPaths.push(new URL(route.request().url()).pathname);
      if (coverPaths.length === 1)
        return route.fulfill({ status: 503, json: { detail: 'cover retry fixture' } });
      return route.continue();
    });
    await dialog.getByRole('button', { name: '保存专辑' }).click();
    await expect(dialog.locator('.edit-recovery')).toContainText(track.title);
    await snapshot(page, info, 'album-conflict', dialog.locator('.edit-recovery'));
    await dialog.getByRole('button', { name: '应用到原曲目中仍在的曲目' }).click();
    await expect(dialog.getByRole('status')).toHaveText('元数据已保存。请重试封面操作。');
    await snapshot(page, info, 'album-cover-retry', dialog.locator('.scroll-dialog-footer'));
    const current = await (await page.request.get(single)).json();
    expect(current.album_id).not.toBe(album.id);
    await dialog.getByRole('button', { name: '重试封面操作' }).click();
    await expect(dialog).toBeHidden();
    expect(writes).toBe(2);
    expect(coverPaths).toEqual(Array(2).fill(`/api/v1/manage/albums/${current.album_id}/cover`));
  } finally {
    for (const item of base.tracks) {
      const url = `/api/v1/manage/tracks/${item.track_id}/metadata`;
      const current = await (await page.request.get(url)).json();
      await page.request.put(url, {
        headers,
        data: { version: current.version, overrides: item.overrides },
      });
      if (current.album_id !== album.id)
        await page.request.delete(`/api/v1/manage/albums/${current.album_id}/cover`, { headers });
    }
  }
});

test('目录并发后可重选曲目，整批响应丢失后核对实际覆盖值', async ({ page }, info) => {
  const path = '/api/v1/manage/metadata/folders';
  const list = await (await page.request.get(path)).json();
  const detail = await (
    await page.request.get(`${path}?folder=${encodeURIComponent(list.items[0].folder)}`)
  ).json();
  const [first, second] = detail.tracks;
  expect(second).toBeTruthy();
  const firstPath = `/api/v1/manage/tracks/${first.track_id}/metadata`;
  const secondPath = `/api/v1/manage/tracks/${second.track_id}/metadata`;
  const isolated = await page.request.put(secondPath, {
    headers,
    data: {
      version: second.metadata_version,
      overrides: { ...second.overrides, album: '目录范围夹具' },
    },
  });
  expect(isolated.ok()).toBe(true);
  const temporaryAlbum = (await isolated.json()).album_id;
  const trashed = await page.request.post(`/api/v1/manage/albums/${temporaryAlbum}/trash`, {
    headers,
  });
  expect(trashed.status()).toBe(202);
  const trash = await trashed.json();
  let writes = 0;
  try {
    await manageTab(page, '概览');
    const panel = page.getByRole('region', { name: '按文件夹批量整理' });
    await panel.getByRole('list', { name: '文件夹分组' }).getByRole('button').first().click();
    const name = panel.getByRole('textbox', { name: '专辑', exact: true });
    await name.fill('目录统一的新名称');
    expect(
      (
        await page.request.post(`/api/v1/manage/library/trash/${trash.id}/restore`, { headers })
      ).ok(),
    ).toBe(true);
    expect(
      (
        await page.request.put(firstPath, {
          headers,
          data: {
            version: first.metadata_version,
            overrides: { ...first.overrides, title: '目录内服务器新标题' },
          },
        })
      ).ok(),
    ).toBe(true);
    await page.route(`**${path}`, async (route) => {
      if (route.request().method() !== 'PUT') return route.continue();
      if (++writes === 1) {
        expect(route.request().postDataJSON().tracks).toEqual([
          { track_id: first.track_id, version: first.metadata_version },
        ]);
        return route.continue();
      }
      return loseWrite(route);
    });
    await panel.getByRole('button', { name: '应用到整组歌曲' }).click();
    await expect(panel.locator('.edit-recovery')).toContainText('目录内服务器新标题');
    await expect(panel.locator('.edit-recovery')).toContainText(`新增 ${second.title}`);
    await expect(name).toHaveValue('目录统一的新名称');
    await snapshot(page, info, 'folder-conflict', panel.locator('.edit-recovery'));
    await panel.getByRole('button', { name: '应用到最新曲目集合' }).click();
    await expect(panel.getByRole('status')).toContainText('已更新 2 首');
    expect(writes).toBe(2);
  } finally {
    await page.request.post(`/api/v1/manage/library/trash/${trash.id}/restore`, { headers });
    for (const item of detail.tracks) {
      const url = `/api/v1/manage/tracks/${item.track_id}/metadata`;
      const current = await (await page.request.get(url)).json();
      await page.request.put(url, {
        headers,
        data: { version: current.version, overrides: item.overrides },
      });
    }
  }
});

test('书目个人进度不冲突，系列联动冲突可选择服务器并保存独立字段', async ({ page }, info) => {
  const created = await page.request.post('/api/v1/books', {
    headers,
    multipart: {
      library_id: await newTestShelf(page),
      file: {
        name: '冲突测试短篇.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n晨间正文。\n第二章\n午后正文。'),
      },
    },
  });
  expect(created.status()).toBe(201);
  const { id } = await created.json();
  const path = `/api/v1/books/${id}`;
  try {
    await section(page, '书架');
    await page
      .locator('.bookshelf-grid')
      .getByRole('button', { name: /冲突测试短篇/ })
      .click();
    await page.getByRole('button', { name: '编辑书籍' }).click();
    const form = page.getByRole('dialog', { name: '编辑书籍' });
    const base = await (await page.request.get(path)).json();
    expect((await page.request.post(`${path}/progress/complete`, { headers })).status()).toBe(204);
    expect(await (await page.request.get(path)).json()).toMatchObject({
      metadata_version: base.metadata_version,
    });
    await form.locator('input[name=title]').fill('我的书名');
    let writes = 0;
    await page.route(`**${path}/metadata`, async (route) => {
      if (++writes === 1) return loseWrite(route);
      return route.continue();
    });
    await form.getByRole('button', { name: '保存', exact: true }).click();
    await expect(page.getByRole('heading', { name: '我的书名', exact: true })).toBeVisible();
    expect(writes).toBe(1);
    const current = await (await page.request.get(path)).json();
    expect(current.metadata_version).toBe(base.metadata_version + 1);
    await page.getByRole('button', { name: '编辑书籍' }).click();
    await form.locator('textarea[name=description]').fill('独立维护的简介');
    const unrelated = await page.request.patch(`${path}/metadata`, {
      headers,
      data: { metadata_version: current.metadata_version, subtitle: '服务器单独填写的副标题' },
    });
    expect(unrelated.ok()).toBe(true);
    await form.getByRole('button', { name: '保存', exact: true }).click();
    await expect
      .poll(async () => (await (await page.request.get(path)).json()).description)
      .toBe('独立维护的简介');
    const merged = await (await page.request.get(path)).json();
    expect(merged).toMatchObject({
      metadata_version: current.metadata_version + 2,
      subtitle: '服务器单独填写的副标题',
    });
    await expect(form).toBeHidden();
    await page.getByRole('button', { name: '编辑书籍' }).click();
    await expect(form.locator('textarea[name=description]')).toHaveValue('独立维护的简介');
    await form.locator('input[name=series_name]').fill('我的系列');
    await form.locator('textarea[name=description]').fill('同期保存的本地简介');
    expect(
      (
        await page.request.patch(`${path}/metadata`, {
          headers,
          data: {
            metadata_version: merged.metadata_version,
            series_name: '我的系列',
            series_index: 2,
          },
        })
      ).ok(),
    ).toBe(true);
    await form.getByRole('button', { name: '保存', exact: true }).click();
    const comparison = form.locator('.edit-recovery');
    await expect(comparison).toContainText('我的系列');
    await snapshot(page, info, 'book-conflict', comparison);
    await comparison.getByRole('button', { name: /^采用服务器/ }).click();
    await comparison.getByRole('button', { name: '保存所选修改' }).click();
    await expect(comparison).toBeHidden();
    expect(await (await page.request.get(path)).json()).toMatchObject({
      title: '我的书名',
      description: '同期保存的本地简介',
      series_name: '我的系列',
      series_index: 2,
    });
  } finally {
    await page.request.delete(path, { headers });
  }
});

for (const books of [false, true]) {
  test(`${books ? '书库' : '音乐库'}配置冲突展示差异并显式覆盖`, async ({ page }, info) => {
    const endpoint = books ? '/api/v1/book-libraries' : '/api/v1/libraries';
    const list = `${endpoint}?include_disabled=true`;
    const source = info.outputPath('long-source-'.repeat(5));
    await mkdir(source, { recursive: true });
    const created = await page.request.post(endpoint, {
      headers,
      data: {
        name: `合成并发配置 ${info.project.name}`,
        source_roots: [source],
        paused_source_roots: [source],
      },
    });
    expect(created.status(), await created.text()).toBe(201);
    const baseline = await created.json();
    const sources = baseline.sources.map((item: { root: string }) => item.root);
    const paused = baseline.sources
      .filter((item: { watch_enabled: number }) => item.watch_enabled === 0)
      .map((item: { root: string }) => item.root);
    const payload = {
      source_roots: sources,
      paused_source_roots: paused,
      name: baseline.name,
      ...(books
        ? {
            auto_pair: baseline.auto_pair,
            external_metadata_mode: baseline.external_metadata_mode,
            ignore_patterns: baseline.ignore_patterns,
          }
        : { enabled: baseline.enabled }),
    };
    const url = `${endpoint}/${baseline.id}`;
    try {
      await manageTab(page, books ? '书库与存储' : '存储与曲库');
      const panel = page.getByRole('region', { name: books ? '书库与存储配置' : '音乐库配置' });
      await panel.getByRole('button', { name: baseline.name, exact: true }).click();
      await panel.getByRole('button', { name: '编辑配置', exact: true }).click();
      const draft = panel.getByRole('textbox', { name: books ? '名称' : '库名称', exact: true });
      await draft.fill('新库配置名称');
      expect(
        (
          await page.request.put(url, {
            headers,
            data: {
              ...payload,
              name: '服务端库配置名称',
              version: baseline.version,
              paused_source_roots: [],
              ...(books
                ? {
                    auto_pair: !baseline.auto_pair,
                    external_metadata_mode: 'off',
                    ignore_patterns: ['*.server.tmp'],
                  }
                : { enabled: false }),
            },
          })
        ).ok(),
      ).toBe(true);
      await panel
        .getByRole('button', { name: books ? '保存书库' : '保存音乐库', exact: true })
        .click();
      const conflict = panel.locator('.edit-recovery');
      await expect(conflict).toContainText('服务端库配置名称');
      await expect(conflict).toContainText('扫描来源');
      await expect(conflict).toContainText('不监听');
      await expect(draft).toHaveValue('新库配置名称');
      const overwrite = conflict.getByRole('button', { name: '以我的修改覆盖保存' });
      await snapshot(
        page,
        info,
        books ? 'book-library-conflict' : 'music-library-conflict',
        conflict,
      );
      if (!books) {
        await expect(overwrite).toBeDisabled();
        const disable = conflict.getByRole('button', { name: '停用', exact: true });
        await disable.click();
        await page.route(`**${url}`, (route) => route.abort('timedout'), { times: 1 });
        await overwrite.click();
        await expect(panel.getByText('请求未完成，草稿已保留。请重试保存。')).toBeVisible();
        await expect(disable).toHaveAttribute('aria-pressed', 'true');
        await expect(overwrite).toBeEnabled();
      }
      await overwrite.click();
      await expect(panel.getByRole('heading', { name: '新库配置名称', exact: true })).toBeVisible();
      const refreshed = await (await page.request.get(list)).json();
      expect(
        (books ? refreshed.items : refreshed).find(
          (item: { id: string }) => item.id === baseline.id,
        ),
      ).toMatchObject({
        version: baseline.version + 2,
        name: '新库配置名称',
        ...(books
          ? { auto_pair: baseline.auto_pair, ignore_patterns: baseline.ignore_patterns }
          : { enabled: false }),
      });
    } finally {
      await expect(await page.request.delete(url, { headers })).toBeOK();
    }
  });
}

for (const uncertain of [false, true]) {
  test(`专辑拆分后字段同值仍须确认封面范围（${uncertain ? '响应丢失' : '明确 409'}）`, async ({
    page,
  }, info) => {
    const endpoint = '/api/v1/manage/metadata/albums';
    const title = '并发封面范围测试专辑';
    const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
    expect(tracks).toHaveLength(2);
    const originals = await Promise.all(
      tracks.map(async (track: { id: string }) =>
        (await page.request.get(`/api/v1/manage/tracks/${track.id}/metadata`)).json(),
      ),
    );
    const ids = new Set<string>();
    let coverWrites = 0;
    try {
      for (const item of originals) {
        const prepared = await page.request.put(`/api/v1/manage/tracks/${item.track_id}/metadata`, {
          headers,
          data: {
            version: item.version,
            overrides: {
              ...item.overrides,
              album: title,
              album_artists: ['合成封面测试'],
            },
          },
        });
        expect(prepared.ok()).toBe(true);
      }
      const albums = (await (await page.request.get('/api/v1/albums')).json()).items;
      const album = albums.find((item: { title: string }) => item.title === title);
      const base = await (await page.request.get(`${endpoint}?album_id=${album.id}`)).json();
      expect(base.tracks).toHaveLength(2);
      const dialog = await albumEditor(page, title);
      const cover = await page.request.get(`/api/v1/tracks/${base.cover_track_id}/cover`);
      expect(cover.ok()).toBe(true);
      await dialog.getByLabel('流派风格 (GENRE)', { exact: true }).fill('合成流派');
      await dialog.locator('input[type=file]').setInputFiles({
        name: 'cover.png',
        mimeType: cover.headers()['content-type'],
        buffer: await cover.body(),
      });
      for (const [index, item] of base.tracks.entries()) {
        const result = await page.request.put(`/api/v1/manage/tracks/${item.track_id}/metadata`, {
          headers,
          data: {
            version: item.metadata_version,
            overrides: {
              ...item.overrides,
              genres: ['合成流派'],
              ...(index ? { album: '并发拆出的专辑' } : {}),
            },
          },
        });
        expect(result.ok()).toBe(true);
        ids.add((await result.json()).album_id);
      }
      expect(ids.size).toBe(2);
      if (uncertain)
        await page.route(`**${endpoint}`, (route) => route.abort('timedout'), { times: 1 });
      await page.route('**/api/v1/manage/albums/*/cover*', async (route) => {
        coverWrites++;
        await route.abort();
      });
      await dialog.getByRole('button', { name: '保存专辑' }).click();
      const recovery = dialog.locator('.edit-recovery');
      await expect(recovery).toContainText('已移出');
      await expect(dialog.getByAltText('新选专辑封面预览')).toBeAttached();
      expect(coverWrites).toBe(0);
      if (uncertain) await snapshot(page, info, 'album-split-cover', recovery);
    } finally {
      for (const item of originals) {
        const path = `/api/v1/manage/tracks/${item.track_id}/metadata`;
        const current = await (await page.request.get(path)).json();
        await page.request.put(path, {
          headers,
          data: { version: current.version, overrides: item.overrides },
        });
      }
    }
  });
}

for (const scenario of ['upload', 'delete', 'merge-upload', 'merge-delete'] as const) {
  const merging = scenario.startsWith('merge');
  const deleting = scenario.endsWith('delete');
  const name = `${merging ? '合并后成员再变' : '拆分'}并待${deleting ? '删除' : '上传'}`;
  test(`专辑元数据 200 后核对封面范围（${name}）`, async ({ page }, info) => {
    const endpoint = '/api/v1/manage/metadata/albums';
    const original = '待整理的跨目录专辑';
    const destination = '已有曲目的目标专辑';
    const later = '稍后并入的专辑';
    const source = info.outputPath('source');
    await mkdir(source, { recursive: true });
    const originalTracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
    const cover = await page.request.get(
      `/api/v1/tracks/${originalTracks.find((track: { has_cover: boolean }) => track.has_cover).id}/cover`,
    );
    expect(cover.ok()).toBe(true);
    const coverBytes = await cover.body();
    const input = fileURLToPath(
      new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url),
    );
    const created = await page.request.post('/api/v1/libraries', {
      headers,
      data: { name, source_roots: [source], paused_source_roots: [source] },
    });
    expect(created.status(), await created.text()).toBe(201);
    const library = await created.json();
    const scoped = { ...headers, 'X-Wildstring-Library': library.id };
    try {
      const titles = merging
        ? [original, original, destination, later]
        : [original, original, destination];
      for (const [index, title] of titles.entries()) {
        const disc = index + 1;
        const folder = join(library.managed_root, `Disc ${disc}`);
        await mkdir(folder, { recursive: true });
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
          `title=封面测试曲 ${disc}`,
          '-metadata',
          `album=${title}`,
          '-metadata',
          'artist=合成艺人',
          '-metadata',
          'album_artist=合成艺人',
          join(folder, '01.mp3'),
        ]);
      }
      const scan = await page.request.post('/api/v1/manage/library/scan', { headers: scoped });
      expect(scan.ok(), await scan.text()).toBe(true);
      const albums = (await (await page.request.get('/api/v1/albums', { headers: scoped })).json())
        .items;
      const album = albums.find((item: { title: string }) => item.title === original);
      const file = {
        name: 'cover.png',
        mimeType: cover.headers()['content-type'],
        buffer: coverBytes,
      };
      for (const item of merging ? albums : [album]) {
        const savedCover = await page.request.post(`/api/v1/manage/albums/${item.id}/cover`, {
          headers: scoped,
          multipart: {
            file,
            save_sidecar: 'false',
          },
        });
        expect(savedCover.ok(), await savedCover.text()).toBe(true);
      }
      await page.reload();
      await section(page, '专辑');
      await page.getByRole('button', { name: `打开专辑 ${original}`, exact: true }).click();
      await page.getByLabel('集合更多操作').click();
      await page.getByRole('button', { name: '编辑专辑与封面', exact: true }).click();
      const dialog = page.getByRole('dialog', { name: '编辑专辑', exact: true });
      if (merging) {
        await dialog.getByLabel('专辑名称 (ALBUM)', { exact: true }).fill(destination);
      } else {
        await dialog.getByLabel('专辑艺人 (ALBUMARTIST)', { exact: true }).fill('');
      }
      if (deleting) {
        await dialog.getByRole('button', { name: '移除封面', exact: true }).click();
      } else {
        await dialog.locator('input[type=file]').setInputFiles(file);
      }
      const coverWrites: string[] = [];
      await page.route('**/api/v1/manage/albums/*/cover*', async (route) => {
        coverWrites.push(route.request().method());
        await route.continue();
      });
      const [response] = await Promise.all([
        page.waitForResponse(
          (res) => res.url().endsWith(endpoint) && res.request().method() === 'PUT',
        ),
        dialog.getByRole('button', { name: '保存专辑' }).click(),
      ]);
      expect(response.status()).toBe(200);
      const result = await response.json();
      expect(result.updated).toBe(2);
      const footer = dialog.locator('.album-cover-scope');
      const status = footer.getByRole('status');
      await expect(status).toBeInViewport();
      expect(coverWrites).toEqual([]);
      const refreshed = page.waitForResponse(
        (res) =>
          res.url().endsWith(`/api/v1/albums/${result.album_id}?include_unavailable=true`) &&
          res.ok(),
      );
      if (merging) {
        expect(result.album_ids).toEqual([result.album_id]);
        expect(result.destination_track_count).toBe(3);
        await expect(status).toContainText('目标专辑还包含其他曲目');
        const button = (count: number) =>
          footer.getByRole('button', { name: `对全部 ${count} 首应用封面更改` });
        await expect(button(3)).toBeVisible();
        if (!deleting) await snapshot(page, info, 'album-cover-merged-after-save', footer);
        expect(coverWrites).toEqual([]);
        const fourth = albums.find((item: { title: string }) => item.title === later);
        const joined = await page.request.put(endpoint, {
          headers: scoped,
          data: { album_id: fourth.id, overrides: { album: destination } },
        });
        expect(joined.ok(), await joined.text()).toBe(true);
        const albumQuery = `${endpoint}?album_id=${result.album_id}`;
        const read = async (): Promise<AlbumMetadataRecord> =>
          (await page.request.get(albumQuery, { headers: scoped })).json();
        const before = await read();
        expect(before.tracks).toHaveLength(4);
        expect(before.tracks.every((track) => track.custom_cover)).toBe(true);
        expect(before.membership).not.toBe(result.destination_membership);
        if (deleting) {
          await page.route(
            `**${albumQuery}`,
            (route) => route.fulfill({ status: 503, json: { detail: 'temporary read failure' } }),
            { times: 1 },
          );
        }
        const [stale] = await Promise.all([
          page.waitForResponse(
            (res) =>
              new URL(res.url()).pathname.endsWith('/cover') &&
              res.request().method() === (deleting ? 'DELETE' : 'POST'),
          ),
          button(3).click(),
        ]);
        expect(stale.status()).toBe(409);
        expect(await stale.json()).toEqual({ detail: 'album_membership_changed' });
        expect((await read()).tracks).toEqual(before.tracks);
        if (deleting) {
          await expect(footer.getByRole('alert')).toContainText('封面草稿已保留');
          await footer.getByRole('button', { name: '重新检查' }).click();
        }
        await expect(status).toContainText('请重新确认应用范围');
        await expect(button(4)).toBeEnabled();
        await expect(dialog.getByText('本专辑包含曲目 (4 首)', { exact: true })).toBeVisible();
        await expect(dialog.getByRole('cell', { name: '封面测试曲 4' })).toBeVisible();
        expect(coverWrites).toEqual([deleting ? 'DELETE' : 'POST']);
        if (!deleting) {
          await expect(dialog.getByAltText('新选专辑封面预览')).toBeVisible();
          await snapshot(page, info, 'album-cover-membership-changed', footer);
        }
        await button(4).click();
        await refreshed;
        const after = await read();
        expect(after.membership).toBe(before.membership);
        expect(after.tracks).toHaveLength(4);
        for (const track of before.tracks) {
          const saved = after.tracks.find((item) => item.track_id === track.track_id);
          expect(saved?.metadata_version).toBe(track.metadata_version + 1);
          expect(Boolean(saved?.custom_cover)).toBe(!deleting);
        }
      } else {
        expect(new Set(result.album_ids).size).toBe(2);
        expect(result.destination_track_count).toBeNull();
        await expect(status).toContainText('请在各专辑中分别设置封面');
        await expect(footer.getByRole('button')).toHaveCount(1);
        await expect(dialog.locator('input[type=file]')).toBeDisabled();
        await expect(dialog.getByLabel('同时在专辑目录保存 cover.jpg 实体文件')).toBeDisabled();
        await expect(
          dialog.getByRole('button', { name: /更换封面图片|上传本地封面/ }),
        ).toBeDisabled();
        if (scenario === 'upload') {
          await expect(dialog.getByAltText('新选专辑封面预览')).toBeVisible();
          await expect(dialog.getByRole('button', { name: '取消新选' })).toBeDisabled();
          await snapshot(page, info, 'album-cover-split-after-save', footer);
        }
        await footer.getByRole('button', { name: '关闭', exact: true }).click();
        await answerConfirmation(page, '确认');
        expect(coverWrites).toEqual([]);
      }
      await refreshed;
      const method = deleting ? 'DELETE' : 'POST';
      expect(coverWrites).toEqual(merging ? [method, method] : []);
      await expect(dialog).toBeHidden();
      await expect(
        page.getByRole('heading', {
          name: merging ? destination : original,
          exact: true,
        }),
      ).toBeVisible();
    } finally {
      const active = (await (await page.request.get('/api/v1/libraries')).json()).find(
        (item: { id: string }) => item.id === library.id,
      );
      await page.request.put(`/api/v1/libraries/${library.id}`, {
        headers,
        data: {
          name,
          enabled: false,
          version: active.version,
          source_roots: [source],
          paused_source_roots: [source],
        },
      });
    }
  });
}

test('封面失败后放弃封面，专辑详情刷新到已保存的新名称', async ({ page }) => {
  const endpoint = '/api/v1/manage/metadata/albums';
  const album = (await (await page.request.get('/api/v1/albums')).json()).items[0];
  const base = await (await page.request.get(`${endpoint}?album_id=${album.id}`)).json();
  await section(page, '专辑');
  await page.getByRole('button', { name: `打开专辑 ${album.title}`, exact: true }).click();
  await page.getByLabel('集合更多操作').click();
  await page.getByRole('button', { name: '编辑专辑与封面', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '编辑专辑', exact: true });
  const name = '封面失败仍已保存的专辑';
  const cover = await page.request.get(`/api/v1/tracks/${base.cover_track_id}/cover`);
  try {
    await dialog.getByLabel('专辑名称 (ALBUM)', { exact: true }).fill(name);
    await dialog.locator('input[type=file]').setInputFiles({
      name: 'cover.png',
      mimeType: cover.headers()['content-type'],
      buffer: await cover.body(),
    });
    await page.route('**/api/v1/manage/albums/*/cover', (route) =>
      route.fulfill({ status: 503, json: { detail: 'cover retry fixture' } }),
    );
    await dialog.getByRole('button', { name: '保存专辑' }).click();
    await expect(dialog.getByRole('button', { name: '重试封面操作' })).toBeVisible();
    const current = await (
      await page.request.get(`/api/v1/manage/tracks/${base.tracks[0].track_id}/metadata`)
    ).json();
    expect(current.album_id).not.toBe(album.id);
    const refreshed = page.waitForResponse(
      (res) =>
        res.url().endsWith(`/api/v1/albums/${current.album_id}?include_unavailable=true`) &&
        res.ok(),
    );
    await dialog.getByRole('button', { name: '取消', exact: true }).click();
    await answerConfirmation(page, '确认');
    await refreshed;
    await expect(dialog).toBeHidden();
    await expect(page.getByRole('heading', { name, exact: true })).toBeVisible();
  } finally {
    for (const item of base.tracks) {
      const path = `/api/v1/manage/tracks/${item.track_id}/metadata`;
      const current = await (await page.request.get(path)).json();
      await page.request.put(path, {
        headers,
        data: { version: current.version, overrides: item.overrides },
      });
    }
  }
});

test('歌词从打轴预览返回文本后保留时间戳和关闭确认', async ({ page }, info) => {
  const { dialog } = await trackEditor(page);
  await dialog.getByRole('button', { name: '歌词', exact: true }).click();
  const textarea = dialog.getByLabel('歌词内容');
  await expect(textarea).not.toHaveValue('');
  await dialog.getByRole('button', { name: '逐行打点' }).click();
  await dialog.getByLabel('第 1 句时间（秒）').fill('0.765');
  await dialog.getByRole('button', { name: '预览修改', exact: true }).click();
  await dialog.getByRole('button', { name: '文本编辑' }).click();
  await expect(textarea).toHaveValue(/\[00:00\.765\]/);
  await snapshot(page, info, 'lyrics-preview-back-to-text', dialog);
  await dialog.getByRole('button', { name: '关闭歌曲编辑' }).click();
  const prompt = page.getByRole('dialog', { name: '放弃未保存的更改？' });
  await expect(prompt).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(prompt).toBeHidden();
  await expect(textarea).toHaveValue(/\[00:00\.765\]/);
});

async function createReviewBook(page: Page, title: string) {
  const created = await page.request.post('/api/v1/books', {
    headers,
    multipart: {
      library_id: await newTestShelf(page),
      file: {
        name: `${title}.txt`,
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n晨间正文。'),
      },
    },
  });
  expect(created.status()).toBe(201);
  return (await created.json()).id as string;
}

function bookRow(page: Page, title: string) {
  return page.locator('.bookshelf-grid').getByRole('button', { name: title, exact: false });
}

async function openReviewBookEditor(page: Page, title: string) {
  await bookRow(page, title).click();
  await page.getByRole('button', { name: '编辑书籍' }).click();
  const form = page.getByRole('dialog', { name: '编辑书籍' });
  await expect(form.locator('input[name=title]')).toHaveValue(title);
  return form;
}

test('应用在线候选保留未提交的手工简介和关闭确认', async ({ page }) => {
  const title = '候选草稿测试书';
  const id = await createReviewBook(page, title);
  const path = `/api/v1/books/${id}`;
  try {
    await section(page, '书架');
    const form = await openReviewBookEditor(page, title);
    const base = await (await page.request.get(path)).json();
    const description = form.locator('textarea[name=description]');
    await description.fill('我的未提交简介');
    await form.locator('input[name=title]').fill('手工草稿书名');
    await page.route(`**${path}/metadata/search?*`, (route) =>
      route.fulfill({
        json: {
          items: [
            { provider: 'itunes', external_id: 'candidate', fields: { title: '在线候选书名' } },
          ],
        },
      }),
    );
    await page
      .locator('.book-edit-panel')
      .getByRole('button', { name: '搜索', exact: true })
      .click();
    const candidate = page.getByRole('button', { name: /在线候选书名/ });
    await candidate.click();
    await answerConfirmation(page, '取消');
    await expect(form.locator('input[name=title]')).toHaveValue('手工草稿书名');
    const saved = page.waitForResponse(
      (res) => res.url().endsWith(`${path}/metadata`) && res.request().method() === 'PATCH',
    );
    await candidate.click();
    await answerConfirmation(page, '确认');
    expect((await saved).request().postDataJSON()).toEqual({
      title: '在线候选书名',
      metadata_version: base.metadata_version,
    });
    await expect(form.locator('input[name=title]')).toHaveValue('在线候选书名');
    await expect(description).toHaveValue('我的未提交简介');
    await form.getByRole('button', { name: '关闭', exact: true }).click();
    expect(await answerConfirmation(page, '取消')).toBe('放弃未保存的更改？');
    await expect(description).toHaveValue('我的未提交简介');
    await form.getByRole('button', { name: '保存', exact: true }).click();
    await expect
      .poll(async () => (await (await page.request.get(path)).json()).description)
      .toBe('我的未提交简介');
  } finally {
    await page.request.delete(path, { headers });
  }
});

for (const decision of ['server', 'mine', 'discard'] as const) {
  const choice = { server: '采用服务器', mine: '保留我的', discard: '放弃草稿' }[decision];
  test(`书名候选在并发后保存，手工简介仍须比较（${choice}）`, async ({ page }, info) => {
    const title = '并发候选测试书';
    const candidateTitle = '候选已保存的书名';
    const mine = '我的未保存简介';
    const server = '服务器简介';
    const id = await createReviewBook(page, title);
    const path = `/api/v1/books/${id}`;
    try {
      await section(page, '书架');
      const form = await openReviewBookEditor(page, title);
      const base = await (await page.request.get(path)).json();
      await form.locator('textarea[name=description]').fill(mine);
      const remote = await page.request.patch(`${path}/metadata`, {
        headers,
        data: { metadata_version: base.metadata_version, description: server },
      });
      expect(remote.ok()).toBe(true);
      await page.route(`**${path}/metadata/search?*`, (route) =>
        route.fulfill({
          json: {
            items: [
              { provider: 'itunes', external_id: 'title', fields: { title: candidateTitle } },
            ],
          },
        }),
      );
      const versions: number[] = [];
      await page.route(`**${path}/metadata`, async (route) => {
        versions.push(route.request().postDataJSON().metadata_version);
        await route.continue();
      });
      await page
        .locator('.book-edit-panel')
        .getByRole('button', { name: '搜索', exact: true })
        .click();
      await page.getByRole('button', { name: candidateTitle }).click();
      await expect(form.locator('input[name=title]')).toHaveValue(candidateTitle);
      const recovery = form.locator('.edit-recovery');
      await expect(recovery).toContainText('我的修改');
      await expect(recovery).toContainText(mine);
      await expect(recovery).toContainText('服务器当前值');
      await expect(recovery).toContainText(server);
      const save = recovery.getByRole('button', { name: '保存所选修改' });
      await expect(save).toBeDisabled();
      const applied = await (await page.request.get(path)).json();
      expect(applied).toMatchObject({
        title: candidateTitle,
        description: server,
        metadata_version: base.metadata_version + 2,
      });
      expect(versions).toEqual([base.metadata_version, base.metadata_version + 1]);
      if (decision === 'server')
        await snapshot(page, info, 'book-candidate-draft-conflict', recovery);
      if (decision === 'discard') {
        await recovery.getByRole('button', { name: '放弃草稿载入最新' }).click();
        await answerConfirmation(page, '确认');
      } else {
        await recovery.getByRole('button', { name: `${choice}简介` }).click();
        await save.click();
        await expect(form).toBeHidden();
        await page.getByRole('button', { name: '编辑书籍' }).click();
      }
      await expect(recovery).toHaveCount(0);
      await expect(form.locator('input[name=title]')).toHaveValue(candidateTitle);
      await expect(form.locator('textarea[name=description]')).toHaveValue(
        decision === 'mine' ? mine : server,
      );
      expect(await (await page.request.get(path)).json()).toMatchObject({
        title: candidateTitle,
        description: decision === 'mine' ? mine : server,
        metadata_version: applied.metadata_version + Number(decision === 'mine'),
      });
      expect(versions).toEqual(
        decision === 'mine'
          ? [base.metadata_version, base.metadata_version + 1, applied.metadata_version]
          : [base.metadata_version, base.metadata_version + 1],
      );
    } finally {
      await page.request.delete(path, { headers });
    }
  });
}

for (const holdConflict of [false, true]) {
  test(`切到书目 B 时隔离 A 的迟到${holdConflict ? '冲突核对' : '保存响应'}`, async ({ page }) => {
    const a = await createReviewBook(page, '迟到请求书目A');
    const b = await createReviewBook(page, '迟到请求书目B');
    const path = `/api/v1/books/${a}`;
    const hold = gate();
    const started = gate();
    const done = gate();
    const bHold = gate();
    const bStarted = gate();
    try {
      await section(page, '书架');
      const form = await openReviewBookEditor(page, '迟到请求书目A');
      if (holdConflict) {
        const base = await (await page.request.get(path)).json();
        const concurrent = await page.request.patch(`${path}/metadata`, {
          headers,
          data: {
            metadata_version: base.metadata_version,
            title: '服务器书目A',
          },
        });
        expect(concurrent.ok()).toBe(true);
      }
      await page.route(
        `**${holdConflict ? path : `${path}/metadata`}`,
        async (route) => {
          const res = await route.fetch();
          started.resolve();
          await hold.promise;
          await route.fulfill({ response: res }).catch(() => {});
          done.resolve();
        },
        { times: 1 },
      );
      await form.locator('input[name=title]').fill('迟到的本地更改');
      await form.getByRole('button', { name: '保存', exact: true }).click();
      await started.promise;
      await page.keyboard.press('Escape');
      await answerConfirmation(page, '确认');
      await page.getByRole('button', { name: '返回书架', exact: true }).click();
      await page.route(
        `**/api/v1/books/${b}`,
        async (route) => {
          const res = await route.fetch();
          bStarted.resolve();
          await bHold.promise;
          await route.fulfill({ response: res });
        },
        { times: 1 },
      );
      const loaded = page.waitForResponse(
        (res) => res.url().endsWith(`/api/v1/books/${b}`) && res.ok(),
      );
      await bookRow(page, '迟到请求书目B').click();
      await bStarted.promise;
      hold.resolve();
      await done.promise;
      bHold.resolve();
      await loaded;
      await page.getByRole('button', { name: '编辑书籍' }).click();
      await expect(form.locator('input[name=title]')).toHaveValue('迟到请求书目B');
      await expect(form.locator('.edit-recovery')).toHaveCount(0);
      await expect(form.getByRole('button', { name: '保存', exact: true })).toBeDisabled();
      await form.locator('input[name=title]').fill('继续编辑 B');
      await expect(form.getByRole('button', { name: '保存', exact: true })).toBeEnabled();
    } finally {
      hold.resolve();
      bHold.resolve();
      await page.request.delete(path, { headers });
      await page.request.delete(`/api/v1/books/${b}`, { headers });
    }
  });
}

test('书目系列同值且服务端修改卷号时仍须确认', async ({ page }) => {
  const title = '系列同值测试书';
  const id = await createReviewBook(page, title);
  const path = `/api/v1/books/${id}`;
  try {
    await section(page, '书架');
    const form = await openReviewBookEditor(page, title);
    const base = await (await page.request.get(path)).json();
    await form.locator('input[name=series_name]').fill('相同的系列名');
    const concurrent = await page.request.patch(`${path}/metadata`, {
      headers,
      data: {
        metadata_version: base.metadata_version,
        series_name: '相同的系列名',
        series_index: 5,
      },
    });
    expect(concurrent.ok()).toBe(true);
    await form.getByRole('button', { name: '保存', exact: true }).click();
    const comparison = form.locator('.edit-recovery');
    await expect(comparison.getByRole('group', { name: '系列 / 卷号' })).toBeVisible();
    await comparison.getByRole('button', { name: '采用服务器系列 / 卷号' }).click();
    await comparison.getByRole('button', { name: '保存所选修改' }).click();
    await expect(comparison).toBeHidden();
    expect(await (await page.request.get(path)).json()).toMatchObject({
      series_index: 5,
      metadata_version: base.metadata_version + 1,
    });
  } finally {
    await page.request.delete(path, { headers });
  }
});

for (const lyrics of [false, true]) {
  test(`${lyrics ? '歌词' : '单曲'}显式重读锁定编辑，读取失败保留草稿`, async ({ page }) => {
    const { dialog, id, path } = await trackEditor(page);
    const endpoint = lyrics ? `/api/v1/manage/tracks/${id}/lyrics` : path;
    const hold = gate();
    const started = gate();
    const newValue = '等待重读时仍保留的草稿';
    if (lyrics) {
      await dialog.getByRole('button', { name: '歌词', exact: true }).click();
      await dialog.getByLabel('歌词内容').fill(newValue);
    } else {
      await dialog.getByLabel('歌名', { exact: true }).fill(newValue);
    }
    await dialog.getByRole('button', { name: '预览修改', exact: true }).click();
    const save = dialog.getByRole('button', {
      name: lyrics ? '保存歌词' : '保存修改',
      exact: true,
    });
    await page.route(
      `**${endpoint}`,
      (route) => route.fulfill({ status: 422, json: { detail: '保存被拒绝' } }),
      { times: 1 },
    );
    await save.click();
    const reload = dialog.getByRole('button', {
      name: lyrics ? '重新读取歌词' : '重新读取',
      exact: true,
    });
    await expect(reload).toBeEnabled();
    await page.route(
      `**${endpoint}`,
      async (route) => {
        started.resolve();
        await hold.promise;
        await route.fulfill({ status: 503, json: { detail: '读取暂时失败' } });
      },
      { times: 1 },
    );
    try {
      await reload.click();
      await answerConfirmation(page, '确认');
      await started.promise;
      await expect(save).toBeDisabled();
      await expect(dialog.getByRole('button', { name: '关闭歌曲编辑' })).toBeEnabled();
      const preview = dialog.getByLabel(lyrics ? '歌词修改预览' : '元数据修改预览');
      expect(await preview.evaluate((node) => Boolean(node.closest('[inert]')))).toBe(true);
      hold.resolve();
      await expect(dialog.getByRole('alert')).toContainText('读取暂时失败');
      await expect(preview).toContainText(newValue);
      await expect(save).toBeEnabled();
    } finally {
      hold.resolve();
    }
  });
}

test('目录明确成员冲突时保留草稿，即使移出的曲目已有同值覆盖', async ({ page }) => {
  const endpoint = '/api/v1/manage/metadata/folders';
  const list = await (await page.request.get(endpoint)).json();
  const folder = list.items[0].folder;
  const query = `${endpoint}?folder=${encodeURIComponent(folder)}`;
  const initial = await (await page.request.get(query)).json();
  const name = '目录意图已满足但成员变化';
  await manageTab(page, '概览');
  const panel = page.getByRole('region', { name: '按文件夹批量整理' });
  await panel.getByRole('list', { name: '文件夹分组' }).getByRole('button').first().click();
  const draft = panel.getByRole('textbox', { name: '专辑', exact: true });
  await draft.fill(name);
  const [retained, moved] = initial.tracks;
  const desired = { album: name, album_artists: ['撒野测试'] };
  try {
    for (const item of [retained, moved]) {
      const result = await page.request.put(`/api/v1/manage/tracks/${item.track_id}/metadata`, {
        headers,
        data: { version: item.metadata_version, overrides: { ...item.overrides, ...desired } },
      });
      expect(result.ok()).toBe(true);
    }
    const after = await (await page.request.get(query)).json();
    await page.route(
      `**${endpoint}`,
      (route) => route.fulfill({ status: 409, json: { detail: 'folder_membership_changed' } }),
      { times: 1 },
    );
    await page.route(
      `**${endpoint}?folder=*`,
      (route) =>
        route.fulfill({
          json: {
            ...after,
            tracks: after.tracks.filter(
              (item: { track_id: string }) => item.track_id !== moved.track_id,
            ),
          },
        }),
      { times: 1 },
    );
    await panel.getByRole('button', { name: '应用到整组歌曲' }).click();
    await expect(panel.locator('.edit-recovery')).toContainText(`已移出 ${moved.title}`);
    await expect(draft).toHaveValue(name);
    await expect(panel.getByText(/已更新 \d+ 首/)).toHaveCount(0);
  } finally {
    for (const item of [retained, moved]) {
      const path = `/api/v1/manage/tracks/${item.track_id}/metadata`;
      const current = await (await page.request.get(path)).json();
      await page.request.put(path, {
        headers,
        data: { version: current.version, overrides: item.overrides },
      });
    }
  }
});

test('专辑简介独立保存，版本冲突重读后由用户确认', async ({ page }) => {
  const path = '/api/v1/manage/metadata/albums';
  const album = (await (await page.request.get('/api/v1/albums')).json()).items[0];
  const read = async (): Promise<AlbumMetadataRecord> =>
    (await page.request.get(path + '?album_id=' + album.id)).json();
  const base = await read();
  const dialog = await albumEditor(page, album.title);
  const field = dialog.getByRole('textbox', { name: '专辑简介' });
  const mine = '我的专辑简介，保留现场录音的背景。';
  const other = '另一位管理员补充了发行信息。';
  await field.fill(mine);
  const writes: Record<string, unknown>[] = [];
  await page.route('**' + path, (route) => {
    writes.push(route.request().postDataJSON());
    return route.continue();
  });
  try {
    expect(
      (
        await page.request.put(path, {
          headers,
          data: {
            album_id: album.id,
            album_description: other,
            album_metadata_version: base.album_metadata_version,
          },
        })
      ).ok(),
    ).toBeTruthy();
    await dialog.getByRole('button', { name: '保存专辑' }).click();
    const compare = dialog.locator('.edit-recovery');
    await expect(compare).toContainText(other);
    await expect(compare).toContainText(mine);
    await expect(field).toHaveValue(mine);
    const latest = await read();
    expect(latest.description).toBe(other);
    expect(writes).toHaveLength(1);
    await compare.scrollIntoViewIfNeeded();
    await captureExperience(page, 'album-conflict', [1360, 900]);
    await dialog.getByRole('button', { name: '保存我的简介' }).click();
    await expect(dialog).toBeHidden();
    expect(writes).toEqual(
      [base, latest].map((record) => ({
        album_id: album.id,
        album_description: mine,
        album_metadata_version: record.album_metadata_version,
      })),
    );
    const saved = await read();
    expect(saved.description).toBe(mine);
    expect(saved.tracks).toEqual(base.tracks);
  } finally {
    await page.request.put(path, {
      headers,
      data: {
        album_id: album.id,
        album_description: base.description,
        album_metadata_version: (await read()).album_metadata_version,
      },
    });
  }
});
