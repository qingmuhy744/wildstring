import { expect } from '@playwright/test';
import { readFile } from 'node:fs/promises';
import {
  captureThemes,
  grantRole,
  section,
  audio,
  login,
  podcastCatalog,
  simulateClipboardFallback,
  test,
} from './helpers';

test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', 'Requires the isolated podcast fixture.');

test('节目详情可展开简介、分享链接并优先续听最近未听完的单集', async ({ page }) => {
  const errors = await simulateClipboardFallback(page);
  let resume = false;
  await page.route('**/api/v1/podcasts/radio-test/episodes?*', async (route) => {
    const response = await route.fetch();
    const detail = await response.json();
    detail.podcast.description = '每周午后，和来自不同城市的朋友聊聊声音与生活。'.repeat(12);
    for (const episode of detail.episodes) {
      episode.completed = false;
      episode.position_seconds = 0;
      episode.last_listened_at = null;
    }
    const [latest, older, recent] = detail.episodes;
    latest.pub_date = '2028-03-11T07:00:00Z';
    if (resume) {
      latest.completed = true;
      latest.last_listened_at = '2028-03-14T07:00:00Z';
      older.position_seconds = 9;
      recent.position_seconds = 3;
      recent.last_listened_at = '2028-03-13T07:00:00Z';
    }
    detail.resume_episode = resume ? recent : latest;
    await route.fulfill({ response, json: detail });
  });
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const header = page.locator('.podcast-meta-card');
  await expect(header.getByRole('button', { name: '播放最新一集' })).toHaveAttribute(
    'title',
    /第 6 集/,
  );
  await expect(page.locator('.ep-date').first()).toHaveText('2028年3月11日');
  await header.getByRole('button', { name: '展开简介' }).click();
  await header.getByRole('button', { name: '收起简介' }).click();
  await header.getByRole('button', { name: '午后广播测试的更多操作' }).click();
  await expect(page.getByRole('menuitem', { name: '取消关注' })).toBeVisible();
  await page.getByRole('menuitem', { name: '分享节目' }).click();
  const link = new URL('/?view=podcasts&show=radio-test', page.url()).href;
  await expect(page.locator('html')).toHaveAttribute('data-copied-text', link);
  resume = true;
  await page.goto(link);
  const play = header.getByRole('button', { name: '继续收听' });
  await expect(play).toHaveAttribute('title', /第 4 集/);
  await play.click();
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-4/stream');
  expect(errors).toEqual([]);
});

test('单集详情可阅读长标题、下载原音频，关闭后返回原入口', async ({ page }, info) => {
  const title = '从一段声音开始：聊聊那些陪伴我们走过漫长旅途的故事，以及下一次出发的方向';
  await page.route('**/api/v1/podcasts/radio-test/episodes?*', async (route) => {
    const response = await route.fetch();
    const detail = await response.json();
    detail.episodes[0].title = title;
    detail.episodes[0].pub_date = 'Mon, 25 Aug 2025 12:00:00 GMT';
    await route.fulfill({ response, json: detail });
  });
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const trigger = page.getByRole('button', { name: title, exact: true });
  await trigger.hover();
  await page.mouse.down();
  await expect(trigger).toHaveCSS('background-color', 'rgba(0, 0, 0, 0)');
  await page.mouse.up();
  const dialog = page.getByRole('dialog', { name: title });
  await expect(dialog).toBeVisible();
  await expect(dialog).toContainText('2025年8月25日发布');
  await expect(dialog).toContainText('时长 0:25');
  await dialog.getByRole('button', { name: '关闭详情' }).focus();
  await page.keyboard.press('Tab');
  const description = dialog.getByRole('region', { name: '本集简介' });
  await expect(description).toBeFocused();
  await expect(description).toHaveCSS('outline-offset', '2px');
  await expect(dialog.getByRole('link', { name: '下载 MP3' })).toBeVisible();
  const save = dialog.getByRole('button', { name: '保存到服务器', exact: true });
  await save.click();
  await expect(dialog.getByRole('button', { name: '取消个人保存', exact: true })).toBeVisible();
  await dialog.getByRole('button', { name: '取消个人保存', exact: true }).click();
  for (const width of [320, 393, 820, 1360]) {
    await page.setViewportSize({ width, height: 900 });
    for (const theme of ['light', 'dark']) {
      await page.evaluate((value) => {
        localStorage.setItem('wildstring-theme', value);
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
      }, theme);
      const box = await dialog.boundingBox();
      expect(box!.x).toBeGreaterThanOrEqual(0);
      expect(box!.x + box!.width).toBeLessThanOrEqual(width);
      await expect(dialog.getByRole('button', { name: '关闭详情' })).toBeInViewport();
      await expect(dialog.getByRole('button', { name: '播放单集', exact: true })).toBeInViewport();
      const overflow = await dialog.evaluate(
        (element) => element.scrollWidth - element.clientWidth,
      );
      expect(overflow).toBeLessThanOrEqual(1);
      if (info.project.name === 'desktop' && [393, 820, 1360].includes(width))
        await page.screenshot({ path: `../../artifacts/podcast-episode-${width}-${theme}.png` });
    }
  }
  const pending = page.waitForEvent('download');
  await dialog.getByRole('link', { name: '下载 MP3' }).click();
  const download = await pending;
  expect(download.suggestedFilename()).toBe('第 6 集：给午后的一封声音来信.mp3');
  expect(await download.failure()).toBeNull();
  const file = await readFile((await download.path())!);
  expect(file).toEqual(
    await readFile(new URL('../../../tests/fixtures/audio/playback.mp3', import.meta.url)),
  );
  await expect(dialog).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(trigger).toBeFocused();
});

