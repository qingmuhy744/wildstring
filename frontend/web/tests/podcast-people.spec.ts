import { expect } from '@playwright/test';
import {
  chooseOption,
  audio,
  captureThemes,
  grantRole,
  login,
  podcastCatalog,
  section,
  test,
} from './helpers';

test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', 'Requires the isolated podcast fixture.');

test('逐字稿认领需明确记住声音，跨集预览选中后才应用，撤销保留后续人工修改', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const episode = '**/api/v1/podcasts/episodes/radio-6';
  const person = '**/api/v1/podcasts/people/person';
  const clip = { start: 1, end: 8 };
  let saved = false;
  let applied = false;
  let request: unknown;
  const line = { ...clip, text: '今天我想聊一聊，第一次听到这首歌的那个下午。' };
  await page.route(episode + '/transcript', (route) =>
    route.fulfill({
      json: {
        episode_id: 'radio-6',
        status: 'ready',
        can_edit: true,
        can_transcribe: true,
        transcription_available: true,
        transcription_online: true,
        job: null,
        transcript: { segments: [{ speaker: saved ? '小林' : '说话人 1', ...line }] },
      },
    }),
  );
  await page.route(episode + '/speakers*', (route) => {
    if (route.request().method() === 'PATCH') {
      request = route.request().postDataJSON();
      saved = true;
    }
    return route.fulfill({
      json: {
        transcript_version: saved ? 2 : 1,
        speakers: [
          {
            speaker_id: 'A',
            name: saved ? '小林' : '说话人 1',
            clip,
            duration: 7,
            remembered: saved,
            person_id: saved ? 'person' : null,
            can_remember: true,
            has_voice: true,
            reason: saved ? 'confirmed' : 'no_samples',
            candidates: [],
            segments: [{ ...line, index: 0, override: null }],
          },
        ],
        people: saved ? [{ id: 'person', name: '小林' }] : [],
      },
    });
  });
  const match = {
    episode_id: 'radio-5',
    episode_title: '午后广播特别节目',
    podcast_title: '午后广播测试',
    speaker_id: 'B',
    transcript_version: 7,
    name: '说话人 3',
    clip,
    score: 0.91,
  };
  await page.route(person, (route) =>
    route.fulfill({
      json: {
        id: 'person',
        name: '小林',
        appearances: applied ? [match] : [],
        batches: applied ? [{ id: 'batch', created_at: '2026-11-30T12:00:00Z', hit_count: 1 }] : [],
      },
    }),
  );
  await page.route(person + '/matches/preview', (route) =>
    route.fulfill({ json: { preview_digest: 'digest', matches: [match] } }),
  );
  await page.route(person + '/matches/apply', (route) => {
    applied = true;
    request = route.request().postDataJSON();
    return route.fulfill({ json: { episode_ids: ['radio-5'], applied: 1 } });
  });
  await page.route(person + '/matches/batch/undo', (route) => {
    applied = false;
    return route.fulfill({ json: { episode_ids: [], restored: 0, skipped: 1 } });
  });
  const row = page.locator('.podcast-episode-row').filter({ hasText: '第 6 集' }).first();
  const trigger = row.getByRole('button', { name: '逐字稿', exact: true });
  await trigger.click();
  const open = page.getByRole('button', { name: '确认说话人' });
  await open.click();
  const dialog = page.getByRole('dialog', { name: '确认说话人' });
  await dialog.getByRole('button', { name: /试听/ }).click();
  await dialog.getByRole('button', { name: /停止/ }).click();
  await chooseOption(dialog.getByRole('combobox', { name: '操作' }), { label: '新建人物' });
  await dialog.getByRole('textbox', { name: '姓名' }).fill('小林');
  const remember = dialog.getByRole('checkbox', { name: '记住这个声音' });
  await expect(remember).not.toBeChecked();
  await remember.check();
  for (const width of [1360, 820]) {
    await page.setViewportSize({ width, height: 900 });
    for (const theme of ['light', 'dark']) {
      await page.evaluate((value) => {
        localStorage.setItem('wildstring-theme', value);
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
      }, theme);
      await expect(dialog.getByRole('button', { name: '保存修改' })).toBeInViewport();
      expect(await dialog.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
      await page.screenshot({
        path: '../../artifacts/podcast-people-' + width + '-' + theme + '.png',
      });
    }
  }
  await dialog.getByRole('button', { name: '保存修改' }).click();
  await expect(dialog.getByRole('status')).toContainText('已保存');
  expect(request).toEqual({
    transcript_version: 1,
    cross_podcast: false,
    changes: [{ speaker_id: 'A', action: 'create', name: '小林', remember: true }],
  });
  await dialog.getByRole('button', { name: '查看出场与匹配' }).click();
  const profile = page.getByRole('dialog', { name: '小林' });
  await profile.getByRole('button', { name: '预览同节目匹配' }).click();
  const confirm = profile.getByRole('button', { name: /确认选中/ });
  await expect(confirm).toBeDisabled();
  await profile.getByRole('checkbox', { name: /特别节目/ }).check();
  expect(applied).toBe(false);
  await confirm.click();
  await expect(profile.getByRole('status')).toContainText('已确认');
  expect(request).toEqual({
    episode_id: 'radio-6',
    cross_podcast: false,
    preview_digest: 'digest',
    matches: [{ episode_id: 'radio-5', speaker_id: 'B', transcript_version: 7 }],
  });
  await profile.getByRole('button', { name: '撤销这批修改' }).click();
  await expect(profile.getByRole('status')).toContainText('保留后续修改 1 组');
  // Undo reports its result before the profile refresh allows Escape again.
  await expect(profile.getByRole('button', { name: '关闭', exact: true })).toBeEnabled();
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();
  await expect(page.locator('.episode-reading-lines')).toContainText('小林');
  await page.keyboard.press('Escape');
  await expect(trigger).toBeFocused();
  expect((await audio(page)).source).toBe('');
});

