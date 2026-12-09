import { expect, test, type Page } from '@playwright/test';
import { spawn, type ChildProcess } from 'node:child_process';
import { mkdir } from 'node:fs/promises';
import net from 'node:net';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { manageTab } from './helpers';

const ROOT = resolve(fileURLToPath(new URL('../../..', import.meta.url)));
const EVIDENCE_DIR = resolve(ROOT, 'artifacts/zero-default-evidence');
const HEADER_CLIENT = { 'X-Wildstring-Client': 'web' };

async function freePort(): Promise<number> {
  return await new Promise((resolvePort, reject) => {
    const server = net.createServer();
    server.unref();
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const address = server.address();
      if (!address || typeof address === 'string') {
        server.close(() => reject(new Error('Failed to allocate loopback port')));
        return;
      }
      const { port } = address;
      server.close(() => resolvePort(port));
    });
  });
}

async function startZeroMusicServer(): Promise<{
  baseURL: string;
  stop: () => Promise<void>;
}> {
  const port = await freePort();
  const baseURL = `http://127.0.0.1:${port}`;
  let logs = '';
  const child: ChildProcess = spawn(
    'uv',
    [
      'run',
      '--frozen',
      '--project',
      'backend',
      '--extra',
      'community-sources',
      'python',
      'scripts/serve_web_tests.py',
    ],
    {
      cwd: ROOT,
      env: {
        ...process.env,
        WILDSTRING_WEB_TEST_PORT: String(port),
        WILDSTRING_TEST_ZERO_MUSIC: '1',
        WILDSTRING_TEST_PODCAST: '1',
        WILDSTRING_TEST_BOOKSHELF: '1',
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    },
  );
  child.stdout?.on('data', (chunk) => {
    logs += chunk.toString();
  });
  child.stderr?.on('data', (chunk) => {
    logs += chunk.toString();
  });

  const deadline = Date.now() + 30_000;
  while (Date.now() < deadline) {
    if (child.exitCode !== null) {
      throw new Error(`Zero-music server exited early (${child.exitCode}):\n${logs}`);
    }
    try {
      const response = await fetch(`${baseURL}/health/ready`);
      if (response.ok) {
        return {
          baseURL,
          stop: async () => {
            if (child.exitCode !== null) return;
            child.kill('SIGTERM');
            await new Promise<void>((resolveStop) => {
              const timer = setTimeout(() => {
                if (child.exitCode === null) child.kill('SIGKILL');
                resolveStop();
              }, 3000);
              child.once('exit', () => {
                clearTimeout(timer);
                resolveStop();
              });
            });
          },
        };
      }
    } catch {
      /* Server is still starting up. */
    }
    await new Promise((r) => setTimeout(r, 200));
  }
  child.kill('SIGKILL');
  throw new Error(`Timed out waiting for zero-music server at ${baseURL}:\n${logs}`);
}

async function setTheme(page: Page, theme: 'light' | 'dark') {
  await page.emulateMedia({ colorScheme: theme });
  await page.evaluate((value) => {
    localStorage.setItem('wildstring-theme', value);
    window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
  }, theme);
  await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
}

async function captureThemes(page: Page, name: string) {
  await mkdir(EVIDENCE_DIR, { recursive: true });
  for (const theme of ['light', 'dark'] as const) {
    await setTheme(page, theme);
    const widthOk = await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth + 1,
    );
    expect(widthOk).toBe(true);
    await page.screenshot({
      path: resolve(EVIDENCE_DIR, `${name}-${theme}.png`),
      animations: 'disabled',
      scale: 'css',
    });
  }
}