test('单集列表与详情可以预生成逐字稿，关闭保留任务，不播放也不记收听', async ({ page }) => {
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const workers = '/api/v1/podcasts/transcription-workers';
  const created = await page.request.post(workers, {
    headers,
    data: { name: 'episode-preview-test' },
  });
  expect(created.ok()).toBeTruthy();
  const { worker } = await created.json();
  const episode = '/api/v1/podcasts/episodes/radio-2';
  const calls: string[] = [];
  page.on('request', (request) => {
    const path = new URL(request.url()).pathname;
    if (
      path.startsWith('/api/v1/podcasts/episodes/') &&
      (path.endsWith('/transcript') ||
        path.endsWith('/transcribe') ||
        path.endsWith('/stream') ||
        (path.endsWith('/progress') && request.method() !== 'GET'))
    )
      calls.push(request.method() + ' ' + path);
  });
  try {
    await podcastCatalog(page);
    await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    const row = page.locator('.podcast-episode-row').filter({ hasText: '第 2 集' }).first();
    const trigger = row.getByRole('button', { name: '逐字稿', exact: true });
    await expect(trigger).toBeVisible();
    expect(calls).toEqual([]);
    await trigger.click();
    const dialog = page.getByRole('dialog', { name: /第 2 集/ });
    const generate = dialog.getByRole('button', { name: '生成逐字稿' });
    await expect(generate).toBeVisible();
    expect(calls).toEqual(['GET ' + episode + '/transcript']);
    await generate.click();
    await expect(dialog.getByRole('status')).toContainText('已加入转写队列');
    await page.keyboard.press('Escape');
    await expect(trigger).toBeFocused();
    await row
      .getByRole('button', { name: /第 2 集：/ })
      .first()
      .click();
    await dialog.getByRole('button', { name: '逐字稿', exact: true }).click();
    await dialog.getByRole('button', { name: '取消转写' }).click();
    await expect(generate).toBeVisible();
    expect(calls.filter((c) => !c.endsWith('/transcript'))).toEqual([
      'POST ' + episode + '/transcribe',
      'DELETE ' + episode + '/transcribe',
    ]);
    expect((await audio(page)).source).toBe('');
  } finally {
    await page.request.delete(workers + '/' + worker.id, { headers });
  }
});

