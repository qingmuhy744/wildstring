import { expect } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import {
  answerConfirmation,
  assertLayoutInvariants,
  audio,
  captureThemes,
  chooseOption,
  login,
  manageTab,
  test,
  waitForEntrance,
} from './helpers';

const headers = { 'X-Wildstring-Client': 'web' };
const splitTitle = '拆分隐藏曲与串烧';

test('真实托管副本分轨，切点试听不替换队列、进度与上报，管理中心可撤销整组', async ({
  page,
}, info) => {
  test.setTimeout(65000);
  await login(page);
  const title = '潮汐 + 小径 + 归航';
  const source = await mkdtemp(join(tmpdir(), 'wildstring-split-'));
  const file = join(source, 'night.flac');
  const created = await page.request.post('/api/v1/libraries', {
    headers,
    data: { name: '分轨测试库', source_roots: [], storage_mode: 'copy' },
  });
  await expect(created).toBeOK();
  const { id: library } = await created.json();
  try {
    // Vary the amplitude so both silent gaps and the RMS envelope are visible.
    execFileSync('ffmpeg', [
      '-v',
      'error',
      '-f',
      'lavfi',
      '-i',
      "aevalsrc='sin(2*PI*330*t)*(0.16+0.08*sin(1.7*t)+0.04*sin(7*t))*(1-between(t,12,16)-between(t,29,34))':s=44100:d=48",
      '-metadata',
      'title=' + title,
      '-metadata',
      'album=沿岸录音',
      '-metadata',
      'artist=潮汐档案馆',
      '-metadata',
      'track=9',
      file,
    ]);
    const uploaded = await page.request.post(
      '/api/v1/manage/library/upload?library_id=' + library,
      {
        headers: { ...headers, 'X-Wildstring-Library': library },
        multipart: {
          file: { name: 'night.flac', mimeType: 'audio/flac', buffer: await readFile(file) },
        },
      },
    );
    await expect(uploaded).toBeOK();
    const { id } = await uploaded.json();
    const path = '/api/v1/manage/tracks/' + id;
    await page.reload();
    const open = page.getByRole('button', { name: '歌曲操作 ' + title, exact: true });
    await expect(open).toBeVisible();
    await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
    const main = await page.locator('audio').elementHandle();
    const sourceUrl = (await audio(page)).source;
    const queue = () =>
      page.evaluate(() => {
        const key = Object.keys(localStorage).find((k) => k.startsWith('wildstring:playback:'))!;
        return JSON.parse(localStorage.getItem(key)!).tracks.map((t: { id: string }) => t.id);
      });
    const before = await queue();
    const reported: string[] = [];
    page.on('request', (r) => {
      if (r.url().endsWith('/api/v1/listening') && r.method() === 'POST')
        reported.push(r.postDataJSON().track_id);
    });
    await open.click();
    await page.getByRole('button', { name: splitTitle }).click();
    const dialog = page.getByRole('dialog', { name: splitTitle });
    await expect(dialog.getByText('已自动剔除 2 段长静音')).toBeVisible();
    await expect(dialog.locator('.split-bar')).toHaveCount(120);
    await expect(dialog.locator('.split-region')).toHaveCount(3);
    await expect(dialog.getByRole('tab', { name: '顺延曲号 09, 10' })).toHaveAttribute(
      'aria-selected',
      'true',
    );
    await chooseOption(dialog.getByRole('combobox', { name: '期望段数' }), '3');
    const request = page.waitForRequest((r) => r.url().endsWith(path + '/split/analyze'));
    await dialog.getByRole('button', { name: '重新分析' }).click();
    const analysis = await request;
    expect(analysis.postDataJSON()).toEqual({ expected_parts: 3 });
    expect(analysis.headers()['x-wildstring-library']).toBe(library);
    await dialog.getByRole('tab', { name: '子曲号 01.1' }).click();
    const firstTitle = dialog.getByLabel('第 1 段曲名');
    await firstTitle.fill('潮汐');
    const version = dialog.getByLabel('第 1 段版本说明');
    await version.fill('音'.repeat(81));
    await expect(dialog.getByRole('status')).toContainText('版本说明最多 80 字');
    await version.fill('人工纯享版');
    const start = dialog.getByLabel('第 2 段开始（秒）', { exact: true });
    const generate = dialog.getByRole('button', { name: '生成独立分轨' });
    await start.fill('10');
    await expect(generate).toBeDisabled();
    await start.fill('26');
    await expect(generate).toBeDisabled();
    await start.fill('16.5');
    await expect(generate).toBeEnabled();
    await firstTitle.fill('  ');
    await expect(generate).toBeDisabled();
    await firstTitle.fill('潮汐');
    await dialog.getByRole('heading').click();
    await waitForEntrance(dialog.locator('.ws-indicator'));
    await assertLayoutInvariants(page);
    await captureThemes(page, dialog, info, 'split-waveform');
    const preview = dialog.getByRole('button', { name: /试听切点.*第 2 段开始/ });
    await preview.click();
    const sample = dialog.locator('audio');
    await expect
      .poll(() => sample.evaluate((a: HTMLAudioElement) => a.currentTime))
      .toBeGreaterThan(13.5);
    expect(await sample.evaluate((a: HTMLAudioElement) => a.currentTime)).toBeLessThan(16.5);
    expect(await main!.evaluate((a: HTMLAudioElement) => a.paused)).toBe(true);
    const position = await main!.evaluate((a: HTMLAudioElement) => a.currentTime);
    const previous = await sample.elementHandle();
    await dialog.getByRole('button', { name: /试听切点.*第 1 段结束/ }).click();
    expect(
      await previous!.evaluate(
        (a: HTMLAudioElement) => !a.isConnected && a.paused && !a.hasAttribute('src'),
      ),
    ).toBe(true);
    await expect
      .poll(() => sample.evaluate((a: HTMLAudioElement) => a.currentTime))
      .toBeGreaterThan(9);
    await expect(sample).toHaveCount(0, { timeout: 8000 });
    expect(await audio(page)).toMatchObject({ source: sourceUrl, paused: true, time: position });
    expect(reported).not.toContain(id);
    expect(await queue()).toEqual(before);
    const submit = page.waitForResponse((r) => r.url().endsWith(path + '/split'));
    await generate.click();
    const response = await submit;
    expect(response.ok(), await response.text()).toBe(true);
    expect(response.request().postDataJSON()).toMatchObject({
      numbering: 'subtrack',
      segments: [{ title: '潮汐', version: '人工纯享版' }, { start_ms: 16500 }, { title: '归航' }],
    });
    await expect(dialog).toHaveCount(0);
    await expect(page.getByRole('button', { name: '歌曲操作 潮汐', exact: true })).toBeVisible();
    await manageTab(page, '歌曲信息');
    await chooseOption(page.getByRole('combobox', { name: '选择音乐库' }), library);
    const list = page.locator('.track-admin-rows');
    const child = list
      .getByRole('listitem')
      .filter({ hasText: '归航' })
      .filter({ hasNotText: '小径' });
    const undo = child.getByRole('button', { name: '撤销分轨' });
    await undo.click();
    expect(await answerConfirmation(page, '取消')).toContain('原长母带');
    await expect(undo).toBeVisible();
    await undo.click();
    await answerConfirmation(page, '确认');
    await expect(list.getByRole('listitem')).toHaveCount(1);
    await expect(list.getByRole('button', { name: splitTitle })).toBeVisible();
    await expect(list.getByText(title)).toBeVisible();
  } finally {
    await page.request.delete('/api/v1/libraries/' + library, { headers });
    await rm(source, { recursive: true, force: true });
  }
});

