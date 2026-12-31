import { chooseOption, inspectOptions, mockAssistantModel } from './helpers';
import { section, test, manageTab, captureThemes } from './helpers';
import { expect, type Page } from '@playwright/test';
import { login } from './helpers';

test('回答逐步出现并渲染 Markdown，终态停止跟随且不加载外部图片', async ({ page }, info) => {
  await mockAssistantModel(page);
  await login(page);
  const answer = {
    id: 'stream-answer',
    role: 'assistant',
    content: '',
    partial: true,
    created_at: '2026-10-18T08:00:00Z',
  };
  const run = {
    id: 'stream-run',
    status: 'running',
    stage: 'model',
    draft_ids: [],
    tool_calls: 0,
    error_code: null,
    connection_id: null,
  };
  const conversation = {
    id: 'stream-layout-fixture',
    title: '逐步回答排版',
    created_at: '2026-10-18T08:00:00Z',
    connection_id: null,
    messages: [answer],
    runs: [run],
  };
  const external: string[] = [];
  page.on('request', (request) => {
    if (request.url().startsWith('https://example.com/')) external.push(request.url());
  });
  await page.route('**/api/v1/agent/conversations?*', (route) =>
    route.fulfill({ json: { items: [conversation], total: 1, limit: 100, offset: 0 } }),
  );
  await page.route('**/api/v1/agent/conversations/stream-layout-fixture', (route) =>
    route.fulfill({ json: conversation }),
  );
  await section(page, 'AI 助手');
  await page.getByRole('button', { name: '逐步回答排版', exact: true }).click();
  await expect(page.getByText('正在分析已有资料…', { exact: true })).toBeVisible();
  answer.content =
    '## 比对结果\n\n你的曲库中，共有 **125 首曲目**。\n\n### 最大缺口\n\n- 第一首歌曲\n- 第二首歌曲';
  run.stage = 'writing';
  await expect(page.getByRole('heading', { name: '比对结果', exact: true })).toBeVisible();
  await expect(page.locator('.assistant-markdown strong')).toHaveText('125 首曲目');
  await expect(page.getByText('正在生成 · 内容尚未完成', { exact: true })).toBeVisible();
  answer.content +=
    '\n\n最新收到的正文\n\n[安全来源](https://example.com/releases)\n\n[危险链接](javascript:alert(1))\n\n![外部图片](https://example.com/tracker.jpg)\n\n<script>window.badMarkdown=true</script>';
  await expect(page.getByText('最新收到的正文', { exact: true })).toBeVisible();
  await expect(page.getByRole('link', { name: '安全来源' })).toHaveAttribute(
    'rel',
    'noopener noreferrer',
  );
  await expect(page.getByRole('link', { name: '危险链接' })).toHaveCount(0);
  expect(external).toEqual([]);
  run.status = 'succeeded';
  answer.partial = false;
  await expect(page.getByText('正在生成 · 内容尚未完成', { exact: true })).toHaveCount(0);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(
    true,
  );
  await page.screenshot({
    path: `../../artifacts/054-verification/assistant-markdown-${info.project.name}.png`,
    fullPage: true,
  });
});