test('预览逐字稿不影响正在播放的内容，加载失败可重试，只读账号可读已有结果', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const rows = page.locator('.podcast-episode-row');
  await rows.nth(1).locator('.episode-play-btn').click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  const before = await audio(page);
  const path = '**/api/v1/podcasts/episodes/radio-6/transcript';
  const data = {
    episode_id: 'radio-6',
    status: 'none',
    can_transcribe: false,
    transcription_available: true,
    transcription_online: true,
    job: null,
    transcript: null,
  };
  await page.route(path, (route) =>
    route.fulfill({
      json: {
        ...data,
        status: 'ready',
        transcript: {
          segments: [{ speaker: '嘉宾', start: 1, end: 3, text: '一段可直接阅读的文字' }],
        },
      },
    }),
  );
  await page.route(
    path,
    (route) => route.fulfill({ status: 503, json: { detail: 'unavailable' } }),
    { times: 1 },
  );
  await page.route(path, (route) => route.fulfill({ json: data }), { times: 1 });
  const trigger = rows.first().getByRole('button', { name: '逐字稿', exact: true });
  const dialog = page.getByRole('dialog', { name: /第 6 集/ });
  await trigger.click();
  await expect(dialog.getByRole('status')).toContainText('请联系节目管理员');
  await expect(dialog.getByRole('button', { name: '生成逐字稿' })).toHaveCount(0);
  await page.keyboard.press('Escape');
  await trigger.click();
  await expect(dialog.getByRole('alert')).toContainText('暂时无法读取');
  await dialog.getByRole('button', { name: '重试' }).click();
  await expect(dialog).toContainText('一段可直接阅读的文字');
  await expect(dialog.getByText('嘉宾')).toBeVisible();
  await expect(dialog.getByText('0:01', { exact: true })).toBeVisible();
  await page.keyboard.press('Escape');
  const after = await audio(page);
  expect(after.source).toBe(before.source);
  expect(after.paused).toBe(false);
  expect(after.time).toBeGreaterThan(before.time);
});

test('单集多选沿用筛选，按列表顺序转写，失败时保留选择，不影响播放', async ({ page }) => {
  await login(page);
  const calls: string[][] = [];
  const unexpected: string[] = [];
  const previews: string[][] = [];
  const queries: URLSearchParams[] = [];
  page.on('request', (request) => {
    const path = new URL(request.url()).pathname;
    if (
      path.includes('/podcasts/episodes/') &&
      (path.endsWith('/stream') ||
        path.endsWith('/transcript') ||
        (path.endsWith('/progress') && request.method() !== 'GET'))
    )
      unexpected.push(path);
    if (path.endsWith('/episode-selection')) queries.push(new URL(request.url()).searchParams);
  });
  const routePath = '**/podcasts/radio-test/transcription-batch';
  await page.route(routePath + '/preview', (route) => {
    const ids = route.request().postDataJSON().episode_ids;
    previews.push(ids);
    return route.fulfill({
      json: {
        episode_ids: ids.slice(0, 1),
        duration_seconds: 180,
        unknown: 0,
        ready: 1,
        busy: 0,
        transcription_available: true,
        transcription_online: false,
      },
    });
  });
  await page.route(routePath, (route) => {
    calls.push(route.request().postDataJSON().episode_ids);
    return calls.length === 1
      ? route.fulfill({ status: 503, json: { detail: 'unavailable' } })
      : route.fulfill({ json: { queued: 1, skipped: 0 } });
  });
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.getByRole('button', { name: /^全部单集/ }).click();
  await page.getByRole('button', { name: '未听完', exact: true }).click();
  await page.locator('.podcast-search-input').fill('第');
  const enter = page.getByRole('button', { name: '多选', exact: true });
  const bar = page.getByRole('group', { name: '单集批量操作' });
  const rows = page.locator('.podcast-episode-row');
  await expect(enter).toBeEnabled();
  expect(queries).toHaveLength(0);
  await enter.click();
  const transcribe = bar.getByRole('button', { name: '生成逐字稿' });
  await expect(transcribe).toBeDisabled();
  expect(Object.fromEntries(queries[0])).toMatchObject({
    scope: 'all',
    filter: 'unplayed',
    q: '第',
  });
  await rows.nth(1).getByRole('checkbox').check();
  await rows.first().locator('.episode-title').click();
  await expect(bar.getByRole('status')).toContainText('已选 2 集');
  const dialog = page.getByRole('dialog', { name: '生成逐字稿' });
  await transcribe.click();
  await expect(dialog).toContainText('节点离线');
  await expect(dialog).toContainText('1 集已有逐字稿');
  await expect(dialog).toContainText('可生成 1 集逐字稿 · 3:00');
  expect(calls).toHaveLength(0);
  const submit = dialog.getByRole('button', { name: '加入转写队列' });
  await submit.click();
  await expect(dialog.getByRole('alert')).toContainText('已保留选择');
  await submit.click();
  await expect(dialog).toHaveCount(0);
  await expect(enter).toBeFocused();
  expect(previews[0]).toHaveLength(2);
  expect(calls).toEqual([[previews[0][0]], [previews[0][0]]]);
  expect(unexpected).toEqual([]);
});

