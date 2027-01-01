import { expect } from '@playwright/test';
import { pluginZip } from './plugin-fixture';
import {
  confirmWithKeyboard,
  chooseOption,
  captureThemes,
  login,
  audio,
  manageTab,
  test,
} from './helpers';

const zip = pluginZip('browser-source', '浏览器合成来源', { qrLogin: true });

test('ZIP 导入、扫码、配置、测试、升级及导出使用真实后端', async ({ page }, info) => {
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  if (info.project.name === 'mobile')
    await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'manage');
  else await page.getByRole('button', { name: '管理中心', exact: true }).click();
  await manageTab(page, '音乐数据源');
  const panel = page.locator('.source-plugins');
  await expect(panel).toContainText('服务器支持插件协议 ABI v3');
  await expect(panel.locator('.source-plugin-card')).toHaveCount(0);
  await expect(panel).toContainText('尚未安装插件');
  for (const theme of ['light', 'dark']) {
    await page.evaluate((theme) => (document.documentElement.dataset.theme = theme), theme);
    await panel.screenshot({
      path: `../../artifacts/050-verification/source-plugins-empty-${theme}-${info.project.name}.png`,
    });
  }
  await panel
    .getByLabel('数据源插件 ZIP', { exact: true })
    .setInputFiles({ name: 'synthetic.zip', mimeType: 'application/zip', buffer: zip });
  await panel.getByRole('button', { name: '导入插件', exact: true }).click();
  const plugin = panel.locator('article').filter({ hasText: '浏览器合成来源' });
  await expect(plugin).toContainText('插件 1.0.0 · ABI v3 · native');
  const qr = plugin.getByRole('button', { name: '扫码登录' });
  await qr.click();
  const scan = page.getByRole('dialog', { name: '扫码登录' });
  await expect(scan).toContainText('等待扫码');
  await expect(scan.locator('svg[role="img"]')).toBeVisible();
  await expect(scan).toContainText('请使用合成来源扫码');
  await expect(scan).toContainText('已扫码，请在手机上确认');
  await scan.screenshot({ path: info.outputPath('plugin-qr-scanned.png') });
  await expect(scan).toBeHidden();
  await expect(qr).toBeFocused();
  await expect(plugin).toContainText('登录成功');
  await expect(plugin.getByLabel('Cookie')).toHaveAttribute('placeholder', '已保存，留空保留');
  await expect(plugin.getByLabel('Cookie')).toHaveValue('');
  await expect(plugin.getByLabel('启用此插件')).not.toBeChecked();
  await plugin.getByLabel('启用此插件').check();
  await expect(
    plugin.getByRole('button', { name: '测试 浏览器合成来源', exact: true }),
  ).toBeDisabled();
  await expect(plugin).toContainText('有未保存的设置，请先保存，再测试或升级。');
  await plugin.getByRole('button', { name: '保存 浏览器合成来源', exact: true }).click();
  await expect(plugin.locator('.plugin-operation-result')).toContainText('已保存');
  await plugin.getByRole('button', { name: '测试 浏览器合成来源', exact: true }).click();
  await expect(plugin.locator('.plugin-test-result')).toContainText('已响应');
  for (const theme of ['light', 'dark']) {
    await page.evaluate((theme) => (document.documentElement.dataset.theme = theme), theme);
    await panel.screenshot({
      path: `../../artifacts/050-verification/source-plugins-enabled-${theme}-${info.project.name}.png`,
    });
  }
  await expect(plugin.locator('.plugin-operation-result')).toContainText('已保存');
  await page.route('**/api/v1/manage/source-plugins/browser-source/test', (route) =>
    route.fulfill({ status: 409, json: { detail: 'source_plugin_configuration_changed' } }),
  );
  await plugin.getByRole('button', { name: '测试 浏览器合成来源', exact: true }).click();
  await expect(plugin.locator('.plugin-test-result')).toContainText('配置已变化');
  const exported = await page.request.get('/api/v1/manage/source-plugins/browser-source/export');
  expect(await exported.body()).toEqual(zip);
  await page.screenshot({
    path: `../../artifacts/050-verification/source-plugins-${info.project.name}.png`,
    fullPage: true,
  });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  const maintenance = plugin.locator('.plugin-maintenance');
  await maintenance.getByText('版本与维护', { exact: true }).click();
  await expect(
    maintenance.getByRole('button', { name: '卸载 浏览器合成来源', exact: true }),
  ).toBeDisabled();
  const current = (
    await (await page.request.get('/api/v1/manage/source-plugins')).json()
  ).items.find((p: { id: string }) => p.id === 'browser-source');
  await maintenance
    .getByLabel('浏览器合成来源 升级 ZIP', { exact: true })
    .setInputFiles({ name: 'upgrade.zip', mimeType: 'application/zip', buffer: zip });
  expect(
    (await (await page.request.get('/api/v1/manage/source-plugins')).json()).items.find(
      (p: { id: string }) => p.id === 'browser-source',
    ).version,
  ).toBe(current.version);
  await maintenance.getByRole('button', { name: '确认升级', exact: true }).click();
  await expect(plugin.getByRole('alert')).toContainText('更高版本');
  await maintenance.getByLabel('浏览器合成来源 升级 ZIP', { exact: true }).setInputFiles({
    name: 'wildstring-browser-source-api3-1.0.1.zip',
    mimeType: 'application/zip',
    buffer: pluginZip('browser-source', '浏览器合成来源', { version: '1.0.1' }),
  });
  const uploaded = page.waitForRequest(
    (request) => request.method() === 'POST' && request.url().includes('/source-plugins/import?'),
  );
  await maintenance.getByRole('button', { name: '确认升级', exact: true }).click();
  const request = await uploaded;
  expect(new URL(request.url()).searchParams.get('expected_version')).toBe(String(current.version));
  expect(new URL(request.url()).searchParams.get('expected_id')).toBe('browser-source');
  await expect(plugin.locator('.plugin-operation-result')).toContainText('已升级并停用');
  await expect(plugin).toContainText('插件 1.0.1 · ABI v3 · native');
  await expect(plugin.getByLabel('启用此插件')).not.toBeChecked();
  await expect(maintenance.getByLabel('浏览器合成来源 升级 ZIP', { exact: true })).toHaveValue('');
  await confirmWithKeyboard(
    maintenance.getByRole('button', { name: '卸载 浏览器合成来源', exact: true }),
  );
  await expect(plugin).toHaveCount(0);
  await expect(panel.locator('.plugin-import-result')).toContainText('已卸载');
});

