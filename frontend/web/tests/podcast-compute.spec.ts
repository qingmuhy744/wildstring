import { expect } from '@playwright/test';
import { captureThemes, login, podcastCatalog, manageTab, leaveSettings, test } from './helpers';
test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', 'Requires the isolated podcast fixture.');

test('节点单独授权曲库，节目页暂停、恢复与取消批量任务', async ({ page }, info) => {
  await login(page);
  const workers = '/api/v1/podcasts/transcription-workers';
  const headers = { 'X-Wildstring-Client': 'web' };
  const { worker } = await (
    await page.request.post(workers, { headers, data: { name: '测试工作站' } })
  ).json();
  try {
    const created = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name: '章节测试书库' },
    });
    expect(created.ok()).toBe(true);
    await manageTab(page, '算力节点');
    const row = page.getByTestId('transcription-worker-row-测试工作站');
    await row.getByRole('button', { name: /测试工作站/ }).click();
    const music = row.locator('details').filter({ hasText: '歌词校准' });
    const books = row.locator('details').filter({ hasText: '有声书转写' });
    await music.locator('summary').click();
    const grant = music.getByRole('checkbox').first();
    await expect(grant).not.toBeChecked();
    await grant.check();
    await music.getByRole('button', { name: '保存授权' }).click();
    await expect(music.locator('summary')).toContainText('已授权 1 个曲库');
    await books.locator('summary').click();
    await expect(books.locator('summary')).toContainText('语义搜索');
    await expect(books).toContainText('处理个人笔记还需本人授权');
    await books.getByRole('checkbox', { name: '章节测试书库' }).check();
    await books.getByRole('button', { name: '保存授权' }).click();
    await expect(books.locator('summary')).toContainText('已授权 1 个书库');
    for (const width of [1360, 870]) {
      await page.setViewportSize({ width, height: 860 });
      await captureThemes(page, row, info, 'grant-' + width);
    }
    await grant.uncheck();
    await music.getByRole('button', { name: '保存授权' }).click();
    await expect(music.locator('summary')).toContainText('已授权 0 个曲库');
    await expect(books.getByRole('checkbox', { name: '章节测试书库' })).toBeChecked();
    await leaveSettings(page);
    await podcastCatalog(page);
    await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    const toggle = page.getByRole('button', { name: '转写任务', exact: true });
    const panel = page.getByRole('region', { name: '转写任务' });
    await page.route(
      '**/api/v1/compute/batches?*',
      (route) => route.fulfill({ status: 403, json: { detail: 'transcription_forbidden' } }),
      { times: 1 },
    );
    await toggle.click();
    await expect(panel.getByRole('alert')).toBeVisible();
    await page.route(
      '**/api/v1/compute/batches?*',
      (route) => route.fulfill({ json: { batches: [] } }),
      { times: 1 },
    );
    await panel.getByRole('button', { name: '重试' }).click();
    await expect(panel).toContainText('暂无批量任务');
    await toggle.click();
    const response = await page.request.post('/api/v1/podcasts/radio-test/transcription-batch', {
      headers,
      data: { episode_ids: ['radio-3', 'radio-4', 'radio-5'] },
    });
    expect(response.ok()).toBeTruthy();
    const { queued, batch_id } = await response.json();
    expect(queued).toBeGreaterThan(0);
    await toggle.click();
    const item = panel.getByRole('article').first();
    await item.getByRole('button', { name: '暂停派发' }).click();
    await expect(item.getByRole('button', { name: '继续派发' })).toBeVisible();
    for (const width of [870, 1360]) {
      await page.setViewportSize({ width, height: 860 });
      await captureThemes(page, panel, info, 'queue-' + width);
    }
    await item.getByRole('button', { name: '继续派发' }).click();
    await expect(item.getByRole('button', { name: '暂停派发' })).toBeVisible();
    await item.getByRole('button', { name: '取消等待项' }).click();
    await item.getByRole('button', { name: '确认取消' }).click();
    await expect(item).toContainText(queued + ' 集已取消');
    expect(
      (await (await page.request.get('/api/v1/compute/batches/' + batch_id)).json()).cancelled,
    ).toEqual(queued);
  } finally {
    await page.request.delete(workers + '/' + worker.id, { headers });
  }
});

