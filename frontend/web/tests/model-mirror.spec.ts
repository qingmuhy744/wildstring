import { expect, type Page } from '@playwright/test';
import {
  answerConfirmation,
  assertLayoutInvariants,
  expectRenderedTheme,
  grantRole,
  leaveSettings,
  login,
  manageTab,
  test,
} from './helpers';

const manifest = '/api/v1/models/on-device';
const management = '/api/v1/manage/on-device-models/';

// 读取隔离服务的真实清单。所有管理请求都在浏览器侧应答，避免触发上游下载。
async function mirror(page: Page, { noSpace = false } = {}) {
  const voice = {
    pack_id: 'zonos3-mini',
    status: 'idle',
    downloaded_bytes: 0,
    expected_size_bytes: 1_115_476_064,
  };
  const translation = {
    pack_id: 'hy-mt3-1.8b-q4_k_m',
    status: 'partial',
    downloaded_bytes: 337_108_040,
    expected_size_bytes: 1_348_432_160,
  };
  const reads: string[] = [];
  const writes: string[] = [];
  await page.route('**' + management + '**', (route) => {
    const method = route.request().method();
    const path = new URL(route.request().url()).pathname.slice(management.length);
    const pack = [voice, translation].find(
      (p) => path === p.pack_id + (method === 'POST' ? '/prefetch' : ''),
    );
    if (!pack) return route.fulfill({ status: 404 });
    const failure = noSpace ? 'model_storage_error' : 'model_source_unavailable';
    if (method === 'GET') {
      reads.push(path);
      const error = pack.status === 'failed' ? failure : undefined;
      return route.fulfill({ json: { ...pack, error } });
    }
    writes.push(method + ' ' + path);
    if (method === 'POST') {
      if (noSpace) {
        pack.status = 'failed';
        return route.fulfill({ status: 507, json: { detail: failure } });
      }
      pack.status = 'downloading';
      pack.downloaded_bytes = pack.expected_size_bytes / 2;
      return route.fulfill({ status: 202, json: { pack_id: pack.pack_id, status: pack.status } });
    }
    if (method === 'DELETE') {
      pack.status = 'idle';
      pack.downloaded_bytes = 0;
      return route.fulfill({ status: 204 });
    }
    return route.fulfill({ status: 405 });
  });
  const card = page.getByRole('region', { name: '端侧模型镜像' });
  const speech = card.getByRole('article', { name: /ZONOS3-Mini/ });
  const translate = card.getByRole('article', { name: /Hy-MT3/ });
  return { voice, translation, reads, writes, card, speech, translate };
}

test('端侧模型按包预取、核验、确认清理和断点重试，完成、失败及离页后停止轮询', async ({ page }) => {
  await page.clock.install();
  await login(page);
  const { voice, translation, reads, writes, speech, translate } = await mirror(page);
  const expectPollingStopped = async () => {
    const count = reads.length;
    await page.clock.fastForward(6100);
    await page.evaluate(() => new Promise(requestAnimationFrame));
    expect(reads).toHaveLength(count);
  };
  await manageTab(page, '算力节点');
  const voiceStatus = speech.getByRole('status');
  const translationStatus = translate.getByRole('status');
  await expect(voiceStatus).toHaveText('未下载');
  await expect(translationStatus).toHaveText('部分下载');
  await expect(translate).toContainText('25%');
  await expectPollingStopped();
  expect(writes).toEqual([]);

  const clean = speech.getByRole('button', { name: '清理缓存' });
  const progress = speech.getByRole('progressbar', { name: /ZONOS3-Mini/ });
  await speech.getByRole('button', { name: '预取' }).click();
  await expect(voiceStatus).toHaveText('下载中');
  await expect(progress).toHaveAttribute('aria-valuenow', String(voice.expected_size_bytes / 2));
  await expect(progress).toHaveAttribute('aria-valuemax', String(voice.expected_size_bytes));
  await expect(progress).toHaveAttribute('aria-valuetext', /MB \/ .* GB · 50%/);
  await expect(clean).toBeDisabled();
  await expect(clean).toHaveAccessibleDescription(/下载或核验期间无法清理缓存/);
  voice.status = 'verifying';
  voice.downloaded_bytes = voice.expected_size_bytes;
  await page.clock.fastForward(2100);
  await expect(voiceStatus).toHaveText('核验中');
  await expect(clean).toBeDisabled();
  voice.status = 'ready';
  await page.clock.fastForward(2100);
  await expect(voiceStatus).toHaveText('已就绪');
  await expectPollingStopped();
  expect(reads.filter((id) => id === translation.pack_id)).toHaveLength(1);

  await clean.click();
  expect(await answerConfirmation(page, '取消')).toContain('ZONOS3-Mini');
  await expect(clean).toBeFocused();
  expect(writes).toEqual(['POST zonos3-mini/prefetch']);
  await clean.click();
  await answerConfirmation(page, '确认');
  await expect(voiceStatus).toHaveText('未下载');
  await expect(speech.getByRole('button', { name: '预取' })).toBeEnabled();

  await translate.getByRole('button', { name: '继续下载' }).click();
  await expect(translate).toContainText('50%');
  translation.status = 'failed';
  await page.clock.fastForward(2100);
  await expect(translationStatus).toHaveText('失败');
  await expect(translate.getByRole('alert')).toContainText('模型来源不可用');
  await expectPollingStopped();
  await translate.getByRole('button', { name: '重试' }).click();
  await expect(translationStatus).toHaveText('下载中');
  await expect(translate.getByRole('alert')).toHaveCount(0);
  expect(writes).toEqual([
    'POST zonos3-mini/prefetch',
    'DELETE zonos3-mini',
    'POST hy-mt3-1.8b-q4_k_m/prefetch',
    'POST hy-mt3-1.8b-q4_k_m/prefetch',
  ]);
  await leaveSettings(page);
  await expectPollingStopped();
});