test('跨页全选按顺序追加待播，保留重复单集原来的位置和来源', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const pending = Array.from({ length: 619 }, (_, i) => ({
    id: 'test-' + i,
    version: 0,
    saved: false,
    completed: false,
    favorite: false,
  }));
  await page.route('**/radio-test/episode-selection?*', (route) =>
    route.fulfill({ json: pending }),
  );
  let queue = [{ episode_id: 'test-4', origin: 'rule' }];
  const writes: string[][] = [];
  await page.route('**/api/v1/podcasts/queue', (route) => {
    if (route.request().method() === 'GET')
      return route.fulfill({ json: { items: queue, version: 13 } });
    const body = route.request().postDataJSON();
    expect(body.version).toBe(13);
    expect(body.items[0]).toEqual(queue[0]);
    queue = body.items;
    writes.push(body.items.map((item: { episode_id: string }) => item.episode_id));
    return route.fulfill({ json: { items: body.items, version: 14 } });
  });
  await page.getByRole('button', { name: '多选', exact: true }).click();
  const bar = page.getByRole('group', { name: '单集批量操作' });
  await bar.getByRole('checkbox').check();
  await expect(bar.getByRole('status')).toHaveText('已选 619 集');
  await bar.getByRole('button', { name: '加入待播' }).click();
  await expect(bar).toHaveCount(0);
  expect(writes).toEqual([
    ['test-4', ...pending.filter((item) => item.id !== 'test-4').map((item) => item.id)],
  ]);

  const lookups: string[][] = [];
  await page.route('**/api/v1/podcasts/queue/resolve', (route) => {
    const ids: string[] = route.request().postDataJSON().episode_ids;
    lookups.push(ids);
    return route.fulfill({
      json: ids
        .slice()
        .reverse()
        .map((id) => ({ id, title: '第 ' + id + ' 集', podcast_title: '样例节目' })),
    });
  });
  await page.getByRole('button', { name: '待播列表', exact: true }).click();
  const titles = page.locator('.podcast-inbox-item strong');
  await expect(titles).toHaveCount(619);
  await expect(titles.first()).toHaveText('第 test-4 集');
  await expect(titles.last()).toHaveText('第 test-618 集');
  expect(lookups).toEqual(writes);
});