test('说话人长列表滚动不带动背景，过期修改需重新读取', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const path = '**/api/v1/podcasts/episodes/radio-6/';
  const segments = Array.from({ length: 40 }, (_, index) => ({
    index,
    start: index * 5,
    end: index * 5 + 4,
    text: '第' + (index + 1) + '段发言。' + '长句应在试听按钮前自动换行。'.repeat(5),
    speaker: '说话人 1',
    override: null,
  }));
  await page.route(path + 'transcript', (route) =>
    route.fulfill({
      json: {
        episode_id: 'radio-6',
        status: 'ready',
        can_edit: true,
        can_transcribe: true,
        transcription_available: true,
        transcription_online: true,
        job: null,
        transcript: { segments },
      },
    }),
  );
  let forbidden = false;
  await page.route(path + 'speakers*', (route) => {
    if (forbidden)
      return route.fulfill({ status: 403, json: { detail: 'transcription_forbidden' } });
    if (route.request().method() === 'PATCH')
      return route.fulfill({ status: 409, json: { detail: 'podcast_transcript_conflict' } });
    return route.fulfill({
      json: {
        transcript_version: 1,
        people: [],
        speakers: [
          {
            speaker_id: 'A',
            name: '说话人 1',
            clip: { start: 0, end: 4 },
            duration: 160,
            remembered: false,
            person_id: null,
            can_remember: false,
            has_voice: false,
            reason: 'missing_voice',
            candidates: [],
            segments,
          },
        ],
      },
    });
  });
  const trigger = page
    .locator('.podcast-episode-row')
    .filter({ hasText: '第 6 集' })
    .first()
    .getByRole('button', { name: '逐字稿', exact: true });
  await trigger.click();
  const outer = page.locator('.episode-dialog-description');
  const open = page.getByRole('button', { name: '确认说话人' });
  await open.click();
  const before = await outer.evaluate((el) => el.scrollTop);
  const dialog = page.getByRole('dialog', { name: '确认说话人' });
  const body = dialog.locator('.scroll-dialog-body');
  await chooseOption(dialog.getByRole('combobox', { name: '操作' }), { label: '拆出部分发言' });
  await dialog.getByRole('textbox', { name: '姓名' }).fill('另一位嘉宾');
  await dialog.getByRole('checkbox', { name: /第1段发言/ }).check();
  const scroll = () => body.evaluate((el) => el.scrollTop);
  await body.hover();
  await page.mouse.wheel(0, 100000);
  await expect
    .poll(async () => body.evaluate((el) => el.scrollHeight - el.clientHeight - el.scrollTop))
    .toBeLessThanOrEqual(1);
  await page.mouse.wheel(0, 500);
  await dialog.locator('header').hover();
  await page.mouse.wheel(0, -500);
  await expect(dialog.getByRole('button', { name: '保存修改' })).toBeInViewport();
  await body.hover();
  await page.mouse.wheel(0, -100000);
  await expect.poll(scroll).toBe(0);
  await page.mouse.wheel(0, -500);
  await page.mouse.move(4, 4);
  await page.mouse.wheel(0, 500);
  expect(await outer.evaluate((el) => el.scrollTop)).toBe(before);
  await dialog.getByRole('button', { name: '保存修改' }).click();
  await expect(dialog.getByRole('alert')).toContainText('已更新');
  forbidden = true;
  await dialog.getByRole('button', { name: '重新读取' }).click();
  await expect(dialog.getByRole('alert')).toContainText('需要节目管理权限');
  await expect(dialog.getByRole('button', { name: '重新读取' })).toHaveCount(0);
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();
  await outer.hover();
  await page.mouse.wheel(0, 400);
  await expect.poll(() => outer.evaluate((el) => el.scrollTop)).toBeGreaterThan(before);
  await page.keyboard.press('Escape');
  await expect(trigger).toBeFocused();
});

