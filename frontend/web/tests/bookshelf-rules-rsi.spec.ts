import { expect, type Page, type Locator } from '@playwright/test';
import { copyFile, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { login, manageTab, section, test } from './helpers';
import type { AgentDraft } from '../src/agent-api';

test.use({ serviceWorkers: 'block' });
const headers = { 'X-Wildstring-Client': 'web' };
const dest = fileURLToPath(new URL('../../../artifacts/bookshelf-rules-visual/', import.meta.url));
async function capture(page: Page, target: Locator, state: string) {
  await mkdir(dest, { recursive: true });
  for (const [width, height] of [
    [1360, 900],
    [1024, 768],
  ]) {
    await page.setViewportSize({ width, height });
    for (const theme of ['light', 'dark']) {
      await page.evaluate((value) => {
        localStorage.setItem('wildstring-theme', value);
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
      }, theme);
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await target.evaluate((el) => el.scrollIntoView({ block: 'start', behavior: 'instant' }));
      expect(
        await page.evaluate(
          () => document.documentElement.scrollWidth <= document.documentElement.clientWidth,
        ),
      ).toBe(true);
      expect(await target.evaluate((el) => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
      if (state === 'stale') {
        const alert = target.getByRole('alert');
        await expect(alert).toBeInViewport();
        await expect(target.getByRole('button', { name: '重新预览' })).toBeInViewport();
        // Compare resolved colors in the active theme, including dark mode.
        expect(
          await alert.evaluate((el) => {
            const probe = document.createElement('span');
            probe.style.color = 'var(--danger)';
            el.append(probe);
            const matches = getComputedStyle(el).color === getComputedStyle(probe).color;
            probe.remove();
            return matches;
          }),
        ).toBe(true);
      }
      if (state === 'applied-batch') {
        await expect(target.getByRole('button', { name: '从本次整理提炼库规则' })).toBeInViewport();
      }
      await page.screenshot({
        path: join(dest, `${width}x${height}-${theme}-${state}.png`),
        animations: 'disabled',
        scale: 'css',
      });
    }
  }
  await page.setViewportSize({ width: 1360, height: 900 });
}
async function seed(page: Page, source: string, name: string) {
  for (const [i, title] of ['雾中的灯塔', '潮线以北', '冬日港湾'].entries()) {
    const folder = join(source, 'HD 北岸', `0${i + 1} - ${title}`);
    await mkdir(folder, { recursive: true });
    await copyFile(
      fileURLToPath(new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url)),
      join(folder, '01.mp3'),
    );
    await writeFile(
      join(folder, 'metadata.json'),
      JSON.stringify({ title, ...(i === 2 ? { series_name: '港湾文集' } : {}) }),
    );
  }
  const lib = await page.request.post('/api/v1/book-libraries', {
    headers,
    data: {
      name,
      default_access: 'restricted',
      auto_pair: false,
      source_roots: [source],
      paused_source_roots: [source],
    },
  });
  expect(lib.ok()).toBeTruthy();
  const { id, managed_root } = await lib.json();
  const url = `/api/v1/book-libraries/${id}`;
  expect((await page.request.post(url + '/scan', { headers })).ok()).toBeTruthy();
  const books = (await (await page.request.get('/api/v1/books?library_id=' + id)).json()).items as {
    id: string;
    title: string;
    series_name: string;
  }[];
  const locked = books.find((b) => b.title === '潮线以北')!;
  expect(
    (
      await page.request.patch('/api/v1/books/' + locked.id + '/metadata', {
        headers,
        data: { series_index: 2 },
      })
    ).ok(),
  ).toBeTruthy();
  return { url, id, books, managed_root };
}
async function openRules(page: Page, name: string) {
  await manageTab(page, '书库与存储');
  await page
    .getByRole('region', { name: '书库与存储配置' })
    .getByRole('button', { name, exact: true })
    .click();
  return page.getByRole('region', { name: '系列识别规则' });
}
async function edit(rules: Locator) {
  await rules.getByRole('button', { name: '添加别名' }).click();
  await rules.getByLabel('别名', { exact: true }).fill('北岸');
  await rules.getByLabel('规范系列名').fill('北岸来信');
  await rules.getByRole('button', { name: '添加清洗词' }).click();
  await rules.getByLabel('清洗词条').fill('HD');
  await rules.getByRole('checkbox').check();
  await expect(rules.getByRole('button', { name: '保存规则' })).toBeDisabled();
  await rules.getByRole('button', { name: '预览规则' }).click();
  await expect(rules.getByText('雾中的灯塔', { exact: true })).toBeVisible();
  await expect(rules.getByText('锁定或人工维护 1 · 侧车保护 1')).toBeVisible();
}
test('书库规则应用、过期恢复和 AI 草案审阅', async ({ page }) => {
  test.setTimeout(100000);
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'ws-series-owner-'));
  const name = '北岸有声书库';
  let connection = '';
  let libraryUrl = '';
  try {
    const { url, id, books } = await seed(page, source, name);
    libraryUrl = url;
    const conn = await page.request.post('/api/v1/agent/connections', {
      headers,
      data: {
        name: '系列整理模型',
        model: 'bookshelf-rules-fixture',
        base_url: 'https://model.example/v1',
      },
    });
    expect(conn.ok()).toBeTruthy();
    connection = (await conn.json()).id;
    await page.reload();
    const rules = await openRules(page, name);
    await edit(rules);
    await capture(page, rules, 'editor-preview');
    expect((await page.request.post(url + '/scan', { headers })).ok()).toBeTruthy();
    await rules.getByRole('button', { name: '保存规则' }).click();
    await expect(rules.getByRole('alert')).toContainText('书库已变化');
    await capture(page, rules, 'stale');
    await rules.getByRole('button', { name: '重新预览' }).click();
    await rules.getByRole('button', { name: '保存规则' }).click();
    await expect(rules.getByLabel('规范系列名')).toHaveValue('北岸来信');
    await expect
      .poll(
        async () =>
          (await (await page.request.get('/api/v1/books?library_id=' + id)).json()).items.find(
            (b: { title: string }) => b.title === '雾中的灯塔',
          ).series_name,
      )
      .toBe('北岸来信');
    await rules.getByText('让 AI 提炼规则草案', { exact: true }).click();
    await rules.getByRole('combobox').selectOption(connection);
    await rules.getByRole('button', { name: '生成规则草案' }).click();
    await expect(rules.getByRole('status')).toContainText('未发现新的规则变更');
    await rules.getByRole('textbox', { name: '整理说明（可选）' }).fill('根据系列分组核对清洗词。');
    await rules.locator('details').getByRole('checkbox').check();
    await capture(page, rules.locator('details'), 'ai-panel');
    await rules.getByRole('button', { name: '生成规则草案' }).click();
    await rules.getByRole('button', { name: '查看待确认草案' }).click();
    await page.getByRole('button', { name: '查看草案 系列识别规则', exact: true }).first().click();
    const detail = page.getByRole('article', { name: '草案详情' });
    await expect(detail.getByRole('heading', { name: '规则变更' })).toBeVisible();
    await capture(page, detail, 'pending');
    expect((await page.request.post(url + '/scan', { headers })).ok()).toBeTruthy();
    await detail.getByRole('button', { name: '接受并应用' }).click();
    await expect(detail.getByRole('button', { name: '刷新预览' })).toBeVisible();
    await expect(detail.getByRole('button', { name: '拒绝草案' })).toBeEnabled();
    await detail.getByRole('button', { name: '刷新预览' }).click();
    const accepted = page.waitForResponse(
      (r) => r.url().endsWith('/accept') && r.request().method() === 'POST',
    );
    await detail.getByRole('button', { name: '接受并应用' }).click();
    expect((await accepted).status()).toBe(200);

    const batch = await page.request.post('/api/v1/agent/drafts', {
      headers,
      data: {
        kind: 'book_curation_batch',
        title: '北岸系列整理',
        payload: {
          items: books
            .slice(0, 2)
            .map((b) => ({ book_id: b.id, metadata: { series_name: '北岸来信' } })),
        },
      },
    });
    expect(batch.ok()).toBeTruthy();
    const d: AgentDraft = await batch.json();
    expect(
      (
        await page.request.post('/api/v1/agent/drafts/' + d.id + '/accept', {
          headers,
          data: {
            version: d.version,
            preview_digest: d.preview_digest,
            idempotency_key: 'series-batch-' + d.id,
          },
        })
      ).ok(),
    ).toBeTruthy();
    await page.getByRole('button', { name: '处理记录', exact: true }).click();
    await page.getByRole('button', { name: '查看草案 北岸系列整理', exact: true }).click();
    const derive = detail.getByRole('button', { name: '从本次整理提炼库规则' });
    await expect(derive).toBeEnabled();
    const choice = detail.getByRole('combobox');
    if (await choice.isVisible()) await choice.selectOption(connection);
    await capture(page, detail, 'applied-batch');
    const generated = page.waitForResponse((r) => r.url().endsWith('/rule-draft'));
    await derive.click();
    const reply = await generated;
    expect(reply.request().postDataJSON().source_draft_id).toBe(d.id);
    expect(reply.status()).toBe(200);
    await expect(detail.getByRole('heading', { name: '规则变更' })).toBeVisible();
    expect((await page.request.post(url + '/scan', { headers })).ok()).toBeTruthy();
    await detail.getByRole('button', { name: '接受并应用' }).click();
    await expect(detail.getByRole('button', { name: '刷新预览' })).toBeVisible();
    const rejected = page.waitForResponse((r) => r.url().endsWith('/reject'));
    await detail.getByRole('button', { name: '拒绝草案', exact: true }).click();
    expect((await (await rejected).json()).status).toBe('rejected');
    await expect(detail.getByRole('button', { name: '刷新预览' })).toHaveCount(0);
  } finally {
    if (connection)
      await page.request.delete('/api/v1/agent/connections/' + connection, { headers });
    if (libraryUrl) expect((await page.request.delete(libraryUrl, { headers })).status()).toBe(204);
    await rm(source, { recursive: true, force: true });
  }
});
test('书库管理员编辑规则，编辑者无规则管理及草案审批权限', async ({ page, browser }) => {
  test.setTimeout(65000);
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'ws-series-member-'));
  let libraryUrl = '';
  try {
    const name = '海港分馆';
    const { url, id, managed_root } = await seed(page, source, name);
    libraryUrl = url;
    for (const profile of ['librarian', 'editor']) {
      const username = `rules-${profile}-${randomUUID().slice(0, 8)}`,
        password = 'rules-test-password';
      const account = await page.request.post('/api/v1/manage/users', {
        headers,
        data: { username, password, profile },
      });
      expect(account.ok()).toBeTruthy();
      const grant = await page.request.put(url + '/access/' + (await account.json()).id, {
        headers,
        data: { granted: true },
      });
      expect(grant.ok()).toBeTruthy();
      const ctx = await browser.newContext({
        baseURL: new URL(page.url()).origin,
        locale: 'zh-CN',
        serviceWorkers: 'block',
      });
      try {
        const member = await ctx.newPage();
        expect(
          (
            await member.request.post('/api/v1/auth/login', {
              headers,
              data: { username, password },
            })
          ).ok(),
        ).toBeTruthy();
        await member.goto('/');
        await expect(member.locator('.app-shell')).toBeVisible();
        if (profile === 'librarian') {
          const rules = await openRules(member, name);
          await edit(rules);
          await expect(member.locator('body')).not.toContainText(source);
          await expect(member.locator('body')).not.toContainText(managed_root);
          await rules.getByRole('button', { name: '保存规则' }).click();
          await expect
            .poll(
              async () =>
                (await (await member.request.get(url + '/rules')).json()).rules.series_aliases,
            )
            .toEqual({ 北岸: '北岸来信' });
          await expect(rules.getByLabel('规范系列名')).toHaveValue('北岸来信');
          await section(member, '书架');
          await member.getByLabel('书库', { exact: true }).selectOption(id);
          await member.getByLabel('全部系列').selectOption('北岸来信');
          await expect(member.locator('.bookshelf-grid')).toContainText('雾中的灯塔');
          await openRules(member, name);
          for (const group of ['系列别名', '清洗词']) {
            await rules
              .getByRole('group', { name: group, exact: true })
              .getByRole('button', { name: '移除' })
              .click();
          }
          await rules.getByRole('checkbox').check();
          await rules.getByRole('button', { name: '预览规则' }).click();
          await expect(rules.getByText('雾中的灯塔', { exact: true })).toBeVisible();
          await rules.getByRole('button', { name: '保存规则' }).click();
          await expect
            .poll(
              async () =>
                (
                  await (await member.request.get('/api/v1/books?library_id=' + id)).json()
                ).items.find((b: { title: string }) => b.title === '雾中的灯塔').series_name,
            )
            .toBe('HD 北岸');
          await rules.getByRole('button', { name: '预览规则' }).click();
          await expect(rules.getByText('没有需要变更的现有书目')).toBeVisible();
          const { version } = await (await page.request.get(url + '/rules')).json();
          expect(
            (
              await page.request.put(url + '/rules', {
                headers,
                data: {
                  version,
                  rules: { noise_words: ['修订版'] },
                },
              })
            ).ok(),
          ).toBeTruthy();
          await rules.getByRole('button', { name: '保存规则' }).click();
          await rules.getByRole('button', { name: '重新预览' }).click();
          await expect(rules.getByLabel('清洗词条')).toHaveValue('修订版');
          await expect(rules.getByText('没有需要变更的现有书目')).toBeVisible();
        } else {
          await section(member, '管理中心');
          await expect(
            member.locator('.management').getByRole('button', { name: /^书架/ }),
          ).toHaveCount(0);
          await section(member, '待确认');
          await expect(member.getByRole('button', { name: '接受并应用' })).toHaveCount(0);
          await expect(member.getByRole('region', { name: '系列识别规则' })).toHaveCount(0);
          expect((await member.request.get(url + '/rules')).status()).toBe(403);
          const draft = await page.request.post('/api/v1/agent/drafts', {
            headers,
            data: {
              kind: 'book_rule',
              title: '受限系列规则',
              payload: { library_id: id, proposed_rules: { noise_words: ['录制版'] } },
            },
          });
          expect(draft.ok()).toBeTruthy();
          const d = await draft.json();
          await expect(member.getByRole('button', { name: '查看草案 受限系列规则' })).toHaveCount(
            0,
          );
          const denied = await member.request.post('/api/v1/agent/drafts/' + d.id + '/approve', {
            headers,
            data: { version: d.version, preview_digest: d.preview_digest },
          });
          expect([403, 404]).toContain(denied.status());
          expect(
            (
              await page.request.post('/api/v1/agent/drafts/' + d.id + '/reject', {
                headers,
                data: { version: d.version },
              })
            ).ok(),
          ).toBeTruthy();
        }
      } finally {
        await ctx.close();
      }
    }
  } finally {
    if (libraryUrl) expect((await page.request.delete(libraryUrl, { headers })).status()).toBe(204);
    await rm(source, { recursive: true, force: true });
  }
});