test('节点负载按任务展示，刷新保持草稿，失权清空数据', async ({ page }, info) => {
  await login(page);
  const endpoint = '/api/v1/podcasts/transcription-workers';
  let utilization = 0;
  let interactive = true;
  let scenario = 'normal';
  const sampleTime = new Date().toISOString();
  const base = {
    token_prefix: 'wstw_fixture',
    created_at: sampleTime,
    last_seen_at: sampleTime,
    protocol_version: 1,
    library_ids: [],
    online: true,
    capabilities: { job_types: ['transcribe'], device: 'MPS' },
    jobs: [],
    telemetry: null,
    sampled_at: sampleTime,
    recent: { count: 0, speed: null },
  };
  const task = {
    job_type: 'lyrics_align',
    stage: 'aligning',
    role: 'active',
    title: '深夜电台',
    total_chunks: 0,
    progress_chunk: 0,
  };
  const build = () => ({
    libraries: [{ id: 'lib-1', name: '默认音乐库' }],
    queue: {
      transcribe: 617,
      audiobook: 13,
      voiceprint_only: 2,
      lyrics_align: 1,
      text_embed: 38,
      prefetched: 1,
      retry: 1,
      expired: 0,
      paused: 0,
    },
    workers: [
      {
        ...base,
        name: '工作站',
        id: 'a',
        capabilities: {
          device: 'cuda:0',
          dtype: 'bfloat16',
          engines: ['moss-hf'],
          job_types: ['transcribe', 'audiobook', 'lyrics_align'],
        },
        telemetry: {
          version: '0.1.0',
          models_loaded: true,
          gpu: {
            name: 'GeForce RTX 5060 Laptop',
            total_mib: 8151,
            used_mib: 4850,
            utilization_pct: utilization,
            temperature_c: 62,
            allocated_mib: 3300,
          },
          tuning: {
            mode: 'bounded',
            source: 'file',
            preference: 'auto',
            strategy: interactive ? 'interactive' : 'batch',
            vocal_cache_enabled: interactive,
            prefetch: true,
            idle_unload_sec: 120,
            chunk_target_sec: interactive ? 180 : 360,
            vram_limit_mib: 6200,
            wait_limit_sec: interactive ? 60 : 150,
          },
        },
        jobs: [
          task,
          {
            ...task,
            title: '原集 · 关于城市和音乐的长谈'.repeat(3),
            job_type: 'transcribe',
            role: 'suspended',
            progress_chunk: 7,
            total_chunks: 12,
          },
          { ...task, title: '下一集', role: 'prefetched', job_type: 'transcribe' },
        ],
        recent: {
          count: 10,
          speed: 8.4,
          elapsed_sec: 400,
          stages: { download: 36, inference: 312, voiceprint: 40, upload: 12 },
        },
      },
      {
        ...base,
        name: '书房 Mac',
        id: 'b',
        telemetry: { models_loaded: false },
        recent: { count: 3, speed: 3.2 },
      },
      {
        ...base,
        name: '文本节点',
        id: 'embed',
        capabilities: {
          job_types: ['text_embed'],
          text_embed: true,
          embedding_model: 'Qwen/Qwen3-Embedding-0.6B',
          embedding_dim: 1024,
          engines: [],
        },
        jobs: [
          {
            job_type: 'text_embed',
            stage: 'embedding',
            role: 'active',
            title: null,
            total_chunks: 3,
            progress_chunk: 1,
          },
        ],
      },
      {
        ...base,
        name: '家庭工作站'.repeat(9),
        id: 'c',
        protocol_version: 2,
        last_seen_at: null,
        online: false,
        capabilities: {},
      },
    ],
  });
  let release!: () => void;
  const hold = new Promise<void>((ok) => {
    release = ok;
  });
  await page.route('**' + endpoint, async (route) => {
    await hold;
    if (scenario === 'error' || scenario === 'denied')
      return route.fulfill({
        status: scenario === 'error' ? 503 : 403,
        headers: { 'X-Wildstring-Trace-Id': 'trace-worker-failed' },
        json: { detail: 'worker_unavailable' },
      });
    if (scenario === 'empty')
      return route.fulfill({
        json: {
          ...build(),
          workers: [],
          queue: {
            transcribe: 0,
            audiobook: 0,
            voiceprint_only: 0,
            lyrics_align: 0,
            text_embed: 0,
            prefetched: 0,
            retry: 0,
            expired: 0,
            paused: 0,
          },
        },
      });
    return route.fulfill({ json: build() });
  });
  await manageTab(page, '算力节点');
  const monitor = page.getByTestId('transcription-workers-settings');
  const row = page.getByTestId('transcription-worker-row-工作站');
  const refresh = monitor.getByRole('button', { name: '刷新节点状态' });
  await expect(monitor.getByRole('status')).toBeVisible();
  release();
  await expect(row).toContainText('GPU 0%');
  await expect(monitor).toContainText('暂无硬件采样');
  await expect(monitor).toContainText('尚未连接');
  await expect(monitor).toContainText('617');
  await expect(monitor.getByText('等待生成向量').locator('..').locator('dd')).toHaveText('38');
  const embedding = monitor.getByTestId('transcription-worker-row-文本节点');
  const job = embedding.getByRole('button', { name: /文本节点/ });
  await expect(job).toContainText('文本向量 · 编码中');
  await expect(job).toContainText('已完成 1 / 3 批');
  await job.click();
  await expect(embedding.getByText('Qwen/Qwen3-Embedding-0.6B · 1024 维')).toBeVisible();
  await expect(embedding.locator('.worker-lease')).toContainText('文本向量');
  await job.click();
  const mismatched = monitor.getByRole('button', { name: /家庭工作站/ });
  await mismatched.click();
  await expect(monitor.getByText(/节点协议不匹配/)).toBeVisible();
  await mismatched.click();
  await row.getByRole('button', { name: /工作站/ }).click();
  await expect(row).toContainText('7 / 12');
  await expect(row.locator('.worker-detail')).toContainText('8.4×');
  await expect(row).toContainText('自动并设上限');
  const metric = (name: string) => row.getByText(name, { exact: true }).locator('..').locator('dd');
  await expect(metric('策略偏好')).toHaveText('自动选择');
  await expect(metric('生效策略')).toHaveText('交互优先');
  await expect(metric('目标分片')).toHaveText('3:00');
  await expect(metric('人声缓存')).toHaveText('开启');
  await expect(metric('单曲等待目标')).toHaveText('1:00');
  for (const width of [1360, 870]) {
    await page.setViewportSize({ width, height: 920 });
    await captureThemes(page, monitor, info, 'node-load-' + width, { viewport: true });
    await metric('生效策略').scrollIntoViewIfNeeded();
    await captureThemes(
      page,
      row.locator('.worker-detail-grid > div').last(),
      info,
      'node-tuning-' + width,
    );
    await row.getByRole('button', { name: '吊销', exact: true }).scrollIntoViewIfNeeded();
    await expect(row.getByRole('button', { name: '吊销', exact: true })).toBeInViewport();
    await captureThemes(page, row.locator('.worker-admin'), info, 'node-admin-' + width, {
      viewport: true,
    });
  }
  await row.locator('summary').click();
  const grant = row.getByRole('checkbox');
  await grant.check();
  await monitor.getByLabel('节点名称').fill('第二台');
  utilization = 81;
  interactive = false;
  await refresh.click();
  await expect(row).toContainText('GPU 81%');
  await expect(metric('生效策略')).toHaveText('批量优先');
  await expect(metric('目标分片')).toHaveText('6:00');
  await expect(metric('人声缓存')).toHaveText('关闭');
  await expect(grant).toBeChecked();
  await expect(monitor.getByLabel('节点名称')).toHaveValue('第二台');
  scenario = 'error';
  await refresh.click();
  await expect(monitor.getByRole('alert')).toContainText('刷新失败');
  const alert = monitor.getByRole('alert');
  await expect(alert.getByRole('button', { name: '复制诊断编号' })).toBeVisible();
  await expect(alert).not.toContainText('trace-worker-failed');
  await captureThemes(page, alert, info, 'worker-error');
  scenario = 'denied';
  await monitor.getByRole('button', { name: '重试' }).click();
  await expect(monitor.getByRole('alert')).toContainText('仅实例所有者');
  await expect(row).toHaveCount(0);
  await expect(alert.getByRole('button')).toHaveCount(0);
  await expect(alert).not.toContainText('trace-worker-failed');
  await captureThemes(page, alert, info, 'worker-denied');
  scenario = 'empty';
  await refresh.click();
  await expect(monitor).toContainText('尚未创建算力节点');
});
