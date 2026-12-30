import {
  chooseOption,
  openBookLibrary,
  grantRole,
  login,
  manageTab,
  section,
  test,
} from './helpers';
import { expect, type Page, type TestInfo } from '@playwright/test';
import { copyFile, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const headers = { 'X-Wildstring-Client': 'web' };

async function capture(page: Page, info: TestInfo, name: string, anchor: string) {
  const evidence = fileURLToPath(
    new URL('../../../artifacts/bookshelf-batch-admin/', import.meta.url),
  );
  await mkdir(evidence, { recursive: true });
  await page
    .locator(anchor)
    .evaluate((element) => element.scrollIntoView({ block: 'start', behavior: 'instant' }));
  for (const theme of ['light', 'dark'] as const) {
    await page.evaluate((value) => {
      localStorage.setItem('wildstring-theme', value);
      window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
    }, theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(
      page.viewportSize()!.width,
    );
    await page.screenshot({
      path: join(evidence, `${info.project.name}-${theme}-${name}.png`),
      scale: 'css',
      animations: 'disabled',
    });
  }
}

test('书库设置、书架和待确认文件的批量操作', async ({ page, isMobile }, info) => {
  test.setTimeout(90000);
  if (isMobile) await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'wildstring-books-batch-'));
  let libraryPath: string | undefined;
  try {
    for (const folder of ['Story', 'Poems', 'Essays']) await mkdir(join(source, folder));
    await copyFile(
      new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url),
      join(source, 'Story', '01.mp3'),
    );
    await writeFile(join(source, 'Story', 'Story.txt'), '第一章\n晨间正文。');
    await writeFile(join(source, 'Story', 'Creator Notes.txt'), '书目简介，简述故事与创作背景。');
    await writeFile(join(source, 'Story', 'Edition Notes.txt'), '这是另一份待确认文件。');
    await writeFile(join(source, 'Poems', 'Poems.txt'), '午夜诗篇。');
    await writeFile(join(source, 'Essays', 'Essays.txt'), '白日散记。');
    await writeFile(join(source, 'Broken.epub'), 'Invalid EPUB');

    const name = `书架批量验收 ${info.project.name} ${Date.now()}`;
    const created = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: {
        name,
        source_roots: [source],
        paused_source_roots: [source],
        storage_mode: 'hardlink',
      },
    });
    expect(created.status()).toBe(201);
    const library = await created.json();
    const prefix = `/api/v1/book-libraries/${library.id}`;
    libraryPath = prefix;
    await manageTab(page, '书库与存储');
    const panel = page.getByRole('region', { name: '书库与存储配置' });
    await panel.getByRole('button', { name, exact: true }).click();
    const sections = panel.locator('.book-library-section');
    await expect(sections.locator(':scope > h3')).toHaveText([
      '扫描与便携清单',
      '存储与迁移',
      '危险操作',
    ]);
    const storage = panel.getByRole('region', { name: '存储与迁移' });
    await expect(panel.locator('.library-overview')).toContainText(library.managed_root);
    await expect(panel.locator('.library-overview')).toContainText('硬链接');
    await expect(storage.getByRole('combobox', { name: '目标存储模式' })).toHaveAttribute(
      'data-value',
      'hardlink',
    );
    const migration = storage.getByRole('button', { name: '迁移书库存储', exact: true });
    await expect(migration).toBeDisabled();
    await chooseOption(storage.getByRole('combobox', { name: '目标存储模式' }), 'copy');
    await expect(migration).toBeEnabled();
    await chooseOption(storage.getByRole('combobox', { name: '目标存储模式' }), 'hardlink');
    await expect(sections.last().getByRole('button', { name: '删除书库' })).toBeVisible();
    await capture(page, info, 'storage', '.book-library-section:has(.book-migration-mode)');

    const scans = sections.first();
    const repaired = page.waitForResponse((response) =>
      response.url().endsWith(prefix + '/repair'),
    );
    await scans.getByRole('button', { name: '修复书目' }).click();
    const scan = await (await repaired).json();
    expect(scan.errors).toBe(1);
    await expect(scans.getByRole('status').filter({ hasText: '失败 1 项' })).toBeVisible();
    await capture(page, info, 'maintenance', '.book-library-section:has(.book-scan-status)');

    const queue = panel.getByRole('region', { name: /扫描待确认|待确认文件/ });
    const note = queue.getByRole('checkbox', { name: /Creator Notes/ });
    await expect(note).toBeVisible();
    const noteDetails = queue.locator('details').filter({ hasText: 'Creator Notes.txt' });
    await note.check();
    await expect(noteDetails).not.toHaveAttribute('open', '');
    await capture(page, info, 'intake', '.book-intake-header');
    await queue.getByRole('button', { name: '批量吸收为简介' }).click();
    await expect(
      queue.getByRole('status').filter({ hasText: '成功 1 项 · 跳过 0 项 · 失败 0 项' }),
    ).toBeVisible();
    await queue.getByRole('button', { name: '全选本页' }).click();
    await queue.getByRole('button', { name: '批量忽略' }).click();
    await expect(queue.getByRole('checkbox')).toHaveCount(0);
    await expect(
      queue.getByRole('status').filter({ hasText: '成功 1 项 · 跳过 0 项 · 失败 0 项' }),
    ).toBeVisible();

    const books = await (await page.request.get(`/api/v1/books?library_id=${library.id}`)).json();
    expect(books.items).toHaveLength(3);
    const dual = books.items.find((book: { has_audiobook: boolean }) => book.has_audiobook);
    expect(dual.has_ebook).toBe(true);
    await section(page, '书架');
    await openBookLibrary(page, library.id);
    const grid = page.locator('.bookshelf-grid');
    const cards = grid.getByRole('checkbox');
    await page.getByRole('button', { name: '批量管理' }).click();
    await expect(cards).toHaveCount(3);
    await expect(grid.getByRole('button', { name: '书目操作' })).toHaveCount(0);
    await cards.nth(0).click();
    await cards.nth(2).click({ modifiers: ['Shift'] });
    await expect(page.getByRole('status').filter({ hasText: '已选 3 本' })).toBeVisible();
    await page.getByRole('button', { name: '清空选择' }).click();
    await page.getByRole('button', { name: '全选当前' }).click();
    await expect(grid.getByRole('checkbox', { checked: true })).toHaveCount(3);
    await capture(page, info, 'selection', '.bookshelf-heading');
    const tagUpdate = page.waitForRequest((request) =>
      request.url().endsWith('/api/v1/books/batch'),
    );
    await page.getByRole('button', { name: '编辑元数据', exact: true }).click();
    const modal = page.getByRole('dialog', { name: '编辑元数据' });
    await expect(modal.getByRole('button', { name: '保存' })).toBeDisabled();
    await modal.getByRole('checkbox', { name: '作者' }).check();
    await modal.getByRole('textbox', { name: '作者' }).fill('吴编辑，周作者');
    await modal.getByRole('checkbox', { name: '标签' }).check();
    await modal.getByRole('textbox', { name: '标签' }).fill('批量整理');
    await chooseOption(modal.getByRole('combobox', { name: '标签操作' }), 'add');
    await capture(page, info, 'metadata', '.book-batch-dialog');
    await modal.getByRole('button', { name: '保存' }).click();
    const payload = (await tagUpdate).postDataJSON();
    expect(payload.metadata).toEqual({
      authors: ['吴编辑', '周作者'],
      tags: ['批量整理'],
      tags_mode: 'add',
    });
    await expect(
      page.getByRole('status').filter({ hasText: '成功 3 本 · 跳过 0 本 · 失败 0 本' }),
    ).toBeVisible();
    await expect(
      grid.locator('.bookshelf-card-authors').filter({ hasText: '吴编辑 · 周作者' }),
    ).toHaveCount(3);

    await page.getByRole('button', { name: '全选当前' }).click();
    await page.getByRole('button', { name: '清空选择' }).click();
    await expect(page.getByRole('status').filter({ hasText: '已选 0 本' })).toBeVisible();
    await expect(cards).toHaveCount(3);
    await page.getByRole('button', { name: '全选当前' }).click();
    page.once('dialog', async (dialog) => {
      expect(dialog.message()).toContain('单载体书目会跳过');
      await dialog.accept();
    });
    await page.getByRole('button', { name: '移除电子书', exact: true }).click();
    await expect(
      page.getByRole('status').filter({ hasText: '成功 1 本 · 跳过 2 本 · 失败 0 本' }),
    ).toBeVisible();
    await expect(
      grid.locator(`[data-book-id="${dual.id}"]`).getByText('有声书 · 未开始', { exact: true }),
    ).toBeVisible();
    await capture(page, info, 'result', '.bookshelf-heading');

    await page.getByRole('button', { name: '完成选择' }).click();
    await grid.locator(`[data-book-id="${dual.id}"]`).click();
    await page.getByRole('button', { name: '收听', exact: true }).click();
    await expect(page.locator('.book-player-bar')).toBeVisible();
    await page.getByRole('button', { name: '返回书架', exact: true }).click();
    await page.getByRole('button', { name: '批量管理' }).click();
    await cards.and(grid.locator(`[data-book-id="${dual.id}"]`)).click();
    page.once('dialog', async (dialog) => {
      expect(dialog.message()).toContain('1 本书');
      await dialog.accept();
    });
    await page.getByRole('button', { name: '删除', exact: true }).click();
    await expect(page.locator('.book-player-bar')).toHaveCount(0);
    await expect(cards).toHaveCount(2);

    const credentials = {
      username: `batch-${info.project.name}-${Date.now()}`,
      password: 'batch-reader-password',
    };
    const reader = await page.request.post('/api/v1/manage/users', {
      headers,
      data: { ...credentials, profile: 'user', library_ids: [] },
    });
    expect(reader.status()).toBe(201);
    await grantRole(page.request, 'book/' + library.id, (await reader.json()).id, 'viewer');
    const context = await page
      .context()
      .browser()!
      .newContext({ viewport: page.viewportSize(), locale: 'zh-CN' });
    try {
      expect(
        (
          await context.request.post(new URL('/api/v1/auth/login', page.url()).href, {
            headers,
            data: credentials,
          })
        ).ok(),
      ).toBe(true);
      const member = await context.newPage();
      await member.goto(page.url());
      await section(member, '书架');
      await openBookLibrary(member, library.id);
      await member.getByRole('button', { name: '批量管理' }).click();
      await member.getByRole('button', { name: '全选当前' }).click();
      for (const name of ['编辑元数据', '重新扫描', '移除电子书', '移除有声书', '删除']) {
        await expect(member.getByRole('button', { name, exact: true })).toHaveCount(0);
      }
      await member.getByRole('button', { name: '标记已读' }).click();
      await expect(member.getByRole('status').filter({ hasText: '成功 2 本' })).toBeVisible();
      expect(
        (
          await (await page.request.get(`/api/v1/books?library_id=${library.id}`)).json()
        ).items.every((book: { progress_status: string }) => book.progress_status === 'unread'),
      ).toBe(true);
    } finally {
      await context.close();
    }

    await manageTab(page, '书库与存储');
    await panel.getByRole('button', { name, exact: true }).click();
    await chooseOption(storage.getByRole('combobox', { name: '目标存储模式' }), 'copy');
    await migration.click();
    await expect(panel.locator('.library-overview')).toContainText('独立副本', { timeout: 15000 });
    await expect(storage.getByRole('combobox', { name: '目标存储模式' })).toHaveAttribute(
      'data-value',
      'copy',
    );
    await expect(migration).toBeDisabled();
  } finally {
    try {
      if (libraryPath)
        expect((await page.request.delete(libraryPath, { headers })).status()).toBe(204);
    } finally {
      await rm(source, { recursive: true, force: true });
    }
  }
});