test('手动专辑与单曲调整可叠加归零，保持实际音频播放', async ({ page }, info) => {
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  const gainBtn = page.getByRole('button', { name: '响度', exact: true });
  await gainBtn.click();
  const panel = page.getByRole('dialog', { name: '响度均衡与手动调整' });
  await expect(panel).toBeFocused();
  await expect(panel.getByRole('button', { name: '关闭响度设置', exact: true })).not.toBeFocused();
  await expect(panel.getByRole('button', { name: '关闭', exact: true })).not.toBeFocused();
  await expect(panel.getByRole('checkbox', { name: /根据峰值防止削波/ })).toHaveCSS(
    'accent-color',
    'rgb(175, 69, 37)',
  );
  await panel.getByLabel('专辑增益 dB', { exact: true }).fill('-3');
  await panel.getByRole('button', { name: '保存专辑调整', exact: true }).click();
  await expect(panel.getByRole('status')).toContainText('已保存');
  await panel.getByLabel('单曲增益 dB', { exact: true }).fill('-2');
  await panel.getByRole('button', { name: '保存单曲调整', exact: true }).click();
  await expect(panel).toContainText('实际 -5.0');
  await captureThemes(page, panel, info, 'gain-dialog', { viewport: true });
  await panel.locator('.scroll-dialog-body').evaluate((el) => {
    el.scrollTop = el.scrollHeight;
  });
  await captureThemes(page, panel, info, 'gain-dialog-stats', { viewport: true });
  await page.screenshot({
    path: `../../artifacts/050-verification/playback-gain-${info.project.name}.png`,
  });
  expect((await audio(page)).paused).toBe(false);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await panel.getByRole('button', { name: '归零专辑', exact: true }).click();
  await expect(panel).toContainText('实际 -2.0');
  await panel.getByRole('button', { name: '归零单曲', exact: true }).click();
  await expect(panel).toContainText('实际 0.0');
  await page.keyboard.press('Escape');
  await expect(panel).toHaveCount(0);
  await expect(gainBtn).toBeFocused();
});