test('相近候选保留待确认状态，展示来源并支持排除', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const path = '**/api/v1/podcasts/episodes/radio-6/';
  const clip = { start: 3, end: 12 };
  const segments = [
    { ...clip, index: 0, text: '这句话还需要听一遍。', speaker: '说话人 1', override: null },
  ];
  await page.route(path + 'transcript', (route) =>
    route.fulfill({
      json: {
        episode_id: 'radio-6',
        status: 'ready',
        can_edit: true,
        can_transcribe: true,
        transcription_available: true,
        transcription_online: true,
        job: null,
        transcript: { segments },
      },
    }),
  );
  const people = [
    { id: 'a', name: '小林' },
    { id: 'b', name: '小雨' },
  ];
  let last: unknown;
  await page.route(path + 'speakers*', (route) => {
    if (route.request().method() === 'PATCH') last = route.request().postDataJSON();
    const candidates = people.slice(last ? 1 : 0).map((p) => ({
      person_id: p.id,
      name: p.name,
      episode_title: '夏日特辑 · ' + p.name,
      score: 0.89,
    }));
    return route.fulfill({
      json: {
        transcript_version: last ? 2 : 1,
        people,
        speakers: [
          {
            speaker_id: 'A',
            name: '说话人 1',
            clip,
            duration: 9,
            remembered: false,
            person_id: null,
            can_remember: true,
            has_voice: true,
            reason: last ? 'confirm' : 'ambiguous',
            candidates,
            segments,
          },
        ],
      },
    });
  });
  await page
    .locator('.podcast-episode-row')
    .filter({ hasText: '第 6 集' })
    .first()
    .getByRole('button', { name: '逐字稿', exact: true })
    .click();
  await page.getByRole('button', { name: '确认说话人' }).click();
  const dialog = page.getByRole('dialog', { name: '确认说话人' });
  await expect(dialog.getByRole('combobox', { name: '操作' })).toHaveAttribute(
    'data-value',
    'rename',
  );
  await expect(dialog.getByText(/夏日特辑/)).toHaveCount(2);
  await page.screenshot({ path: '../../artifacts/podcast-people-candidates.png' });
  await dialog.getByRole('button', { name: '不是此人' }).first().click();
  await expect(dialog.getByText(/夏日特辑/)).toHaveCount(1);
  expect(last).toEqual({
    transcript_version: 1,
    cross_podcast: false,
    changes: [{ speaker_id: 'A', action: 'reject', person_id: 'a' }],
  });
  await dialog.getByRole('button', { name: '选择此人' }).click();
  await expect(dialog.getByRole('combobox', { name: '人物', exact: true })).toHaveAttribute(
    'data-value',
    'b',
  );
  await expect(dialog.getByRole('checkbox', { name: '记住这个声音' })).not.toBeChecked();
});

