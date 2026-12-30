import {
  inspectOptions,
  chooseOption,
  captureExperience,
  captureThemes,
  expectInstantFormFocus,
  section,
  test,
} from './helpers';
import { expect, type Page } from '@playwright/test';
import { login, audio } from './helpers';
const headers = { 'X-Wildstring-Client': 'web' };
const localSources = ['personal', 'community', 'discovery', 'revisit'];

async function fixture(page: Page, waitForAI?: () => Promise<void>) {
  const connection = (id: string, shared: boolean) => ({
    id,
    name: id === 'mine' ? '我的连接' : '全站共享',
    shared,
    model: 'synthetic-model',
    enabled: true,
  });
  await page.route('**/api/v1/agent/access', (route) =>
    route.fulfill({
      json: {
        enabled: true,
        daily_limit: 20,
        used_today: 4,
        remaining: 16,
        background_allowed: false,
        search_available: false,
        search_enabled: false,
      },
    }),
  );
  await page.route('**/api/v1/agent/connections?*', (route) =>
    route.fulfill({
      json: {
        items: [connection('mine', false), connection('shared', true)],
        total: 2,
        limit: 100,
        offset: 0,
      },
    }),
  );
  await login(page);
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  let preferences: any = {
    version: 1,
    use_ai: false,
    use_lastfm: false,
    count: 20,
    connection_id: 'local',
    sources: localSources,
    source_capabilities: {
      sources: [...localSources, 'apple_music_charts', 'listenbrainz_artists', 'lastfm_tags'],
      external_sources: ['apple_music_charts', 'lastfm_charts', 'lastfm_tags', 'lastfm_artists'],
    },
    lastfm_tags: [],
    external_enabled: false,
    external_refresh_days: 7,
    external_sources: ['lastfm_charts', 'lastfm_tags', 'lastfm_artists'],
    external_use_ai: false,
    external_call_limit: 6,
    daily_enabled: false,
    daily_time: '00:00',
  };
  const daily: any = {
    id: 'daily-synthetic',
    date: '2026-10-18',
    engine: 'local',
    connection_id: 'local',
    items: tracks.map((track: any, i: number) => ({
      track,
      reason: i ? '本站用户汇总常听，与本地探索一起保留。' : '来自你最近反复听的歌曲。',
      source_ids: i ? ['community', 'discovery'] : ['personal', 'revisit'],
    })),
    source_status: [
      { id: 'personal', status: 'ok', matched: 2 },
      { id: 'community', status: 'ok', matched: 2 },
    ],
    warnings: [],
    degraded: false,
  };
  const calls = {
    save: [] as any[],
    daily: [] as any[],
    discover: [] as any[],
    external: 0,
    rank: [] as string[],
  };
  page.on('request', (request) => {
    if (request.url().includes('/recommendations/external')) calls.external++;
  });
  await page.route('**/api/v1/recommendations/preferences', (route) => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON();
      calls.save.push(body);
      preferences = { ...preferences, ...body, version: preferences.version + 1 };
    }
    return route.fulfill({ json: preferences });
  });
  await page.route('**/api/v1/recommendations/daily', (route) => route.fulfill({ json: daily }));
  await page.route('**/api/v1/recommendations/daily/refresh', async (route) => {
    calls.daily.push(route.request().postDataJSON());
    await waitForAI?.();
    return route.fulfill({
      json: {
        ...daily,
        engine: 'local',
        degraded: true,
        warnings: [{ source: 'ai', code: 'daily_budget_exceeded' }],
      },
    });
  });
  await page.route('**/api/v1/ai/discover', async (route) => {
    calls.discover.push(route.request().postDataJSON());
    await waitForAI?.();
    return route.fulfill({
      json: {
        ...daily,
        title: '已核对的真实曲库候选',
        mode: 'local',
        degraded: true,
        warnings: [{ source: 'ai', code: 'daily_budget_exceeded' }],
      },
    });
  });
  await section(page, '推荐');
  return {
    tracks,
    calls,
    getPreferences: () => preferences,
    setPreferences: (value: any) => {
      preferences = value;
    },
    daily,
  };
}

test('从管理中心返回推荐时，等待每日歌曲加载后恢复滚动位置', async ({ page }) => {
  const { daily } = await fixture(page);
  await section(page, '全部歌曲');
  const first = daily.items[0];
  daily.items = Array.from({ length: 20 }, (_, index) => ({
    ...first,
    track: { ...first.track, id: 'daily-' + index },
  }));
  await section(page, '推荐');
  const rows = page.locator('.daily-track');
  await expect(rows).toHaveCount(3);
  await page.getByRole('button', { name: '查看全部 20 首' }).click();
  await expect(rows).toHaveCount(20);
  const previous = await page.evaluate(() => {
    window.scrollTo(0, 680);
    return window.scrollY;
  });
  expect(previous).toBeGreaterThan(0);
  await section(page, '管理中心');
  await expect(page.getByRole('region', { name: '曲库概览' })).toBeVisible();
  await page.goBack();
  await expect(rows).toHaveCount(20);
  await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(previous);
});