test('真实后端：搜索配置、长期记忆管理与摘要开关', async ({ page }, info) => {
  await login(page);
  await manageTab(page, 'AI 服务');
  await page.getByRole('button', { name: '联网搜索', exact: true }).click();
  const search = page.getByRole('region', { name: '联网搜索', exact: true });
  await expect(search.getByRole('button', { name: '保存搜索设置', exact: true })).toBeEnabled();
  await chooseOption(search.getByRole('combobox', { name: '搜索服务', exact: true }), 'tavily');
  await search.getByLabel('搜索 API Key', { exact: true }).fill('synthetic-browser-search-key');
  await search.getByLabel('每日搜索请求上限').fill('12');
  const testSearch = search.getByRole('button', { name: '测试搜索（不计入额度）' });
  await expect(testSearch).toBeDisabled();
  await search.getByLabel('启用联网搜索').uncheck();
  await search.getByRole('button', { name: '保存搜索设置', exact: true }).click();
  await expect(testSearch).toBeEnabled();
  await page.route('**/api/v1/agent/search-settings/test', (r) =>
    r.fulfill({ json: { sources: [{ title: 'Example' }] } }),
  );
  await testSearch.click();
  await expect(search).toContainText('搜索接口已返回可核对来源');
  await search.getByLabel('启用联网搜索').check();
  await search.getByRole('button', { name: '保存搜索设置', exact: true }).click();
  await expect(search).toContainText('联网搜索设置已保存');
  await captureThemes(page, search, info, 'search-service');
  const settings = await (await page.request.get('/api/v1/agent/search-settings')).json();
  expect(settings).toMatchObject({
    enabled: true,
    provider: 'tavily',
    daily_budget: 12,
    has_api_key: true,
  });
  expect(JSON.stringify(settings)).not.toContain('synthetic-browser-search-key');
  await section(page, '助手设置');
  const toggle = page.getByLabel('对话时允许联网检索');
  await expect(toggle).not.toBeChecked();
  await captureThemes(page, page.getByRole('region', { name: 'AI 用量' }), info, 'personal-access');
  await toggle.check();
  await expect
    .poll(
      async () => (await (await page.request.get('/api/v1/agent/access')).json()).search_enabled,
    )
    .toBe(true);
  await expect(page.getByLabel('搜索 API Key')).toHaveCount(0);
  await toggle.uncheck();
  await expect
    .poll(
      async () => (await (await page.request.get('/api/v1/agent/access')).json()).search_enabled,
    )
    .toBe(false);
  await page.getByRole('button', { name: '记忆', exact: true }).click();
  const panel = page.getByRole('region', { name: '记忆设置' });
  const original = `优先录音室版本-${info.project.name}`;
  await panel.getByLabel('长期记忆内容').fill(original);
  await panel.getByRole('button', { name: '保存长期记忆', exact: true }).click();
  await expect(panel.getByText(original, { exact: true })).toBeVisible();
  await panel
    .locator('article')
    .filter({ hasText: original })
    .getByRole('button', { name: '编辑记忆', exact: true })
    .click();
  await panel.getByLabel('长期记忆内容').fill(`${original}，保留发行年份`);
  await panel.getByRole('button', { name: '更新记忆', exact: true }).click();
  await expect(panel.getByText(`${original}，保留发行年份`, { exact: true })).toBeVisible();
  await panel.getByLabel('启用长对话摘要').uncheck();
  await expect
    .poll(
      async () =>
        (await (await page.request.get('/api/v1/agent/assistant-preferences')).json())
          .context_summary,
    )
    .toBe(false);
  await page.screenshot({
    path: `../../artifacts/050-verification/research-settings-${info.project.name}.png`,
    fullPage: true,
  });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(
    true,
  );
  page.once('dialog', (dialog) => dialog.accept());
  await panel
    .locator('article')
    .filter({ hasText: original })
    .getByRole('button', { name: '删除记忆', exact: true })
    .click();
  await expect(panel.getByText(`${original}，保留发行年份`, { exact: true })).toHaveCount(0);
  await panel.getByLabel('启用长对话摘要').check();
  await manageTab(page, 'AI 服务');
  await page.getByRole('button', { name: '联网搜索', exact: true }).click();
  await search.getByLabel('启用联网搜索').uncheck();
  await search.getByLabel('清除已保存的搜索密钥').check();
  await search.getByRole('button', { name: '保存搜索设置', exact: true }).click();
  await expect
    .poll(
      async () =>
        (await (await page.request.get('/api/v1/agent/search-settings')).json()).has_api_key,
    )
    .toBe(false);
});

