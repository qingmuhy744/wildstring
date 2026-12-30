import { chooseOption, mockAssistantModel } from './helpers';
import { expect } from '@playwright/test';
import type { AgentRun, AgentStep, Conversation } from '../src/agent-api';
import { audio, captureThemes, login, section, test } from './helpers';

test('助手切换会话失败后刷新恢复对应连接，后续刷新保留手动选择', async ({ page }, info) => {
  const now = new Date().toISOString();
  const sessions = ['a', 'b'].map((id) => ({
    id,
    title: '会话 ' + id,
    created_at: now,
    connection_id: id,
    runs: [],
    messages: [{ id, role: 'assistant', created_at: now, content: '回复 ' + id }],
  }));
  const connections = sessions.map(({ id }) => ({
    id,
    name: '模型 ' + id,
    model: id,
    enabled: true,
  }));
  await page.route('**/api/v1/agent/conversations?*', (r) =>
    r.fulfill({
      json: {
        items: sessions.map(({ id, title, created_at }) => ({ id, title, created_at })),
        total: 2,
      },
    }),
  );
  await page.route('**/api/v1/agent/connections?*', (r) =>
    r.fulfill({ json: { items: connections, total: 2 } }),
  );
  await page.route('**/api/v1/agent/conversations/a', (r) => r.fulfill({ json: sessions[0] }));
  let reads = 0;
  await page.route('**/api/v1/agent/conversations/b', (r) => {
    if (++reads === 1) return r.fulfill({ status: 503, json: { detail: 'unavailable' } });
    if (reads === 3) sessions[1].messages[0].content = '联机后更新';
    return r.fulfill({ json: sessions[1] });
  });
  let sent = '';
  await page.route('**/api/v1/agent/conversations/b/messages', (r) => {
    sent = r.request().postDataJSON().connection_id;
    return r.fulfill({ json: sessions[1] });
  });
  await login(page);
  await section(page, 'AI 助手');
  const panel = page.locator('.assistant-page');
  const choice = panel.getByRole('combobox', { name: '助手模型' });
  await panel.getByRole('button', { name: '会话 a', exact: true }).click();
  await expect(choice).toHaveAttribute('data-value', 'a');
  await panel.getByRole('button', { name: '会话 b', exact: true }).click();
  await expect(panel.getByRole('alert')).toBeVisible();
  await expect(choice).toBeDisabled();
  await expect(choice).toHaveAttribute('data-value', 'a');
  await captureThemes(page, panel, info, 'assistant-error');
  await panel.getByRole('button', { name: '刷新', exact: true }).click();
  await expect(panel.getByText('回复 b')).toBeVisible();
  await expect(choice).toHaveAttribute('data-value', 'b');
  await expect(panel.getByRole('alert')).toHaveCount(0);
  await captureThemes(page, panel, info, 'assistant-recovered');
  await panel.getByRole('textbox', { name: '给助手的消息' }).fill('继续');
  await panel.getByRole('button', { name: '发送', exact: true }).click();
  await expect.poll(() => sent).toBe('b');
  await chooseOption(choice, 'a');
  await page.evaluate(() => window.dispatchEvent(new Event('online')));
  await expect(panel.getByText('联机后更新')).toBeVisible();
  await expect(choice).toHaveAttribute('data-value', 'a');
});

declare global {
  interface Window {
    pushAssistantBytes: (text: string, finish?: boolean) => void;
  }
}