test('统一连接和来源：保存不执行模型，显式请求共用连接与额度', async ({ page }, info) => {
  await page.clock.install();
  let finishAI!: () => void;
  const holdAI = () =>
    new Promise<void>((resolve) => {
      finishAI = resolve;
    });
  const { calls, getPreferences } = await fixture(page, holdAI);
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  await expect(panel.getByRole('button', { name: '播放推荐', exact: true })).toBeEnabled();
  await page.screenshot({
    path: `../../artifacts/recommendations-daily-${info.project.name}-light.png`,
    fullPage: true,
  });
  await captureExperience(page, 'discover');
  await panel.locator('.ai-discover > summary').click();
  await captureExperience(page, 'discover-open');
  const selector = panel.getByRole('combobox', { name: '这次找歌使用的连接', exact: true });
  await expect(selector).toHaveAttribute('data-value', 'local');
  await inspectOptions(selector, async (options) => {
    await expect(options).toHaveCount(3);
  });
  await chooseOption(selector, 'shared');
  await expect(panel.locator('.model-budget').first()).toContainText('今日剩余 16 次');
  await panel.getByRole('button', { name: '推荐偏好', exact: true }).click();
  await expect(
    panel.getByRole('combobox', { name: '找歌与推荐模型连接', exact: true }),
  ).toHaveAttribute('data-value', 'shared');
  await panel.getByLabel('我常听', { exact: true }).uncheck();
  const online = panel.getByRole('group', { name: '本库推荐的可选联网来源' });
  const apple = online.getByLabel('Apple Music 地区榜单');
  const similar = online.getByLabel('ListenBrainz 相似艺人');
  await expect(apple).not.toBeChecked();
  await expect(similar).not.toBeChecked();
  await expect(panel.getByLabel('Last.fm 相似关系')).toHaveCount(0);
  await apple.check();
  await similar.check();
  await online.evaluate((el) => el.scrollIntoView({ block: 'center' }));
  await captureExperience(page, 'recommendation-providers');
  await panel.getByLabel('Last.fm 公共标签', { exact: true }).check();
  await panel
    .getByLabel('Last.fm 推荐标签', { exact: true })
    .pressSequentially('rock, indie, jazz');
  await expect(panel.getByLabel('Last.fm 推荐标签', { exact: true })).toHaveValue(
    'rock, indie, jazz',
  );
  await panel.getByLabel('每日首数', { exact: true }).fill('12');
  await panel.getByLabel('启用库外收歌建议', { exact: true }).check();
  const outside = panel.getByRole('group', { name: '库外推荐，留给自己慢慢收' });
  await expect(outside.getByLabel('Apple Music 地区榜单')).not.toBeChecked();
  await expect(outside.getByLabel('ListenBrainz 相似艺人')).toHaveCount(0);
  await outside.getByLabel('Apple Music 地区榜单').check();
  await outside.evaluate((el) => el.scrollIntoView({ block: 'center' }));
  await captureExperience(page, 'recommendation-external-sources');
  await chooseOption(panel.getByRole('combobox', { name: '收歌建议更新频率', exact: true }), '14');
  await panel.getByRole('button', { name: '保存推荐偏好', exact: true }).click();
  await expect(panel.getByRole('status').first()).toContainText('偏好已保存');
  expect(calls.discover).toHaveLength(0);
  expect(calls.daily).toHaveLength(0);
  expect(calls.external).toBe(0);
  expect(calls.save[0]).not.toHaveProperty('source_capabilities');
  expect(calls.save[0]).not.toHaveProperty('use_ai');
  expect(calls.save[0]).not.toHaveProperty('use_lastfm');
  expect(getPreferences()).toMatchObject({
    connection_id: 'shared',
    count: 12,
    lastfm_tags: ['rock', 'indie', 'jazz'],
    external_refresh_days: 14,
    external_use_ai: false,
  });
  expect(getPreferences().sources).not.toContain('personal');
  expect(getPreferences().sources).toEqual(
    expect.arrayContaining(['apple_music_charts', 'listenbrainz_artists']),
  );
  expect(getPreferences().external_sources).toContain('apple_music_charts');
  const refresh = panel.getByRole('button', { name: '换一批', exact: true });
  await refresh.click();
  await expect.poll(() => calls.daily.length).toBe(1);
  await page.clock.fastForward(21_000);
  await expect(refresh).toBeDisabled();
  finishAI();
  await expect(refresh).toBeEnabled();
  await expect(panel.getByText('部分来源不可用，查看推荐依据', { exact: true })).toBeVisible();
  expect(calls.daily[0]).toEqual({ connection_id: 'shared', sources: getPreferences().sources });
  await panel.getByLabel('找歌或生成歌单', { exact: true }).fill('合成测试曲');
  const generate = panel.getByRole('button', { name: '生成候选', exact: true });
  await generate.click();
  await expect.poll(() => calls.discover.length).toBe(1);
  await page.clock.fastForward(21_000);
  await expect(panel.getByRole('alert')).toHaveCount(0);
  await expect(refresh).toBeDisabled();
  finishAI();
  expect(calls.discover[0]).toMatchObject({
    connection_id: 'shared',
    prompt: '合成测试曲',
    limit: 30,
  });
  const preview = panel.getByLabel('歌单候选预览');
  await preview.getByText('部分来源不可用，查看推荐依据', { exact: true }).click();
  await expect(preview).toContainText('模型额度不足');
  await preview.getByRole('button', { name: '修改需求' }).click();
  await chooseOption(selector, 'local');
  await expect(
    panel.getByRole('combobox', { name: '找歌与推荐模型连接', exact: true }),
  ).toHaveAttribute('data-value', 'local');
  await expect(panel.getByLabel('使用已选模型整理收歌建议')).toBeDisabled();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('长歌单预览压缩行高，调序和移除后试听与保存使用相同顺序', async ({ page }, info) => {
  const { tracks, daily } = await fixture(page);
  const items = Array.from({ length: 30 }, (_, i) => ({
    track:
      i < 2
        ? tracks[i]
        : {
            ...tracks[i % 2],
            id: 'draft-' + i,
            title: i === 2 ? '长歌名与现场版特别收录曲目'.repeat(9) : '第' + (i + 1) + '首试音曲',
            duration_ms: (178 + i) * 1000,
          },
    reason:
      i === 2
        ? '很长的推荐依据'.repeat(20)
        : i % 2
          ? '来自曲库用户近30天的实际收听热度'
          : '探索曲库中尚未听过的歌曲',
    source_ids: [i % 2 ? 'community' : 'discovery'],
  }));
  await page.route('**/api/v1/ai/discover', (route) =>
    route.fulfill({
      json: {
        ...daily,
        title: '周末出发',
        mode: 'ai',
        items,
        degraded: true,
        warnings: [{ source: 'ai', code: 'daily_budget_exceeded' }],
      },
    }),
  );
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  await panel.locator('.ai-discover > summary').click();
  const prompt = panel.getByLabel('找歌或生成歌单', { exact: true });
  await prompt.fill('选一些适合周末出行的歌，优先选我曲库里的。');
  await panel.getByRole('button', { name: '生成候选', exact: true }).click();
  const preview = panel.getByRole('region', { name: '歌单候选预览' });
  const rows = preview.locator('.discovery-track');
  await expect(rows).toHaveCount(30);
  await expect(prompt).toBeHidden();
  await expect(preview.getByRole('status')).toContainText('30 首');
  const save = preview.getByRole('button', { name: '确认保存歌单' });
  const name = preview.getByLabel('候选歌单名称');
  await expect(save).toBeInViewport();
  await expect(name).toHaveValue('周末出发');
  await captureExperience(page, 'candidate-list', [1728, 900]);
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: width === 900 ? 720 : 900 });
    await expect(save).toBeInViewport();
    expect(
      await rows.evaluateAll((nodes) =>
        nodes.every((n) => n.clientHeight <= 76 && n.scrollWidth <= n.clientWidth + 1),
      ),
    ).toBe(true);
    expect(await preview.evaluate((n) => n.scrollWidth <= n.clientWidth + 1)).toBe(true);
    await expect(rows.nth(3)).toBeInViewport({ ratio: 1 });
    const bounds = await rows.evaluateAll((nodes) => {
      const list = nodes[0].parentElement!.getBoundingClientRect();
      return nodes
        .map((node) => node.getBoundingClientRect().bottom)
        .some((bottom) => Math.abs(list.bottom - bottom) < 1);
    });
    expect(bounds).toBe(true);
    await expect(rows.last()).not.toBeInViewport();
  }
  await rows.last().scrollIntoViewIfNeeded();
  await expect(save).toBeInViewport();
  await expect(rows.last().getByRole('button', { name: /候选下移/ })).toBeDisabled();
  await rows
    .last()
    .getByRole('button', { name: /更多操作/ })
    .click();
  await page.getByRole('menuitem', { name: '从候选中移除' }).click();
  await expect(rows).toHaveCount(29);
  await expect(preview.getByRole('status')).toContainText('29 首');
  await rows.first().scrollIntoViewIfNeeded();
  await expect(rows.first().getByRole('button', { name: /候选上移/ })).toBeDisabled();
  await rows
    .first()
    .getByRole('button', { name: /候选下移/ })
    .press('Enter');
  await expect(rows.first().locator('strong')).toHaveText(tracks[1].title);
  await name.fill('');
  await expect(save).toBeDisabled();
  await name.fill('周末路上听');
  await section(page, '全部歌曲');
  await section(page, '推荐');
  await expect(name).toHaveValue('周末路上听');
  await expect(rows).toHaveCount(29);
  await expect(rows.first().locator('strong')).toHaveText(tracks[1].title);
  await preview.getByRole('button', { name: '修改需求' }).click();
  await expect(prompt).toBeFocused();
  await expect(prompt).toHaveValue('选一些适合周末出行的歌，优先选我曲库里的。');
  await preview.getByRole('button', { name: '收起输入' }).click();
  await expect(name).toHaveValue('周末路上听');
  await preview.getByRole('button', { name: '试听候选' }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(tracks[1].id);
  await expect(rows.first().getByRole('button', { name: /^播放 / })).toHaveAttribute(
    'aria-current',
    'true',
  );
  await rows.first().hover();
  await captureThemes(page, preview, info, 'candidate-playing');
  let saved: string[] = [];
  let creates = 0;
  page.on('request', (req) => {
    if (req.method() === 'POST' && req.url().endsWith('/api/v1/playlists')) creates++;
  });
  await page.route('**/api/v1/playlists', (route) =>
    route.request().method() === 'POST'
      ? route.fulfill({ json: { id: 'preview-test', version: 1, name: '周末路上听' } })
      : route.continue(),
  );
  await page.route('**/api/v1/playlists/preview-test/tracks', (route) => {
    saved = route.request().postDataJSON().track_ids;
    return route.fulfill({ json: { id: 'preview-test', version: 2, name: '周末路上听' } });
  });
  await page.route('**/api/v1/playlists/preview-test/tracks', (route) => route.abort(), {
    times: 1,
  });
  await save.click();
  await expect(preview.getByRole('alert')).toContainText('歌单已建立');
  await section(page, '全部歌曲');
  await section(page, '推荐');
  await preview.getByRole('button', { name: '重试保存' }).click();
  await expect(preview).toHaveCount(0);
  expect(creates).toBe(1);
  expect(saved).toEqual([tracks[1].id, tracks[0].id, ...items.slice(2, -1).map((i) => i.track.id)]);
});