test('联网回答来源可点击、历史摘要可查看并清除', async ({ page }, info) => {
  await mockAssistantModel(page);
  await login(page);
  const conversation = {
    id: 'research-fixture',
    title: '发行考证夹具',
    connection_id: null,
    created_at: '2026-10-18T08:00:00Z',
    context_summary: {
      summary: '用户希望核对最初发行，排除精选集。',
      updated_at: '2026-10-18T08:00:00Z',
    },
    messages: [
      {
        id: 'source-message',
        role: 'assistant',
        content: '本次来源提供了发行记录，仍需区分录音与再版。',
        created_at: '2026-10-18T08:00:00Z',
        sources: [
          {
            id: 's1',
            title: '正式发行公告',
            url: 'https://example.com/releases?id=42',
            published_at: null,
          },
        ],
      },
    ],
    runs: [],
  };
  await page.route('**/api/v1/agent/conversations?*', (route) =>
    route.fulfill({ json: { items: [conversation], total: 1, limit: 100, offset: 0 } }),
  );
  await page.route('**/api/v1/agent/conversations/research-fixture', (route) =>
    route.fulfill({ json: conversation }),
  );
  await page.route('**/api/v1/agent/conversations/research-fixture/summary', (route) =>
    route.fulfill({ json: { ok: true } }),
  );
  await section(page, 'AI 助手');
  await page.getByRole('button', { name: '发行考证夹具', exact: true }).click();
  await expect(page.getByRole('link', { name: '正式发行公告' })).toHaveAttribute(
    'href',
    'https://example.com/releases?id=42',
  );
  await page.getByText('已压缩较早对话 · 查看上下文摘要', { exact: true }).click();
  await expect(page.getByText('用户希望核对最初发行，排除精选集。', { exact: true })).toBeVisible();
  await page.screenshot({
    path: `../../artifacts/050-verification/research-answer-${info.project.name}.png`,
    fullPage: true,
  });
  page.once('dialog', (dialog) => dialog.accept());
  await page.getByRole('button', { name: '清除摘要', exact: true }).click();
  await expect(page.getByText('已压缩较早对话 · 查看上下文摘要', { exact: true })).toHaveCount(0);
});

test('模型高级设置按域名适配，手动选择后保留协议和足量的推理预算', async ({ page }) => {
  await login(page);
  await manageTab(page, 'AI 服务');
  await page.setViewportSize({ width: 960, height: 800 });
  const form = page.getByRole('region', { name: '模型连接管理' }).locator('form');
  const url = form.getByLabel('接口地址 (Base URL)');
  const protocol = form.getByRole('combobox', { name: 'API 协议' });
  const provider = form.getByRole('combobox', { name: '供应商适配' });
  const effort = form.getByRole('combobox', { name: '推理强度' });
  const tokens = form.getByLabel('单次输出 Token 上限');
  const timeout = form.getByLabel('超时（秒）');
  const budget = form.getByLabel('全服每日模型调用上限');
  await form.getByRole('button', { name: '高级设置' }).click();
  for (const [host, adapter] of [
    ['api.openai.com', 'openai'],
    ['dashscope.aliyuncs.com', 'qwen'],
    ['api.deepseek.com.example.test', 'generic'],
  ]) {
    await url.fill('https://' + host + '/v1');
    await expect(provider).toHaveAttribute('data-value', adapter);
    await expect(protocol).toHaveAttribute('data-value', 'chat_completions');
  }
  for (const input of [tokens, timeout, budget]) {
    await input.clear();
    await expect(input).toHaveValue('');
  }
  await budget.fill('0');
  await timeout.fill('60');
  await tokens.fill('1024');
  await expect(tokens).toHaveAttribute('min', '1024');
  await expect(tokens).toHaveAttribute('max', '65536');
  const warning = form.getByText(/思考和工具参数共用输出上限/);
  await expect(warning).toBeVisible();
  await chooseOption(effort, 'none');
  await expect(warning).toBeHidden();
  await chooseOption(effort, 'medium');
  await expect(tokens).toHaveValue('16384');
  await expect(timeout).toHaveValue('60');
  await url.fill('api.deepseek.com');
  await expect(provider).toHaveAttribute('data-value', 'deepseek');
  expect(await url.evaluate((el) => el.matches(':invalid'))).toBe(true);
  await url.fill('https://api.deepseek.com');
  await expect(effort).toHaveAttribute('data-value', 'auto');
  await inspectOptions(effort, async (options) => {
    await expect(options).toHaveText(['沿用模型默认', 'none', 'low', 'high', 'max']);
  });
  await chooseOption(effort, 'max');
  await expect(tokens).toHaveValue('32768');
  await expect(timeout).toHaveValue('120');
  await chooseOption(protocol, 'gemini');
  await expect(provider).toHaveAttribute('data-value', 'gemini');
  await expect(effort).toHaveAttribute('data-value', 'auto');
  await url.fill('https://api.openai.com/v1');
  await expect(protocol).toHaveAttribute('data-value', 'gemini');
  await inspectOptions(effort, async (options) => {
    await expect(options).toHaveText(['沿用模型默认', 'none', 'low', 'medium', 'high', 'xhigh']);
  });
  await tokens.fill('65536');
  await chooseOption(effort, 'xhigh');
  await expect(tokens).toHaveValue('65536');
  await chooseOption(provider, 'deepseek');
  await expect(effort).toHaveAttribute('data-value', 'auto');
  await expect(protocol).toHaveAttribute('data-value', 'chat_completions');
  await expect(tokens).toHaveValue('65536');
  await expect(budget).toHaveValue('0');
  expect(await form.evaluate((el) => el.scrollWidth <= el.clientWidth)).toBe(true);
  await form.getByLabel('连接名称').fill('测试');
  await form.getByLabel('模型名称').fill('fixture');
  await tokens.clear();
  await form.getByRole('button', { name: '高级设置' }).click();
  await form.getByRole('button', { name: '添加连接' }).click();
  await expect(tokens).toBeFocused();
});