test('fragmented assistant events isolate thinking and persist a collapsible timeline', async ({
  page,
}, info) => {
  await mockAssistantModel(page);
  await login(page);
  await page.addInitScript(() => {
    const fetchNetwork = window.fetch.bind(window);
    window.fetch = async (input, init) => {
      if (typeof input !== 'string' || !input.endsWith('/timeline-test/messages'))
        return fetchNetwork(input, init);
      if (new Headers(init?.headers).get('Accept') !== 'text/event-stream')
        throw new Error('Expected SSE negotiation');
      return new Response(
        new ReadableStream<Uint8Array>({
          start(controller) {
            window.pushAssistantBytes = (text, finish) => {
              controller.enqueue(new TextEncoder().encode(text));
              if (finish) controller.close();
            };
          },
        }),
        { headers: { 'Content-Type': 'text/event-stream' } },
      );
    };
  });
  await page.reload();
  const start = new Date().toISOString();
  const conversation: Conversation = {
    id: 'timeline-test',
    title: '曲库核对',
    created_at: start,
    messages: [],
    runs: [],
  };
  await page.route('**/api/v1/agent/conversations?*', (route) =>
    route.fulfill({ json: { items: [conversation], total: 1, limit: 100, offset: 0 } }),
  );
  await page.route('**/api/v1/agent/conversations/timeline-test', (route) =>
    route.fulfill({ json: conversation }),
  );

  await section(page, 'AI 助手');
  await page.getByRole('button', { name: '曲库核对', exact: true }).click();
  const panel = page.locator('.assistant-page');
  await panel.getByRole('textbox', { name: '给助手的消息' }).fill('核对曲库中的录音');
  await panel.getByRole('button', { name: '发送', exact: true }).click();
  await page.waitForFunction(() => !!window.pushAssistantBytes);

  const runId = 'timeline-run';
  let seq = 0;
  async function emit(event: string, data: object, finish = false) {
    const text = `event: ${event}\r\ndata: ${JSON.stringify({ ...data, seq: ++seq, run_id: runId })}\r\n\r\n`;
    await page.evaluate((value) => window.pushAssistantBytes(value), text.slice(0, 7));
    await page.evaluate((value) => window.pushAssistantBytes(value), text.slice(7, -1));
    await page.evaluate(({ byte, end }) => window.pushAssistantBytes(byte, end), {
      byte: text.slice(-1),
      end: finish,
    });
  }
  await page.evaluate(() => window.pushAssistantBytes(': ping\n\n'));
  await emit('run.started', {
    conversation_id: conversation.id,
    message_id: 'answer',
    started_at: start,
    max_calls: 12,
  });
  const model: AgentStep = {
    id: '1',
    kind: 'model',
    status: 'running',
    round: 1,
    max_rounds: 12,
    started_at: start,
  };
  const thought: AgentStep = { id: '2', kind: 'thought', status: 'running', started_at: start };
  const tool: AgentStep = {
    id: '3',
    kind: 'tool',
    tool_name: 'search_tracks',
    status: 'running',
    started_at: start,
  };
  await emit('step', { step: model });
  await emit('step', { step: thought });
  thought.summary = '先核对曲库已收录的录音。' + '依据专辑、年份及发行记录逐项比对。'.repeat(48);
  await emit('thought', { step_id: thought.id, text: thought.summary });
  await emit('step', { step: { ...model, status: 'done', elapsed_ms: 810 } });
  await emit('step', { step: tool });
  const timeline = page.getByRole('region', { name: '执行过程' });
  const toggle = timeline.getByRole('button').first();
  await expect(toggle).toHaveAttribute('aria-expanded', 'true');
  await expect(timeline.getByRole('region', { name: '思考摘要' })).toContainText(
    '先核对曲库已收录的录音',
  );
  await expect(timeline.getByRole('status')).toContainText('第 1/12 轮');
  await expect(timeline.getByText('查找歌曲')).toBeVisible();
  await emit('delta', { message_id: 'answer', text: '已核对曲库中的录音。' });
  await expect(page.locator('.assistant-markdown')).toHaveText('已核对曲库中的录音。');

  const sizes = [
    [1360, 900],
    [1024, 720],
    [390, 844],
  ];
  async function capture(state: string) {
    const originalSize = page.viewportSize()!;
    for (const [width, height] of sizes) {
      await page.setViewportSize({ width, height });
      if (width === 390) await page.getByRole('button', { name: '收起最近对话' }).click();
      const target =
        state === 'failed' ? page.getByRole('button', { name: '复制诊断编号' }) : timeline;
      await target.scrollIntoViewIfNeeded();
      await captureThemes(page, target, info, `${state}-${width}`, { viewport: true });
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
        true,
      );
      if (width === 390) await page.getByRole('button', { name: '展开最近对话' }).click();
    }
    // Reopening at phone width would start with the history panel collapsed.
    await page.setViewportSize(originalSize);
  }

  await capture('running');
  const run: AgentRun = {
    id: runId,
    status: 'succeeded',
    connection_id: null,
    draft_ids: [],
    tool_calls: [],
    error_code: null,
    created_at: start,
    updated_at: new Date().toISOString(),
    steps: [
      { ...model, status: 'done', elapsed_ms: 810 },
      { ...thought, status: 'done', elapsed_ms: 680 },
      { ...tool, status: 'done', count: 3, elapsed_ms: 240 },
    ],
  };
  conversation.runs = [run];
  conversation.messages = [
    { id: 'prompt', role: 'user', content: '核对曲库中的录音', created_at: start, run_id: runId },
    {
      id: 'answer',
      role: 'assistant',
      content: '已核对曲库中的录音。',
      created_at: start,
      run_id: runId,
    },
  ];
  await emit('run.finished', { status: run.status, conversation }, true);
  await expect(toggle).toHaveAttribute('aria-expanded', 'false');
  for (const theme of ['light', 'dark'] as const) {
    const metrics = await page.evaluate((nextTheme) => {
      const root = document.documentElement;
      const previous = root.dataset.theme ?? '';
      root.dataset.theme = nextTheme;
      const button = document.querySelector('.assistant-steps-toggle');
      if (!(button instanceof HTMLElement)) {
        if (previous) root.dataset.theme = previous;
        else delete root.dataset.theme;
        return null;
      }
      const styles = getComputedStyle(button);
      const measured = {
        borderTopWidth: styles.borderTopWidth,
        borderRightWidth: styles.borderRightWidth,
        paddingLeft: parseFloat(styles.paddingLeft),
        paddingRight: parseFloat(styles.paddingRight),
      };
      if (previous) root.dataset.theme = previous;
      else delete root.dataset.theme;
      return measured;
    }, theme);
    expect(metrics).not.toBeNull();
    expect(metrics!.borderTopWidth).toBe('0px');
    expect(metrics!.borderRightWidth).toBe('0px');
    expect(metrics!.paddingLeft).toBeGreaterThanOrEqual(6);
    expect(metrics!.paddingRight).toBeGreaterThanOrEqual(6);
  }
  await capture('collapsed');
  await page.reload();
  await section(page, 'AI 助手');
  await page.getByRole('button', { name: '曲库核对', exact: true }).click();
  await expect(toggle).toHaveAttribute('aria-expanded', 'false');
  await toggle.click();
  await expect(timeline.getByRole('region', { name: '思考摘要' })).toContainText(
    '先核对曲库已收录的录音',
  );
  await capture('history');

  run.status = 'failed';
  run.error_code = 'timeout';
  run.trace_id = 'trace-timeline-test';
  run.steps![1] = { ...thought, status: 'done', summary: '已核对曲库内的录音。' };
  run.steps![2] = { ...tool, status: 'error', error_code: 'timeout', elapsed_ms: 310 };
  conversation.messages[1].content = '模型服务响应超时。请缩小问题后重试，或切换模型连接。';
  await page.reload();
  await section(page, 'AI 助手');
  await page.getByRole('button', { name: '曲库核对', exact: true }).click();
  await toggle.click();
  const diagnostic = page.getByRole('button', { name: '复制诊断编号' });
  await expect(diagnostic).toBeVisible();
  await diagnostic.click();
  await expect(diagnostic).toContainText('已复制');
  await capture('failed');
});