test('找歌无匹配、连接权限不足和移除末曲都能继续修改原需求', async ({ page }, info) => {
  const { daily } = await fixture(page);
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  await panel.locator('.ai-discover > summary').click();
  const prompt = panel.getByLabel('找歌或生成歌单', { exact: true });
  const submit = panel.getByRole('button', { name: '生成候选' });
  const preview = panel.getByLabel('歌单候选预览');
  const url = '**/api/v1/ai/discover';
  await prompt.fill('周末的歌');
  await page.route(
    url,
    (route) => route.fulfill({ status: 403, json: { detail: 'permission_required' } }),
    { times: 1 },
  );
  await submit.click();
  await expect(panel.getByRole('alert')).toContainText('没有操作权限');
  await expect(prompt).toHaveValue('周末的歌');
  await expect(submit).toBeEnabled();
  await page.route(
    url,
    (route) =>
      route.fulfill({
        json: { title: '周末', mode: 'local', items: [], warning: 'no_local_matches' },
      }),
    { times: 1 },
  );
  await submit.click();
  await expect(preview).toContainText('没有匹配的本地曲目');
  await expect(preview.getByRole('button', { name: '确认保存歌单' })).toHaveCount(0);
  await expect(panel.getByRole('alert')).toHaveCount(0);
  await captureThemes(page, preview, info, 'candidate-empty');
  await page.route(
    url,
    (route) =>
      route.fulfill({ json: { title: '周末', mode: 'local', items: daily.items.slice(0, 1) } }),
    { times: 1 },
  );
  await submit.click();
  await preview.getByRole('button', { name: /更多操作/ }).click();
  await page.getByRole('menuitem', { name: '从候选中移除' }).click();
  await expect(preview).toHaveCount(0);
  await expect(prompt).toHaveValue('周末的歌');
  await expect(submit).toBeEnabled();
});