async function pluginFixture(
  page: import('@playwright/test').Page,
  project: string,
  expired = false,
) {
  let items = [
    '合成音源一 / Example Lyrics',
    '合成音源二 / Example Catalog',
    '合成音源三 / Example Music',
  ].map((name, i) => ({
    id: `preview-${i}`,
    name,
    version: 3,
    plugin_version: i === 1 ? '2.0.0' : '1.1.3',
    api_version: i === 1 ? 2 : 3,
    runtime: i === 1 ? '' : 'wasm',
    available: i !== 1,
    enabled: i !== 1,
    metadata_enabled: true,
    lyrics_enabled: true,
    priority: 50,
    upstream: 'https://example.com/plugin',
    license: 'GPL-3.0-only',
    config: { base_url: 'https://example.com/service' },
    configured_secrets: ['cookie'],
    capabilities: expired && i === 0 ? ['lyrics', 'qr_login'] : ['lyrics'],
    auth_status: expired && i === 0 ? 'expired' : 'ok',
    settings: [
      { key: 'base_url', label: '外部服务地址（可选）', type: 'url' },
      { key: 'cookie', label: '平台 Cookie（可选，留空保留）', type: 'secret' },
    ],
  }));
  await page.route('**/api/v1/manage/source-plugins', (route) =>
    route.fulfill({ json: { api_version: 3, items } }),
  );
  await page.addInitScript(() => localStorage.setItem('wildstring:theme', 'light'));
  await login(page);
  if (project === 'mobile')
    await chooseOption(page.getByRole('combobox', { name: '浏览方式' }), 'manage');
  else await page.getByRole('button', { name: '管理中心', exact: true }).click();
  await manageTab(page, '音乐数据源');
  const panel = page.locator('.source-plugins');
  await expect(panel.locator('.source-plugin-card')).toHaveCount(3);
  return {
    panel,
    setItems: (next: typeof items) => {
      items = next;
    },
    getItems: () => items,
  };
}

test('插件扫码登录仅对支持的来源开放，过期可重扫，关闭后不再轮询', async ({ page }, info) => {
  const { panel } = await pluginFixture(page, info.project.name, true);
  await page.setViewportSize({ width: 820, height: 900 });
  const open = panel.getByRole('button', { name: '扫码登录' });
  await expect(open).toHaveCount(1);
  await expect(panel).toContainText('登录已过期 · 请重新扫码');
  const dialog = page.getByRole('dialog', { name: '扫码登录' });
  let starts = 0,
    polls = 0;
  let image = '';
  await page.route('**/preview-0/qr-login/start', (route) => {
    expect(route.request().postDataJSON()).toEqual({});
    return route.fulfill({
      json: {
        login_id: 'qr-' + ++starts,
        expires_in: 60,
        qr_url: 'https://example.org/login',
        qr_image_data_url: image,
      },
    });
  });
  await page.route('**/preview-0/qr-login/poll', (route) => {
    expect(route.request().postDataJSON()).toEqual({ login_id: 'qr-1' });
    polls++;
    return route.fulfill({ json: { status: 'expired' } });
  });
  await page.clock.install({ time: new Date(2026, 0, 1) });
  await page.clock.pauseAt(new Date(2026, 0, 1, 0, 0, 1));
  await open.click();
  const code = dialog.getByRole('img', { name: '登录二维码' });
  await expect(code).toBeVisible();
  image = 'data:image/png;base64,' + (await code.screenshot()).toString('base64');
  await page.clock.fastForward(1999);
  expect(polls).toBe(0);
  await page.clock.fastForward(1);
  await expect(dialog).toContainText('二维码已过期');
  await dialog.getByRole('button', { name: '重新扫码' }).click();
  await expect(code).toHaveAttribute('src', image);
  await expect(dialog).toContainText('等待扫码');
  for (const width of [820, 1360]) {
    await page.setViewportSize({ width, height: 900 });
    for (const theme of ['light', 'dark']) {
      await page.evaluate((value) => (document.documentElement.dataset.theme = value), theme);
      await expect(code).toHaveCSS('background-color', 'rgb(255, 255, 255)');
      await expect(code).toHaveCSS('padding', '12px');
      await expect(code).toHaveCSS('border-radius', '10px');
      await expect(code).toHaveCSS('image-rendering', 'pixelated');
      await page.screenshot({ path: info.outputPath(`plugin-qr-${width}-${theme}.png`) });
    }
  }
  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
  await expect(open).toBeFocused();
  await page.clock.fastForward(2100);
  expect(starts).toBe(2);
  expect(polls).toBe(1);
});

