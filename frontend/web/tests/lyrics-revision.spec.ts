import { expect, type Page } from '@playwright/test';
import { captureThemes, login, personalSettings, test } from './helpers';

test('歌词审阅需单独授权，核对逐行修订后才应用，可在站内撤销', async ({ page }, info) => {
  await login(page);
  await personalSettings(page, 'assistant');
  await page.getByRole('button', { name: 'MCP 工具凭据', exact: true }).click();
  const permission = page.getByRole('checkbox', { name: '审阅歌词正文' });
  await expect(permission).not.toBeChecked();
  await permission.check();
  await expect(page.getByText(/外部客户端可读取已授权曲库/)).toBeVisible();
  await captureThemes(
    page,
    permission.locator('xpath=ancestor::fieldset'),
    info,
    'lyrics-permission',
  );

  const { id, lyrics, original, line, after } = await openDraft(page);
  const preview = page.getByRole('region', { name: '歌词文字修订' });
  await expect(preview.getByRole('cell', { name: line.text, exact: true })).toBeVisible();
  await expect(preview).toContainText(after);
  await expect(page.getByRole('button', { name: '修订并重新对齐' })).toBeVisible();
  await captureThemes(page, preview.locator('xpath=ancestor::article'), info, 'lyrics-review');
  await page.setViewportSize({ width: 980, height: 800 });
  await captureThemes(
    page,
    preview.locator('xpath=ancestor::article'),
    info,
    'lyrics-review-narrow',
  );
  expect(await lyrics()).toEqual(original);
  await page.getByRole('button', { name: '仅改词并应用' }).click();
  await expect.poll(async () => (await lyrics())[line.index].text).toBe(after);
  await page.goto(`/#agent/drafts/${id}`);
  await page.reload();
  await page.getByRole('button', { name: '撤销此变更', exact: true }).click();
  await page.getByRole('button', { name: '确认撤销', exact: true }).click();
  await expect.poll(lyrics).toEqual(original);
});

async function openDraft(page: Page) {
  const headers = { 'X-Wildstring-Client': 'web' };
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  const track_id = tracks.find((track: { title: string }) => track.title === '夜晚测试曲').id;
  const lyrics = async () =>
    (await (await page.request.get(`/api/v1/tracks/${track_id}/lyrics`)).json()).lines;
  const original = await lyrics();
  const review = await page.request.post('/api/v1/agent/tools/get_lyrics_for_review', {
    headers,
    data: { track_id },
  });
  expect(review.ok()).toBeTruthy();
  const { version, file_version, source_digest, items } = (await review.json()).result;
  const line = items.find((item: { sung: boolean }) => item.sung);
  const after = line.text + '修订';
  const draft = await page.request.post('/api/v1/agent/drafts', {
    headers,
    data: {
      kind: 'lyrics_revision',
      title: '核对《夜晚测试曲》第一句',
      payload: {
        track_id,
        version,
        file_version,
        source_digest,
        patches: [
          { line_id: line.line_id, before: line.text, after, reason: '与原唱核对后补全句尾' },
        ],
      },
      evidence: [{ source: '合成样本', summary: '逐行核对歌词' }],
    },
  });
  expect(draft.ok()).toBeTruthy();
  const { id } = await draft.json();
  await page.goto(`/#agent/drafts/${id}`);
  await page.reload();
  return { id, lyrics, original, line, after, items, headers };
}

test('批准修订后只对草稿计算，确认时间候选一次生效', async ({ page }, info) => {
  await login(page);
  const { id, lyrics, original, line, after, items, headers } = await openDraft(page);
  const workers = '/api/v1/podcasts/transcription-workers';
  const jobs = '/api/v1/podcasts/transcription-jobs';
  const { worker, token } = await (
    await page.request.post(workers, { headers, data: { name: 'lyric-review-test' } })
  ).json();
  const library = (await (await page.request.get('/api/v1/libraries')).json())[0];
  const grant = await page.request.put(`${workers}/${worker.id}/libraries`, {
    headers,
    data: { library_ids: [library.id] },
  });
  expect(grant.ok()).toBeTruthy();
  const workerHeaders = { Authorization: `Bearer ${token}`, 'X-WildString-Worker-Protocol': '1' };
  const claim = () =>
    page.request.post(`${jobs}/claim`, {
      headers: workerHeaders,
      data: { capabilities: { job_types: ['lyrics_align'] } },
    });
  expect((await claim()).status()).toBe(204);
  await page.getByRole('button', { name: '修订并重新对齐' }).click();
  const pane = page.getByRole('region', { name: '歌词时间校准' });
  await expect(pane).toBeVisible();
  await expect(page.getByRole('button', { name: '仅改词并应用' })).toHaveCount(0);
  await pane.getByRole('button', { name: '开始校准' }).click();
  await expect(pane.getByRole('button', { name: '取消任务' })).toBeVisible();
  const claimed = await (await claim()).json();
  expect(claimed.lyrics_text).toContain(after);
  const lines = items
    .filter((item: { sung: boolean }) => item.sung)
    .map((item: { line_id: string; text: string; time_ms: number }) => ({
      time_ms: item.time_ms + 150,
      end_ms: item.time_ms + 500,
      text: item.line_id === line.line_id ? after : item.text,
    }));
  const completed = await page.request.post(`${jobs}/${claimed.job_id}/complete`, {
    headers: workerHeaders,
    data: {
      job_type: 'lyrics_align',
      lyrics_result: {
        bundle: { kind: 'synced', lines },
        line_diagnostics: claimed.lyrics_line_ids.map((line_id: string) => ({
          line_id,
          confidence: 0.92,
          low_confidence: false,
        })),
      },
    },
  });
  expect(completed.ok()).toBeTruthy();
  const apply = pane.getByRole('button', { name: '应用逐行对齐' });
  await expect(apply).toBeVisible({ timeout: 10000 });
  await captureThemes(page, pane, info, 'lyrics-review-alignment');
  expect(await lyrics()).toEqual(original);
  await apply.click();
  await expect
    .poll(async () => (await lyrics())[line.index])
    .toMatchObject({ text: after, time_ms: line.time_ms + 150 });
  await page.goto(`/#agent/drafts/${id}`);
  await page.reload();
  await page.getByRole('button', { name: '撤销此变更', exact: true }).click();
  await page.getByRole('button', { name: '确认撤销', exact: true }).click();
  await expect.poll(lyrics).toEqual(original);
  await page.request.delete(`${workers}/${worker.id}`, { headers });
});
