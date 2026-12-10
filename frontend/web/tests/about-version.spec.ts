import { expect } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import packageInfo from '../package.json' with { type: 'json' };
import { login, personalSettings, test } from './helpers';

const serverHash = '0123456789abcdef0123456789abcdef01234567';
const webBuild: {
  build_number: number | null;
  commit_sha: string | null;
  commit_time: string | null;
} = JSON.parse(
  execFileSync(
    'python3',
    [fileURLToPath(new URL('../../../scripts/build_identity.py', import.meta.url))],
    {
      encoding: 'utf8',
    },
  ),
);

test('关于页显示两端构建身份并复制完整提交哈希', async ({ page }) => {
  await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
  await login(page);
  await page.route('**/api/v1/auth/status', (route) =>
    route.fulfill({
      json: {
        version: '0.9.0-alpha.5',
        build: {
          build_number: 321,
          commit_sha: serverHash,
          commit_time: '2026-01-02T03:04:05Z',
          dirty: true,
        },
      },
    }),
  );
  await personalSettings(page, 'about');
  const web = page.getByRole('region', { name: '网页端', exact: true });
  const server = page.getByRole('region', { name: '服务端', exact: true });
  await expect(web).toContainText(
    `v${packageInfo.version}${webBuild.build_number ? `+${webBuild.build_number}` : ''}`,
  );
  await expect(web).toContainText(webBuild.commit_time || '未知');
  const webHash = await web.locator('.about-hash span').textContent();
  expect(webHash).toBe(webBuild.commit_sha || '未知');
  if (webBuild.commit_sha) {
    await web.getByRole('button', { name: '复制提交哈希' }).click();
    await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(webHash);
    await expect(page.getByRole('status')).toHaveText('已复制提交哈希。');
  } else {
    await expect(web.getByRole('button', { name: '复制提交哈希' })).toHaveCount(0);
  }
  await expect(server).toContainText('v0.9.0-alpha.5+321 dirty');
  await expect(server).toContainText('2026-01-02T03:04:05Z');
  await expect(server).toContainText(serverHash);
  await server.getByRole('button', { name: '复制提交哈希' }).click();
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(serverHash);
  for (const [width, height] of [
    [1360, 900],
    [1024, 768],
  ]) {
    await page.setViewportSize({ width, height });
    await page.evaluate((scroll) => window.scrollTo(0, scroll), width === 1024 ? 110 : 0);
    const notice = (await page.getByRole('status').boundingBox())!;
    const player = (await page.locator('.player').boundingBox())!;
    expect(notice.y + notice.height).toBeLessThan(player.y - 8);
    for (const theme of ['light', 'dark']) {
      await page.evaluate((value) => (document.documentElement.dataset.theme = value), theme);
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
        true,
      );
      await page.screenshot({
        path: `../../artifacts/version-about-visual/about-${width}-${theme}.png`,
      });
    }
  }
});

test('服务端版本失败时保留客户端信息并说明重试方法', async ({ page }) => {
  await login(page);
  await page.route('**/api/v1/auth/status', (route) => route.fulfill({ status: 503, json: {} }));
  await personalSettings(page, 'about');
  await expect(page.getByRole('region', { name: '网页端', exact: true })).toContainText(
    `v${packageInfo.version}`,
  );
  await expect(page.getByRole('status')).toHaveText('无法读取服务器版本，请重新打开此页面重试。');
});