test('真实后端：Gemini 四项连接自动适配，编辑时保留供应商与输出上限', async ({ page }, info) => {
  await login(page);
  await manageTab(page, 'AI 服务');
  const panel = page.getByRole('region', { name: '模型连接管理' });
  const form = panel.locator('form');
  const advanced = form.getByRole('button', { name: '高级设置' });
  const url = form.getByLabel('接口地址 (Base URL)', { exact: true });
  const name = 'Gemini 原生-' + info.project.name;
  await expect(advanced).toHaveAttribute('aria-expanded', 'false');
  await expect(form.locator('input:visible')).toHaveCount(4);
  await expect(form.getByRole('combobox')).toHaveCount(0);
  await expect(form.getByRole('switch')).toHaveCount(3);
  await form.getByLabel('连接名称', { exact: true }).fill(name);
  await url.fill('https://generativelanguage.googleapis.com/v1beta');
  await form.getByLabel('模型名称', { exact: true }).fill('gemini-2.5-flash');
  await form.getByLabel('API Key', { exact: true }).fill('synthetic-gemini-browser-key');
  await expect(form).toContainText('Gemini · 沿用模型默认 · 8192 Token · 90 秒');
  await captureThemes(page, form, info, 'settings');
  await advanced.click();
  await expect(advanced).toHaveAttribute('aria-expanded', 'true');
  await expect(form.getByRole('combobox', { name: 'API 协议' })).toHaveAttribute(
    'data-value',
    'gemini',
  );
  const provider = form.getByRole('combobox', { name: '供应商适配' });
  await expect(provider).toHaveAttribute('data-value', 'gemini');
  await form.getByRole('switch', { name: /使用模型原生联网搜索/ }).click();
  await form.getByRole('switch', { name: '共享给已获 AI 授权的用户' }).click();
  await chooseOption(form.getByRole('combobox', { name: '推理强度' }), 'high');
  const tokens = form.getByLabel('单次输出 Token 上限');
  await expect(tokens).toHaveValue('32768');
  await tokens.fill('49152');
  await captureThemes(page, form, info, 'settings-advanced');
  await advanced.click();
  await expect(form).toContainText('Gemini · high · 49152 Token · 120 秒');
  await panel.getByRole('button', { name: '添加连接', exact: true }).click();
  await expect(panel.getByText(name, { exact: true })).toBeVisible();
  const saved = (await (await page.request.get('/api/v1/agent/connections')).json()).items.find(
    (item: { name: string }) => item.name === name,
  );
  expect(saved).toMatchObject({
    name,
    protocol: 'gemini',
    provider: 'gemini',
    reasoning_effort: 'high',
    max_output_tokens: 49152,
    timeout: 120,
    native_search: true,
    shared: true,
    has_api_key: true,
  });
  const row = panel.locator('article.workspace-row').filter({ hasText: name });
  await row.getByRole('button', { name: '编辑连接' }).click();
  await expect(advanced).toHaveAttribute('aria-expanded', 'false');
  await expect(form.getByRole('switch')).toHaveCount(3);
  await url.fill('https://api.openai.com/v1');
  await advanced.click();
  await expect(provider).toHaveAttribute('data-value', 'gemini');
  await expect(tokens).toHaveValue('49152');
  await chooseOption(form.getByRole('combobox', { name: '推理强度' }), 'medium');
  await expect(tokens).toHaveValue('49152');
  await expect(form.getByLabel('超时（秒）')).toHaveValue('120');
  const patch = page.waitForRequest(
    (request) =>
      request.method() === 'PATCH' && request.url().endsWith('/agent/connections/' + saved.id),
  );
  await form.getByRole('button', { name: '保存连接修改' }).click();
  expect((await patch).postDataJSON()).toMatchObject({
    max_output_tokens: 49152,
    timeout: 120,
    provider: 'gemini',
  });
  await expect(form.getByRole('button', { name: '添加连接' })).toBeVisible();
  page.once('dialog', (dialog) => dialog.accept());
  await row.getByRole('button', { name: '撤销', exact: true }).click();
  await expect(panel.getByText(name, { exact: true })).toHaveCount(0);
});