test('单集多选可批量收藏和标记，取消个人保存必须确认，切换范围退出多选', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const enter = page.getByRole('button', { name: '多选', exact: true });
  const bar = page.getByRole('group', { name: '单集批量操作' });
  const rows = page.locator('.podcast-episode-row');
  const actions: string[] = [];
  const flags = { saved: false, completed: false, favorite: false, version: 0 };
  await page.route('**/radio-test/episode-selection?*', (route) =>
    route.fulfill({
      json: [
        { id: 'radio-6', ...flags },
        { id: 'radio-5', ...flags },
      ],
    }),
  );
  await page.route('**/radio-test/episode-actions', (route) => {
    const { action, episode_ids } = route.request().postDataJSON();
    expect(episode_ids).toEqual(['radio-6', 'radio-5']);
    actions.push(action);
    if (action === 'save' || action === 'release') flags.saved = action === 'save';
    if (action === 'complete' || action === 'uncomplete') flags.completed = action === 'complete';
    if (action === 'favorite' || action === 'unfavorite') flags.favorite = action === 'favorite';
    return route.fulfill({ json: { progress: [], conflicts: {} } });
  });
  const choose = async () => {
    await enter.click();
    await bar.getByRole('checkbox').check();
  };
  const menu = async (label: string) => {
    await bar.getByRole('button', { name: '更多批量操作' }).click();
    await page.getByRole('menuitem', { name: label, exact: true }).click();
  };
  for (const label of ['收藏', '取消收藏', '标为已听完', '标为未听完']) {
    await choose();
    await menu(label);
    await expect(bar).toHaveCount(0);
  }
  await choose();
  await bar.getByRole('button', { name: '保存到服务器' }).click();
  const modal = page.getByRole('dialog');
  await modal.getByRole('button', { name: '保存到服务器' }).click();
  await expect(bar).toHaveCount(0);
  await choose();
  await menu('取消个人保存');
  await expect(modal).toContainText('共享音频');
  await expect(modal.getByRole('button', { name: '取消', exact: true })).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(rows.first().getByRole('checkbox')).toBeChecked();
  expect(actions).toEqual(['favorite', 'unfavorite', 'complete', 'uncomplete', 'save']);
  await menu('取消个人保存');
  await modal.getByRole('button', { name: '取消个人保存' }).click();
  await expect(bar).toHaveCount(0);
  expect(actions.at(-1)).toBe('release');
  await choose();
  await page.getByRole('button', { name: /^全部单集/ }).click();
  await expect(bar).toHaveCount(0);
});
test('批量进度冲突仅保留变化的单集，确认后用最新版本重试', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.route('**/radio-test/episode-selection?*', (route) =>
    route.fulfill({
      json: ['radio-6', 'radio-5'].map((id) => ({
        id,
        version: 0,
        saved: false,
        completed: false,
        favorite: false,
      })),
    }),
  );
  const writes: { episode_ids: string[]; versions: Record<string, number> }[] = [];
  await page.route('**/radio-test/episode-actions', (route) => {
    writes.push(route.request().postDataJSON());
    return route.fulfill({
      json: { progress: [], conflicts: writes.length === 1 ? { 'radio-5': 2 } : {} },
    });
  });
  await page.getByRole('button', { name: '多选', exact: true }).click();
  const bar = page.getByRole('group', { name: '单集批量操作' });
  await bar.getByRole('checkbox').check();
  const mark = async () => {
    await bar.getByRole('button', { name: '更多批量操作' }).click();
    await page.getByRole('menuitem', { name: '标为已听完' }).click();
  };
  await mark();
  await expect(bar.getByRole('alert')).toContainText('1 集的进度发生变化');
  await expect(bar.getByRole('status')).toHaveText('已选 1 集');
  await mark();
  await expect(bar).toHaveCount(0);
  expect(writes[1]).toMatchObject({ episode_ids: ['radio-5'], versions: { 'radio-5': 2 } });
});

test('多选读取失败可重试，缺少节点只提示配置，关闭后保留勾选和焦点', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.route(
    '**/radio-test/episode-selection?*',
    (route) => route.fulfill({ status: 503, json: { detail: 'unavailable' } }),
    { times: 1 },
  );
  await page.route('**/radio-test/transcription-batch/preview', (route) =>
    route.fulfill({
      json: {
        episode_ids: ['radio-6'],
        duration_seconds: 25,
        unknown: 0,
        ready: 0,
        busy: 0,
        transcription_available: false,
        transcription_online: false,
      },
    }),
  );
  await page.getByRole('button', { name: '多选', exact: true }).click();
  const bar = page.getByRole('group', { name: '单集批量操作' });
  await bar.getByRole('button', { name: '重试' }).click();
  const box = page.locator('.podcast-episode-row').first().getByRole('checkbox');
  await box.check();
  const trigger = bar.getByRole('button', { name: '生成逐字稿' });
  await trigger.click();
  const dialog = page.getByRole('dialog', { name: '生成逐字稿' });
  await expect(dialog.getByRole('status')).toContainText('管理中心 → 算力与任务 → 算力节点');
  await expect(dialog.getByRole('combobox', { name: '转写模式' })).toHaveCount(0);
  await expect(dialog.getByRole('button', { name: '加入转写队列' })).toHaveCount(0);
  await page.keyboard.press('Escape');
  await expect(trigger).toBeFocused();
  await expect(box).toBeChecked();
});