test('节目人物只在查看时发现声音，自动归名可以撤销并排除，关闭后刷新', async ({ page }) => {
  await login(page);
  await podcastCatalog(page);
  let scans = 0;
  let undone = false;
  const clip = { start: 0, end: 8 };
  const point = {
    episode_id: 'radio-6',
    episode_title: '第 6 集 · 午后广播测试',
    speaker_id: 'B',
    name: '小林',
  };
  const person = { ...point, person_id: 'local', episodes: 32, samples: 2 };
  const api = '**/api/v1/podcasts/';
  await page.route(api + '*/people', (route) =>
    route.fulfill({
      json: {
        people: [person],
        automatic: undone ? [] : [{ ...point, score: 0.89 }],
      },
    }),
  );
  await page.route(api + '*/people/discovery', (route) => {
    scans++;
    return route.fulfill({
      json: {
        recurring: [{ ...point, clip, speaker_id: 'A', episodes: 8, name: '说话人 1' }],
        pending: Array.from({ length: 34 }, (_, i) => ({
          ...point,
          clip,
          episode_id: 'radio-' + i,
          episode_title:
            '第 ' +
            i +
            ' 集 · 这是一档标题特别特别长的播客，重复出现的声音需要试听后再确认。'.repeat(2),
          candidate: '小林',
          ambiguous: i === 0,
          score: 0.72,
        })),
      },
    });
  });
  await page.route(api + 'episodes/radio-6/speakers*', (route) => {
    if (route.request().method() === 'PATCH') {
      expect(route.request().postDataJSON().changes).toEqual([
        { action: 'reject', speaker_id: 'B', person_id: 'local' },
      ]);
      undone = true;
    }
    const speaker = {
      name: '说话人 1',
      speaker_id: 'A',
      clip,
      duration: 8,
      has_voice: true,
      can_remember: true,
      remembered: false,
      reason: 'no_samples',
      candidates: [],
      segments: [{ ...clip, index: 0, text: '早上好，今天一起听雨。' }],
    };
    return route.fulfill({
      json: {
        transcript_version: undone ? 3 : 2,
        people: [{ id: 'local', name: '小林' }],
        speakers: [
          speaker,
          {
            ...speaker,
            speaker_id: 'B',
            ...(undone
              ? { reason: 'rejected' }
              : { reason: 'confirmed', person_id: 'local', auto_score: 0.89, name: '小林' }),
          },
        ],
      },
    });
  });
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const open = page.getByRole('button', { name: '节目人物', exact: true });
  await open.click();
  const directory = page.getByRole('dialog', { name: '节目人物' });
  await expect(directory.getByText(/出场 32 集/)).toBeVisible();
  expect(scans).toBe(0);
  await directory.getByRole('button', { name: /常驻声音/ }).click();
  await expect(directory.getByText(/出现在 8 集/)).toBeVisible();
  await directory.getByRole('button', { name: '试听与确认' }).click();
  const create = page.getByRole('dialog', { name: '确认说话人' });
  await expect(create.getByRole('combobox', { name: '操作' })).toHaveAttribute(
    'data-value',
    'create',
  );
  await expect(create.getByRole('checkbox', { name: '记住这个声音' })).not.toBeChecked();
  await page.keyboard.press('Escape');
  await directory.getByRole('button', { name: /待确认/ }).click();
  await expect(directory.getByText(/多人声音接近/)).toBeVisible();
  expect(scans).toBe(1);
  for (const width of [1360, 820]) {
    await page.setViewportSize({ width, height: 900 });
    for (const theme of ['light', 'dark']) {
      await page.evaluate((value) => {
        localStorage.setItem('wildstring-theme', value);
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
      }, theme);
      await expect(directory).toBeVisible();
      expect(await directory.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(
        1,
      );
      await page.screenshot({
        path: '../../artifacts/show-voices-' + width + '-' + theme + '.png',
      });
    }
  }
  const body = directory.locator('.scroll-dialog-body');
  await body.hover();
  await page.mouse.wheel(0, 1000);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
  await directory.getByRole('button', { name: /自动归名/ }).click();
  await directory.getByRole('button', { name: /试听与确认/ }).click();
  const editor = page.getByRole('dialog', { name: '确认说话人' });
  await expect(editor.getByText(/自动归名 · 相似度 0.89/)).toBeVisible();
  await page.screenshot({ path: '../../artifacts/speaker-auto-review.png' });
  await editor.getByRole('button', { name: '撤销并排除此人' }).click();
  await expect(editor.getByRole('status')).toContainText('已保存');
  await page.keyboard.press('Escape');
  await expect(directory.getByText(/暂无自动归名/)).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();
  await page.route(api + '*/people', (route) => route.fulfill({ status: 503, json: {} }), {
    times: 1,
  });
  await open.click();
  await directory.getByRole('button', { name: '重新读取' }).click();
  await expect(directory.getByText(/出场 32 集/)).toBeVisible();
  await page.route(api + '*/people/discovery', (route) => route.fulfill({ status: 403, json: {} }));
  await directory.getByRole('button', { name: /待确认/ }).click();
  await expect(directory.getByRole('alert')).toContainText('需要节目管理权限');
  await expect(directory.getByText(/出场 32 集/)).toHaveCount(0);
});

test('节目人物按姓名或已选人物查发言，失权后清空，点时间从另一期的原句播放', async ({
  page,
}, info) => {
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const base = '**/api/v1/podcasts/';
  const hit = {
    episode_id: 'radio-5',
    podcast_title: '午后广播测试',
    episode_title: '第 5 集：给午后的一封声音来信',
    index: 5,
    start: 7.5,
    end: 9,
    text: '那天午后，雨打在玻璃上。',
  };
  await page.route(base + 'radio-test/people', (route) =>
    route.fulfill({
      json: {
        people: [
          {
            person_id: 'p',
            name: '小林',
            episode_id: 'radio-6',
            speaker_id: 'A',
            episodes: 2,
            samples: 1,
          },
        ],
        automatic: [],
      },
    }),
  );
  let params: URLSearchParams | undefined;
  await page.route(base + 'people/search?*', (route) => {
    params = new URL(route.request().url()).searchParams;
    return route.fulfill({
      json: { items: params.get('q') === '无匹配' ? [] : [hit], has_more: false },
    });
  });
  await page.getByRole('button', { name: '节目人物', exact: true }).click();
  const directory = page.getByRole('dialog', { name: '节目人物' });
  await directory.getByRole('button', { name: '查看发言' }).click();
  const jump = directory.getByRole('button', { name: /从 0:07 播放.*第 5 集/ });
  await expect(jump).toBeVisible();
  expect(params?.get('person_id')).toBe('p');
  await page.route(
    base + 'episodes/radio-5',
    (route) => route.fulfill({ status: 404, json: { detail: 'podcast_episode_not_found' } }),
    { times: 1 },
  );
  await jump.click();
  await expect(directory.getByRole('alert')).toContainText('不再有访问权限');
  await expect(directory.getByText(hit.text)).toHaveCount(0);
  expect((await audio(page)).source).toBe('');
  const name = directory.getByRole('searchbox', { name: '姓名' });
  const keyword = directory.getByRole('searchbox', { name: /发言关键词/ });
  await name.fill('青禾');
  await keyword.fill('无匹配');
  await keyword.press('Enter');
  await expect(directory.getByText(/没有找到已确认的发言/)).toBeVisible();
  await keyword.fill('午后');
  await keyword.press('Enter');
  await expect(jump).toBeVisible();
  expect(params?.get('name')).toBe('青禾');
  expect(params?.get('q')).toBe('午后');
  expect(params?.has('person_id')).toBe(false);
  await page.setViewportSize({ width: 820, height: 700 });
  await captureThemes(page, directory, info, 'speech-search');
  await jump.click();
  await expect(directory).toHaveCount(0);
  await expect.poll(async () => (await audio(page)).source).toContain('/episodes/radio-5/stream');
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  expect((await audio(page)).time).toBeGreaterThanOrEqual(7.5);
  expect((await audio(page)).time).toBeLessThan(11);
});

test('只读播客成员可以按姓名查发言，不加载管理目录或声纹', async ({ page }) => {
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const credentials = { username: 'podcast-listener', password: 'fixture-listener-password' };
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...credentials, library_ids: [] },
  });
  await grantRole(page.request, 'podcast/family', (await created.json()).id, 'viewer');
  await page.request.post('/api/v1/auth/logout', { headers });
  await page.request.post('/api/v1/auth/login', { headers, data: credentials });
  await page.reload();
  await section(page, '播客');
  await page.getByRole('tab', { name: '播客库', exact: true }).click();
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  const requests: string[] = [];
  page.on('request', (req) => {
    const path = new URL(req.url()).pathname;
    if (path.includes('/people') || path.endsWith('/speakers')) requests.push(path);
  });
  await page.getByRole('button', { name: '查找发言', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '查找发言' });
  await expect(dialog.getByRole('button', { name: /待确认|自动归名/ })).toHaveCount(0);
  const name = dialog.getByRole('searchbox', { name: '姓名' });
  await name.fill('尚未登记的人物');
  await name.press('Enter');
  await expect(dialog.getByText(/没有找到已确认的发言/)).toBeVisible();
  expect(requests).toEqual(['/api/v1/podcasts/people/search']);
});