test('手动分段与分析失败重试，关窗释放试听，取消重新分析保留草稿', async ({ page }, info) => {
  await login(page);
  const open = page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true });
  await open.click();
  await page.route(
    '**/manage/tracks/*/split/analyze',
    (r) => r.fulfill({ status: 409, json: { detail: 'split_analysis_failed' } }),
    { times: 1 },
  );
  await page.getByRole('button', { name: splitTitle }).click();
  const dialog = page.getByRole('dialog', { name: splitTitle });
  await expect(dialog.getByRole('alert')).toContainText('音频分析失败');
  await dialog.getByRole('button', { name: '重新分析' }).click();
  await dialog.getByRole('button', { name: '平分第 1 段' }).click();
  await expect(dialog.getByRole('listitem')).toHaveCount(2);
  await dialog.getByRole('button', { name: '重新分析' }).click();
  await answerConfirmation(page, '取消');
  await expect(dialog.getByRole('listitem')).toHaveCount(2);
  await dialog.getByRole('tab', { name: '顺延曲号 09, 10' }).click();
  await dialog.getByRole('button', { name: '生成独立分轨' }).click();
  await expect(dialog.getByRole('alert')).toContainText('后续曲号已被占用');
  await page.setViewportSize({ width: 390, height: 560 });
  const body = dialog.locator('.ws-modal-body');
  await body.hover();
  await page.mouse.wheel(0, 650);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
  await expect(dialog.getByRole('heading')).toBeInViewport({ ratio: 1 });
  await expect(dialog.getByRole('button', { name: '生成独立分轨' })).toBeInViewport({ ratio: 1 });
  await page.mouse.wheel(0, -650);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBe(0);
  await page.setViewportSize({ width: 390, height: 844 });
  await captureThemes(page, dialog, info, 'split-manual-390');
  await dialog
    .getByRole('button', { name: /试听切点/ })
    .first()
    .click();
  const sample = await dialog.locator('audio').elementHandle();
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  expect(
    await sample!.evaluate(
      (a: HTMLAudioElement) => a.paused && !a.hasAttribute('src') && !a.isConnected,
    ),
  ).toBe(true);
  await expect(open).toBeFocused();
});

test('本地编辑者与网盘管理员都不能从歌曲菜单发起分轨', async ({ page }) => {
  await login(page);
  for (const role of ['editor', 'manager']) {
    await page.route('**/api/v1/sharing', async (route) => {
      const response = await route.fetch();
      const sharing = await response.json();
      for (const space of sharing.spaces) {
        if (space.kind === 'music') {
          space.role = role;
          space.storage_backend = role === 'manager' ? 'gdrive' : 'local';
        }
      }
      await route.fulfill({ response, json: sharing });
    });
    await page.reload();
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
    await expect(page.getByRole('button', { name: '编辑歌曲信息', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: splitTitle })).toHaveCount(0);
    await page.unroute('**/api/v1/sharing');
  }
});