test('库名变化后保留未保存规则，别名判重并去除请求字段两端空白', async ({ page }) => {
  await login(page);
  const source = await mkdtemp(join(tmpdir(), 'ws-series-rename-'));
  const name = '更名测试书库';
  let libraryUrl = '';
  try {
    const { url } = await seed(page, source, name);
    libraryUrl = url;
    const rules = await openRules(page, name);
    const aliases = rules.getByRole('group', { name: '系列别名' });
    const add = aliases.getByRole('button', { name: '添加别名' });
    const keys = aliases.getByRole('textbox', { name: '别名', exact: true });
    const values = aliases.getByRole('textbox', { name: '规范系列名' });
    await add.click();
    await keys.first().fill(' HD 北岸 ');
    await values.first().fill(' 北岸来信 ');
    await add.click();
    await keys.last().fill('ｈｄ  北岸');
    await values.last().fill('其他系列');
    await expect(aliases.getByRole('alert')).toContainText('别名重复');
    const save = rules.getByRole('button', { name: '保存规则' });
    const preview = rules.getByRole('button', { name: '预览规则' });
    await expect(save).toBeDisabled();
    await expect(preview).toBeDisabled();
    await aliases.getByRole('button', { name: '移除' }).last().click();
    await expect(aliases.getByRole('alert')).toHaveCount(0);
    await rules.getByRole('button', { name: '添加清洗词' }).click();
    await rules.getByLabel('清洗词条').fill(' LP ');
    await rules.getByRole('checkbox').check();
    const expectedRules = { series_aliases: { 'HD 北岸': '北岸来信' }, noise_words: ['LP'] };
    const previewed = page.waitForRequest((r) => r.url().endsWith(url + '/rules/preview'));
    await preview.click();
    expect((await previewed).postDataJSON().rules).toEqual(expectedRules);
    await expect(rules.getByText('雾中的灯塔')).toBeVisible();

    const { version } = await (await page.request.get(url + '/rules')).json();
    const renamed = await page.request.put(url, {
      headers,
      data: {
        version,
        name: name + '新馆',
        source_roots: [source],
        paused_source_roots: [source],
      },
    });
    expect(renamed.ok()).toBeTruthy();
    await save.click();
    await rules.getByRole('button', { name: '重新预览' }).click();
    await expect(rules.getByText('雾中的灯塔')).toBeVisible();
    await expect(keys.first()).toHaveValue(' HD 北岸 ');
    await expect(values.first()).toHaveValue(' 北岸来信 ');
    await expect(rules.getByLabel('清洗词条')).toHaveValue(' LP ');
    const saved = page.waitForResponse(
      (r) => r.url().endsWith(url + '/rules') && r.request().method() === 'PUT',
    );
    await save.click();
    const response = await saved;
    expect(response.ok()).toBeTruthy();
    expect(response.request().postDataJSON().rules).toEqual(expectedRules);
    expect((await response.json()).applied_count).toBe(1);
    await expect(
      page.getByRole('status').filter({ hasText: '规则已保存，已更新 1 本书。' }),
    ).toBeVisible();
  } finally {
    if (libraryUrl) expect((await page.request.delete(libraryUrl, { headers })).status()).toBe(204);
    await rm(source, { recursive: true, force: true });
  }
});