test('opening a running chat tries SSE before polling when the stream fails', async ({ page }) => {
  await mockAssistantModel(page);
  await login(page);
  const now = new Date().toISOString();
  const chat: Conversation = {
    id: 'reconnect-fixture',
    title: '恢复运行',
    created_at: now,
    messages: [
      {
        id: 'answer',
        role: 'assistant',
        content: '',
        partial: true,
        created_at: now,
        run_id: 'reconnect',
      },
    ],
    runs: [
      {
        id: 'reconnect',
        status: 'running',
        draft_ids: [],
        tool_calls: [],
        error_code: null,
        connection_id: null,
      },
    ],
  };
  const requests: string[] = [];
  await page.route('**/api/v1/agent/conversations?*', (route) =>
    route.fulfill({ json: { items: [chat], total: 1, limit: 100, offset: 0 } }),
  );
  await page.route('**/api/v1/agent/conversations/reconnect-fixture', (route) => {
    requests.push('conversation');
    return route.fulfill({ json: chat });
  });
  await page.route('**/runs/reconnect/events?after_seq=0', (route) => {
    requests.push('events');
    chat.runs![0].status = 'succeeded';
    chat.messages![0].content = '已从轮询恢复回答。';
    chat.messages![0].partial = false;
    return route.fulfill({ status: 503, json: { detail: 'network_unavailable' } });
  });
  await section(page, 'AI 助手');
  await page.getByRole('button', { name: '恢复运行', exact: true }).click();
  await expect(page.locator('.assistant-markdown')).toHaveText('已从轮询恢复回答。');
  expect(requests).toEqual(['conversation', 'events', 'conversation']);

  await section(page, '歌曲');
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
  const source = (await audio(page)).source;
  await section(page, 'AI 助手');
  await page.getByRole('button', { name: '恢复运行', exact: true }).click();
  await expect(page.locator('.assistant-markdown')).toHaveText('已从轮询恢复回答。');
  expect((await audio(page)).source).toBe(source);
});