test('插件轮询短暂断网后可继续，连续三次失败才提示重新扫码', async ({ page }, info) => {
  const { panel } = await pluginFixture(page, info.project.name, true);
  await page.route('**/preview-0/qr-login/start', (route) =>
    route.fulfill({
      json: { login_id: 'resumable', expires_in: 60, qr_url: 'https://example.org' },
    }),
  );
  let polls = 0;
  await page.route('**/preview-0/qr-login/poll', (route) => {
    expect(route.request().postDataJSON()).toEqual({ login_id: 'resumable' });
    return ++polls === 3 ? route.fulfill({ json: { status: 'scanned' } }) : route.abort();
  });
  await panel.getByRole('button', { name: '扫码登录' }).click();
  const dialog = page.getByRole('dialog', { name: '扫码登录' });
  await expect(dialog).toContainText('已扫码', { timeout: 10000 });
  await expect(dialog.getByRole('alert')).toBeVisible({ timeout: 10000 });
  expect(polls).toBe(6);
  await expect(dialog.getByRole('button', { name: '重新扫码' })).toBeVisible();
});

test('ZIP 拖放和选取校验不会自动上传，取消与重新选择可用', async ({ page }, info) => {
  const { panel } = await pluginFixture(page, info.project.name);
  let requests = 0;
  await page.route('**/api/v1/manage/source-plugins/import*', (route) => {
    requests++;
    return route.fulfill({ json: {} });
  });
  const importer = panel.locator('.plugin-import');
  const input = importer.getByLabel('数据源插件 ZIP', { exact: true });
  const action = importer.getByRole('button', { name: '导入插件', exact: true });
  const drop = importer.locator('.plugin-dropzone');
  await expect(action).toBeDisabled();
  await input.setInputFiles({
    name: 'wrong.txt',
    mimeType: 'text/plain',
    buffer: Buffer.from('wrong'),
  });
  await expect(importer.getByRole('alert')).toContainText('.zip');
  await input.setInputFiles({
    name: 'empty.zip',
    mimeType: 'application/zip',
    buffer: Buffer.alloc(0),
  });
  await expect(importer.getByRole('alert')).toContainText('空的');
  const large = await page.evaluateHandle(() => {
    const transfer = new DataTransfer();
    transfer.items.add(new File([new Uint8Array(16 * 1024 * 1024 + 1)], 'large.zip'));
    return transfer;
  });
  await drop.dispatchEvent('drop', { dataTransfer: large });
  await large.dispose();
  await expect(importer.getByRole('alert')).toContainText('超过 16 MiB');
  const multiple = await page.evaluateHandle(() => {
    const transfer = new DataTransfer();
    transfer.items.add(new File(['PK1'], 'one.zip'));
    transfer.items.add(new File(['PK2'], 'two.zip'));
    return transfer;
  });
  await drop.dispatchEvent('drop', { dataTransfer: multiple });
  await multiple.dispose();
  await expect(importer.getByRole('alert')).toContainText('一个插件');
  const valid = await page.evaluateHandle((bytes) => {
    const transfer = new DataTransfer();
    transfer.items.add(
      new File([new Uint8Array(bytes)], 'rock-lyrics.ZIP', { type: 'application/zip' }),
    );
    return transfer;
  }, Array.from(zip));
  await drop.dispatchEvent('dragenter', { dataTransfer: valid });
  await expect(drop).toHaveClass(/is-dragging/);
  await drop.dispatchEvent('drop', { dataTransfer: valid });
  await valid.dispose();
  await expect(drop).not.toHaveClass(/is-dragging/);
  await expect(importer).toContainText('rock-lyrics.ZIP');
  await expect(importer).toContainText('KiB');
  await expect(importer.getByRole('alert')).toHaveCount(0);
  await expect(action).toBeEnabled();
  expect(requests).toBe(0);
  const chooser = page.waitForEvent('filechooser');
  await importer.getByRole('button', { name: '重新选择', exact: true }).click();
  await (
    await chooser
  ).setFiles({ name: 'selected.zip', mimeType: 'application/zip', buffer: zip });
  await expect(importer).toContainText('selected.zip');
  await importer.getByRole('button', { name: '移除文件', exact: true }).click();
  await expect(importer).not.toContainText('selected.zip');
  await expect(action).toBeDisabled();
  expect(requests).toBe(0);
});

