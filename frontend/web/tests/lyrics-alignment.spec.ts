import { expect } from '@playwright/test';
import { chooseOption, audio, captureThemes, login, test } from './helpers';

test('临时歌词校准可重新调度、试听、明确应用和恢复', async ({ page }, info) => {
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const tracks = await (await page.request.get('/api/v1/tracks')).json();
  const track = tracks.items.find((row: { title: string }) => row.title === '晴天测试曲');
  const path = `/api/v1/manage/tracks/${track.id}/lyrics`;
  const read = async () => (await page.request.get(path)).json();
  const before = await read();
  const workers = '/api/v1/podcasts/transcription-workers';
  const jobs = '/api/v1/podcasts/transcription-jobs';
  const { worker, token } = await (
    await page.request.post(workers, { headers, data: { name: '合成歌词测试节点' } })
  ).json();
  const workerHeaders = { Authorization: `Bearer ${token}`, 'X-WildString-Worker-Protocol': '1' };
  const claim = () =>
    page.request.post(`${jobs}/claim`, {
      headers: workerHeaders,
      data: {
        worker_name: worker.name,
        capabilities: { job_types: ['lyrics_align'], after_chunk: true },
      },
    });
  try {
    await expect(
      await page.request.put(`${workers}/${worker.id}/libraries`, {
        headers,
        data: { library_ids: [track.library_id] },
      }),
    ).toBeOK();
    expect((await claim()).status()).toBe(204);
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
    await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
    await dialog.getByRole('button', { name: '歌词', exact: true }).click();
    const field = dialog.getByLabel('歌词内容', { exact: true });
    await field.fill('作词：测试\n雨落\n雨落');
    await dialog.getByRole('button', { name: '生成逐字时间' }).click();
    const panel = dialog.getByRole('region', { name: '歌词时间校准' });
    const mode = panel.getByRole('combobox', { name: '执行时机' });
    await expect(mode).toHaveAttribute('data-value', 'after_episode');
    await chooseOption(mode, 'after_chunk');
    await panel.getByRole('button', { name: '开始校准' }).click();
    await expect(panel.getByText('等待校准', { exact: true })).toBeVisible();
    await chooseOption(mode, 'dedicated');
    await captureThemes(page, panel, info, 'lyrics-schedule', { viewport: true });
    const rescheduled = page.waitForResponse(
      (r) => r.url().endsWith('/schedule') && r.request().method() === 'PATCH',
    );
    await panel.getByRole('button', { name: '更改调度' }).click();
    expect((await rescheduled).status()).toBe(200);
    const claimed = await claim();
    expect(claimed.status()).toBe(200);
    const job = await claimed.json();
    expect(job.lyrics_text).toBe('雨落\n雨落');
    expect(new Set(job.lyrics_line_ids).size).toBe(2);
    const lines = [100, 400].map((time_ms) => ({
      time_ms,
      end_ms: time_ms + 200,
      text: '雨落',
      words: [
        { text: '雨', start_ms: time_ms, end_ms: time_ms + 100 },
        { text: '落', start_ms: time_ms + 100, end_ms: time_ms + 200 },
      ],
    }));
    const completion = await page.request.post(`${jobs}/${job.job_id}/complete`, {
      headers: { ...workerHeaders, 'Idempotency-Key': `${job.job_id}:complete:lyrics` },
      data: {
        protocol_version: 1,
        job_type: 'lyrics_align',
        worker_name: worker.name,
        lyrics_result: {
          bundle: { kind: 'synced', lines },
          line_diagnostics: job.lyrics_line_ids.map((line_id: string, i: number) => ({
            line_id,
            confidence: i === 0 ? 0.95 : 0.1,
            low_confidence: i === 1,
          })),
        },
      },
    });
    await expect(completion).toBeOK();
    await expect(panel.getByText('低可信度 10%')).toBeVisible({ timeout: 10000 });
    expect((await read()).version).toBe(before.version);
    await expect(panel.locator('del').last()).toHaveText(before.effective.lines.at(-1).text);
    await panel.locator('summary').first().click();
    for (const width of [1360, 1024]) {
      await page.setViewportSize({ width, height: width === 1360 ? 900 : 768 });
      await captureThemes(page, panel, info, `lyrics-alignment-${width}`, { viewport: true });
    }
    await panel.getByRole('button', { name: '试听', exact: true }).last().click();
    await expect.poll(async () => (await audio(page)).source).toContain(track.id);
    await panel.getByRole('button', { name: '应用逐行对齐' }).click();
    await expect(field).toHaveValue(/\[00:00.400\]雨落/);
    const applied = await read();
    expect(applied.effective.lines[1].words).toHaveLength(2);
    await dialog.getByRole('button', { name: '历史版本' }).click();
    page.once('dialog', (prompt) => prompt.accept());
    await dialog.getByRole('button', { name: '恢复到修改前' }).click();
    await expect(field).toHaveValue(before.text);
    expect((await read()).effective).toEqual(before.effective);
  } finally {
    await page.request.delete(`${workers}/${worker.id}`, { headers });
    const latest = await read();
    if (latest.override !== before.override) {
      await page.request.put(path, {
        headers,
        data: { version: latest.version, file_version: latest.file_version, text: before.override },
      });
    }
  }
});

test('没有歌词节点时可预览整体平移，保留原版或确认后从历史恢复', async ({ page }, info) => {
  await login(page);
  const tracks = await (await page.request.get('/api/v1/tracks')).json();
  const track = tracks.items.find((row: { title: string }) => row.title === '晴天测试曲');
  const path = `/api/v1/manage/tracks/${track.id}/lyrics`;
  const read = async () => (await page.request.get(path)).json();
  const before = await read();
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
  await dialog.getByRole('button', { name: '歌词', exact: true }).click();
  const start = dialog.getByRole('button', { name: '校准时间', exact: true });
  await expect(start).toBeVisible();
  await captureThemes(page, dialog, info, 'lyrics-entry', { viewport: true });
  await start.click();
  const panel = dialog.getByRole('region', { name: '歌词时间校准' });
  await expect(panel.getByText(/没有可用的歌词节点/)).toBeVisible();
  const offset = panel.getByLabel('平移毫秒数（正值延后）');
  await offset.fill('-1000');
  await panel.getByRole('button', { name: '预览整体平移' }).click();
  await expect(panel.getByRole('alert')).toContainText('歌曲开头');
  await expect(panel.getByRole('button', { name: '重新检查' })).toHaveCount(1);
  await captureThemes(page, panel, info, 'lyrics-negative', { viewport: true });
  await offset.fill('200');
  await panel.getByRole('button', { name: '预览整体平移' }).click();
  await expect(panel.getByRole('button', { name: '应用整体平移' })).toBeVisible();
  await panel.getByRole('button', { name: '保持原样' }).click();
  expect((await read()).version).toBe(before.version);
  await start.click();
  await offset.fill('200');
  await panel.getByRole('button', { name: '预览整体平移' }).click();
  await panel.getByRole('button', { name: '应用整体平移' }).click();
  await expect(dialog.getByLabel('歌词内容', { exact: true })).toHaveValue(/\[00:00.200\]/);
  await dialog.getByRole('button', { name: '历史版本' }).click();
  page.once('dialog', (prompt) => prompt.accept());
  await dialog.getByRole('button', { name: '恢复到修改前' }).click();
  await expect(dialog.getByLabel('歌词内容', { exact: true })).toHaveValue(before.text);
  expect((await read()).effective).toEqual(before.effective);
});