test('资料编辑能改节目与筛选后的原稿段落，不显示管理任务入口', async ({ page }, info) => {
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const username = 'podcast-proofreader';
  const password = 'trial-proofreader-password';
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { username, password, library_ids: [] },
  });
  await grantRole(page.request, 'podcast/family', (await created.json()).id, 'editor');
  await page.request.post('/api/v1/auth/logout', { headers });
  expect(
    (await page.request.post('/api/v1/auth/login', { headers, data: { username, password } })).ok(),
  ).toBeTruthy();
  await page.reload();
  await section(page, '播客');
  await page.getByRole('tab', { name: '播客库', exact: true }).click();
  await expect(page.getByText('午后广播测试', { exact: true })).toBeVisible();
  await captureThemes(page, page.locator('.podcasts-overview'), info, 'library-browse', {
    viewport: true,
  });
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.getByRole('button', { name: '午后广播测试的更多操作' }).click();
  await expect(page.getByRole('menuitem', { name: '存储与下载设置…' })).toHaveCount(0);
  await page.getByRole('menuitem', { name: '编辑节目资料' }).click();
  const editor = page.getByRole('dialog', { name: '编辑节目资料' });
  const note = '午后广播系列访谈';
  await editor.getByLabel('节目简介').fill(note);
  await captureThemes(page, editor, info, 'edit-show', { viewport: true });
  const saved = page.waitForRequest(
    (req) => req.method() === 'PUT' && req.url().endsWith('/radio-test/settings?library_id=family'),
  );
  await editor.getByRole('button', { name: '保存修改' }).click();
  expect((await saved).postDataJSON()).toEqual({ description: note });
  await expect(page.getByRole('button', { name: '午后广播测试的更多操作' })).toBeFocused();
  await expect(page.locator('.podcast-meta-card')).toContainText(note);
  await page.request.put('/api/v1/podcasts/radio-test/settings?library_id=family', {
    headers,
    data: { description: '' },
  });
  let correction: { text: string } | undefined;
  await page.route('**/api/v1/podcasts/episodes/radio-6/transcript', (route) => {
    const request = route.request();
    if (request.method() === 'PATCH') correction = request.postDataJSON();
    return route.fulfill({
      json: {
        episode_id: 'radio-6',
        status: 'ready',
        can_edit: true,
        can_transcribe: false,
        transcript: {
          transcript_version: correction ? 8 : 7,
          segments: [
            { speaker: '主持人', start: 0, end: 1, text: '欢迎收听' },
            { speaker: '嘉宾', start: 2, end: 4, text: correction?.text ?? '今天天气好' },
          ],
        },
      },
    });
  });
  await page
    .locator('.podcast-episode-row')
    .first()
    .getByRole('button', { name: '逐字稿', exact: true })
    .click();
  const dialog = page.getByRole('dialog', { name: /第 6 集/ });
  await expect(dialog.getByRole('button', { name: '生成逐字稿' })).toHaveCount(0);
  await dialog.getByRole('button', { name: '查找', exact: true }).click();
  await dialog.getByLabel('搜索逐字稿').fill('天气');
  await dialog.getByRole('button', { name: '校对文字', exact: true }).click();
  const open = dialog.getByRole('button', { name: '校对 0:02 的文字' });
  await open.click();
  const line = page.getByRole('dialog', { name: '校对 0:02 的文字' });
  await expect(line.getByLabel('校对文字')).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();
  await open.click();
  await line.getByLabel('校对文字').fill('今天的天气很好');
  await page.setViewportSize({ width: 900, height: 720 });
  await captureThemes(page, line, info, 'correct-line', { viewport: true });
  const bounds = (await line.boundingBox())!;
  expect(Math.abs(bounds.y + bounds.height / 2 - 360)).toBeLessThan(1);
  await line.getByRole('button', { name: '保存校对' }).click();
  await expect(line).toHaveCount(0);
  expect(correction).toEqual({ index: 1, transcript_version: 7, text: '今天的天气很好' });
  await expect(dialog.getByText('今天的天气很好')).toBeVisible();
  await expect(open).toBeFocused();
});