test('ZIP 上传反馈就地显示，处理中禁用重复提交，失败保留文件可重试', async ({ page }, info) => {
  const { panel, getItems, setItems } = await pluginFixture(page, info.project.name);
  const other = panel.getByRole('article', { name: '合成音源三 / Example Music', exact: true });
  await other.getByLabel('来源优先级').fill('7');
  let release: (() => void) | undefined;
  const submissions: Buffer[] = [];
  await page.route('**/api/v1/manage/source-plugins/import', async (route) => {
    submissions.push(route.request().postDataBuffer()!);
    if (submissions.length === 1) {
      await new Promise<void>((resolve) => {
        release = resolve;
      });
      return route.fulfill({ status: 422, json: { detail: 'source_plugin_invalid_zip' } });
    }
    const imported = { ...getItems()[0], id: 'new-preview', name: '新增测试来源', enabled: false };
    setItems([...getItems(), imported]);
    return route.fulfill({ json: imported });
  });
  const importer = panel.locator('.plugin-import');
  await importer
    .getByLabel('数据源插件 ZIP', { exact: true })
    .setInputFiles({ name: 'retry.zip', mimeType: 'application/zip', buffer: zip });
  await importer.getByRole('button', { name: '导入插件', exact: true }).click();
  await expect(
    importer.getByRole('button', { name: '正在上传并校验…', exact: true }),
  ).toBeDisabled();
  await expect(importer.getByRole('button', { name: '重新选择', exact: true })).toBeDisabled();
  await expect.poll(() => submissions.length).toBe(1);
  release!();
  await expect(importer.getByRole('alert')).toContainText('不符合格式');
  await expect(importer).toContainText('retry.zip');
  await importer.getByRole('button', { name: '导入插件', exact: true }).click();
  await expect(importer.locator('.plugin-import-result')).toContainText('已导入');
  await expect(importer).not.toContainText('retry.zip');
  await expect(panel.locator('.source-plugin-card')).toHaveCount(4);
  await expect(other.getByLabel('来源优先级')).toHaveValue('7');
  await expect(other).toContainText('未保存');
  expect(submissions).toEqual([zip, zip]);
  await expect(importer.getByRole('button', { name: '导入插件', exact: true })).toBeDisabled();
});

test('插件卡片层次、显式升级、错误反馈和浅深色窄屏布局', async ({ page }, info) => {
  const { panel, getItems, setItems } = await pluginFixture(page, info.project.name);
  const card = panel.getByRole('article', { name: '合成音源一 / Example Lyrics', exact: true });
  const maintenance = card.locator('.plugin-maintenance');
  await expect(maintenance).not.toHaveAttribute('open');
  await expect(card.getByLabel('启用此插件')).toBeChecked();
  await card.getByText('版本与维护', { exact: true }).click();
  await expect(
    maintenance.getByRole('button', { name: '卸载 合成音源一 / Example Lyrics', exact: true }),
  ).toBeDisabled();
  await expect(maintenance.getByRole('link', { name: '导出 ZIP', exact: true })).toHaveAttribute(
    'href',
    '/api/v1/manage/source-plugins/preview-0/export',
  );
  let attempts = 0;
  await page.route('**/api/v1/manage/source-plugins/import?*', (route) => {
    attempts++;
    const url = new URL(route.request().url());
    expect(url.searchParams.get('expected_id')).toBe('preview-0');
    expect(url.searchParams.get('expected_version')).toBe('3');
    if (attempts === 1)
      return route.fulfill({ status: 409, json: { detail: 'source_plugin_identity_conflict' } });
    setItems(
      getItems().map((p) =>
        p.id === 'preview-0' ? { ...p, version: 4, plugin_version: '1.1.4', enabled: false } : p,
      ),
    );
    return route.fulfill({ json: getItems()[0] });
  });
  await maintenance
    .getByLabel('合成音源一 / Example Lyrics 升级 ZIP', { exact: true })
    .setInputFiles({ name: 'fixture-update.zip', mimeType: 'application/zip', buffer: zip });
  expect(attempts).toBe(0);
  await maintenance.getByRole('button', { name: '确认升级', exact: true }).click();
  await expect(card.locator('.plugin-operation-result')).toContainText('插件 ID 不同');
  await expect(maintenance).toContainText('fixture-update.zip');
  await maintenance.getByRole('button', { name: '确认升级', exact: true }).click();
  await expect(card.locator('.plugin-operation-result')).toContainText('已升级并停用');
  await expect(card.getByLabel('启用此插件')).not.toBeChecked();
  await expect(card.getByLabel('外部服务地址（可选）')).toHaveValue('https://example.com/service');
  await expect(card.getByLabel('平台 Cookie（可选，留空保留）')).toHaveAttribute(
    'placeholder',
    '已保存，留空保留',
  );
  await expect(maintenance).not.toContainText('fixture-update.zip');
  await maintenance
    .getByRole('button', { name: '卸载 合成音源一 / Example Lyrics', exact: true })
    .scrollIntoViewIfNeeded();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await expect(maintenance.getByRole('button', { name: '确认升级', exact: true })).toBeDisabled();
  await expect(card.locator('.plugin-maintenance')).toHaveAttribute('open', '');
  for (const theme of ['light', 'dark']) {
    await page.evaluate((theme) => (document.documentElement.dataset.theme = theme), theme);
    await card.screenshot({
      path: `../../artifacts/0512-source-plugin-maintenance-${theme}-${info.project.name}.png`,
    });
    await maintenance.getByText('版本与维护', { exact: true }).click();
    await panel.screenshot({
      style: '.player { visibility: hidden; }',
      path: `../../artifacts/0512-source-plugin-overview-${theme}-${info.project.name}.png`,
    });
    await maintenance.getByText('版本与维护', { exact: true }).click();
  }
  if (info.project.name === 'desktop') {
    const line = await page.locator('.sidebar-bottom').evaluate((el) => ({
      border: getComputedStyle(el).borderTopStyle,
      width: getComputedStyle(el).borderTopWidth,
    }));
    expect(line).toEqual({ border: 'solid', width: '1px' });
    await page
      .locator('.sidebar')
      .screenshot({ path: '../../artifacts/0512-sidebar-separator.png' });
  }
});