test('个人与大家排行按真实范围请求，跨页队列完整且不展示账号', async ({ page }) => {
  const { tracks, calls } = await fixture(page);
  const ranked = Array.from({ length: 23 }, (_, i) => ({
    rank: i + 1,
    track: {
      ...tracks[i % 2],
      id: `rank-${i}`,
      title: `排行合成歌曲 ${String(i + 1).padStart(2, '0')}`,
    },
    play_count: 23 - i,
    listened_ms: (23 - i) * 60000,
    reason: '曲库用户汇总的实际收听记录',
  }));
  await page.route('**/api/v1/recommendations/rankings?*', (route) => {
    const q = new URL(route.request().url()).searchParams;
    calls.rank.push(q.toString());
    const offset = Number(q.get('offset')),
      limit = Number(q.get('limit'));
    return route.fulfill({
      json: {
        items: ranked.slice(offset, offset + limit),
        total: 23,
        limit,
        offset,
        scope: q.get('scope'),
        period: q.get('period'),
        metric: q.get('metric'),
        generated_at: '2026-10-18T08:00:00Z',
      },
    });
  });
  await page.getByRole('button', { name: '收听排行', exact: true }).click();
  const panel = page.getByRole('region', { name: '收听排行', exact: true });
  await expect(panel.locator('.ranking-track')).toHaveCount(20);
  const titleBox = await panel.locator('.ranking-track .track-title').first().boundingBox();
  const rowBox = await panel.locator('.ranking-track').first().boundingBox();
  expect(titleBox!.width).toBeGreaterThan(120);
  expect(rowBox!.height).toBeLessThan(180);
  await panel.getByRole('button', { name: '大家常听', exact: true }).click();
  await chooseOption(panel.getByRole('combobox', { name: '排行时间范围' }), '7d');
  await chooseOption(panel.getByRole('combobox', { name: '排行指标' }), 'listened_ms');
  await expect.poll(() => calls.rank.at(-1)).toContain('metric=listened_ms');
  await expect(panel).not.toContainText('不展示个人记录');
  await expect(
    panel.getByRole('button', { name: '大家常听', exact: true }),
  ).toHaveAccessibleDescription(/不展示个人记录/);
  await captureExperience(page, 'rankings');
  await expect(panel).not.toContainText('qingmuhy');
  await panel.getByRole('button', { name: '播放排行', exact: true }).click();
  await expect
    .poll(() => calls.rank.some((query) => query.includes('limit=23&offset=0')))
    .toBe(true);
  await expect
    .poll(async () =>
      page.evaluate(() => Object.values(localStorage).some((value) => value.includes('rank-22'))),
    )
    .toBe(true);
  await panel.getByRole('button', { name: '查看更多排行 · 20 / 23', exact: true }).click();
  await expect(panel.locator('.ranking-track')).toHaveCount(23);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('库外推荐未开启时保留设置入口', async ({ page }, info) => {
  await fixture(page);
  await page.getByRole('button', { name: '库外推荐', exact: true }).click();
  const toggle = page.getByRole('button', { name: '推荐偏好', exact: true });
  await expect(toggle).toBeVisible();
  await captureExperience(page, 'external-off');
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const preferences = page.locator('#recommendation-preferences');
  await expectInstantFormFocus(toggle, preferences, toggle);
  await expect(preferences.getByLabel('启用库外收歌建议')).toBeVisible();
  await captureThemes(page, preferences, info, 'preferences', { viewport: true });
});

test('库外收歌建议只给线索，想收跨批保留，失败回滚与库内播放区分', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  const { tracks, getPreferences, setPreferences } = await fixture(page);
  setPreferences({ ...getPreferences(), external_enabled: true, external_refresh_days: 0 });
  await section(page, '全部歌曲');
  await section(page, '推荐');
  const outside = {
    external_id: 'lastfm:outside',
    name: '晚风里的新线索',
    artists: ['合成推荐艺人'],
    album: '尚未收藏的合成专辑',
    source_url: 'https://www.last.fm/music/Wildstring+Fixture/_/Outside',
    reason: '结合你最近的摇滚收听与真实公开标签，留作下一次收歌的线索。',
    evidence: [{ source: 'Last.fm 标签', summary: '公开标签 rock，不代表新近发行。' }],
    local_track: null,
    wanted: false,
  };
  const imported = {
    ...outside,
    external_id: 'lastfm:local',
    name: tracks[0].title,
    album: tracks[0].album,
    local_track: tracks[0],
    reason: '这条线索已经匹配到你的曲库。',
    wanted: true,
  };
  const versions = {
    ...imported,
    external_id: 'lastfm:versions',
    name: '青花瓷',
    album: null,
    local_track: null,
    local_versions: [
      { ...tracks[0], album: '我很忙' },
      { ...tracks[1], album: '地表最强演唱会' },
    ],
  };
  let wanted: any[] = [imported, versions];
  let batch: any = {
    id: 'external-1',
    items: [outside, imported, versions],
    wanted_items: wanted,
    generated_at: '2026-10-18T08:00:00Z',
    next_refresh_at: null,
    status: 'ready',
    cached: true,
    stale: false,
    warnings: [],
    degraded: false,
    source_status: [
      { id: 'lastfm_tags', status: 'ok', candidate_count: 3, matched: 1, unmatched: 2 },
    ],
    connection_id: 'local',
  };
  let failDismiss = false,
    refreshCount = 0;
  await page.route('**/api/v1/recommendations/external', (route) =>
    route.fulfill({ json: { ...batch, wanted_items: wanted } }),
  );
  await page.route('**/api/v1/recommendations/external/refresh', (route) => {
    expect(route.request().postDataJSON()).toEqual({});
    refreshCount++;
    batch = {
      ...batch,
      id: 'external-2',
      items: [
        {
          ...outside,
          external_id: 'apple_music:another',
          name: '下一盒磁带的声音',
          source_url: 'https://music.apple.com/tw/album/synthetic/1?i=2',
          reason: 'Apple Music 台湾榜；尚未与本库精确匹配',
          evidence: [{ source: 'apple_music_charts', summary: 'Apple Music 台湾榜' }],
        },
      ],
    };
    return route.fulfill({ json: { ...batch, wanted_items: wanted } });
  });
  await page.route('**/api/v1/recommendations/external/feedback', (route) => {
    const body = route.request().postDataJSON();
    if (failDismiss && body.action === 'dismiss')
      return route.fulfill({
        status: 503,
        headers: { 'X-Wildstring-Trace-Id': 'trace-external-feedback' },
        json: { detail: 'external_temporarily_unavailable' },
      });
    const item = [...batch.items, ...wanted].find(
      (entry) => entry.external_id === body.external_id,
    );
    wanted = wanted.filter((value) => value.external_id !== body.external_id);
    if (body.action === 'want') wanted.push({ ...item, wanted: true });
    return route.fulfill({ json: { ok: true } });
  });
  await page.getByRole('button', { name: '库外推荐', exact: true }).click();
  const panel = page.getByRole('region', { name: '库外推荐', exact: true });
  await expect(panel.locator('.external-suggestion')).toHaveCount(1);
  await captureExperience(page, 'external');
  const card = panel
    .locator('.external-suggestion')
    .filter({ has: page.getByRole('heading', { name: outside.name, exact: true }) });
  await expect(card.getByRole('button', { name: /播放/ })).toHaveCount(0);
  await expect(card.getByRole('link', { name: '查看 Last.fm 资料 ↗' })).toHaveAttribute(
    'href',
    outside.source_url,
  );
  await panel.getByRole('button', { name: '我想收 · 2', exact: true }).click();
  await expect(
    panel.getByRole('button', { name: `播放已入库 ${tracks[0].title}`, exact: true }),
  ).toBeVisible();
  const versionCard = panel.locator('article').filter({
    has: page.getByRole('heading', { name: versions.name, exact: true }),
  });
  await expect(versionCard.getByText('已收录 · 2 个版本', { exact: true })).toBeVisible();
  await versionCard.getByText('选择版本', { exact: true }).click();
  await expect(versionCard.getByRole('button', { name: /我很忙/ })).toBeVisible();
  const livePlayback = page.waitForRequest((request) =>
    request.url().includes(`/tracks/${tracks[1].id}/stream`),
  );
  await versionCard.getByRole('button', { name: /地表最强演唱会/ }).click();
  await livePlayback;
  await panel.getByRole('button', { name: '全部线索', exact: true }).click();
  await page.evaluate(() =>
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {
        writeText: async (value: string) => {
          (window as unknown as { copied: string }).copied = value;
        },
      },
    }),
  );
  await card.getByRole('button', { name: '复制歌名与艺人', exact: true }).click();
  await expect(panel.getByRole('status')).toContainText('已复制');
  expect(await page.evaluate(() => (window as unknown as { copied: string }).copied)).toBe(
    '合成推荐艺人 - 晚风里的新线索',
  );
  await card.getByRole('button', { name: '想收这首', exact: true }).click();
  await expect(panel.getByRole('status')).toContainText('已记在想收清单');
  await panel.getByRole('button', { name: '换一批收歌建议', exact: true }).click();
  await expect.poll(() => refreshCount).toBe(1);
  await panel.getByRole('button', { name: '我想收 · 3', exact: true }).click();
  await expect(panel.getByRole('heading', { name: outside.name, exact: true })).toBeVisible();
  await panel.getByRole('button', { name: '全部线索', exact: true }).click();
  failDismiss = true;
  const other = panel
    .locator('.external-suggestion')
    .filter({ has: page.getByRole('heading', { name: '下一盒磁带的声音', exact: true }) });
  await expect(other.getByRole('link', { name: '在 Apple Music 查看 ↗' })).toHaveAttribute(
    'href',
    'https://music.apple.com/tw/album/synthetic/1?i=2',
  );
  await expect(other.getByRole('link', { name: /Last.fm/ })).toHaveCount(0);
  if (process.env.WILDSTRING_EXPERIENCE_SHOTS) {
    const initial = page.viewportSize()!;
    for (const width of [1360, 900]) {
      await page.setViewportSize({ width, height: width === 900 ? 720 : 900 });
      await other.evaluate((el) => el.scrollIntoView({ block: 'center' }));
      await captureExperience(page, 'recommendation-apple-card', [width]);
    }
    await page.setViewportSize(initial);
  }
  await other.getByRole('button', { name: '不再推荐', exact: true }).click();
  await expect(
    panel.getByRole('alert').getByRole('button', { name: '复制诊断编号' }),
  ).toBeVisible();
  await expect(panel.getByRole('alert')).not.toContainText('trace-external-feedback');
  await expect(other).toBeVisible();
  await expect(panel.getByRole('button', { name: '我想收 · 3', exact: true })).toBeVisible();
  await panel.getByText('推荐来自哪里', { exact: true }).click();
  await expect(panel).toContainText('未匹配 2 首');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await panel.getByRole('button', { name: '我想收 · 3', exact: true }).click();
  await versionCard.getByText('选择版本', { exact: true }).click();
  await versionCard.scrollIntoViewIfNeeded();
  await page.screenshot({
    path: `../../artifacts/recommendations-external-${info.project.name}-light.png`,
    fullPage: false,
  });
  await page.evaluate(() => {
    localStorage.setItem('wildstring-theme', 'dark');
    window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: 'dark' }));
  });
  await page.screenshot({
    path: `../../artifacts/recommendations-external-${info.project.name}-dark.png`,
    fullPage: false,
  });
});