test('零音乐库冷启动、管理页无阻塞切换、首库自选硬链建库、停用与删除', async ({ browser }) => {
  test.setTimeout(90_000);
  const server = await startZeroMusicServer();
  const context = await browser.newContext({
    baseURL: server.baseURL,
    locale: 'zh-CN',
    viewport: { width: 1360, height: 900 },
  });
  const page = await context.newPage();

  try {
    await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
    await page.goto('/');
    await page.getByLabel('账号', { exact: true }).fill('admin');
    await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
    const [signedIn] = await Promise.all([
      page.waitForResponse(
        (response) =>
          response.url().endsWith('/api/v1/auth/login') && response.request().method() === 'POST',
      ),
      page.getByRole('button', { name: '进入曲库' }).click(),
    ]);
    expect(signedIn.ok()).toBeTruthy();

    // Cold-start browse stays clean with 0 music libraries.
    await expect(page.locator('.app-shell')).toBeVisible();
    await expect(
      page.getByText('暂无可播放的音乐，可联系管理员分配访问权限。', { exact: true }),
    ).toBeVisible();
    expect(await (await page.request.get(`${server.baseURL}/api/v1/libraries`)).json()).toEqual([]);

    // Non-music management tabs render cleanly with 0 music libraries.
    await manageTab(page, '概览');
    await expect(
      page.getByText(
        '尚未配置音乐库。播客、书库和系统设置均可正常使用；需要管理音乐时请先新建音乐库。',
      ),
    ).toBeVisible();
    await expect(page.getByLabel('选择音乐库', { exact: true })).toHaveCount(0);
    await captureThemes(page, 'zero-overview');

    await manageTab(page, '全服节目');
    await expect(page.getByRole('heading', { name: '全服节目', exact: true })).toBeVisible();

    await manageTab(page, '书库与存储');
    await expect(page.getByRole('region', { name: '书库与存储配置', exact: true })).toBeVisible();

    await manageTab(page, '数据源');
    await expect(page.getByRole('heading', { name: '联网资料', exact: true })).toBeVisible();

    await manageTab(page, '服务状态');
    await expect(page.getByRole('heading', { name: '服务状态', exact: true })).toBeVisible();

    // Clicking "新建音乐库" from the empty overview state navigates directly to 存储与曲库.
    await manageTab(page, '概览');
    await page.getByRole('button', { name: '新建音乐库', exact: true }).click();
    const panel = page.getByRole('region', { name: '音乐库配置', exact: true });
    await expect(panel.getByText('暂无音乐库。', { exact: true })).toBeVisible();
    await captureThemes(page, 'zero-libraries-list');

    // Create the very first music library using hardlink mode via FolderPicker.
    await panel.getByRole('button', { name: '新建音乐库', exact: true }).click();
    await panel.getByLabel('库名称', { exact: true }).fill('极简硬链首库');
    await panel.getByRole('button', { name: '浏览添加来源', exact: true }).click();
    const picker = page.getByRole('dialog', { name: '选择音乐来源文件夹', exact: true });
    await picker.getByRole('button', { name: /^默认音乐来源（只读）/ }).click();
    await picker.getByRole('button', { name: '选择此文件夹', exact: true }).click();
    await panel.getByLabel('存储模式', { exact: true }).selectOption('hardlink');
    await panel.getByRole('button', { name: '保存音乐库', exact: true }).click();

    await expect(panel.getByRole('heading', { name: '极简硬链首库', exact: true })).toBeVisible();
    await expect(panel.locator('dd').filter({ hasText: '硬链接' })).toBeVisible();
    await expect(panel.getByRole('button', { name: '停用并保留音乐', exact: true })).toBeEnabled();
    await expect(panel.getByRole('button', { name: '删除音乐库', exact: true })).toBeEnabled();
    await captureThemes(page, 'first-library-detail');
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight));
    await captureThemes(page, 'first-library-detail-danger');

    // Disable & re-enable the library seamlessly (no default-library lock).
    await panel.getByRole('button', { name: '停用并保留音乐', exact: true }).click();
    await expect(panel.getByRole('button', { name: '重新启用', exact: true })).toBeVisible();
    await panel.getByRole('button', { name: '重新启用', exact: true }).click();
    await expect(panel.getByRole('button', { name: '停用并保留音乐', exact: true })).toBeVisible();

    // Overview tab updates automatically via wildstring:libraries-updated.
    await manageTab(page, '概览');
    await expect(page.getByRole('heading', { name: '极简硬链首库', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '导入音乐', exact: true })).toBeVisible();

    // Mobile 390px fallback visual & overflow check on management shell and library detail.
    await page.setViewportSize({ width: 390, height: 844 });
    await manageTab(page, '存储与曲库');
    await panel.getByRole('button', { name: '极简硬链首库', exact: true }).click();
    await expect(panel.getByRole('button', { name: '删除音乐库', exact: true })).toBeEnabled();
    await captureThemes(page, 'mobile-library-detail');
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight));
    await captureThemes(page, 'mobile-library-detail-danger');

    // Delete the music library via confirmation dialog and return to 0-music-library state.
    await page.setViewportSize({ width: 1360, height: 900 });
    let dialogMessage = '';
    page.once('dialog', async (dialog) => {
      dialogMessage = dialog.message();
      await dialog.accept();
    });
    await panel.getByRole('button', { name: '删除音乐库', exact: true }).click();
    expect(dialogMessage).toContain('极简硬链首库');
    expect(dialogMessage).toContain('不会删除只读导入源');
    await expect(panel.getByText('暂无音乐库。', { exact: true })).toBeVisible();
    await expect(panel.getByRole('status').filter({ hasText: '音乐库已删除。' })).toBeVisible();

    const remaining = await (
      await page.request.get(`${server.baseURL}/api/v1/libraries?include_disabled=true`, {
        headers: HEADER_CLIENT,
      })
    ).json();
    expect(remaining).toEqual([]);

    await manageTab(page, '概览');
    await expect(
      page.getByText(
        '尚未配置音乐库。播客、书库和系统设置均可正常使用；需要管理音乐时请先新建音乐库。',
      ),
    ).toBeVisible();
  } finally {
    await context.close();
    await server.stop();
  }
});