test('新用户默认关闭 AI，所有者可授权、设置限额和恢复不限', async ({ page }, info) => {
  await login(page);
  const username = 'ai-access-' + Date.now();
  const headers = { 'X-Wildstring-Client': 'web' };
  const created = await page.request.post('/api/v1/manage/users', {
    headers,
    data: { username, password: 'synthetic-test-password', profile: 'user' },
  });
  expect(created.ok()).toBeTruthy();
  const { id } = await created.json();
  await manageTab(page, '用户');
  const row = page.getByRole('listitem').filter({ hasText: username });
  await expect(row).toContainText('未启用');
  const open = async () => {
    await row.getByRole('button', { name: username + '的更多操作' }).click();
    await page.getByRole('menuitem', { name: 'AI 授权' }).click();
  };
  await open();
  const form = page.getByRole('dialog', { name: username + ' 的 AI 授权' });
  const enable = form.getByLabel('启用 AI');
  const background = form.getByLabel('允许后台任务使用 AI');
  const limit = form.getByRole('spinbutton');
  await expect(enable).not.toBeChecked();
  await expect(background).toBeDisabled();
  await enable.check();
  await background.check();
  await limit.fill('7');
  const save = form.getByRole('button', { name: '保存 AI 授权' });
  await save.click();
  await expect(form).toHaveCount(0);
  await expect(page.getByRole('status').filter({ hasText: 'AI 授权已保存' })).toBeVisible();
  await expect(row).toContainText('今日 0 / 7');
  await open();
  await expect(limit).toHaveValue('7');
  const readAccess = async () =>
    (await page.request.get('/api/v1/manage/users/' + id + '/ai-access')).json();
  expect(await readAccess()).toMatchObject({
    enabled: true,
    background_allowed: true,
    daily_limit: 7,
    remaining: 7,
  });
  for (const [width, height] of [
    [1360, 900],
    [900, 720],
  ]) {
    await page.setViewportSize({ width, height });
    await captureThemes(page, form, info, 'ai-access-' + width, { viewport: true });
  }
  await limit.clear();
  page.once('dialog', (dialog) => dialog.dismiss());
  await page.keyboard.press('Escape');
  await expect(limit).toHaveValue('');
  await save.click();
  await expect(row).toContainText('今日 0 / 不限');
  await expect.poll(readAccess).toMatchObject({ daily_limit: null, remaining: null });
});