test('推荐偏好的连接管理入口打开管理中心 AI 服务', async ({ page }) => {
  await fixture(page);
  await page.getByRole('button', { name: '推荐偏好', exact: true }).click();
  await page
    .getByRole('region', { name: '推荐' })
    .getByRole('button', { name: '管理模型连接 ↗', exact: true })
    .first()
    .click();
  const panel = page.getByRole('region', { name: '模型连接管理', exact: true });
  await expect(panel).toContainText('模型连接');
  await expect(panel.getByRole('button', { name: '添加连接', exact: true })).toBeVisible();
});

test('真实后端：账号推荐设置、本地请求和收听排行可回读', async ({ page }, info) => {
  await login(page);
  const tracks = (await (await page.request.get('/api/v1/tracks')).json()).items;
  const existing = await (await page.request.get('/api/v1/recommendations/preferences')).json();
  const saved = await page.request.put('/api/v1/recommendations/preferences', {
    headers,
    data: {
      version: existing.version,
      connection_id: 'local',
      use_ai: false,
      count: 6,
      sources: localSources,
      external_enabled: false,
      external_use_ai: false,
    },
  });
  expect(saved.ok()).toBe(true);
  await section(page, '推荐');
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  await panel.locator('.ai-discover > summary').click();
  await expect(
    panel.getByRole('combobox', { name: '这次找歌使用的连接', exact: true }),
  ).toHaveAttribute('data-value', 'local');
  await panel.getByRole('button', { name: '推荐偏好', exact: true }).click();
  await panel.getByLabel('每日首数', { exact: true }).fill('8');
  await panel.getByRole('button', { name: '保存推荐偏好', exact: true }).click();
  await expect(panel.getByRole('status').first()).toContainText('偏好已保存');
  expect((await (await page.request.get('/api/v1/recommendations/preferences')).json()).count).toBe(
    8,
  );
  const refresh = page.waitForResponse((response) =>
    response.url().endsWith('/recommendations/daily/refresh'),
  );
  await panel.getByRole('button', { name: '换一批', exact: true }).click();
  expect((await refresh).ok()).toBeTruthy();
  await expect(panel.getByRole('button', { name: '播放推荐', exact: true })).toBeEnabled();
  const batch = await (await page.request.get('/api/v1/recommendations/daily')).json();
  expect(batch.connection_id).toBe('local');
  expect(
    batch.items.every((item: any) => tracks.some((track: any) => track.id === item.track.id)),
  ).toBe(true);
  const listen = await page.request.post('/api/v1/listening', {
    headers,
    data: {
      session_id: crypto.randomUUID(),
      track_id: tracks[0].id,
      listened_ms: 6000,
      state: 'paused',
    },
  });
  expect(listen.ok()).toBe(true);
  await panel.getByRole('button', { name: '推荐偏好', exact: true }).click();
  await panel.getByRole('button', { name: '收听排行', exact: true }).click();
  const ranking = page.getByRole('region', { name: '收听排行', exact: true });
  await expect(ranking.locator('.ranking-track')).not.toHaveCount(0);
  await expect(ranking).toContainText(tracks[0].title);
  await panel.locator('.ai-discover > summary').click();
  await ranking.evaluate((element) =>
    window.scrollTo(0, window.scrollY + element.getBoundingClientRect().top - 24),
  );
  await page.screenshot({
    path: `../../artifacts/recommendations-real-rankings-${info.project.name}.png`,
    fullPage: false,
  });
  const firstTitle = await ranking
    .locator('.ranking-track .track-title strong')
    .first()
    .innerText();
  const firstTrack = tracks.find((track: { title: string }) => track.title === firstTitle);
  expect(firstTrack).toBeDefined();
  await ranking.getByRole('button', { name: '播放排行', exact: true }).click();
  await expect.poll(async () => (await audio(page)).source).toContain(firstTrack.id);
});