test('清单重试后显示来源与许可，窄窗和明暗主题下进度、断点和存储失败提示可见', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await login(page);
  const { voice, card, speech, translate } = await mirror(page, { noSpace: true });
  voice.status = 'downloading';
  voice.downloaded_bytes = 663_150_624;
  let release!: () => void;
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  let attempts = 0;
  await page.route(
    '**' + manifest,
    async (route) => {
      if (++attempts === 1) {
        await held;
        return route.fulfill({ status: 503 });
      }
      const catalog = await (await route.fetch()).json();
      return route.fulfill({ json: { ...catalog, packs: [] } });
    },
    { times: 2 },
  );
  await manageTab(page, '算力节点');
  await expect(card.getByRole('status')).toBeVisible();
  release();
  await expect(card.getByRole('alert')).toContainText('无法加载模型清单');
  const retry = card.getByRole('button', { name: '重试' });
  await retry.click();
  await expect(card.getByRole('status')).toContainText('暂无可用的端侧模型');
  await retry.click();
  await expect(card.getByRole('article')).toHaveCount(2);
  await expect(speech).toContainText('Zyphra/ZONOS3-Mini');
  await expect(translate).toContainText('tencent/Hy-MT3-1.8B-GGUF');
  for (const row of [speech, translate]) await expect(row).toContainText('Apache-2.0');
  await expect(card).toContainText('kyoro1123/baybook');
  await expect(card).toContainText('GPL-3.0');
  await expect(speech).toContainText('59%');
  const resume = translate.getByRole('button', { name: '继续下载' });
  await expect(resume).toBeEnabled();
  const dir = process.env.WILDSTRING_MIRROR_EVIDENCE;
  for (const width of [1360, 820]) {
    await page.setViewportSize({ width, height: 960 });
    await card.evaluate((node) => node.scrollIntoView({ block: 'center', behavior: 'instant' }));
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      await expectRenderedTheme(page, theme);
      await expect(card).toBeInViewport({ ratio: 1 });
      await assertLayoutInvariants(page);
      for (const row of [speech, translate]) {
        expect(await row.evaluate((el) => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
      }
      const player = (await page.locator('.player').boundingBox())!;
      const bounds = (await card.boundingBox())!;
      expect(bounds.y + bounds.height).toBeLessThanOrEqual(player.y);
      if (dir)
        await page.screenshot({
          path: `${dir}/model-mirror-${width}-${theme}.png`,
          animations: 'disabled',
          scale: 'css',
        });
    }
  }
  await resume.click();
  await expect(translate.getByRole('button', { name: '重试' })).toBeEnabled();
  await expect(translate.getByRole('alert')).toContainText(/可用空间.*写入权限/);
  await expect(translate).toContainText('25%');
  await expect(speech).toContainText('下载中');
});

test('普通账号即使能管理音乐库也看不到镜像卡，不发送镜像管理请求', async ({ page }) => {
  await login(page);
  const headers = { 'X-Wildstring-Client': 'web' };
  const account = { username: 'mirror-' + Date.now(), password: 'mirror-test-password' };
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { ...account, profile: 'user' },
  });
  expect(created.status()).toBe(201);
  const [library] = await (await page.request.get('/api/v1/libraries')).json();
  await grantRole(page.request, 'music/' + library.id, (await created.json()).id, 'manager');
  await page.request.post('/api/v1/auth/logout', { headers });
  const session = await page.request.post('/api/v1/auth/login', { headers, data: account });
  expect(session.status()).toBe(200);
  const requests: string[] = [];
  await page.route('**' + management + '**', (route) => {
    requests.push(route.request().url());
    return route.fulfill({ status: 403, json: { detail: 'permission_denied' } });
  });
  await page.reload();
  await manageTab(page, '任务记录');
  await expect(page.getByRole('tab', { name: '算力节点' })).toHaveCount(0);
  await expect(page.getByRole('region', { name: '端侧模型镜像' })).toHaveCount(0);
  await leaveSettings(page);
  expect(requests).toEqual([]);
});