test('迁移的 Python 插件只能换装同一来源的 ABI v3 包，换装后重新启用', async ({ page }, info) => {
  const { panel, getItems, setItems } = await pluginFixture(page, info.project.name);
  const card = panel.getByRole('article', { name: '合成音源二 / Example Catalog' });
  await expect(panel.getByRole('link', { name: /下载 ABI v3/ })).toHaveAttribute(
    'href',
    'https://github.com/qingmuhy744/wildstring-plugin/releases',
  );
  await expect(panel.getByRole('article', { name: '合成音源一 / Example Lyrics' })).toContainText(
    'ABI v3 · WASM',
  );
  await expect(card).toContainText('插件 2.0.0 · ABI v2 · Python');
  await expect(card).toContainText('wildstring-preview-1-api3-<version>.zip');
  await expect(card.getByLabel('启用此插件')).toBeHidden();
  await expect(card.getByRole('button', { name: /测试 合成音源二/ })).toHaveCount(0);
  await expect(card.getByRole('button', { name: /卸载 合成音源二/ })).toBeEnabled();
  for (const width of [1360, 900]) {
    await page.setViewportSize({ width, height: 900 });
    await captureThemes(page, card, info, 'migrated-' + width);
  }
  await page.route('**/api/v1/manage/source-plugins/import?*', (route) => {
    const url = new URL(route.request().url());
    expect(url.searchParams.get('expected_id')).toBe('preview-1');
    expect(url.searchParams.get('expected_version')).toBe('3');
    const upgraded = {
      ...getItems()[1],
      api_version: 3,
      runtime: 'wasm',
      plugin_version: '1.0.0',
      version: 4,
      available: true,
    };
    setItems(getItems().map((p) => (p.id === upgraded.id ? upgraded : p)));
    return route.fulfill({ json: upgraded });
  });
  await page.route('**/api/v1/manage/source-plugins/import', (route) =>
    route.fulfill({ status: 422, json: { detail: 'python_plugin_runtime_removed' } }),
  );
  const importer = panel.locator('.plugin-import');
  await importer.getByLabel('数据源插件 ZIP', { exact: true }).setInputFiles({
    name: 'legacy.zip',
    mimeType: 'application/zip',
    buffer: Buffer.from('legacy'),
  });
  await importer.getByRole('button', { name: '导入插件', exact: true }).click();
  await expect(importer.getByRole('alert')).toContainText('不再支持 Python v2');
  await expect(importer.getByRole('alert')).toContainText('ABI v3 ZIP');
  await card.getByLabel(/升级 ZIP$/).setInputFiles({
    name: 'wildstring-preview-1-api3-1.0.0.zip',
    mimeType: 'application/zip',
    buffer: zip,
  });
  await card.getByRole('button', { name: '确认升级' }).click();
  await expect(card).toContainText('插件 1.0.0 · ABI v3 · WASM');
  await expect(card.getByLabel('启用此插件')).toBeEnabled();
  await expect(card.getByLabel('启用此插件')).not.toBeChecked();
  await expect(card.getByLabel('外部服务地址（可选）')).toHaveValue('https://example.com/service');
});