test('失去来源权限保留原偏好，仍可取消最后一项且不能重新选中', async ({ page }) => {
  const { calls, getPreferences, setPreferences } = await fixture(page);
  setPreferences({
    ...getPreferences(),
    sources: ['listenbrainz_artists'],
    external_enabled: true,
    external_sources: ['apple_music_charts'],
    external_call_limit: 3,
    source_capabilities: { sources: localSources, external_sources: [] },
  });
  await section(page, '全部歌曲');
  await section(page, '推荐');
  await page.getByRole('button', { name: '推荐偏好', exact: true }).click();
  const form = page.getByRole('form', { name: '推荐偏好' });
  const similar = form.getByRole('checkbox', { name: /ListenBrainz.*不可用/ });
  const charts = form.getByRole('checkbox', { name: /Apple Music.*不可用/ });
  await expect(similar).toBeChecked();
  await expect(charts).toBeChecked();
  await form.getByLabel('每日首数').fill('8');
  const save = form.getByRole('button', { name: '保存推荐偏好' });
  await save.click();
  await expect(save).toBeDisabled();
  expect(calls.save[0]).toMatchObject({
    sources: ['listenbrainz_artists'],
    external_sources: ['apple_music_charts'],
    external_call_limit: 3,
  });
  await charts.evaluate((el) => el.scrollIntoView({ block: 'center' }));
  await captureExperience(page, 'recommendation-revoked');
  await similar.press('Space');
  await expect(similar).toBeDisabled();
  await charts.uncheck();
  await expect(charts).toBeDisabled();
  await save.click();
  await expect(similar).toHaveCount(0);
  await expect(charts).toHaveCount(0);
  expect(calls.save[1]).toMatchObject({ sources: [], external_sources: [] });
});

test('偏好读取失败时只用本地检索，不会默用付费模型', async ({ page }) => {
  await fixture(page);
  await page.route('**/api/v1/recommendations/preferences', (route) =>
    route.fulfill({ status: 503, json: { detail: 'unavailable' } }),
  );
  let modelCalls = 0;
  page.on('request', (request) => {
    if (request.method() === 'POST' && /\/ai\/discover|\/daily\/refresh/.test(request.url()))
      modelCalls++;
  });
  await section(page, '全部歌曲');
  await section(page, '推荐');
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  await expect(panel.getByRole('alert')).toBeVisible();
  await expect(panel.getByRole('button', { name: '推荐偏好', exact: true })).toHaveCount(0);
  await panel.getByRole('button', { name: '换一批', exact: true }).click();
  await expect(panel.getByRole('button', { name: '播放推荐', exact: true })).toBeEnabled();
  await panel.locator('.ai-discover > summary').click();
  await panel.getByLabel('找歌或生成歌单', { exact: true }).fill('晴天');
  await panel.getByRole('button', { name: '生成候选', exact: true }).click();
  await expect(panel.getByLabel('歌单候选预览')).toContainText('晴天测试曲');
  expect(modelCalls).toBe(0);
});

test('真实后端：切换账号后推荐偏好与所有者连接隔离', async ({ page }, info) => {
  await login(page);
  const username = `recommend-user-${info.project.name}`,
    password = 'synthetic-private-password';
  const [library] = await (await page.request.get('/api/v1/libraries')).json();
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { username, password, profile: 'user', library_ids: [library.id] },
  });
  expect(created.ok()).toBe(true);
  const model = await page.request.post('/api/v1/agent/connections', {
    headers,
    data: {
      name: `所有者推荐连接-${info.project.name}`,
      base_url: 'https://model.example.invalid/v1',
      model: 'synthetic-unused',
      daily_call_budget: 0,
    },
  });
  expect(model.ok()).toBe(true);
  // The API setup happened outside the tab. Refresh the account snapshot on focus.
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  const preferences = await (await page.request.get('/api/v1/recommendations/preferences')).json();
  expect(
    (
      await page.request.put('/api/v1/recommendations/preferences', {
        headers,
        data: {
          version: preferences.version,
          count: 11,
          connection_id: 'local',
          use_ai: false,
          external_enabled: false,
          lastfm_tags: ['private-admin-preference'],
        },
      })
    ).ok(),
  ).toBe(true);
  await section(page, '推荐');
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  await panel.getByRole('button', { name: '推荐偏好', exact: true }).click();
  await expect(panel.getByLabel('每日首数', { exact: true })).toHaveValue('11');
  await expect(panel.getByLabel('Last.fm 推荐标签', { exact: true })).toHaveValue(
    'private-admin-preference',
  );
  const modelName = `所有者推荐连接-${info.project.name}`;
  await inspectOptions(
    panel.getByRole('combobox', { name: '找歌与推荐模型连接' }),
    async (options) => {
      await expect(options.filter({ hasText: modelName })).toHaveCount(1);
    },
  );
  await page
    .getByRole('button', { name: /^退出登录/ })
    .first()
    .click();
  await page.getByLabel('账号', { exact: true }).fill(username);
  await page.getByLabel('密码', { exact: true }).fill(password);
  await page.getByRole('button', { name: '进入曲库' }).click();
  await section(page, '推荐');
  await page.getByRole('button', { name: '推荐偏好', exact: true }).click();
  await expect(panel.getByLabel('每日首数', { exact: true })).toHaveValue('20');
  expect(
    (await (await page.request.get('/api/v1/recommendations/preferences')).json()).lastfm_tags,
  ).toEqual([]);
  await expect(panel.getByLabel('Last.fm 推荐标签', { exact: true })).toHaveCount(0);
  await expect(panel).not.toContainText(modelName);
  await expect(panel.getByRole('combobox', { name: '找歌与推荐模型连接' })).toHaveCount(0);
  await expect(
    page.locator('.sidebar').getByRole('button', { name: '助手', exact: true }),
  ).toHaveCount(0);
});

test('每日推荐点播后台记录接受反馈，成功不留回执，失败仍提示', async ({ page }, info) => {
  const { tracks } = await fixture(page);
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  let count = 0;
  await page.route('**/api/v1/recommendations/feedback', (route) =>
    route.fulfill(++count === 1 ? { status: 204 } : { status: 503, json: {} }),
  );
  const accepted = page.waitForResponse('**/api/v1/recommendations/feedback');
  await panel.getByRole('button', { name: '播放 ' + tracks[0].title, exact: true }).click();
  expect((await accepted).request().postDataJSON()).toMatchObject({
    action: 'accept',
    track_id: tracks[0].id,
  });
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await expect(panel.locator(':scope > [role="status"]')).toHaveCount(0);
  await captureThemes(page, panel, info, 'recommendation-play', { viewport: true });
  await panel.getByRole('button', { name: '播放 ' + tracks[1].title, exact: true }).click();
  await expect(panel.getByRole('alert')).toContainText('偏好未保存');
  await expect(panel.locator('.daily-track')).toHaveCount(2);
});

test('每日推荐单曲菜单和多选保留当前播放，可预览歌词并保存自选歌单', async ({ page }, info) => {
  const { tracks } = await fixture(page);
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  const savedQueue = () =>
    page.evaluate(() => {
      const key = Object.keys(localStorage).find((key) => key.startsWith('wildstring:playback:'));
      return key ? JSON.parse(localStorage.getItem(key)!) : null;
    });
  await panel.getByRole('button', { name: '播放推荐', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await page.locator('audio').evaluate((element: HTMLAudioElement) => element.pause());
  const before = await audio(page);
  const first = panel
    .locator('.daily-track')
    .filter({ has: page.getByRole('button', { name: `播放 ${tracks[0].title}`, exact: true }) });
  if (info.project.name === 'desktop') await first.click({ button: 'right' });
  else await first.getByRole('button', { name: /更多操作/ }).click();
  const firstMenu = page.getByRole('menu', { name: tracks[0].title + '的操作', exact: true });
  await firstMenu.getByRole('menuitem', { name: '查看歌词', exact: true }).click();
  const lyrics = page.getByRole('dialog', { name: `歌词 · ${tracks[0].title}` });
  await expect(lyrics).toContainText('第一行');
  await page.getByRole('button', { name: '关闭歌词预览' }).click();
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).paused).toBe(true);
  expect((await audio(page)).time).toBeCloseTo(before.time, 1);

  await panel
    .locator('.daily-track')
    .filter({ has: page.getByRole('button', { name: '播放 ' + tracks[1].title, exact: true }) })
    .getByRole('button', { name: /更多操作/ })
    .click();
  const secondMenu = page.getByRole('menu', { name: tracks[1].title + '的操作', exact: true });
  await secondMenu.getByRole('menuitem', { name: '下一首播放', exact: true }).click();
  await expect(firstMenu).toBeHidden();
  await expect
    .poll(async () => (await savedQueue())?.tracks.map((track: any) => track.id))
    .toEqual([tracks[0].id, tracks[1].id, tracks[1].id]);
  await panel.getByRole('button', { name: '挑选歌曲', exact: true }).click();
  const selectionName = '选择 ' + tracks[1].title;
  const toggle = panel.getByRole('button', { name: selectionName, exact: true });
  await expect(toggle).toHaveAttribute('aria-pressed', 'false');
  await toggle.press('Enter');
  await expect(toggle).toHaveAttribute('aria-pressed', 'true');
  await expect(panel.getByRole('checkbox', { name: selectionName, exact: true })).toBeChecked();
  await expect(panel.getByRole('group', { name: '挑选推荐歌曲' })).toContainText('已选 1 首');
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).paused).toBe(true);
  await captureThemes(page, panel, info, 'daily-select', { viewport: true });
  await panel.getByRole('checkbox', { name: '选择 ' + tracks[0].title, exact: true }).check();
  await panel
    .getByRole('group', { name: '挑选推荐歌曲' })
    .getByRole('button', { name: '加入播放队列', exact: true })
    .click();
  await expect
    .poll(async () => (await savedQueue())?.tracks.map((track: any) => track.id))
    .toEqual([tracks[0].id, tracks[1].id, tracks[1].id, tracks[0].id, tracks[1].id]);
  expect((await audio(page)).source).toBe(before.source);
  expect((await audio(page)).paused).toBe(true);

  await panel.getByRole('button', { name: '挑选歌曲', exact: true }).click();
  await panel.getByRole('checkbox', { name: `选择 ${tracks[1].title}`, exact: true }).check();
  await panel
    .getByRole('group', { name: '挑选推荐歌曲' })
    .getByRole('button', { name: '加入歌单…', exact: true })
    .click();
  const dialog = page.getByRole('dialog', { name: '加入歌单', exact: true });
  await chooseOption(dialog.getByRole('combobox', { name: '目标歌单' }), 'new');
  const playlistName = `我的今日挑选-${info.project.name}`;
  await dialog.getByLabel('歌单名称').fill(playlistName);
  await dialog.getByRole('button', { name: '确认加入' }).click();
  await expect(dialog).not.toBeVisible();
  const lists = await (await page.request.get('/api/v1/playlists?limit=100')).json();
  const saved = lists.items.find((list: any) => list.name === playlistName);
  expect(saved).toBeTruthy();
  const content = await (await page.request.get(`/api/v1/playlists/${saved.id}/tracks`)).json();
  expect(content.items.map((track: any) => track.id)).toEqual([tracks[1].id]);
  expect((await audio(page)).paused).toBe(true);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.screenshot({
    path: `../../artifacts/daily-actions-${info.project.name}.png`,
    fullPage: true,
  });
  await panel.getByRole('button', { name: '播放 ' + tracks[1].title, exact: true }).press('Enter');
  await expect.poll(async () => (await audio(page)).source).not.toBe(before.source);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
});

test('每日推荐加入已有歌单失败保留所选，可重试且不重复创建歌单', async ({ page }) => {
  const { tracks } = await fixture(page);
  const panel = page.getByRole('region', { name: '推荐', exact: true });
  let creates = 0,
    writes = 0;
  const list = {
    id: 'daily-retry',
    name: '失败重试歌单',
    kind: 'manual',
    version: 1,
    track_count: 0,
    duration_ms: 0,
    cover_track_id: null,
  };
  await page.route('**/api/v1/playlists', async (route) => {
    if (route.request().method() !== 'POST') return route.fallback();
    creates++;
    return route.fulfill({ json: list });
  });
  await page.route('**/api/v1/playlists/daily-retry', (route) => route.fulfill({ json: list }));
  await page.route('**/api/v1/playlists/daily-retry/tracks', (route) => {
    writes++;
    expect(route.request().postDataJSON().track_ids).toEqual([tracks[0].id]);
    return route.fulfill(
      writes === 1
        ? { status: 409, json: { detail: 'playlist_version_conflict' } }
        : { json: { ...list, version: 2, track_count: 1 } },
    );
  });
  await panel.getByRole('button', { name: '挑选歌曲', exact: true }).click();
  await panel.getByRole('checkbox', { name: `选择 ${tracks[0].title}`, exact: true }).check();
  await panel
    .getByRole('group', { name: '挑选推荐歌曲' })
    .getByRole('button', { name: '加入歌单…' })
    .click();
  const dialog = page.getByRole('dialog', { name: '加入歌单', exact: true });
  await chooseOption(dialog.getByRole('combobox', { name: '目标歌单' }), 'new');
  await dialog.getByLabel('歌单名称').fill(list.name);
  await dialog.getByRole('button', { name: '确认加入' }).click();
  await expect(dialog.getByRole('alert')).toContainText('歌单已创建');
  await expect(dialog).toContainText('已选 1 首');
  await dialog.getByRole('button', { name: '确认加入' }).click();
  await expect(dialog).not.toBeVisible();
  expect(creates).toBe(1);
  expect(writes).toBe(2);
});

test('找歌首次拼音选词不重写面板，支持续输、插入、清空和切页恢复', async ({ page }) => {
  const { calls } = await fixture(page);
  const panel = page.locator('.ai-discover');
  await panel.locator('summary').click();
  const input = panel.getByLabel('找歌或生成歌单', { exact: true });
  await input.click();
  const changes = await input.evaluateHandle((el) => {
    const writes: string[] = [];
    const observer = new MutationObserver((entries) => {
      for (const entry of entries) writes.push(entry.attributeName ?? entry.type);
    });
    observer.observe(el.closest('details')!, { attributeFilter: ['open'] });
    observer.observe(el, { childList: true });
    return writes;
  });
  const cdp = await page.context().newCDPSession(page);
  const compose = async (pinyin: string, text: string) => {
    await cdp.send('Input.imeSetComposition', {
      text: pinyin,
      selectionStart: pinyin.length,
      selectionEnd: pinyin.length,
    });
    await cdp.send('Input.insertText', { text });
  };
  await compose('xusong', '许嵩');
  await expect(input).toBeFocused();
  await expect(input).toHaveJSProperty('selectionStart', 2);
  await compose('dege', '的歌');
  await input.press('ArrowLeft');
  await compose('xin', '新');
  await expect(input).toHaveValue('许嵩的新歌');
  await expect(input).toHaveJSProperty('selectionStart', 4);
  expect(await changes.jsonValue()).toEqual([]);
  await changes.dispose();
  await input.fill('');
  await expect(input).toBeFocused();
  await expect(panel.getByRole('button', { name: '生成候选' })).toBeDisabled();
  await compose('xusong', '许嵩');
  await section(page, '全部歌曲');
  await section(page, '推荐');
  await expect(input).toHaveValue('许嵩');
  expect(calls.discover).toHaveLength(0);
});

test('找歌仅在 Last.fm 返回 33 时说明应用密钥的 Pro 限制', async ({ page }) => {
  const { daily } = await fixture(page);
  const sources = ['lastfm_similar', 'lastfm_charts'];
  let code = 'lastfm_error_33';
  await page.route('**/api/v1/ai/discover', (route) =>
    route.fulfill({
      json: {
        ...daily,
        title: '本地结果',
        mode: 'local',
        degraded: true,
        source_status: [
          ...daily.source_status,
          ...sources.map((id) => ({ id, status: 'unavailable', error_code: code, matched: 0 })),
        ],
        warnings: sources.map((source) => ({ source, code })),
      },
    }),
  );
  const panel = page.locator('.ai-discover');
  await panel.locator('summary').click();
  await panel.locator('textarea').fill('许嵩');
  const generate = panel.getByRole('button', { name: '生成候选', exact: true });
  await generate.click();
  const provenance = panel.locator('.recommendation-provenance');
  await provenance.locator('summary').click();
  await expect(provenance.getByText(/API Key.*Pro/)).toHaveCount(1);
  await expect(provenance).not.toContainText('本次来源查询未完成');
  await expect(panel.getByRole('button', { name: '试听候选' })).toBeEnabled();
  code = 'provider_request_timeout';
  await panel.getByRole('button', { name: '修改需求' }).click();
  await generate.click();
  await expect(provenance).toContainText('本次来源查询未完成');
  await expect(provenance).not.toContainText('Pro');
});

test('相似艺人未获授权或未找到唯一艺人时说明下一步，保留本库试听', async ({ page }) => {
  const { daily } = await fixture(page);
  const warnings = [
    { source: 'apple_music_charts', code: 'provider_disabled' },
    { source: 'listenbrainz_artists', code: 'musicbrainz_disabled' },
    { source: 'listenbrainz_artists', code: 'musicbrainz_no_match' },
    { source: 'listenbrainz_artists', code: 'listenbrainz_empty_seed' },
    { source: 'apple_music_charts', code: 'source_call_budget_exhausted' },
  ];
  await page.route('**/api/v1/ai/discover', (route) =>
    route.fulfill({
      json: {
        ...daily,
        title: '本地结果',
        mode: 'local',
        degraded: true,
        source_status: [
          ...daily.source_status,
          { id: 'apple_music_charts', status: 'unavailable', matched: 0 },
          { id: 'listenbrainz_artists', status: 'unavailable', matched: 0 },
        ],
        warnings,
      },
    }),
  );
  const panel = page.locator('.ai-discover');
  await panel.locator('summary').click();
  await panel.locator('textarea').fill('找歌');
  await panel.getByRole('button', { name: '生成候选', exact: true }).click();
  const provenance = panel.locator('.recommendation-provenance');
  await provenance.locator('summary').click();
  for (const reason of [
    '启用联网资料',
    '启用 MusicBrainz',
    '未能确认唯一艺人',
    '先收听或收藏',
    '联网次数或时间已用完',
  ])
    await expect(provenance).toContainText(reason);
  await expect(provenance).not.toContainText('Pro');
  await expect(panel.getByRole('button', { name: '试听候选' })).toBeEnabled();
  await provenance.evaluate((el) => el.scrollIntoView({ block: 'center' }));
  await captureExperience(page, 'recommendation-source-failures');
});
