import { spawn, type ChildProcess } from 'node:child_process';
import path from 'node:path';
import { expect, type Locator, type Page, type Route } from '@playwright/test';
import type {
  CastCommandPayload,
  CastDevice,
  CastNode,
  CastPlaybackState,
  CastSnapshot,
} from '../src/cast';
import {
  installControlledAccountEvents,
  expectSelectArrow,
  chooseOption,
  captureExperience,
  captureThemes,
  audio,
  leaveSettings,
  login,
  podcastCatalog,
  personalSettings,
  section,
  test,
} from './helpers';

const SHOTS_DIR = process.env.WILDSTRING_CAST_SHOTS;
const nodeName = "Living Room's $Speaker";

const MOCK_NODE_SCRIPT = `
import asyncio, json, os, signal, sys
import websockets

WS_URL = sys.argv[1]
TOKEN = sys.argv[2]

async def main():
    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(sig, stop_event.set)

    initial_state = {
        "state": "stopped",
        "track_id": None,
        "position_ms": 0,
        "duration_ms": 210000,
        "volume": 25,
        "muted": False,
    }

    states = {}
    queues = {}
    indices = {}

    async with websockets.connect(
        WS_URL,
        additional_headers={"Authorization": f"Bearer {TOKEN}"},
    ) as ws:
        await ws.send(json.dumps({
            "type": "node_hello",
            "node_name": "客厅路由",
            "version": "0.1.0",
            "lan_ip": "192.168.21.1",
            "protocols": ["dlna", "airplay2"],
            "capabilities": ["play_queue", "volume", "mute", "seek"],
        }))
        await ws.send(json.dumps({
            "type": "device_snapshot",
            "devices": [
                {
                    "id": "dlna:xiaoai-7972",
                    "protocol": "dlna",
                    "name": "小爱音箱-7972",
                    "manufacturer": "Mi, Inc.",
                    "model": "L09A",
                    "host": "192.168.21.138",
                    "port": 9999,
                    "capabilities": {
                        "can_seek": True,
                        "can_pause": True,
                        "can_set_volume": True,
                        "can_mute": True,
                        "can_next_uri": False,
                        "codecs": ["mp3", "flac", "aac"],
                    },
                },
                {
                    "id": "airplay2:edifier-s260",
                    "protocol": "airplay2",
                    "name": "EDIFIER S260",
                    "manufacturer": "EDIFIER",
                    "model": "S260",
                    "host": "192.168.21.123",
                    "port": 7000,
                    "capabilities": {
                        "can_seek": False,
                        "can_pause": True,
                        "can_set_volume": True,
                        "can_mute": True,
                        "can_next_uri": False,
                        "codecs": ["aac", "alac"],
                    },
                },
            ],
        }))
        print("READY", flush=True)

        async def reader():
            try:
                async for raw in ws:
                    msg = json.loads(raw)
                    if msg.get("type") != "command":
                        continue
                    print("CMD:" + raw, flush=True)
                    await ws.send(json.dumps({
                        "type": "command_ack",
                        "command_id": msg["command_id"],
                        "ok": True,
                    }))
                    device_id = msg["device_id"]
                    state = states.setdefault(device_id, dict(initial_state, device_id=device_id))
                    action = msg.get("action")
                    emit_state = True
                    if action == "play_queue":
                        tracks = msg.get("tracks") or []
                        idx = msg.get("start_index") or 0
                        track = tracks[idx] if 0 <= idx < len(tracks) else (tracks[0] if tracks else {})
                        queues[device_id], indices[device_id] = tracks, idx
                        state["state"] = "playing"
                        state["track_id"] = track.get("track_id")
                        state["position_ms"] = int(msg.get("position_ms") or 0)
                        state["duration_ms"] = int(track.get("duration_ms") or 210000)
                    elif action in ("next", "previous"):
                        tracks = queues[device_id]
                        delta = 1 if action == "next" else -1
                        idx = max(0, min(indices[device_id] + delta, len(tracks) - 1))
                        indices[device_id] = idx
                        state["track_id"] = tracks[idx]["track_id"]
                        state["position_ms"] = 0
                        state["duration_ms"] = tracks[idx]["duration_ms"]
                    elif action == "set_volume":
                        state["volume"] = int(msg.get("volume", state["volume"]))
                    elif action == "set_mute":
                        state["muted"] = bool(msg.get("muted", state["muted"]))
                    elif action == "pause":
                        state["state"] = "paused"
                    elif action == "resume":
                        state["state"] = "playing"
                    elif action == "stop":
                        state["state"] = "stopped"
                        state["track_id"] = None
                        state["position_ms"] = 0
                    elif action == "seek":
                        state["position_ms"] = int(msg.get("position_ms") or 0)
                    else:
                        emit_state = False

                    if emit_state:
                        await ws.send(json.dumps({
                            "type": "playback_state_update",
                            **state,
                        }))
            except websockets.ConnectionClosed:
                print("CLOSED", flush=True)
            finally:
                stop_event.set()

        reader_task = asyncio.create_task(reader())
        await stop_event.wait()
        reader_task.cancel()

try:
    asyncio.run(main())
except websockets.ConnectionClosed:
    print("CLOSED", flush=True)
`;

interface MockNodeHandle {
  child: ChildProcess;
  commands: Array<Record<string, unknown>>;
  waitReady: () => Promise<void>;
  waitClosed: () => Promise<void>;
  stop: () => Promise<void>;
}

function startMockCastNode(wsUrl: string, token: string): MockNodeHandle {
  const pythonBin = path.resolve(import.meta.dirname, '../../../scripts/.venv/bin/python');
  const child = spawn(pythonBin, ['-c', MOCK_NODE_SCRIPT, wsUrl, token], {
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  const commands: Array<Record<string, unknown>> = [];
  let readyResolved = false;
  let closedResolved = false;
  let resolveReady: () => void = () => {};
  let rejectReady: (err: Error) => void = () => {};
  let resolveClosed: () => void = () => {};

  const readyPromise = new Promise<void>((res, rej) => {
    resolveReady = res;
    rejectReady = rej;
  });
  const closedPromise = new Promise<void>((res) => {
    resolveClosed = res;
  });

  let stdoutBuf = '';
  let stderrBuf = '';

  child.stdout?.on('data', (chunk: Buffer) => {
    stdoutBuf += chunk.toString();
    const lines = stdoutBuf.split('\n');
    stdoutBuf = lines.pop() ?? '';
    for (const line of lines) {
      if (line === 'READY' && !readyResolved) {
        readyResolved = true;
        resolveReady();
      } else if (line === 'CLOSED' && !closedResolved) {
        closedResolved = true;
        resolveClosed();
      } else if (line.startsWith('CMD:')) {
        try {
          commands.push(JSON.parse(line.slice(4)) as Record<string, unknown>);
        } catch {
          // Ignore malformed debug output.
        }
      }
    }
  });

  child.stderr?.on('data', (chunk: Buffer) => {
    stderrBuf += chunk.toString();
  });

  child.on('exit', (code) => {
    if (!readyResolved) {
      readyResolved = true;
      rejectReady(new Error(`Mock cast node exited early (${code}): ${stderrBuf}`));
    }
    if (!closedResolved) {
      closedResolved = true;
      resolveClosed();
    }
  });

  return {
    child,
    commands,
    waitReady: () => readyPromise,
    waitClosed: () => closedPromise,
    stop: async () => {
      if (child.exitCode === null && !child.killed) {
        child.kill('SIGTERM');
      }
      await closedPromise;
    },
  };
}

async function setTheme(page: Page, theme: 'light' | 'dark') {
  await page.emulateMedia({ colorScheme: theme });
  await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
}

test('投放节点加载、失败重试与空态生成入口', async ({ page }) => {
  await login(page);
  let release!: () => void;
  const pending = new Promise<void>((resolve) => (release = resolve));
  await page.route('**/api/v1/cast/nodes', (route) => route.fulfill({ json: { items: [] } }));
  await page.route(
    '**/api/v1/cast/nodes',
    async (route) => {
      await pending;
      await route.fulfill({ status: 503, json: { detail: '无法读取投放节点，请重试。' } });
    },
    { times: 1 },
  );
  const settings = await personalSettings(page, 'playback');
  const card = settings.getByRole('region', { name: '投放节点' });
  const form = card.getByRole('form', { name: '生成配对凭据' });
  try {
    await expect(card.getByRole('status')).toContainText('正在读取投放节点');
    await card.scrollIntoViewIfNeeded();
    await captureExperience(page, 'cast-nodes-loading');
  } finally {
    release();
  }
  const alert = card.getByRole('alert');
  await expect(alert).toBeVisible();
  await expect(form).not.toContainText('尚未配对投放节点');
  await captureExperience(page, 'cast-nodes-error');
  await alert.getByRole('button', { name: '重试' }).click();
  await expect(form).toContainText('尚未配对投放节点');
  await captureExperience(page, 'cast-nodes-empty');
  const create = form.getByRole('button', { name: '生成配对凭据' });
  const name = form.getByRole('textbox', { name: '节点名称' });
  await create.click();
  await expect(name).toBeFocused();
  await name.fill('   ');
  await create.click();
  await expect(name).toBeFocused();
});

test('投放节点配对、SSE 实时发现、输出切换与远程音量控制', async ({ page }, testInfo) => {
  test.skip(testInfo.project.name !== 'desktop', 'Runs in desktop browser project');
  test.setTimeout(60_000);

  await login(page);

  const settings = await personalSettings(page, 'playback');
  const card = settings.getByTestId('cast-nodes-settings');
  await expect(card).toBeVisible();

  await card.getByLabel('节点名称', { exact: true }).fill(nodeName);
  await card.getByRole('button', { name: '生成配对凭据', exact: true }).click();

  await expect(card.getByTestId('cast-token-reveal')).toBeVisible();
  const token = (await card.getByTestId('cast-created-token').textContent())?.trim() ?? '';
  expect(token).toMatch(/^wsc_/);
  const originUrl = new URL(page.url()).origin;
  await expect(card.getByTestId('cast-pair-command')).toHaveText(
    `wildstring-cast pair --server '${originUrl}' --token '${token}' --name 'Living Room'\\''s $Speaker' --interface br-lan --config /etc/wildstring-cast/config.toml`,
  );
  await expect(card.getByTestId(`cast-node-row-${nodeName}`)).toBeVisible();
  await expect(card.getByTestId(`cast-node-row-${nodeName}`)).toContainText('离线');

  if (SHOTS_DIR) {
    await card.scrollIntoViewIfNeeded();
    await setTheme(page, 'dark');
    await page.screenshot({
      path: `${SHOTS_DIR}/desktop-dark-settings-reveal.png`,
      animations: 'disabled',
      mask: [card.getByTestId('cast-created-token'), card.getByTestId('cast-pair-command')],
    });
  }

  await leaveSettings(page);
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  await expect(page.getByTestId('cast-output-trigger')).toHaveCount(0);

  // Start playing a real track first so PlayerBar has active media before switching output.
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect(page.getByRole('button', { name: '暂停', exact: true })).toBeVisible();

  const catalog = page.getByRole('table', { name: '歌曲列表' });
  const localTitle = (await page.locator('.player .now-playing-text strong').innerText()).trim();
  await catalog.getByRole('button', { name: `歌曲操作 ${localTitle}` }).click();
  await page.getByRole('button', { name: `将 ${localTitle} 加入队列`, exact: true }).click();

  const origin = new URL(page.url());
  const wsProto = origin.protocol === 'https:' ? 'wss:' : 'ws:';
  const wsUrl = `${wsProto}//${origin.host}/api/cast/ws`;
  const mockNode = startMockCastNode(wsUrl, token);
  let addedFavorite: string | undefined;

  try {
    await mockNode.waitReady();

    // /api/v1/events SSE should reveal the output button automatically without reload.
    const trigger = page.getByTestId('cast-output-trigger');
    await expect(trigger).toBeVisible({ timeout: 10000 });
    await trigger.click();

    const popover = page.getByTestId('cast-output-popover');
    await expect(popover).toBeVisible();
    await expect(popover).toContainText('本机浏览器');
    await expect(popover).toContainText(nodeName);
    await expect(popover).toContainText('小爱音箱-7972');
    await expect(popover).toContainText('DLNA');
    await expect(popover).toContainText('EDIFIER S260');
    await expect(popover).toContainText('AirPlay 2');

    // Select XiaoAi speaker -> forwards queue & shows active chip + volume slider.
    await popover.getByRole('button', { name: /小爱音箱-7972/ }).click();
    await expect.poll(() => mockNode.commands.some((c) => c.action === 'play_queue')).toBe(true);
    await expect(page.getByTestId('cast-active-chip')).toContainText('正在投放到 小爱音箱-7972');

    const volumeSlider = popover.locator('#cast-volume-range');
    await expect(volumeSlider).toBeVisible();
    await volumeSlider.fill('20');
    await expect
      .poll(() => mockNode.commands.some((c) => c.action === 'set_volume' && c.volume === 20))
      .toBe(true);
    await expect(popover.locator('.cast-volume-readout')).toHaveText('20%');

    await expect
      .poll(async () => {
        const [pBox, barBox] = await Promise.all([
          popover.boundingBox(),
          page.locator('.player').boundingBox(),
        ]);
        return !!pBox && !!barBox && pBox.y + pBox.height <= barBox.y;
      })
      .toBe(true);

    if (SHOTS_DIR) {
      await setTheme(page, 'dark');
      await page.screenshot({
        path: `${SHOTS_DIR}/desktop-dark-popover.png`,
        animations: 'disabled',
      });
      await setTheme(page, 'light');
      await page.screenshot({
        path: `${SHOTS_DIR}/desktop-light-popover.png`,
        animations: 'disabled',
      });
    }

    await page.setViewportSize({ width: 390, height: 844 });
    await expect
      .poll(async () => {
        const [pBox, barBox] = await Promise.all([
          popover.boundingBox(),
          page.locator('.player').boundingBox(),
        ]);
        return !!pBox && !!barBox && pBox.y + pBox.height <= barBox.y;
      })
      .toBe(true);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
      true,
    );
    if (SHOTS_DIR) {
      await setTheme(page, 'dark');
      await page.screenshot({
        path: `${SHOTS_DIR}/mobile-dark-popover.png`,
        animations: 'disabled',
      });
    }
    await page.setViewportSize({ width: 1360, height: 900 });

    // Close popover with Escape cleanly before opening Settings.
    await page.keyboard.press('Escape');
    await expect(popover).toHaveCount(0);

    await page.getByRole('button', { name: '全屏播放', exact: true }).click();
    const fullscreen = page.locator('.fullscreen-player');
    await fullscreen.getByRole('button', { name: '暂停', exact: true }).click();
    await expect(fullscreen.getByRole('button', { name: '播放', exact: true })).toBeVisible();
    await fullscreen.getByRole('button', { name: '播放', exact: true }).click();
    await expect(fullscreen.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
    const progress = fullscreen.getByRole('slider', { name: '播放进度' });
    const duration = Number(await progress.getAttribute('max')) * 1000;
    const bounds = (await progress.boundingBox())!;
    // A click at 25% is a no-op when the short fixture is already at three seconds.
    const y = bounds.y + bounds.height / 2;
    await page.mouse.move(bounds.x + bounds.width * 0.75, y);
    await page.mouse.down();
    await page.mouse.move(bounds.x + bounds.width / 4, y, { steps: 4 });
    await page.mouse.up();
    await expect
      .poll(() =>
        mockNode.commands.some((command) => {
          const position = Number(command.position_ms);
          return (
            command.action === 'seek' &&
            command.device_id === 'dlna:xiaoai-7972' &&
            position > duration * 0.15 &&
            position < duration * 0.35
          );
        }),
      )
      .toBe(true);
    expect(
      mockNode.commands
        .filter((c) => ['pause', 'resume'].includes(String(c.action)))
        .map((c) => [c.action, c.device_id]),
    ).toEqual([
      ['pause', 'dlna:xiaoai-7972'],
      ['resume', 'dlna:xiaoai-7972'],
    ]);
    expect(await page.locator('audio').evaluate((el: HTMLAudioElement) => el.paused)).toBe(true);

    const localBeforeNext = await audio(page);
    const xiaoQueue = mockNode.commands.find((command) => command.action === 'play_queue')!
      .tracks as {
      track_id: string;
      title: string;
    }[];
    const secondTrack = xiaoQueue[1];
    await fullscreen.getByRole('button', { name: '下一首', exact: true }).click();
    await expect(
      fullscreen.getByRole('heading', { name: secondTrack.title, exact: true }),
    ).toBeVisible();
    await expect(page.locator('.notification-popover-wrap')).toBeHidden();
    await fullscreen.getByRole('button', { name: `歌曲操作 ${secondTrack.title}` }).click();
    await fullscreen.getByRole('button', { name: '曲目资料', exact: true }).click();
    const trackInfo = page.getByRole('dialog', { name: '曲目资料', exact: true });
    await expect(trackInfo.getByRole('heading', { name: secondTrack.title })).toBeVisible();
    await trackInfo.getByRole('button', { name: '关闭曲目资料', exact: true }).click();
    const lyrics = fullscreen.getByRole('list', { name: '歌词' });
    const secondTrackLyric = lyrics.getByRole('button', { name: /内嵌第三行/ });
    await secondTrackLyric.click();
    await expect
      .poll(() => mockNode.commands.at(-1))
      .toMatchObject({
        action: 'seek',
        device_id: 'dlna:xiaoai-7972',
        position_ms: 8_000,
      });
    await expect(secondTrackLyric).toHaveAttribute('aria-current', 'true');
    const fullscreenVolume = fullscreen.getByRole('slider', { name: '设备音量' });
    await expect(fullscreenVolume).toHaveValue('0.2');
    await fullscreenVolume.fill('0.37');
    await expect
      .poll(() => mockNode.commands.at(-1))
      .toMatchObject({
        action: 'set_volume',
        device_id: 'dlna:xiaoai-7972',
        volume: 37,
      });
    await expect.poll(() => audio(page)).toMatchObject(localBeforeNext);
    await fullscreen.getByRole('button', { name: '暂停', exact: true }).click();
    await expect(fullscreen.getByRole('button', { name: '播放', exact: true })).toBeVisible();

    await page.setViewportSize({ width: 390, height: 844 });
    const output = fullscreen.getByTestId('fullscreen-cast-output');
    await expect(output).toBeInViewport({ ratio: 1 });
    await output.click();
    await expect(popover).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(popover).toBeHidden();
    await expect(output).toBeFocused();
    await page.setViewportSize({ width: 1360, height: 900 });

    if (SHOTS_DIR) {
      await expect(page.locator('[data-sonner-toast]')).toHaveCount(0);
      for (const [kind, width, height] of [
        ['desktop', 1360, 900],
        ['narrow-desktop', 980, 800],
        ['mobile', 390, 844],
      ] as const) {
        await page.setViewportSize({ width, height });
        await expect(fullscreenVolume).toBeVisible();
        expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
          true,
        );
        for (const theme of ['light', 'dark'] as const) {
          await setTheme(page, theme);
          await page.screenshot({
            path: `${SHOTS_DIR}/${kind}-${theme}-cast-fullscreen.png`,
            animations: 'disabled',
          });
        }
      }
      await page.setViewportSize({ width: 1360, height: 900 });
    }

    await page.keyboard.press('Escape');
    await expect(fullscreen).not.toBeVisible();
    const compact = page.locator('.player');
    await page.evaluate(() => (document.activeElement as HTMLElement)?.blur());
    for (const [action, label] of [
      ['resume', '暂停'],
      ['pause', '播放'],
    ]) {
      await page.keyboard.press('Space');
      await expect
        .poll(() => mockNode.commands.at(-1))
        .toMatchObject({
          action,
          device_id: 'dlna:xiaoai-7972',
        });
      await expect(compact.getByRole('button', { name: label, exact: true })).toBeVisible();
      expect((await audio(page)).paused).toBe(true);
    }
    const favorite = compact.getByRole('button', {
      name: `喜欢 ${secondTrack.title}`,
      exact: true,
    });
    await expect(favorite).toBeEnabled();
    addedFavorite = secondTrack.track_id;
    const favoriteResponse = page.waitForResponse(
      (response) =>
        response.request().method() === 'PUT' &&
        response.url().endsWith(`/tracks/${secondTrack.track_id}/favorite`),
    );
    await favorite.click();
    expect((await favoriteResponse).ok()).toBe(true);
    await expect(
      compact.getByRole('button', { name: `取消喜欢 ${secondTrack.title}` }),
    ).toBeVisible();
    const compactVolume = compact.getByRole('slider', { name: '设备音量' });
    await expect(compactVolume).toHaveValue('0.37');
    await compactVolume.fill('0.42');
    await expect
      .poll(() => mockNode.commands.at(-1))
      .toMatchObject({
        action: 'set_volume',
        device_id: 'dlna:xiaoai-7972',
        volume: 42,
      });
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    const queue = page.locator('.queue-panel:visible');
    await expect(queue.locator('.reorder-grip, .queue-reorder')).toHaveCount(0);
    await expect(queue.locator('li[aria-current="true"]')).toContainText(secondTrack.title);
    if (SHOTS_DIR) {
      for (const theme of ['light', 'dark'] as const) {
        await setTheme(page, theme);
        await page.screenshot({
          path: `${SHOTS_DIR}/desktop-${theme}-cast-compact-queue.png`,
          animations: 'disabled',
        });
      }
    }
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    await trigger.click();
    const handoffStart = mockNode.commands.length;
    const edifier = popover.getByRole('button', { name: /EDIFIER S260/ });

    // If the old output rejects Stop, leave it selected and do not start another speaker.
    await page.route(
      '**/api/v1/cast/commands',
      (route) =>
        route.fulfill({
          status: 502,
          json: { detail: 'Synthetic stop failure' },
        }),
      { times: 1 },
    );
    await edifier.click();
    await expect(popover.getByText('Synthetic stop failure').first()).toBeVisible();
    await expect(edifier).toHaveAttribute('aria-pressed', 'false');

    let rejectPlay = true;
    await page.route('**/api/v1/cast/commands', (route) => {
      const payload = route.request().postDataJSON();
      if (
        !rejectPlay ||
        payload.action !== 'play_queue' ||
        payload.device_id !== 'airplay2:edifier-s260'
      )
        return route.fallback();
      rejectPlay = false;
      return route.fulfill({ status: 502, json: { detail: 'Synthetic play failure' } });
    });
    await edifier.click();
    await expect(edifier).toHaveAttribute('aria-pressed', 'true');
    await expect(popover.getByText('Synthetic play failure').first()).toBeVisible();
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect
      .poll(() => mockNode.commands.slice(handoffStart).map((c) => [c.action, c.device_id]))
      .toEqual([
        ['stop', 'dlna:xiaoai-7972'],
        ['play_queue', 'airplay2:edifier-s260'],
      ]);
    expect(mockNode.commands.at(-1)).toMatchObject({
      position_ms: 8_000,
      start_index: 1,
      tracks: xiaoQueue,
    });
    const local = popover.getByRole('button', { name: /本机浏览器/ });
    // The mock receives play_queue before the browser gets its acknowledgement.
    // The refresh action becomes available again once that command settles.
    const refreshDevices = popover.getByRole('button', { name: '刷新', exact: true });
    // Wait for the new device's playback state so the browser can restore it.
    await expect(
      page.locator('.player').getByRole('button', { name: '暂停', exact: true }),
    ).toBeVisible();
    await trigger.click();
    await expect(refreshDevices).toBeEnabled();
    await local.click();
    await expect(local).toHaveAttribute('aria-pressed', 'true');
    expect(mockNode.commands.at(-1)).toMatchObject({
      action: 'stop',
      device_id: 'airplay2:edifier-s260',
    });
    await expect.poll(async () => (await audio(page)).source).toContain(secondTrack.track_id);
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThanOrEqual(8);

    const xiaoai = popover.getByRole('button', { name: /小爱音箱-7972/ });
    for (const [status, detail] of [
      [404, 'cast_device_not_found'],
      [409, 'cast_node_offline'],
      [502, 'cast_node_disconnected'],
    ] as const) {
      const commandIndex = mockNode.commands.length;
      await xiaoai.click();
      await expect(xiaoai).toHaveAttribute('aria-pressed', 'true');
      await expect
        .poll(() => mockNode.commands[commandIndex])
        .toMatchObject({
          action: 'play_queue',
          device_id: 'dlna:xiaoai-7972',
        });
      await expect(refreshDevices).toBeEnabled();
      await page.route(
        '**/api/v1/cast/commands',
        (route) => {
          expect(route.request().postDataJSON()).toMatchObject({ action: 'stop' });
          return route.fulfill({ status, json: { detail } });
        },
        { times: 1 },
      );
      await local.click();
      await expect(local).toHaveAttribute('aria-pressed', 'true');
    }
    await xiaoai.click();
    await expect(xiaoai).toHaveAttribute('aria-pressed', 'true');
    await expect(refreshDevices).toBeEnabled();
    await expect(compact.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
    await page.keyboard.press('Escape');
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    expect(xiaoQueue.map((track) => track.track_id)).toEqual([
      xiaoQueue[0].track_id,
      xiaoQueue[1].track_id,
      xiaoQueue[0].track_id,
    ]);
    await queue.locator('li').nth(2).getByRole('button', { name: localTitle }).click();
    await expect
      .poll(() => mockNode.commands.at(-1))
      .toMatchObject({ action: 'play_queue', start_index: 2 });
    await expect(queue.locator('li').nth(2)).toHaveAttribute('aria-current', 'true');
    await expect(queue.locator('li').first()).not.toHaveAttribute('aria-current', 'true');
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    const addedTitle = localTitle === '晴天测试曲' ? '夜晚测试曲' : '晴天测试曲';
    await catalog.getByRole('button', { name: `歌曲操作 ${addedTitle}` }).click();
    await page.getByRole('button', { name: `将 ${addedTitle} 加入队列`, exact: true }).click();
    await trigger.click();
    await edifier.click();
    await expect
      .poll(() => mockNode.commands.at(-1))
      .toMatchObject({
        action: 'play_queue',
        device_id: 'airplay2:edifier-s260',
        start_index: 2,
      });
    const editedTracks = mockNode.commands.at(-1)?.tracks as { track_id: string }[];
    expect(editedTracks.map((track) => track.track_id)).toEqual([
      ...xiaoQueue.map((track) => track.track_id),
      xiaoQueue[1].track_id,
    ]);
    await expect(refreshDevices).toBeEnabled();
    await local.click();
    await expect(local).toHaveAttribute('aria-pressed', 'true');
    await page.keyboard.press('Escape');
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    await expect(queue.locator('li')).toHaveCount(4);
    await expect(queue.locator('li').nth(2)).toHaveAttribute('aria-current', 'true');
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();

    const settingsAgain = await personalSettings(page, 'playback');
    const rowOnline = settingsAgain.getByTestId(`cast-node-row-${nodeName}`);
    await expect(rowOnline).toContainText('在线');
    await expect(rowOnline).toContainText('192.168.21.1');

    for (const theme of ['light', 'dark'] as const) {
      await setTheme(page, theme);
      const settingsSelects = settingsAgain.locator('.theme-control .ws-select');
      expect(await settingsSelects.count()).toBeGreaterThan(0);
      for (const select of await settingsSelects.all()) {
        await expectSelectArrow(select);
      }
    }

    if (SHOTS_DIR) {
      const cardAgain = settingsAgain.getByTestId('cast-nodes-settings');
      await cardAgain.scrollIntoViewIfNeeded();
      await setTheme(page, 'dark');
      await page.screenshot({
        path: `${SHOTS_DIR}/desktop-dark-settings.png`,
        animations: 'disabled',
      });
      await setTheme(page, 'light');
      await page.screenshot({
        path: `${SHOTS_DIR}/desktop-light-settings.png`,
        animations: 'disabled',
      });

      await page.setViewportSize({ width: 390, height: 844 });
      await expect
        .poll(async () => {
          await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
          const [cardBox, barBox] = await Promise.all([
            cardAgain.boundingBox(),
            page.locator('.player').boundingBox(),
          ]);
          return !!cardBox && !!barBox && cardBox.y + cardBox.height <= barBox.y;
        })
        .toBe(true);
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(
        true,
      );
      await page.screenshot({
        path: `${SHOTS_DIR}/mobile-light-settings.png`,
        animations: 'disabled',
      });

      await page.setViewportSize({ width: 1360, height: 900 });
    }

    // Revoke node -> immediately removes row (verifies cast.loaded sync), disconnects WS, and hides output button.
    await rowOnline.getByRole('button', { name: '撤销', exact: true }).click();
    await rowOnline.getByRole('button', { name: '确认撤销', exact: true }).click();
    await expect(settingsAgain.getByTestId(`cast-node-row-${nodeName}`)).toHaveCount(0);
    await mockNode.waitClosed();

    await leaveSettings(page);
    await expect(page.getByTestId('cast-output-trigger')).toHaveCount(0);
  } finally {
    await mockNode.stop();
    if (addedFavorite) {
      const restored = await page.request.put(`/api/v1/tracks/${addedFavorite}/favorite`, {
        headers: { 'X-Wildstring-Client': 'web' },
        data: { loved: false },
      });
      await expect(restored).toBeOK();
    }
  }
});

function castFixtures() {
  const node: CastNode = {
    id: 'sse-node',
    name: '合成投放节点',
    token_prefix: '',
    online: true,
    lan_ip: '192.0.2.1',
    version: 'test',
    protocols: ['dlna'],
    capabilities: [],
    created_at: '',
    last_seen_at: null,
  };
  const speaker = (id: string, name: string): CastDevice => ({
    target_id: `${node.id}:${id}`,
    node_id: node.id,
    node_name: node.name,
    id,
    protocol: 'dlna',
    name,
    manufacturer: '',
    model: '',
    host: '192.0.2.2',
    port: 8000,
    capabilities: {
      can_seek: true,
      can_pause: true,
      can_set_volume: true,
      can_mute: true,
      can_next_uri: false,
      codecs: ['mp3'],
    },
  });
  const deviceA = speaker('dlna:a', '合成音箱 A');
  const deviceB = speaker('dlna:b', '合成音箱 B');
  const state: CastPlaybackState = {
    node_id: node.id,
    device_id: deviceA.id,
    target_id: deviceA.target_id,
    state: 'stopped',
    track_id: null,
    queue_index: null,
    position_ms: 0,
    duration_ms: null,
    volume: 62,
    muted: false,
    error: null,
  };
  return { node, deviceA, deviceB, state };
}

function sendCastState(page: Page, detail: CastPlaybackState) {
  return page.evaluate(
    (detail) => window.dispatchEvent(new CustomEvent('test-sse-state', { detail })),
    detail,
  );
}

test('首次连接和重连补读投放快照，允许切离已经消失的设备', async ({ page }) => {
  await installControlledAccountEvents(page);
  const { node, deviceA, deviceB, state: initialState } = castFixtures();
  let snapshot: CastSnapshot = { nodes: [], devices: [], states: {} };
  let restReads = 0;
  let holdSnapshot: Promise<void> | undefined;
  await page.route('**/api/v1/cast/devices', async (route) => {
    const captured = snapshot;
    restReads++;
    await holdSnapshot;
    await route.fulfill({ json: captured });
  });
  const commands: {
    action: string;
    device_id: string;
    track_ids?: string[];
    position_ms?: number;
  }[] = [];
  await page.route('**/api/v1/cast/commands', (route) => {
    commands.push(route.request().postDataJSON());
    return route.fulfill({ json: { ok: true, command_id: commands.length } });
  });

  await login(page);
  await expect.poll(() => restReads).toBeGreaterThan(0);
  const trigger = page.getByTestId('cast-output-trigger');
  await expect(trigger).toHaveCount(0);

  // A appeared between the REST read and the first SSE connection.
  snapshot = { nodes: [node], devices: [deviceA, deviceB], states: {} };
  let releaseInitial!: () => void;
  holdSnapshot = new Promise<void>((resolve) => {
    releaseInitial = resolve;
  });
  const beforeOpen = restReads;
  await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
  await expect.poll(() => restReads).toBeGreaterThan(beforeOpen);
  const sendState = (detail: CastPlaybackState) => sendCastState(page, detail);
  await sendState(initialState);
  releaseInitial();
  holdSnapshot = undefined;
  await expect(trigger).toBeVisible();
  await trigger.press('Enter');
  const popover = page.getByRole('dialog', { name: '播放输出' });
  const close = popover.getByRole('button', { name: '关闭' });
  await expect(close).toBeFocused();
  await captureExperience(page, 'cast-bar-focus');
  await page.keyboard.press('Escape');
  await expect(trigger).toBeFocused();
  await trigger.press('Enter');
  await close.click();
  await expect(trigger).toBeFocused();
  await trigger.click();
  const first = popover.getByRole('button', { name: /合成音箱 A/ });
  await expect(first).toBeVisible();
  const search = page.getByRole('searchbox', { name: '搜索曲库' });
  await search.fill('晴天测试曲');
  await search.press('Enter');
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(2);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await trigger.click();
  await first.click();
  await expect(first).toHaveAttribute('aria-pressed', 'true');
  await expect.poll(() => commands.length).toBe(1);
  await expect(popover.locator('#cast-volume-range')).toHaveValue('62');

  const second = popover.getByRole('button', { name: /合成音箱 B/ });
  await page.route('**/api/v1/tracks/missing-cast-track', (route) =>
    route.fulfill({ status: 404, json: { detail: 'Synthetic track lookup failure' } }),
  );
  await sendState({ ...initialState, track_id: 'missing-cast-track', state: 'playing' });
  await second.click();
  await expect(popover.getByRole('alert').first()).toContainText('Synthetic track lookup failure');
  await expect(first).toHaveAttribute('aria-pressed', 'true');
  expect(commands).toHaveLength(1);

  const tracks = await (await page.request.get('/api/v1/tracks')).json();
  const other = tracks.items.find((item: { title: string }) => item.title === '夜晚测试曲');
  expect(commands[0].track_ids).not.toContain(other.id);
  snapshot = {
    ...snapshot,
    states: {
      [deviceA.target_id]: {
        node_id: node.id,
        device_id: deviceA.id,
        target_id: deviceA.target_id,
        state: 'paused',
        track_id: other.id,
        position_ms: 8_000,
        duration_ms: other.duration_ms,
        volume: 25,
        muted: false,
        error: null,
      },
    },
  };
  let releaseStateSnapshot!: () => void;
  holdSnapshot = new Promise<void>((resolve) => {
    releaseStateSnapshot = resolve;
  });
  const beforeState = restReads;
  await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
  await expect.poll(() => restReads).toBeGreaterThan(beforeState);
  const newerState = {
    ...snapshot.states[deviceA.target_id],
    position_ms: 97_000,
    duration_ms: 200_000,
  };
  await page.evaluate(
    (detail) => window.dispatchEvent(new CustomEvent('test-sse-state', { detail })),
    newerState,
  );
  const delayedState = page.waitForResponse('**/api/v1/cast/devices');
  releaseStateSnapshot();
  holdSnapshot = undefined;
  await (await delayedState).finished();
  await page.keyboard.press('Escape');
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  const fullscreen = page.locator('.fullscreen-player');
  await expect(fullscreen.getByRole('heading', { name: other.title, exact: true })).toBeVisible();
  await expect(fullscreen.getByRole('slider', { name: '播放进度' })).toHaveValue('97');
  await page.keyboard.press('Escape');
  await trigger.click();
  await expect(popover.locator('#cast-volume-range')).toHaveValue('25');
  await sendState({ ...newerState, volume: 62 });
  await expect(popover.locator('#cast-volume-range')).toHaveValue('62');
  await page.evaluate(
    (detail) => window.dispatchEvent(new CustomEvent('test-sse-devices', { detail })),
    { ...snapshot, states: {} },
  );
  await expect(popover.locator('#cast-volume-range')).toHaveValue('25');
  await page.evaluate(() => window.dispatchEvent(new Event('test-sse-drop')));
  await expect(popover.getByText('实时状态重连中…')).toBeVisible();
  let releaseSnapshot!: () => void;
  holdSnapshot = new Promise<void>((resolve) => {
    releaseSnapshot = resolve;
  });
  const beforeReconnect = restReads;
  await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
  await expect.poll(() => restReads).toBeGreaterThan(beforeReconnect);
  snapshot = { nodes: [node], devices: [deviceB], states: {} };
  await page.evaluate(
    (detail) => window.dispatchEvent(new CustomEvent('test-sse-devices', { detail })),
    snapshot,
  );
  await expect(first).toHaveCount(0);
  const delayed = page.waitForResponse('**/api/v1/cast/devices');
  releaseSnapshot();
  holdSnapshot = undefined;
  await (await delayed).finished();
  await expect(popover.getByText('实时状态重连中…')).toHaveCount(0);
  await expect(first).toHaveCount(0);
  await expect(popover.getByRole('alert')).toContainText('投放设备已离线');
  await second.click();
  await expect(second).toHaveAttribute('aria-pressed', 'true');
  await expect
    .poll(() => commands.map(({ action, device_id }) => [action, device_id]))
    .toEqual([
      ['play_queue', deviceA.id],
      ['play_queue', deviceB.id],
    ]);
  expect(commands.at(-1)).toMatchObject({ track_ids: [other.id], position_ms: 97_000 });

  snapshot = { nodes: [{ ...node, online: false }], devices: [], states: {} };
  await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
  await expect(second).toHaveCount(0);
  await popover.getByRole('button', { name: '切回本机', exact: true }).click();
  await expect(trigger).toHaveCount(0);
  expect(commands).toHaveLength(2);

  snapshot = { nodes: [node], devices: [deviceA], states: {} };
  await page.evaluate(
    (detail) => window.dispatchEvent(new CustomEvent('test-sse-devices', { detail })),
    snapshot,
  );
  await expect(trigger).toBeVisible();
  const firstTitle = '晴天测试曲';
  const secondTitle = other.title as string;
  const table = page.getByRole('table', { name: '歌曲列表' });
  const localQueueButton = page
    .locator('.player')
    .getByRole('button', { name: '播放队列', exact: true });
  const rows = page.getByRole('complementary', { name: '播放队列' }).locator('li');
  for (const [append, duplicateIndex] of [
    [[secondTitle, firstTitle], 2],
    [[firstTitle, secondTitle], 1],
  ] as const) {
    await search.fill(firstTitle);
    await search.press('Enter');
    await expect(table.getByRole('row')).toHaveCount(2);
    await table.getByRole('button', { name: `播放 ${firstTitle}`, exact: true }).click();
    await search.fill('');
    await search.press('Enter');
    await expect(table.getByRole('row')).toHaveCount(3);
    for (const title of append) {
      await table.getByRole('button', { name: `歌曲操作 ${title}` }).click();
      await page.getByRole('button', { name: `将 ${title} 加入队列`, exact: true }).click();
    }

    const start = commands.length;
    await trigger.click();
    await first.click();
    await expect.poll(() => commands.length).toBe(start + 1);
    const forwarded = commands.at(-1)?.track_ids ?? [];
    expect(forwarded).toHaveLength(3);
    expect(forwarded[duplicateIndex]).toBe(forwarded[0]);
    await page.keyboard.press('Escape');
    await localQueueButton.click();
    await expect(rows.first()).toHaveAttribute('aria-current', 'true');
    await sendState({
      ...initialState,
      state: 'paused',
      track_id: forwarded[0],
      queue_index: duplicateIndex,
      position_ms: 7_000,
    });
    await expect(rows.nth(duplicateIndex)).toHaveAttribute('aria-current', 'true');
    await localQueueButton.click();
    await trigger.click();
    await popover.getByRole('button', { name: /本机浏览器/ }).click();
    await expect(trigger).toHaveAttribute('aria-pressed', 'false');
    await page.keyboard.press('Escape');
    await localQueueButton.click();
    await expect(rows.nth(duplicateIndex)).toHaveAttribute('aria-current', 'true');
    await localQueueButton.click();
  }
});

async function openCastFixture(page: Page) {
  await installControlledAccountEvents(page);
  const fixtures = castFixtures();
  const { node, deviceA, state } = fixtures;
  await page.route('**/api/v1/cast/devices', (route) =>
    route.fulfill({
      json: { nodes: [node], devices: [deviceA], states: { [deviceA.target_id]: state } },
    }),
  );
  const trigger = page.getByTestId('cast-output-trigger');
  const popover = page.getByTestId('cast-output-popover');
  return {
    ...fixtures,
    trigger,
    popover,
    speaker: popover.getByRole('button', { name: /合成音箱 A/ }),
    local: popover.getByRole('button', { name: /本机浏览器/ }),
    compact: page.locator('.player'),
  };
}

for (const endedFirst of [true, false]) {
  test(`投放已起播的页末曲，音箱在补齐${endedFirst ? '前' : '后'}播完都接下一首`, async ({
    page,
  }) => {
    const { trigger, speaker, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });
    await login(page);
    const { items } = await (await page.request.get('/api/v1/tracks')).json();
    const tracks = Array.from({ length: 149 }, (_, i) =>
      i === 49 || i === 50 ? items[i - 49] : { ...items[0], id: `other-${i}`, title: `合成 ${i}` },
    );
    let release!: () => void;
    const blocked = new Promise<void>((resolve) => {
      release = resolve;
    });
    await page.route('**/api/v1/tracks?*', async (route) => {
      const query = new URL(route.request().url()).searchParams;
      const offset = Number(query.get('offset'));
      const limit = Number(query.get('limit'));
      if (limit === 100) await blocked;
      await route.fulfill({
        json: { items: tracks.slice(offset, offset + limit), offset, limit, total: tracks.length },
      });
    });
    const end = () =>
      sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: items[0].id,
      });
    try {
      await page.getByRole('button', { name: '刷新曲库' }).click();
      await page.locator('.track-row .track-title').nth(49).dispatchEvent('click');
      await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0.1);
      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect
        .poll(() => commands[0])
        .toMatchObject({
          action: 'play_queue',
          start_index: 25,
          track_ids: tracks.slice(24, 50).map((track) => track.id),
        });
      await sendCastState(page, { ...state, state: 'playing', track_id: items[0].id });
      if (endedFirst) {
        await end();
        await expect(page.locator('.player .play-button')).toHaveAttribute('aria-pressed', 'false');
        expect(commands).toHaveLength(1);
      }
    } finally {
      release();
    }
    if (!endedFirst) {
      await expect(page.locator('.player').getByRole('button', { name: '播放队列' })).toContainText(
        '100',
      );
      expect(commands).toHaveLength(1);
      await end();
    }
    await expect
      .poll(() => commands[1])
      .toMatchObject({
        action: 'play_queue',
        start_index: 26,
        track_ids: tracks.slice(24, 124).map((track) => track.id),
      });
    if (!endedFirst) {
      // The speaker advances through its original window while the browser loads the next one.
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: tracks[119].id,
        queue_index: 95,
      });
      await page.locator('.player').getByRole('button', { name: '播放队列' }).click();
      const rows = page.locator('.queue-panel li');
      await expect(rows.nth(70)).toHaveAttribute('aria-current', 'true');
      await expect(rows.last()).toContainText('合成 148');
      expect(commands).toHaveLength(2);
      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: tracks[123].id,
        queue_index: 99,
      });
      await expect
        .poll(() => commands[2])
        .toMatchObject({
          action: 'play_queue',
          start_index: 75,
          track_ids: tracks.slice(49).map((track) => track.id),
        });
    }
    expect((await audio(page)).paused).toBe(true);
  });
}

test('把音乐切到音箱不会发布本机暂停接续，切回后主动暂停仍可接续', async ({ page }) => {
  const { trigger, speaker, local, compact } = await openCastFixture(page);
  const writes: string[] = [];
  await page.route('**/api/v1/playback/state', (route) => {
    if (route.request().method() === 'PUT') {
      writes.push(route.request().postDataJSON().playback_state);
    }
    return route.fulfill({ json: { version: writes.length, handoff_supported: true } });
  });
  await page.route('**/api/v1/cast/commands', (route) =>
    route.fulfill({ json: { ok: true, command_id: 1 } }),
  );
  await login(page, { automaticSync: true });
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(() => writes.at(-1)).toBe('playing');
  await trigger.click();
  await speaker.click();
  await expect(speaker).toHaveAttribute('aria-pressed', 'true');
  await expect.poll(async () => (await audio(page)).paused).toBe(true);
  await local.click();
  await expect(local).toHaveAttribute('aria-pressed', 'true');
  await page.keyboard.press('Escape');
  const before = writes.length;
  await compact.getByRole('button', { name: '播放', exact: true }).click();
  await expect.poll(() => writes.length).toBeGreaterThan(before);
  expect(writes).not.toContain('paused');
  await compact.getByRole('button', { name: '暂停', exact: true }).click();
  await expect.poll(() => writes.at(-1)).toBe('paused');
});

for (const [code, reportBeforeAck, warning] of [
  ['dlna_initial_seek_failed', true, '未能跳转到原进度'],
  ['dlna_initial_seek_timeout', false, '跳转到原进度时超时'],
] as const) {
  test(`DLNA 初次定位异常后继续控制音箱并按实时进度切回本机 (${code})`, async ({ page }) => {
    const { trigger, popover, speaker, local, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const reportPlaying = () =>
      sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: commands[0].track_ids![0],
        queue_index: 0,
        position_ms: 4_250,
        error: code,
      });
    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (command.action === 'play_queue') {
        if (reportBeforeAck) await reportPlaying();
        await route.fulfill({ status: 502, json: { detail: code } });
      } else {
        await route.fulfill({ json: { ok: true, command_id: commands.length } });
      }
    });

    await login(page);
    await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
    await page.locator('audio').evaluate((element: HTMLAudioElement) => {
      element.currentTime = 8;
    });
    await trigger.click();
    await speaker.click();
    await expect(popover.getByRole('alert')).toContainText(warning);
    expect(commands[0].position_ms).toBeGreaterThanOrEqual(8_000);
    await expect(compact.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
    if (!reportBeforeAck) await reportPlaying();
    if (SHOTS_DIR) {
      for (const viewport of [
        { width: 1360, height: 900 },
        { width: 900, height: 700 },
        { width: 390, height: 844 },
      ]) {
        await page.setViewportSize(viewport);
        for (const theme of ['light', 'dark'] as const) {
          await setTheme(page, theme);
          expect(
            await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
          ).toBe(true);
          await popover.screenshot({
            path: path.join(SHOTS_DIR, `${code}-${viewport.width}-${theme}.png`),
          });
        }
      }
      await page.setViewportSize({ width: 1360, height: 900 });
    }
    await page.keyboard.press('Escape');
    await compact.getByRole('button', { name: '暂停', exact: true }).click();
    await expect.poll(() => commands.map(({ action }) => action)).toEqual(['play_queue', 'pause']);

    await trigger.click();
    await local.click();
    await expect(local).toHaveAttribute('aria-pressed', 'true');
    await expect.poll(async () => (await audio(page)).time).toBeCloseTo(4.25);
    expect(commands.map(({ action }) => action)).toEqual(['play_queue', 'pause', 'stop']);
  });
}

for (const [code, warning, duplicate] of [
  ['dlna_initial_seek_failed', '未能跳转到原进度', false],
  ['dlna_initial_seek_timeout', '跳转到原进度时超时', true],
] as const) {
  test(`初次定位告警后延迟快照保留新曲目与本机恢复位置 (${code})`, async ({ page }) => {
    const { node, deviceA, deviceB, trigger, popover, speaker, local, compact, state } =
      await openCastFixture(page);
    const secondSpeaker = popover.getByRole('button', { name: /合成音箱 B/ });
    const commands: CastCommandPayload[] = [];
    let snapshotNode = node;
    let destinationState: CastPlaybackState = {
      ...state,
      target_id: deviceB.target_id,
      device_id: deviceB.id,
    };
    const snapshot = (): CastSnapshot => ({
      nodes: [snapshotNode],
      devices: [deviceA, deviceB],
      states: { [deviceA.target_id]: state, [deviceB.target_id]: destinationState },
    });
    let restReads = 0;
    let holdSnapshot: Promise<void> | undefined;
    await page.route('**/api/v1/cast/devices', async (route) => {
      const captured = snapshot();
      restReads++;
      await holdSnapshot;
      await route.fulfill({ json: captured });
    });
    let releaseAck!: () => void;
    const ack = new Promise<void>((resolve) => {
      releaseAck = resolve;
    });
    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (command.action === 'play_queue' && command.device_id === deviceB.id) {
        await ack;
        await route.fulfill({ status: 502, json: { detail: code } });
      } else {
        await route.fulfill({ json: { ok: true, command_id: commands.length } });
      }
    });

    await login(page);
    await page.getByRole('button', { name: '播放全部', exact: true }).click();
    await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
    if (duplicate) {
      await page.getByRole('button', { name: '歌曲操作 夜晚测试曲' }).click();
      await page.getByRole('button', { name: '将 夜晚测试曲 加入队列' }).click();
    }
    await trigger.click();
    await speaker.click();
    await expect.poll(() => commands.length).toBe(1);
    await expect(popover.locator('#cast-volume-range')).toHaveValue('62');
    const [first, second, third] = commands[0].track_ids!;
    const index = duplicate ? 2 : 1;
    if (duplicate) expect(third).toBe(second);
    const { items } = await (await page.request.get('/api/v1/tracks')).json();
    const secondTitle = items.find((item: { id: string }) => item.id === second).title;
    destinationState = {
      ...destinationState,
      state: 'paused',
      track_id: duplicate ? second : first,
      queue_index: duplicate ? 1 : 0,
      position_ms: 3_000,
      updated_at: '2026-12-12T01:00:00Z',
    };
    const refresh = async () => {
      const response = page.waitForResponse('**/api/v1/cast/devices');
      await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
      await response;
    };
    await refresh();
    await sendCastState(page, {
      ...state,
      state: 'paused',
      track_id: second,
      queue_index: index,
      position_ms: 97_000,
    });
    await expect(compact).toContainText(secondTitle);
    // A later Hub poll can still describe B's playback before the handoff.
    destinationState = { ...destinationState, updated_at: '2026-12-12T01:00:01Z' };
    snapshotNode = { ...node, name: '延迟的投放节点快照' };
    let releaseSnapshot!: () => void;
    holdSnapshot = new Promise<void>((resolve) => {
      releaseSnapshot = resolve;
    });
    const beforeRead = restReads;
    const delayedResponse = page.waitForResponse('**/api/v1/cast/devices');
    await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
    await expect.poll(() => restReads).toBe(beforeRead + 1);
    try {
      await secondSpeaker.click();
      await expect
        .poll(() => commands.at(-1))
        .toMatchObject({
          action: 'play_queue',
          device_id: deviceB.id,
          start_index: index,
          position_ms: 97_000,
        });
      releaseAck();
      await expect(popover.getByRole('alert')).toContainText(warning);
      await expect(compact).toContainText(secondTitle);
      releaseSnapshot();
      await (await delayedResponse).finished();
      await expect(popover.getByText(snapshotNode.name, { exact: true })).toBeVisible();
      await expect(compact).toContainText(secondTitle);
      await expect(compact.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
      await expect(compact.getByRole('slider', { name: '播放进度' })).toHaveValue('0');
      await expect(popover.getByRole('alert')).toContainText(warning);

      const staleEvent = { ...snapshot(), nodes: [{ ...node, name: '实时设备列表' }] };
      await page.evaluate(
        (detail) => window.dispatchEvent(new CustomEvent('test-sse-devices', { detail })),
        staleEvent,
      );
      await expect(popover.getByText('实时设备列表', { exact: true })).toBeVisible();
      await expect(compact).toContainText(secondTitle);
      await expect(compact.getByRole('slider', { name: '播放进度' })).toHaveValue('0');
      await expect(popover.getByRole('alert')).toContainText(warning);
    } finally {
      releaseAck();
      releaseSnapshot();
    }
    await local.click();
    await expect(local).toHaveAttribute('aria-pressed', 'true');
    await expect(compact).toContainText(secondTitle);
    await expect.poll(async () => (await audio(page)).time).toBe(0);
    await page.keyboard.press('Escape');
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    await expect(
      page.getByRole('complementary', { name: '播放队列' }).locator('li').nth(index),
    ).toHaveAttribute('aria-current', 'true');
  });
}

for (const [seekFailed, scenario] of [
  [true, 'beforeAck'],
  [true, 'afterAck'],
  [false, 'beforeAck'],
  [false, 'afterAck'],
  [true, 'timestampOnly'],
  [true, 'speakerRemoved'],
] as const) {
  const refreshBeforeAck = scenario === 'beforeAck';
  const prior = seekFailed ? '播放中 63 秒' : '已停止 0 秒';
  const source = {
    beforeAck: '先前的 REST 请求',
    afterAck: '设备事件和随后返回的新 REST 快照',
    timestampOnly: '仅更新时间的设备事件',
    speakerRemoved: '移除音箱 A 后返回的 REST 快照',
  }[scenario];
  test(`同曲同序号切换音箱保留确认进度（${prior}，${source}）`, async ({ page }) => {
    const { node, deviceA, deviceB, state, trigger, speaker, popover, compact } =
      await openCastFixture(page);
    await login(page);
    const { items } = await (await page.request.get('/api/v1/tracks')).json();
    const track = { ...items[0], duration_ms: 200_000 };
    await page.route(`**/api/v1/tracks/${track.id}`, (route) => route.fulfill({ json: track }));
    const sourceState: CastPlaybackState = {
      ...state,
      state: 'paused',
      track_id: track.id,
      queue_index: 0,
      position_ms: 97_000,
      duration_ms: track.duration_ms,
    };
    const before: CastPlaybackState = {
      ...sourceState,
      device_id: deviceB.id,
      target_id: deviceB.target_id,
      state: seekFailed ? 'playing' : 'stopped',
      position_ms: seekFailed ? 63_000 : 0,
      updated_at:
        scenario === 'timestampOnly' ? new Date(Date.now() - 1000).toISOString() : undefined,
    };
    const snapshot = (name: string, target = before): CastSnapshot => ({
      nodes: [{ ...node, name }],
      devices: [deviceA, deviceB],
      states: { [deviceA.target_id]: sourceState, [deviceB.target_id]: target },
    });
    const sendDevices = (detail: CastSnapshot) =>
      page.evaluate(
        (detail) => window.dispatchEvent(new CustomEvent('test-sse-devices', { detail })),
        detail,
      );
    const commands: CastCommandPayload[] = [];
    await page.route('**/api/v1/cast/commands', (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      return seekFailed && command.action === 'play_queue'
        ? route.fulfill({ status: 502, json: { detail: 'dlna_initial_seek_failed' } })
        : route.fulfill({ json: { ok: true, command_id: commands.length } });
    });
    await trigger.click();
    await sendDevices(snapshot(node.name));
    await speaker.click();
    const progress = compact.getByRole('slider', { name: '播放进度' });
    await expect(progress).toHaveValue('97');
    const handoff = async () => {
      await popover.getByRole('button', { name: /合成音箱 B/ }).click();
      await expect
        .poll(() => commands.at(-1))
        .toMatchObject({
          action: 'play_queue',
          device_id: deviceB.id,
          start_index: 0,
          position_ms: 97_000,
        });
      await expect(popover.locator('#cast-volume-range')).toHaveValue('62');
      if (seekFailed) {
        await expect(popover.getByRole('alert')).toContainText('未能跳转到原进度');
        await expect(progress).toHaveValue('0');
      }
    };
    if (!refreshBeforeAck) await handoff();
    let capture!: (route: Route) => void;
    const pending = new Promise<Route>((resolve) => {
      capture = resolve;
    });
    await page.route('**/api/v1/cast/devices', capture);
    await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
    const request = await pending;
    const paused: CastPlaybackState = { ...before, state: 'paused', position_ms: 12_000 };
    const captured = snapshot('最新设备快照', paused);
    if (refreshBeforeAck) {
      await handoff();
      await request.fulfill({ json: snapshot('先前的设备快照') });
      await expect(popover.getByText('先前的设备快照')).toBeVisible();
    } else if (scenario === 'speakerRemoved') {
      await sendDevices({
        nodes: [{ ...node, name: '实时设备列表' }],
        devices: [deviceB],
        states: { [deviceB.target_id]: before },
      });
      await expect(speaker).toHaveCount(0);
    } else {
      const reported =
        scenario === 'timestampOnly' ? { ...before, updated_at: new Date().toISOString() } : before;
      await sendDevices(snapshot('延迟的设备事件', reported));
      await expect(popover.getByText('延迟的设备事件')).toBeVisible();
    }
    const committedPosition = seekFailed ? '0' : '97';
    await expect(progress).toHaveValue(committedPosition);
    if (scenario === 'afterAck') {
      // A changed paused report cannot confirm play_queue, but the post-ACK read is authoritative.
      await sendDevices(snapshot('暂停的设备事件', paused));
      await expect(popover.getByText('暂停的设备事件')).toBeVisible();
      await expect(progress).toHaveValue(committedPosition);
    }
    if (!refreshBeforeAck) {
      await request.fulfill({ json: captured });
      await expect(progress).toHaveValue('12');
      await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
    }
    if (scenario === 'speakerRemoved') {
      await expect(speaker).toHaveCount(0);
      await expect(popover.getByText('实时设备列表')).toBeVisible();
      await expect(popover.getByRole('button', { name: /合成音箱 B/ })).toHaveAttribute(
        'aria-pressed',
        'true',
      );
    }
  });
}

test('定位告警后重新读取的播放进度不会被设备列表中的旧 ACK 兜底覆盖', async ({ page }) => {
  const { node, deviceA, state, trigger, speaker, popover, local, compact } =
    await openCastFixture(page);
  const commands: CastCommandPayload[] = [];
  await page.route('**/api/v1/cast/commands', (route) => {
    const command: CastCommandPayload = route.request().postDataJSON();
    commands.push(command);
    return command.action === 'play_queue'
      ? route.fulfill({ status: 502, json: { detail: 'dlna_initial_seek_failed' } })
      : route.fulfill({ json: { ok: true, command_id: commands.length } });
  });
  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
  await trigger.click();
  await speaker.click();
  await expect(popover.getByRole('alert')).toContainText('未能跳转到原进度');
  const progress = compact.getByRole('slider', { name: '播放进度' });
  await expect(progress).toHaveValue('0');

  // Another controller has advanced to a different track since the ACK.
  const fresh: CastSnapshot = {
    nodes: [node],
    devices: [deviceA],
    states: {
      [deviceA.target_id]: {
        ...state,
        state: 'playing',
        track_id: commands[0].track_ids![1],
        queue_index: 1,
        position_ms: 2_000,
      },
    },
  };
  await page.route('**/api/v1/cast/devices', (route) => route.fulfill({ json: fresh }));
  await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
  await expect(progress).toHaveValue('2');
  await page.evaluate(
    (detail) => window.dispatchEvent(new CustomEvent('test-sse-devices', { detail })),
    { ...fresh, nodes: [{ ...node, name: '更新后的设备列表' }] },
  );
  await expect(popover.getByText('更新后的设备列表', { exact: true })).toBeVisible();
  await expect(progress).toHaveValue('2');
  await local.click();
  await expect(local).toHaveAttribute('aria-pressed', 'true');
  await expect.poll(async () => (await audio(page)).time).toBeCloseTo(2);
});

test('离线音箱的外部曲目无法读取时保留本机队列并切回浏览器', async ({ page }) => {
  const { node, deviceA, trigger, popover, speaker, local, compact, state } =
    await openCastFixture(page);
  const commands: CastCommandPayload[] = [];
  await page.route('**/api/v1/cast/commands', (route) => {
    commands.push(route.request().postDataJSON());
    return route.fulfill({ json: { ok: true, command_id: commands.length } });
  });
  await page.route('**/api/v1/tracks/unavailable-cast-track', (route) =>
    route.fulfill({ status: 404, json: { detail: 'Synthetic track lookup failure' } }),
  );

  await login(page);
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
  const before = await audio(page);
  await trigger.click();
  await speaker.click();
  await expect.poll(() => commands.length).toBe(1);
  await expect(popover.locator('#cast-volume-range')).toHaveValue('62');
  await sendCastState(page, { ...state, state: 'playing', track_id: 'unavailable-cast-track' });
  await local.click();
  await expect(popover.getByRole('alert')).toContainText('Synthetic track lookup failure');
  await expect(local).toHaveAttribute('aria-pressed', 'true');
  await expect.poll(() => commands.map(({ action }) => action)).toEqual(['play_queue', 'stop']);
  expect((await audio(page)).source).toBe(before.source);

  await speaker.click();
  await expect(speaker).toHaveAttribute('aria-pressed', 'true');
  await expect
    .poll(() => commands.map(({ action }) => action))
    .toEqual(['play_queue', 'stop', 'play_queue']);
  await sendCastState(page, { ...state, state: 'playing', track_id: 'unavailable-cast-track' });
  await page.evaluate(
    (detail) => window.dispatchEvent(new CustomEvent('test-sse-devices', { detail })),
    { nodes: [{ ...node, online: false }], devices: [deviceA], states: {} },
  );
  await expect(popover.getByRole('alert')).toContainText('投放设备已离线');
  await local.click();
  await expect(trigger).toHaveCount(0);
  await compact.getByRole('button', { name: '播放队列', exact: true }).click();
  const rows = page.getByRole('complementary', { name: '播放队列' }).getByRole('listitem');
  await expect(rows).toHaveCount(2);
  await expect(rows.first()).toHaveAttribute('aria-current', 'true');
  expect((await audio(page)).source).toBe(before.source);
  expect(commands.map(({ action }) => action)).toEqual(['play_queue', 'stop', 'play_queue']);
});

for (const edit of ['play-next', 'append'] as const) {
  test(`切回浏览器时保留本机队列编辑和投放曲目位置 (${edit})`, async ({ page }) => {
    const { trigger, popover, speaker, local, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    let completeStop!: () => void;
    const stopPending = new Promise<void>((resolve) => {
      completeStop = resolve;
    });
    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (command.action === 'stop') await stopPending;
      await route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    const a = '晴天测试曲';
    const b = '夜晚测试曲';
    const editQueue = async (title: string, playNext = false) => {
      await page.getByRole('button', { name: `歌曲操作 ${title}` }).click();
      await page
        .getByRole('button', {
          name: playNext ? '下一首播放' : `将 ${title} 加入队列`,
          exact: true,
        })
        .click();
    };
    await login(page);
    const search = page.getByRole('searchbox', { name: '搜索曲库' });
    const table = page.getByRole('table', { name: '歌曲列表' });
    await search.fill(a);
    await search.press('Enter');
    await expect(table.getByRole('row')).toHaveCount(2);
    await page.getByRole('button', { name: `播放 ${a}`, exact: true }).click();
    await search.fill('');
    await search.press('Enter');
    await expect(table.getByRole('row')).toHaveCount(3);
    await editQueue(b);
    if (edit === 'play-next') await editQueue(a);
    await trigger.click();
    await speaker.click();
    await expect.poll(() => commands.length).toBe(1);
    await expect(popover.locator('#cast-volume-range')).toHaveValue('62');
    const forwarded = commands[0].track_ids!;
    const remoteIndex = edit === 'play-next' ? 2 : 1;
    expect(forwarded).toHaveLength(remoteIndex + 1);
    if (edit === 'play-next') expect(forwarded[2]).toBe(forwarded[0]);
    await sendCastState(page, {
      ...state,
      state: 'paused',
      track_id: forwarded[remoteIndex],
      queue_index: remoteIndex,
      position_ms: 6_000,
    });
    if (edit === 'play-next') {
      await page.keyboard.press('Escape');
      await editQueue(a, true);
      await trigger.click();
    }
    await local.click();
    await expect.poll(() => commands.at(-1)?.action).toBe('stop');
    try {
      if (edit === 'append') {
        await page.keyboard.press('Escape');
        await editQueue(a);
      }
    } finally {
      completeStop();
    }
    await expect(trigger).toHaveAttribute('aria-pressed', 'false');
    await page.keyboard.press('Escape');
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    const rows = page.getByRole('complementary', { name: '播放队列' }).getByRole('listitem');
    const expected = edit === 'play-next' ? [a, b, a, a] : [a, b, a];
    await expect(rows).toHaveCount(expected.length);
    for (const [index, title] of expected.entries()) {
      await expect(rows.nth(index)).toContainText(title);
    }
    const selected = rows.nth(remoteIndex);
    await expect(selected).toHaveAttribute('aria-current', 'true');
    await expect.poll(async () => (await audio(page)).time).toBeCloseTo(6);
    if (edit === 'play-next') {
      // The active song also appears before and after the selected entry.
      await page.reload();
      await compact.getByRole('button', { name: '播放队列', exact: true }).click();
      await expect(selected).toHaveAttribute('aria-current', 'true');
      await expect.poll(async () => (await audio(page)).time).toBeCloseTo(6);
      expect((await audio(page)).paused).toBe(true);
    }
  });
}

test('旧服务端没有投放接口时仍可在本机播放', async ({ page }) => {
  await page.route('**/api/v1/cast/devices', (route) =>
    route.fulfill({ status: 404, json: { detail: 'Not Found' } }),
  );
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).time).toBeGreaterThan(0);
  await expect(page.getByTestId('cast-output-trigger')).toHaveCount(0);
  await expect(page.locator('.player').getByRole('alert')).toHaveCount(0);
});

for (const scenario of ['single', 'queue-end'] as const) {
  test(`R5 P2-02 音乐自然结束重播从 0 起播且非自然停止保留恢复位置 (${scenario})`, async ({
    page,
  }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    await login(page);
    const search = page.getByRole('searchbox', { name: '搜索曲库' });
    const table = page.getByRole('table', { name: '歌曲列表' });
    await search.fill('晴天测试曲');
    await search.press('Enter');
    await expect(table.getByRole('row')).toHaveCount(2);
    await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    if (scenario === 'queue-end') {
      await search.fill('');
      await search.press('Enter');
      await expect(table.getByRole('row')).toHaveCount(3);
      await page.getByRole('button', { name: '歌曲操作 夜晚测试曲' }).click();
      await page.getByRole('button', { name: '将 夜晚测试曲 加入队列', exact: true }).click();
    }

    await trigger.click();
    await speaker.click();
    await page.keyboard.press('Escape');
    await expect.poll(() => commands[0]).toMatchObject({ action: 'play_queue', start_index: 0 });
    const ids = commands[0].track_ids!;
    expect(ids).toHaveLength(scenario === 'queue-end' ? 2 : 1);

    const targetIndex = scenario === 'queue-end' ? 1 : 0;
    const targetId = ids[targetIndex];
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: ids[0],
      queue_index: 0,
      duration_ms: 180000,
      position_ms: 5000,
    });
    if (scenario === 'queue-end') {
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: targetId,
        queue_index: 1,
        duration_ms: 180000,
        position_ms: 5000,
      });
      await expect(compact).toContainText('夜晚测试曲');
    }

    await sendCastState(page, {
      ...state,
      state: 'stopped',
      stop_reason: 'ended',
      track_id: targetId,
      queue_index: null,
      duration_ms: 180000,
      position_ms: 180000,
    });
    await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect
      .poll(() => commands[1])
      .toMatchObject({
        action: 'play_queue',
        track_ids: ids,
        start_index: targetIndex,
        position_ms: 0,
      });

    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: targetId,
      queue_index: targetIndex,
      duration_ms: 180000,
      position_ms: 65000,
    });
    await sendCastState(page, {
      ...state,
      state: 'stopped',
      stop_reason: null,
      track_id: targetId,
      queue_index: null,
      duration_ms: 180000,
      position_ms: 65000,
    });
    await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect
      .poll(() => commands[2])
      .toMatchObject({
        action: 'play_queue',
        track_ids: ids,
        start_index: targetIndex,
        position_ms: 65000,
      });
  });
}

for (const queued of [false, true]) {
  test(
    '播客投放、定位、暂停、续播与切回本机 ' + (queued ? '待播队列' : '单集'),
    async ({ page }) => {
      test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', '需要隔离播客夹具');
      const { trigger, speaker, local, compact, state } = await openCastFixture(page);
      const commands: CastCommandPayload[] = [];
      await page.route('**/api/v1/cast/commands', (route) => {
        commands.push(route.request().postDataJSON());
        return route.fulfill({ json: { ok: true, command_id: commands.length } });
      });
      await login(page);
      const episodes = queued ? [5, 4] : [6];
      if (queued) {
        const path = '/api/v1/podcasts/queue';
        const { version } = await (await page.request.get(path)).json();
        expect(
          (
            await page.request.put(path, {
              headers: { 'X-Wildstring-Client': 'web' },
              data: {
                version,
                device_id: 'cast-test',
                items: episodes.map((n) => ({ episode_id: 'radio-' + n, origin: 'manual' })),
              },
            })
          ).ok(),
        ).toBeTruthy();
        await page.reload();
      }
      await podcastCatalog(page);
      if (queued) await page.getByRole('button', { name: /播放待播列表 \(2\)/ }).click();
      else {
        await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
        await page.locator('.episode-play-btn').first().click();
      }
      await expect.poll(async () => (await audio(page)).paused).toBe(false);
      await trigger.click();
      await speaker.click();
      const ids = episodes.map((n) => 'podcast_ep_radio-' + n);
      await expect
        .poll(() => commands[0])
        .toMatchObject({ action: 'play_queue', track_ids: ids, start_index: 0 });
      const report = (index: number, playing: boolean) =>
        sendCastState(page, {
          ...state,
          state: playing ? 'playing' : 'paused',
          track_id: ids[index],
          queue_index: index,
          duration_ms: 25000,
          position_ms: playing ? 4000 : 7000,
        });
      await report(0, true);
      await page.keyboard.press('Escape');
      await compact.getByRole('button', { name: '暂停', exact: true }).click();
      await report(0, false);
      await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
      await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('9');
      await compact.getByRole('button', { name: '播放', exact: true }).click();
      await expect
        .poll(() => commands.map((c) => c.action))
        .toEqual(['play_queue', 'pause', 'seek', 'resume']);
      expect(commands[2].position_ms).toBe(9000);
      const index = queued ? 1 : 0;
      if (queued) {
        await compact.getByRole('button', { name: '下一集', exact: true }).click();
        await expect
          .poll(() => commands.at(-1))
          .toMatchObject({ action: 'play_queue', start_index: 1 });
      }
      await report(index, false);
      await expect
        .poll(
          async () =>
            (
              await (
                await page.request.get(
                  '/api/v1/podcasts/episodes/radio-' + episodes[index] + '/progress',
                )
              ).json()
            ).position_seconds,
        )
        .toBe(7);
      if (queued) {
        await trigger.click();
        await captureExperience(page, 'cast-menu');
        await page.keyboard.press('Escape');
        await page.getByRole('button', { name: '全屏播放', exact: true }).click();
        const full = page.getByRole('dialog', { name: '播客全屏播放' });
        await expect(full.getByText(/投放时仅支持/)).toHaveCount(0);
        await expect(page.locator('[data-sonner-toast]')).toHaveCount(0);
        await captureExperience(page, 'cast-stage');
        await full.getByRole('button', { name: /播放倍速 1×/ }).click();
        await expect(page.getByText('投放时仅支持 1×，切回本机可调速。')).toBeVisible();
        await captureExperience(page, 'cast-speed-toast');
        await full.getByRole('button', { name: '收起全屏播放' }).click();
      } else {
        await compact.getByRole('button', { name: /播放倍速 1×/ }).press('Enter');
        await expect(page.getByText('投放时仅支持 1×，切回本机可调速。')).toBeVisible();
      }
      await trigger.click();
      await local.click();
      await expect
        .poll(async () => (await audio(page)).source)
        .toContain('/radio-' + episodes[index] + '/stream');
      await expect.poll(async () => (await audio(page)).time).toBeCloseTo(7, 0);
      expect(commands.at(-1)?.action).toBe('stop');
      await expect(compact.locator('.playback-rate-control .ws-select')).toBeEnabled();
      await expect(compact.getByRole('button', { name: '接下来播放', exact: true })).toContainText(
        String(ids.length),
      );
    },
  );
}

test.describe('播客投放书签', () => {
  test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', '需要隔离播客夹具');

  async function resetLocalEpisode(page: Page, episodeId: string) {
    const path = `/api/v1/podcasts/episodes/${episodeId}/progress`;
    const existing = await (await page.request.get(path)).json();
    const response = await page.request.put(path, {
      headers: { 'X-Wildstring-Client': 'web' },
      data: {
        session_id: crypto.randomUUID(),
        device_id: 'cast-test-reset',
        base_version: existing.version,
        sequence: 1,
        position_seconds: 0,
        duration_seconds: 1800,
        event: 'stop',
        intent: 'restart',
      },
    });
    expect(response.ok()).toBe(true);
  }

  // A late local write would overwrite the simulated bookmark from the other device.
  async function pauseLocalEpisode(page: Page, compact: Locator, episodeId = 'radio-6') {
    const progress = () =>
      page.evaluate((id) => {
        const key = Object.keys(localStorage).find(
          (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':' + id),
        );
        return key ? JSON.parse(localStorage.getItem(key)!) : null;
      }, episodeId);
    await expect.poll(progress).toMatchObject({ permission_pending: false });
    await compact.getByRole('button', { name: '暂停', exact: true }).click();
    await expect.poll(progress).toMatchObject({ event: 'pause', dirty: false });
  }

  async function setup(page: Page, size = 2) {
    const fixture = await openCastFixture(page);
    const { trigger, speaker, compact, state } = fixture;
    const commands: CastCommandPayload[] = [];
    const writes: {
      id: string;
      position_seconds: number;
      event: string;
      intent: string;
      session_id: string;
    }[] = [];
    const queueWrites: string[][] = [];
    const ids = Array.from({ length: size }, (_, i) => (i < 2 ? 'radio-' + (6 - i) : 'extra-' + i));
    let items = ids.map((episode_id) => ({ episode_id, origin: 'manual' }));
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') {
        items = route.request().postDataJSON().items;
        queueWrites.push(items.map((item) => item.episode_id));
      }
      return route.fulfill({ json: { version: 1 + queueWrites.length, items } });
    });
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });
    if (size > 2) {
      await page.route('**/api/v1/podcasts/queue/resolve', async (route) => {
        const requested: string[] = route.request().postDataJSON().episode_ids;
        const response = await route.fetch({
          postData: { episode_ids: requested.filter((id) => !id.startsWith('extra-')) },
        });
        const extras = requested
          .filter((id) => id.startsWith('extra-'))
          .map((id) => ({
            id,
            title: id,
            podcast_id: 'radio-test',
            duration_seconds: 1800,
            position_seconds: 0,
            completed: false,
          }));
        return route.fulfill({ response, json: [...(await response.json()), ...extras] });
      });
    }
    await login(page);
    // A previous test may have left only a few seconds on the short fixture clip.
    await resetLocalEpisode(page, 'radio-6');
    await podcastCatalog(page);
    if (size)
      await page.getByRole('button', { name: '播放待播列表 (' + size + ')', exact: true }).click();
    else {
      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      await page.locator('.episode-play-btn').first().click();
    }
    await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
    await pauseLocalEpisode(page, compact);

    const bookmark = (id: string, position: number) => ({
      episode_id: id,
      version: 12,
      session_id: 'a-different-session',
      device_id: 'other',
      sequence: 1,
      position_seconds: position,
      duration_seconds: 1800,
      completed: false,
    });
    const remote = new Map([
      ['radio-6', bookmark('radio-6', 1200)],
      ['radio-5', bookmark('radio-5', 900)],
    ]);
    const reads: string[] = [];
    let endFailure = 0;
    await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? bookmark(id, 0);
      if (route.request().method() === 'GET') {
        reads.push(id);
        return route.fulfill({ json: current });
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      if (body.event === 'ended' && endFailure) {
        return route.fulfill({
          status: endFailure,
          json: { detail: { current: bookmark(id, 1100) } },
        });
      }
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      return route.fulfill({ json: saved });
    });
    const report = (
      status: CastPlaybackState['state'],
      seconds: number,
      reason?: 'ended',
      id = 'radio-6',
      index = 0,
    ) =>
      sendCastState(page, {
        ...state,
        state: status,
        track_id: 'podcast_ep_' + id,
        queue_index: status === 'stopped' ? null : index,
        duration_ms: 1800000,
        position_ms: seconds * 1000,
        stop_reason: reason,
      });
    await trigger.click();
    await speaker.click();
    await expect
      .poll(() => commands[0])
      .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
    await page.keyboard.press('Escape');
    await report('playing', 0);
    await expect(compact.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
    await report('playing', 1200);
    await expect
      .poll(() => writes[0])
      .toMatchObject({
        event: 'play',
        intent: 'resume',
        position_seconds: 1200,
        duration_seconds: 1800,
        base_version: 12,
      });
    return {
      ...fixture,
      commands,
      writes,
      reads,
      queueWrites,
      report,
      rejectEnd: (status: number) => {
        endFailure = status;
      },
      replaceBookmark: (position: number) => remote.set('radio-6', bookmark('radio-6', position)),
    };
  }

  test('主动恢复重新读取跨端书签，忽略初始化零值，暂停拖动只记 seek', async ({ page }) => {
    const { compact, commands, writes, report, replaceBookmark, reads } = await setup(page);
    await report('paused', 1210);
    await expect.poll(() => writes.at(-1)?.event).toBe('pause');
    replaceBookmark(1200);
    const resumedWrite = writes.length;
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect
      .poll(() => commands[1])
      .toMatchObject({ action: 'play_queue', position_ms: 1200000 });
    expect(reads).toEqual(['radio-6', 'radio-6']);
    await report('playing', 1200);
    // A later progress tick may already have arrived when the assertion runs.
    await expect
      .poll(() => writes[resumedWrite])
      .toMatchObject({ event: 'play', position_seconds: 1200 });
    await report('paused', 1212);
    await expect.poll(() => writes.at(-1)?.event).toBe('pause');
    await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('1790');
    await report('paused', 1790);
    await expect.poll(() => writes.at(-1)).toMatchObject({ event: 'seek', position_seconds: 1790 });
    await report('stopped', 0);
    await expect(compact.getByRole('slider', { name: '播放进度', exact: true })).toHaveValue('0');
    expect(
      writes.some(
        (w) =>
          w.position_seconds === 0 ||
          w.event === 'ended' ||
          (w.position_seconds === 1790 && w.event !== 'seek'),
      ),
    ).toBe(false);
    expect(commands.map((c) => c.action)).toEqual(['play_queue', 'play_queue', 'seek']);
  });

  test('投放切集先询问，确认从头播放才以 restart 发令', async ({ page }) => {
    const { compact, commands, report, writes } = await setup(page);
    await page.route('**/api/v1/podcasts/resume-mode', (route) =>
      route.fulfill({ json: { resume_mode: 'ask' } }),
    );
    const mode = page.waitForResponse('**/api/v1/podcasts/resume-mode');
    await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
    await mode;
    await compact.getByRole('button', { name: '下一集', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '播客单集进度' });
    await expect(dialog).toContainText('15:00');
    expect(commands).toHaveLength(1);
    await dialog.getByRole('button', { name: '从头播放' }).click();
    await expect
      .poll(() => commands[1])
      .toMatchObject({ action: 'play_queue', start_index: 1, position_ms: 0 });
    await report('playing', 0, undefined, 'radio-5', 1);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-5', intent: 'restart', position_seconds: 0 });
  });

  test('旧节点停在片尾不推定为自然结束', async ({ page }) => {
    const { commands, report, writes, queueWrites } = await setup(page);
    await report('stopped', 1800);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ event: 'progress', position_seconds: 1800 });
    expect(queueWrites).toHaveLength(0);
    expect(commands).toHaveLength(1);
  });

  for (const failure of [0, 409, 403]) {
    test(
      '自然结束保留位置并等待确认 ' + (failure ? failure + ' 停止' : '成功后续播'),
      async ({ page }) => {
        const { commands, report, writes, reads, queueWrites, rejectEnd, node, deviceA, state } =
          await setup(page);
        if (failure) {
          rejectEnd(failure);
          await report('stopped', 1800, 'ended');
        } else {
          await page.route('**/api/v1/cast/devices', (route) =>
            route.fulfill({
              json: {
                nodes: [node],
                devices: [deviceA],
                states: {
                  [deviceA.target_id]: {
                    ...state,
                    state: 'stopped',
                    stop_reason: 'ended',
                    track_id: 'podcast_ep_radio-6',
                    position_ms: 1800000,
                    duration_ms: 1800000,
                  },
                },
              },
            }),
          );
          await page.evaluate(() => window.dispatchEvent(new Event('test-sse-open')));
        }
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({
            event: 'ended',
            position_seconds: 1800,
            session_id: writes[0].session_id,
          });
        if (failure) {
          if (failure === 409)
            await expect(page.getByRole('button', { name: '用本机进度' })).toBeVisible();
          else await expect(page.locator('.device-resume-notice')).toBeVisible();
          expect(queueWrites).toEqual([]);
          expect(reads).toEqual(['radio-6']);
          expect(commands).toHaveLength(1);
        } else {
          await expect
            .poll(() => commands[1])
            .toMatchObject({
              action: 'play_queue',
              track_ids: ['podcast_ep_radio-5'],
              start_index: 0,
              position_ms: 900000,
            });
          expect(queueWrites).toEqual([['radio-5']]);
          expect(reads).toEqual(['radio-6', 'radio-5']);
        }
      },
    );
  }

  test('单集沿节目切换，睡眠定时暂停音箱', async ({ page }) => {
    const { compact, commands, report } = await setup(page, 0);
    await compact.getByRole('button', { name: '下一集', exact: true }).click();
    await expect
      .poll(() => commands[1])
      .toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-5'],
        position_ms: 900000,
      });
    await report('playing', 900, undefined, 'radio-5');
    await expect(compact.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
    const now = Date.now();
    await page.clock.setFixedTime(now);
    await compact.getByRole('button', { name: '睡眠定时设置' }).click();
    await chooseOption(page.getByRole('combobox', { name: '睡眠定时', exact: true }), '15');
    await page.clock.setFixedTime(now + 901000);
    await expect.poll(() => commands.at(-1)?.action).toBe('pause');
    await report('paused', 901, undefined, 'radio-5');
    await compact.getByRole('button', { name: '上一集', exact: true }).click();
    await expect
      .poll(() => commands.at(-1))
      .toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-6'],
        position_ms: 1200000,
      });
  });

  test('501 集待播保留完整索引，窗口两端都能选集', async ({ page }) => {
    test.setTimeout(60000);
    const { compact, commands, report } = await setup(page, 501);
    expect(commands[0].track_ids).toHaveLength(500);
    await compact.getByRole('button', { name: '接下来播放', exact: true }).click();
    const rows = page.locator('.queue-panel li');
    await expect(rows).toHaveCount(501);
    await rows.last().locator('.track-title').click();
    await expect.poll(() => commands[1]?.start_index).toBe(499);
    expect(commands[1].track_ids).toHaveLength(500);
    expect(commands[1].track_ids?.at(-1)).toBe('podcast_ep_extra-500');
    await report('playing', 2, undefined, 'extra-500', 499);
    await expect(rows.last()).toHaveAttribute('aria-current', 'true');
    await rows.first().locator('.track-title').click();
    await expect
      .poll(() => commands[2])
      .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
    expect(commands[2].track_ids?.[0]).toBe('podcast_ep_radio-6');
  });

  for (const mode of ['restart', 'ask'] as const) {
    test(`P1-01 ${mode} 偏好不应用于设备交接与投放自动续播`, async ({ page }) => {
      const { node, deviceA, deviceB, trigger, popover, speaker, compact, state } =
        await openCastFixture(page);
      const commands: CastCommandPayload[] = [];
      const writes: {
        id: string;
        position_seconds: number;
        event: string;
        intent: string;
        session_id: string;
      }[] = [];
      let items = ['radio-6', 'radio-5'].map((episode_id) => ({ episode_id, origin: 'manual' }));
      await page.route('**/api/v1/podcasts/queue', (route) => {
        if (route.request().method() === 'PUT') items = route.request().postDataJSON().items;
        return route.fulfill({ json: { version: 2, items } });
      });
      await page.route('**/api/v1/cast/commands', (route) => {
        commands.push(route.request().postDataJSON());
        return route.fulfill({ json: { ok: true, command_id: commands.length } });
      });
      const bookmark = (id: string, position: number) => ({
        episode_id: id,
        version: 12,
        session_id: 'other-session',
        device_id: 'other',
        sequence: 1,
        position_seconds: position,
        duration_seconds: 1800,
        completed: false,
      });
      const remote = new Map([
        ['radio-6', bookmark('radio-6', 2)],
        ['radio-5', bookmark('radio-5', 900)],
      ]);
      let releasePause!: () => void;
      const acknowledgement = new Promise<void>((resolve) => {
        releasePause = resolve;
      });
      await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
        const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
        const current = remote.get(id) ?? bookmark(id, 0);
        if (route.request().method() === 'GET') return route.fulfill({ json: current });
        const body = route.request().postDataJSON();
        writes.push({ id, ...body });
        const saved = {
          ...current,
          ...body,
          version: current.version + 1,
          completed: body.event === 'ended',
        };
        remote.set(id, saved);
        if (body.event === 'pause' && mode === 'ask') await acknowledgement;
        return route.fulfill({ json: saved });
      });

      await login(page);
      await podcastCatalog(page);
      await page.getByRole('button', { name: '播放待播列表 (2)', exact: true }).click();
      await expect.poll(async () => (await audio(page)).paused).toBe(false);
      await expect
        .poll(() => writes.some((w) => w.id === 'radio-6' && w.event === 'play'))
        .toBe(true);

      await page.route('**/api/v1/podcasts/resume-mode', (route) =>
        route.fulfill({ json: { resume_mode: mode } }),
      );
      const modeResp = page.waitForResponse('**/api/v1/podcasts/resume-mode');
      await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
      await modeResp;

      await page.evaluate(
        (detail) => window.dispatchEvent(new CustomEvent('test-sse-devices', { detail })),
        {
          nodes: [node],
          devices: [deviceA, deviceB],
          states: {
            [deviceA.target_id]: state,
            [deviceB.target_id]: { ...state, device_id: deviceB.id, target_id: deviceB.target_id },
          },
        },
      );
      const writesBeforeHandoff = writes.length;
      await trigger.click();
      await speaker.click();
      await expect(page.getByRole('dialog', { name: '播客单集进度' })).toHaveCount(0);
      await expect
        .poll(() => commands.find((c) => c.action === 'play_queue'))
        .toMatchObject({ action: 'play_queue', device_id: deviceA.id, start_index: 0 });
      expect(commands[0].position_ms).toBeGreaterThanOrEqual(2000);
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1215000,
      });
      await expect
        .poll(() =>
          writes
            .slice(writesBeforeHandoff)
            .find((w) => w.id === 'radio-6' && w.event === 'play' && w.position_seconds >= 2),
        )
        .toMatchObject({ intent: 'resume' });
      await sendCastState(page, {
        ...state,
        state: 'paused',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1215000,
      });
      await expect.poll(() => writes.at(-1)).toMatchObject({ id: 'radio-6', event: 'pause' });

      const stateB: CastPlaybackState = {
        ...state,
        device_id: deviceB.id,
        target_id: deviceB.target_id,
        duration_ms: 1800000,
        state: 'playing',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        position_ms: 1215000,
      };
      if (mode === 'ask') {
        // Deliver B's first report between the command ACK render and its passive effects.
        await page.evaluate((detail) => {
          const key = Object.keys(localStorage).find(
            (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-6'),
          )!;
          const observer = new MutationObserver(() => {
            if (!JSON.parse(localStorage.getItem(key)!).permission_pending) return;
            observer.disconnect();
            window.dispatchEvent(new CustomEvent('test-sse-state', { detail }));
          });
          observer.observe(document.body, { attributes: true, childList: true, subtree: true });
        }, stateB);
      }
      const beforeSwitch = writes.length;
      await popover.getByRole('button', { name: /合成音箱 B/ }).click();
      await expect(page.getByRole('dialog', { name: '播客单集进度' })).toHaveCount(0);
      await expect
        .poll(() => commands.at(-1))
        .toMatchObject({
          action: 'play_queue',
          device_id: deviceB.id,
          start_index: 0,
          position_ms: 1215000,
        });
      if (mode === 'restart') await sendCastState(page, stateB);
      await expect(compact.getByRole('button', { name: '暂停', exact: true })).toBeVisible();
      // The previous pause response can arrive after playback has moved to speaker B.
      releasePause();
      await expect
        .poll(() => writes[beforeSwitch])
        .toMatchObject({
          id: 'radio-6',
          event: 'play',
          intent: 'resume',
          position_seconds: 1215,
        });

      await sendCastState(page, {
        ...stateB,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: 'podcast_ep_radio-6',
        queue_index: null,
        position_ms: 1800000,
      });
      await expect(page.getByRole('dialog', { name: '播客单集进度' })).toHaveCount(0);
      await expect
        .poll(() => commands.at(-1))
        .toMatchObject({
          action: 'play_queue',
          device_id: deviceB.id,
          track_ids: ['podcast_ep_radio-5'],
          start_index: 0,
          position_ms: 900000,
        });
      await sendCastState(page, {
        ...stateB,
        state: 'playing',
        track_id: 'podcast_ep_radio-5',
        queue_index: 0,
        position_ms: 900000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'play',
          intent: 'resume',
          position_seconds: 900,
        });
    });
  }

  test('P1-02 切集失败保留旧会话同步能力，初次定位告警视为切集成功', async ({ page }) => {
    const { compact, commands, writes, report } = await setup(page);
    const sessionA = writes[0].session_id;
    let failRadio5Read = true;
    await page.route('**/api/v1/podcasts/episodes/radio-5/progress', (route) => {
      if (failRadio5Read && route.request().method() === 'GET') {
        return route.fulfill({ status: 403, json: { detail: 'forbidden' } });
      }
      return route.fallback();
    });

    await compact.getByRole('button', { name: '下一集', exact: true }).click();
    await expect(compact.getByRole('alert')).toBeVisible();
    expect(commands).toHaveLength(1);
    failRadio5Read = false;
    await report('paused', 1205);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({
        id: 'radio-6',
        session_id: sessionA,
        event: 'pause',
        position_seconds: 1205,
      });

    let resumeMode: 'ask' | 'auto' = 'ask';
    await page.route('**/api/v1/podcasts/resume-mode', (route) =>
      route.fulfill({ json: { resume_mode: resumeMode } }),
    );
    const refreshMode = async (mode: 'ask' | 'auto') => {
      resumeMode = mode;
      const resp = page.waitForResponse('**/api/v1/podcasts/resume-mode');
      await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
      await resp;
    };
    await refreshMode('ask');
    await compact.getByRole('button', { name: '下一集', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '播客单集进度' });
    await expect(dialog).toBeVisible();
    await dialog.getByRole('button', { name: '取消接续' }).click();
    await expect(dialog).toHaveCount(0);
    expect(commands).toHaveLength(1);
    await report('paused', 1210);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({
        id: 'radio-6',
        session_id: sessionA,
        event: 'pause',
        position_seconds: 1210,
      });

    await refreshMode('auto');
    let nextPlayQueueFailure: string | null = 'cast_command_timeout';
    await page.route('**/api/v1/cast/commands', (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (command.action === 'play_queue' && nextPlayQueueFailure) {
        const detail = nextPlayQueueFailure;
        nextPlayQueueFailure = null;
        return route.fulfill({ status: 502, json: { detail } });
      }
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });
    await compact.getByRole('button', { name: '下一集', exact: true }).click();
    await expect.poll(() => commands.length).toBe(2);
    await expect(compact.getByRole('alert')).toBeVisible();
    expect(writes.some((w) => w.id === 'radio-5')).toBe(false);

    await report('paused', 1218);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({
        id: 'radio-6',
        session_id: sessionA,
        event: 'pause',
        position_seconds: 1218,
      });

    nextPlayQueueFailure = 'dlna_initial_seek_failed';
    await report('stopped', 1800, 'ended');
    await expect.poll(() => commands.length).toBe(3);
    expect(commands[2]).toMatchObject({
      action: 'play_queue',
      track_ids: ['podcast_ep_radio-5'],
      position_ms: 900000,
    });
    await report('playing', 905, undefined, 'radio-5', 0);
    await expect
      .poll(() => writes.find((w) => w.id === 'radio-5' && w.event === 'play'))
      .toMatchObject({
        id: 'radio-5',
        intent: 'resume',
        position_seconds: 900,
      });
    expect(writes.at(-1)?.session_id).not.toBe(sessionA);
    await report('paused', 912, undefined, 'radio-5', 0);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({
        id: 'radio-5',
        event: 'pause',
        position_seconds: 912,
      });
  });

  for (const failure of [403, 409] as const) {
    test(`P1-03 ended 上报 ${failure} 后切回本机暂停态保留未确认记录`, async ({ page }) => {
      const { trigger, local, writes, rejectEnd, report } = await setup(page);
      const sessionA = writes[0].session_id;
      rejectEnd(failure);
      await report('stopped', 1800, 'ended');
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-6',
          event: 'ended',
          position_seconds: 1800,
          session_id: sessionA,
        });
      if (failure === 409) {
        await expect(page.getByRole('button', { name: '用本机进度' })).toBeVisible();
      } else {
        await expect(page.locator('.device-resume-notice')).toBeVisible();
      }

      const writeCountBeforeDetach = writes.length;
      await trigger.click();
      await local.click();
      await expect(local).toHaveAttribute('aria-pressed', 'true');
      await expect.poll(async () => (await audio(page)).source).toContain('/radio-6/stream');
      await expect
        .poll(() =>
          page.locator('audio').evaluate((el: HTMLAudioElement) => ({
            paused: el.paused,
            ready: el.readyState >= 1,
            seeking: el.seeking,
          })),
        )
        .toEqual({ paused: true, ready: true, seeking: false });
      await page.evaluate(() => {
        Object.defineProperty(document, 'visibilityState', { value: 'hidden', configurable: true });
        document.dispatchEvent(new Event('visibilitychange'));
      });
      await page.waitForTimeout(100);
      expect(writes).toHaveLength(writeCountBeforeDetach);

      const stored = await page.evaluate(() => {
        const key = Object.keys(localStorage).find(
          (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-6'),
        );
        return key ? JSON.parse(localStorage.getItem(key)!) : null;
      });
      expect(stored).toMatchObject({
        session_id: sessionA,
        event: 'ended',
        position_seconds: 1800,
        dirty: true,
        permission_pending: false,
        conflict: failure === 409,
      });

      if (failure === 409) {
        await expect(page.getByRole('button', { name: '用本机进度' })).toBeVisible();
      } else {
        rejectEnd(0);
        await page.evaluate(() => window.dispatchEvent(new Event('online')));
        await expect
          .poll(() =>
            page.evaluate(() => {
              const key = Object.keys(localStorage).find(
                (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-6'),
              );
              return key ? JSON.parse(localStorage.getItem(key)!).dirty : null;
            }),
          )
          .toBe(false);
      }
    });
  }

  test('P1-05 混排队列 Music -> Podcast 自动续播与手动切入均按播客书签起播并可恢复', async ({
    page,
  }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: {
      id: string;
      position_seconds: number;
      event: string;
      intent: string;
      session_id: string;
    }[] = [];
    let items = [{ episode_id: 'radio-5', origin: 'manual' }];
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') items = route.request().postDataJSON().items;
      return route.fulfill({ json: { version: 2, items } });
    });
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });
    const remote = {
      episode_id: 'radio-5',
      version: 9,
      session_id: 'other-session',
      device_id: 'other',
      sequence: 1,
      position_seconds: 900,
      duration_seconds: 1800,
      completed: false,
    };
    let latestRemote = { ...remote };

    await login(page);
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (1)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await pauseLocalEpisode(page, compact, 'radio-5');

    await section(page, '歌曲');
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲' }).click();
    await page.getByRole('button', { name: '将 晴天测试曲 加入队列', exact: true }).click();
    await compact.getByRole('button', { name: '接下来播放', exact: true }).click();
    const queuePanel = page.getByRole('complementary', { name: /^(接下来播放|播放队列)$/ });
    await queuePanel.getByRole('button', { name: '上移队列第 2 首' }).click();
    await expect(queuePanel.getByRole('listitem').first()).toContainText('晴天测试曲');
    await expect(queuePanel.getByRole('listitem').nth(1)).toContainText('第 5 集');

    await queuePanel.getByRole('listitem').first().locator('.track-title').click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await expect
      .poll(() =>
        page.evaluate(() => {
          const key = Object.keys(localStorage).find(
            (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-5'),
          );
          const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
          return rec?.event === 'stop' && rec.dirty === false;
        }),
      )
      .toBe(true);

    await page.route('**/api/v1/podcasts/episodes/radio-5/progress', (route) => {
      if (route.request().method() === 'GET') return route.fulfill({ json: latestRemote });
      const body = route.request().postDataJSON();
      writes.push({ id: 'radio-5', ...body });
      latestRemote = {
        ...latestRemote,
        ...body,
        version: latestRemote.version + 1,
        completed: body.event === 'ended',
      };
      return route.fulfill({ json: latestRemote });
    });
    await trigger.click();
    await speaker.click();
    await page.keyboard.press('Escape');
    await expect.poll(() => commands[0]).toMatchObject({ action: 'play_queue', start_index: 0 });
    const musicId = commands[0].track_ids![0];
    expect(commands[0].track_ids).toEqual([musicId, 'podcast_ep_radio-5']);

    let resumeMode: 'restart' | 'ask' = 'restart';
    await page.route('**/api/v1/podcasts/resume-mode', (route) =>
      route.fulfill({ json: { resume_mode: resumeMode } }),
    );
    const setMode = async (mode: 'restart' | 'ask') => {
      resumeMode = mode;
      const resp = page.waitForResponse('**/api/v1/podcasts/resume-mode');
      await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
      await resp;
    };
    await setMode('restart');

    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: musicId,
      queue_index: 0,
      position_ms: 20000,
      duration_ms: 180000,
    });
    await sendCastState(page, {
      ...state,
      state: 'stopped',
      stop_reason: 'ended',
      track_id: musicId,
      queue_index: null,
      position_ms: 180000,
      duration_ms: 180000,
    });
    await expect(page.getByRole('dialog', { name: '播客单集进度' })).toHaveCount(0);
    await expect
      .poll(() => commands[1])
      .toMatchObject({
        action: 'play_queue',
        track_ids: [musicId, 'podcast_ep_radio-5'],
        start_index: 1,
        position_ms: 900000,
      });
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_radio-5',
      queue_index: 1,
      position_ms: 900000,
      duration_ms: 1800000,
    });
    await expect
      .poll(() => writes.find((w) => w.event === 'play'))
      .toMatchObject({ intent: 'resume', position_seconds: 900 });
    await sendCastState(page, {
      ...state,
      state: 'paused',
      track_id: 'podcast_ep_radio-5',
      queue_index: 1,
      position_ms: 910000,
      duration_ms: 1800000,
    });
    await expect.poll(() => writes.at(-1)).toMatchObject({ event: 'pause', position_seconds: 910 });
    // A subsequent progress tick can arrive before the next poll. Check the first resume write.
    const resumeAt = writes.length;
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect.poll(() => commands.at(-1)?.action).toBe('resume');
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_radio-5',
      queue_index: 1,
      position_ms: 910000,
      duration_ms: 1800000,
    });
    await expect
      .poll(() => writes[resumeAt])
      .toMatchObject({ id: 'radio-5', event: 'play', position_seconds: 910, intent: 'resume' });

    // Switch back to Music M and verify manual next -> Podcast B under ask mode
    await queuePanel.getByRole('listitem').first().locator('.track-title').click();
    await expect
      .poll(() => commands.at(-1))
      .toMatchObject({ action: 'play_queue', start_index: 0 });
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: musicId,
      queue_index: 0,
      position_ms: 5000,
      duration_ms: 180000,
    });
    await setMode('ask');
    const countBeforeNext = commands.length;
    await compact.getByRole('button', { name: '下一首', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '播客单集进度' });
    await expect(dialog).toBeVisible();
    await expect(dialog).toContainText('15:10');
    expect(commands).toHaveLength(countBeforeNext);
    await dialog.getByRole('button', { name: /继续 15:10/ }).click();
    await expect
      .poll(() => commands.at(-1))
      .toMatchObject({
        action: 'play_queue',
        track_ids: [musicId, 'podcast_ep_radio-5'],
        start_index: 1,
        position_ms: 910000,
      });
  });

  test('P2-02 按当前实时队列解析投放切换，不因音箱旧快照复活已删单集', async ({ page }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    let items = ['radio-6', 'radio-5', 'radio-4'].map((episode_id) => ({
      episode_id,
      origin: 'manual',
    }));
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') items = route.request().postDataJSON().items;
      return route.fulfill({ json: { version: 3, items } });
    });
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    await login(page);
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (3)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await trigger.click();
    await speaker.click();
    await page.keyboard.press('Escape');
    await expect
      .poll(() => commands[0])
      .toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-6', 'podcast_ep_radio-5', 'podcast_ep_radio-4'],
        start_index: 0,
      });
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_radio-6',
      queue_index: 0,
      duration_ms: 1800000,
      position_ms: 5000,
    });

    await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
    await row5.getByRole('button', { name: '已待播', exact: true }).click();
    await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

    await compact.getByRole('button', { name: '接下来播放', exact: true }).click();
    const queueRows = page.getByRole('complementary', { name: '接下来播放' }).getByRole('listitem');
    await expect(queueRows).toHaveCount(2);
    await expect(queueRows.nth(0)).toContainText('第 6 集');
    await expect(queueRows.nth(1)).toContainText('第 4 集');

    await compact.getByRole('button', { name: '下一集', exact: true }).click();
    await expect
      .poll(() => commands[1])
      .toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-6', 'podcast_ep_radio-4'],
        start_index: 1,
      });
    expect(commands[1].track_ids).not.toContain('podcast_ep_radio-5');
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_radio-4',
      queue_index: 1,
      duration_ms: 1800000,
      position_ms: 5000,
    });
    await queueRows.first().locator('.track-title').click();
    await expect
      .poll(() => commands[2])
      .toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-6', 'podcast_ep_radio-4'],
        start_index: 0,
      });
  });

  test('P2-04 冷标签页接入他端投放播客恢复元信息且元信息失败时仍可切回本机', async ({ page }) => {
    await installControlledAccountEvents(page);
    const { node, deviceA, state } = castFixtures();
    const currentSnapshot: CastSnapshot = {
      nodes: [node],
      devices: [deviceA],
      states: {
        [deviceA.target_id]: {
          ...state,
          state: 'paused',
          track_id: 'podcast_ep_radio-6',
          duration_ms: 1800000,
          position_ms: 1200000,
        },
      },
    };
    await page.route('**/api/v1/cast/devices', (route) => route.fulfill({ json: currentSnapshot }));
    const commands: CastCommandPayload[] = [];
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });
    const badTrackRequests: string[] = [];
    page.on('request', (req) => {
      if (req.url().includes('/api/v1/tracks/podcast_ep_')) badTrackRequests.push(req.url());
    });
    const writes: { event: string; position_seconds: number }[] = [];
    await page.route('**/api/v1/podcasts/episodes/radio-6/progress', (route) => {
      if (route.request().method() === 'GET') {
        return route.fulfill({
          json: {
            episode_id: 'radio-6',
            version: 12,
            session_id: 'other-tab-session',
            device_id: 'other',
            sequence: 1,
            position_seconds: 1200,
            duration_seconds: 1800,
            completed: false,
          },
        });
      }
      const body = route.request().postDataJSON();
      writes.push(body);
      return route.fulfill({
        json: {
          episode_id: 'radio-6',
          version: 13,
          session_id: body.session_id,
          device_id: body.device_id,
          sequence: body.sequence,
          position_seconds: body.position_seconds,
          duration_seconds: 1800,
          completed: false,
        },
      });
    });

    await login(page);
    const trigger = page.getByTestId('cast-output-trigger');
    const popover = page.getByTestId('cast-output-popover');
    const speaker = popover.getByRole('button', { name: /合成音箱 A/ });
    const local = popover.getByRole('button', { name: /本机浏览器/ });
    const compact = page.locator('.player');

    await trigger.click();
    await speaker.click();
    await expect(compact).toContainText('第 6 集');
    await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
    await expect(compact.getByRole('button', { name: '前进30秒' })).toBeVisible();
    expect(badTrackRequests).toEqual([]);

    await page.keyboard.press('Escape');
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect.poll(() => commands.at(-1)?.action).toBe('resume');
    await sendCastState(page, {
      ...currentSnapshot.states[deviceA.target_id],
      state: 'playing',
      position_ms: 1205000,
    });
    await expect.poll(() => writes.at(-1)?.event).toBe('play');

    await trigger.click();
    await local.click();
    await expect(local).toHaveAttribute('aria-pressed', 'true');
    await expect.poll(() => commands.at(-1)?.action).toBe('stop');
    await expect.poll(async () => (await audio(page)).source).toContain('/radio-6/stream');
    expect((await audio(page)).paused).toBe(true);
    expect(badTrackRequests).toEqual([]);

    await page.route('**/api/v1/podcasts/episodes/missing-ep', (route) =>
      route.fulfill({ status: 404, json: { detail: 'episode_not_found' } }),
    );
    const speakerPlayQueue = page.waitForResponse(
      (resp) => resp.url().includes('/api/v1/cast/commands') && resp.request().method() === 'POST',
    );
    await speaker.click();
    await speakerPlayQueue;
    await expect(speaker).toHaveAttribute('aria-pressed', 'true');
    const missingLookup = page.waitForResponse('**/api/v1/podcasts/episodes/missing-ep');
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_missing-ep',
      duration_ms: 600000,
      position_ms: 5000,
    });
    await missingLookup;
    await local.click();
    await expect(local).toHaveAttribute('aria-pressed', 'true');
    await expect(trigger).toHaveAttribute('aria-pressed', 'false');
    await expect(popover.getByRole('alert')).toBeVisible();
    expect(badTrackRequests).toEqual([]);
  });

  for (const interruption of ['pause', 'seek', 'detach'] as const) {
    test(`R4 P1-02 延迟读取 B 期间 ${interruption} 取消旧准备且不覆盖新状态`, async ({ page }) => {
      const { trigger, local, compact, commands, writes, report } = await setup(page);
      let release!: () => void;
      const gate = new Promise<void>((resolve) => {
        release = resolve;
      });
      let radio5Reads = 0;
      await page.route('**/api/v1/podcasts/episodes/radio-5/progress', async (route) => {
        if (route.request().method() === 'GET' && ++radio5Reads === 1) {
          await gate;
          await route
            .fulfill({
              json: {
                episode_id: 'radio-5',
                version: 12,
                session_id: 'a-different-session',
                device_id: 'other',
                sequence: 1,
                position_seconds: 900,
                duration_seconds: 1800,
                completed: false,
              },
            })
            .catch(() => {});
          return;
        }
        await route.fallback();
      });

      try {
        await compact.getByRole('button', { name: '下一集', exact: true }).click();
        await expect.poll(() => radio5Reads).toBe(1);

        if (interruption === 'pause') {
          await compact.getByRole('button', { name: '暂停', exact: true }).click();
          await expect.poll(() => commands.at(-1)?.action).toBe('pause');
          await report('paused', 1215);
          await expect
            .poll(() => writes.at(-1))
            .toMatchObject({ id: 'radio-6', event: 'pause', position_seconds: 1215 });
        } else if (interruption === 'seek') {
          await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('1300');
          await expect
            .poll(() => commands.at(-1))
            .toMatchObject({ action: 'seek', position_ms: 1300000 });
        } else {
          await trigger.click();
          await local.click();
          await expect.poll(() => commands.at(-1)?.action).toBe('stop');
          await expect(local).toHaveAttribute('aria-pressed', 'true');
        }

        release();
        await page.waitForTimeout(150);

        expect(
          commands
            .slice(1)
            .some((c) => c.action === 'play_queue' && c.track_ids?.includes('podcast_ep_radio-5')),
        ).toBe(false);
        expect(writes.some((w) => w.id === 'radio-5')).toBe(false);
        if (interruption === 'pause') {
          await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
        }
      } finally {
        release();
      }
    });
  }

  test('R4 P1-02 延迟读取 B 期间改选音乐时取消旧播客准备且不被覆盖', async ({ page }) => {
    const { compact, commands, writes, state } = await setup(page);
    await section(page, '歌曲');
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    let radio5Reads = 0;
    await page.route('**/api/v1/podcasts/episodes/radio-5/progress', async (route) => {
      if (route.request().method() === 'GET' && ++radio5Reads === 1) {
        await gate;
        await route
          .fulfill({
            json: {
              episode_id: 'radio-5',
              version: 12,
              session_id: 'a-different-session',
              device_id: 'other',
              sequence: 1,
              position_seconds: 900,
              duration_seconds: 1800,
              completed: false,
            },
          })
          .catch(() => {});
        return;
      }
      await route.fallback();
    });

    try {
      await compact.getByRole('button', { name: '下一集', exact: true }).click();
      await expect.poll(() => radio5Reads).toBe(1);
      await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
      await expect
        .poll(() => commands.find((c, i) => i > 0 && c.action === 'play_queue'))
        .toBeTruthy();
      const postCommands = commands.slice(1).filter((c) => c.action === 'play_queue');
      expect(postCommands).toHaveLength(1);
      const musicId = postCommands[0].track_ids![0];
      expect(musicId).not.toMatch(/^podcast_ep_/);
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: musicId,
        queue_index: 0,
        position_ms: 0,
        duration_ms: 180000,
      });

      release();
      await page.waitForTimeout(150);

      expect(
        commands
          .slice(1)
          .some((c) => c.action === 'play_queue' && c.track_ids?.includes('podcast_ep_radio-5')),
      ).toBe(false);
      expect(writes.some((w) => w.id === 'radio-5')).toBe(false);
      await expect(compact).toContainText('晴天测试曲');
    } finally {
      release();
    }
  });

  test('R4 P1-04 非自然停止后恢复不使用暂停中的本机近零位置', async ({ page }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    await login(page);
    await resetLocalEpisode(page, 'radio-6');
    await podcastCatalog(page);
    await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    await page.locator('.episode-play-btn').first().click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await pauseLocalEpisode(page, compact);
    expect((await audio(page)).time).toBeLessThan(2);

    const remote = new Map([
      [
        'radio-6',
        {
          episode_id: 'radio-6',
          version: 12,
          session_id: 'other-session',
          device_id: 'other',
          sequence: 1,
          position_seconds: 1200,
          duration_seconds: 1800,
          completed: false,
        },
      ],
    ]);
    await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id)!;
      if (route.request().method() === 'GET') return route.fulfill({ json: current });
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = { ...current, ...body, version: current.version + 1, completed: false };
      remote.set(id, saved);
      return route.fulfill({ json: saved });
    });

    await trigger.click();
    await speaker.click();
    await page.keyboard.press('Escape');
    await expect
      .poll(() => commands[0])
      .toMatchObject({ action: 'play_queue', position_ms: 1200000 });
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_radio-6',
      queue_index: 0,
      duration_ms: 1800000,
      position_ms: 1200000,
    });
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

    await sendCastState(page, {
      ...state,
      state: 'stopped',
      track_id: 'podcast_ep_radio-6',
      queue_index: null,
      duration_ms: 1800000,
      position_ms: 1230000,
    });
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-6', event: 'progress', position_seconds: 1230 });
    expect((await audio(page)).time).toBeLessThan(2);

    const resumeAt = writes.length;
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect
      .poll(() => commands[1])
      .toMatchObject({ action: 'play_queue', position_ms: 1230000 });
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_radio-6',
      queue_index: 0,
      duration_ms: 1800000,
      position_ms: 1230000,
    });
    await expect
      .poll(() => writes[resumeAt])
      .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1230, intent: 'resume' });

    await sendCastState(page, {
      ...state,
      state: 'stopped',
      track_id: 'podcast_ep_radio-6',
      queue_index: null,
      duration_ms: 1800000,
      position_ms: 1245000,
    });
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-6', event: 'progress', position_seconds: 1245 });
    await sendCastState(page, {
      ...state,
      state: 'stopped',
      track_id: 'podcast_ep_radio-6',
      queue_index: null,
      duration_ms: 1800000,
      position_ms: 0,
    });
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect
      .poll(() => commands[2])
      .toMatchObject({ action: 'play_queue', position_ms: 1245000 });
  });

  test('R4 P2-01 删除混排队列末尾播客后点下一首不再发裸 next', async ({ page }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: { id: string; event: string }[] = [];
    let items = [{ episode_id: 'radio-5', origin: 'manual' }];
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') items = route.request().postDataJSON().items;
      return route.fulfill({ json: { version: 2, items } });
    });
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    await login(page);
    await resetLocalEpisode(page, 'radio-5');
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (1)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await pauseLocalEpisode(page, compact, 'radio-5');

    await section(page, '歌曲');
    await page.getByRole('button', { name: '歌曲操作 晴天测试曲' }).click();
    await page.getByRole('button', { name: '将 晴天测试曲 加入队列', exact: true }).click();
    await compact.getByRole('button', { name: '接下来播放', exact: true }).click();
    const queuePanel = page.getByRole('complementary', { name: /^(接下来播放|播放队列)$/ });
    await queuePanel.getByRole('button', { name: '上移队列第 2 首' }).click();
    await queuePanel.getByRole('listitem').first().locator('.track-title').click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await expect
      .poll(() =>
        page.evaluate(() => {
          const key = Object.keys(localStorage).find(
            (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-5'),
          );
          const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
          return rec?.event === 'stop' && rec.dirty === false;
        }),
      )
      .toBe(true);

    await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      if (route.request().method() === 'GET') {
        return route.fulfill({
          json: {
            episode_id: id,
            version: 5,
            session_id: 'other-session',
            device_id: 'other',
            sequence: 1,
            position_seconds: 300,
            duration_seconds: 1800,
            completed: false,
          },
        });
      }
      const body = route.request().postDataJSON();
      writes.push({ id, event: body.event });
      return route.fulfill({
        json: {
          episode_id: id,
          version: 6,
          session_id: body.session_id,
          device_id: body.device_id,
          sequence: body.sequence,
          position_seconds: body.position_seconds,
          duration_seconds: 1800,
          completed: false,
        },
      });
    });

    await trigger.click();
    await speaker.click();
    await page.keyboard.press('Escape');
    await expect.poll(() => commands[0]).toMatchObject({ action: 'play_queue', start_index: 0 });
    const musicId = commands[0].track_ids![0];
    expect(commands[0].track_ids).toEqual([musicId, 'podcast_ep_radio-5']);
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: musicId,
      queue_index: 0,
      position_ms: 5000,
      duration_ms: 180000,
    });
    await queuePanel.getByRole('button', { name: '关闭队列', exact: true }).click();

    await podcastCatalog(page);
    await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
    await row5.getByRole('button', { name: '已待播', exact: true }).click();
    await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();
    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    await expect(queuePanel.getByRole('listitem')).toHaveCount(1);
    await expect(queuePanel.getByRole('listitem').first()).toContainText('晴天测试曲');
    await queuePanel.getByRole('button', { name: '关闭队列', exact: true }).click();

    await compact.getByRole('button', { name: '下一首', exact: true }).click();
    await page.waitForTimeout(150);
    expect(commands).toHaveLength(1);
    expect(commands.some((c) => c.action === 'next')).toBe(false);
    expect(writes.some((w) => w.id === 'radio-5')).toBe(false);
  });

  test('R4 P2-02 自动续播遇到最新 GET 已听完单集时直接跳过且不建会话', async ({ page }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const reads: string[] = [];
    const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });
    await page.route('**/api/v1/podcasts/queue/preferences', (route) =>
      route.fulfill({
        json: {
          default_action: 'queue_last',
          auto_limit: 3,
          auto_continue: true,
          shows: {
            'radio-test': {
              action: 'queue_last',
              auto_limit: 3,
              order: 'desc',
              skip_completed: true,
              auto_continue: true,
            },
          },
        },
      }),
    );
    await page.route('**/api/v1/podcasts/radio-test/playback', async (route) => {
      const response = await route.fetch();
      const body = await response.json();
      body.episodes = body.episodes.map((ep: { id: string; completed: boolean }) =>
        ['radio-6', 'radio-5', 'radio-4'].includes(ep.id) ? { ...ep, completed: false } : ep,
      );
      await route.fulfill({ json: body });
    });

    await login(page);
    await resetLocalEpisode(page, 'radio-6');
    await podcastCatalog(page);
    await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
    await page.locator('.episode-play-btn').first().click();
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await pauseLocalEpisode(page, compact);

    const remote = new Map([
      [
        'radio-6',
        {
          episode_id: 'radio-6',
          version: 12,
          session_id: 'other-session',
          device_id: 'other',
          sequence: 1,
          position_seconds: 1200,
          duration_seconds: 1800,
          completed: false,
        },
      ],
      [
        'radio-5',
        {
          episode_id: 'radio-5',
          version: 15,
          session_id: 'other-session',
          device_id: 'other',
          sequence: 3,
          position_seconds: 1800,
          duration_seconds: 1800,
          completed: true,
        },
      ],
      [
        'radio-4',
        {
          episode_id: 'radio-4',
          version: 9,
          session_id: 'other-session',
          device_id: 'other',
          sequence: 2,
          position_seconds: 300,
          duration_seconds: 1800,
          completed: false,
        },
      ],
    ]);
    await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? {
        episode_id: id,
        version: 1,
        session_id: 'other-session',
        device_id: 'other',
        sequence: 1,
        position_seconds: 0,
        duration_seconds: 1800,
        completed: false,
      };
      if (route.request().method() === 'GET') {
        reads.push(id);
        return route.fulfill({ json: current });
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      return route.fulfill({ json: saved });
    });

    await trigger.click();
    await speaker.click();
    await page.keyboard.press('Escape');
    await expect
      .poll(() => commands[0])
      .toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-6'],
        position_ms: 1200000,
      });
    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_radio-6',
      queue_index: 0,
      duration_ms: 1800000,
      position_ms: 1200000,
    });
    await expect.poll(() => writes.at(-1)).toMatchObject({ id: 'radio-6', event: 'play' });

    await sendCastState(page, {
      ...state,
      state: 'stopped',
      stop_reason: 'ended',
      track_id: 'podcast_ep_radio-6',
      queue_index: null,
      duration_ms: 1800000,
      position_ms: 1800000,
    });
    await expect
      .poll(() => commands[1])
      .toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-4'],
        start_index: 0,
        position_ms: 300000,
      });
    expect(reads).toEqual(['radio-6', 'radio-5', 'radio-4']);
    expect(commands.some((c) => c.track_ids?.includes('podcast_ep_radio-5'))).toBe(false);
    expect(writes.some((w) => w.id === 'radio-5')).toBe(false);

    await sendCastState(page, {
      ...state,
      state: 'playing',
      track_id: 'podcast_ep_radio-4',
      queue_index: 0,
      duration_ms: 1800000,
      position_ms: 300000,
    });
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-4', event: 'play', position_seconds: 300, intent: 'resume' });
    await expect(compact).toContainText('第 4 集');
  });

  for (const seekTo of [600, 0] as const) {
    test(`R4 P2-03 冷标签页首次播放前明确定位到 ${seekTo}s 时保留目标不回跳旧书签`, async ({
      page,
    }) => {
      await installControlledAccountEvents(page);
      const { node, deviceA, state } = castFixtures();
      const pausedState: CastPlaybackState = {
        ...state,
        state: 'paused',
        track_id: 'podcast_ep_radio-6',
        duration_ms: 1800000,
        position_ms: 1200000,
      };
      await page.route('**/api/v1/cast/devices', (route) =>
        route.fulfill({
          json: {
            nodes: [node],
            devices: [deviceA],
            states: { [deviceA.target_id]: pausedState },
          },
        }),
      );
      const commands: CastCommandPayload[] = [];
      await page.route('**/api/v1/cast/commands', (route) => {
        commands.push(route.request().postDataJSON());
        return route.fulfill({ json: { ok: true, command_id: commands.length } });
      });
      const writes: { event: string; position_seconds: number; intent: string }[] = [];
      await page.route('**/api/v1/podcasts/episodes/radio-6/progress', (route) => {
        if (route.request().method() === 'GET') {
          return route.fulfill({
            json: {
              episode_id: 'radio-6',
              version: 12,
              session_id: 'other-tab-session',
              device_id: 'other',
              sequence: 1,
              position_seconds: 1200,
              duration_seconds: 1800,
              completed: false,
            },
          });
        }
        const body = route.request().postDataJSON();
        writes.push(body);
        return route.fulfill({
          json: {
            episode_id: 'radio-6',
            version: 13,
            session_id: body.session_id,
            device_id: body.device_id,
            sequence: body.sequence,
            position_seconds: body.position_seconds,
            duration_seconds: 1800,
            completed: false,
          },
        });
      });

      await login(page);
      const trigger = page.getByTestId('cast-output-trigger');
      const popover = page.getByTestId('cast-output-popover');
      const speaker = popover.getByRole('button', { name: /合成音箱 A/ });
      const compact = page.locator('.player');

      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect(compact).toContainText('第 6 集');
      await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();

      await compact.getByRole('slider', { name: '播放进度', exact: true }).fill(String(seekTo));
      await expect
        .poll(() => commands[0])
        .toMatchObject({ action: 'seek', position_ms: seekTo * 1000 });
      if (seekTo === 600) {
        await sendCastState(page, { ...pausedState, position_ms: seekTo * 1000 });
      }
      await compact.getByRole('button', { name: '播放', exact: true }).click();
      await expect.poll(() => commands.map((c) => c.action)).toEqual(['seek', 'resume']);

      await sendCastState(page, {
        ...pausedState,
        state: 'playing',
        position_ms: seekTo * 1000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ event: 'play', position_seconds: seekTo, intent: 'resume' });
    });
  }

  test('R4 P2-04 resume 返回 dlna_initial_seek_timeout 保留警告并提交播客会话绑定', async ({
    page,
  }) => {
    const { compact, commands, writes, report } = await setup(page);
    await report('paused', 1210);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-6', event: 'pause', position_seconds: 1210 });

    let rejectNextResume = true;
    await page.route('**/api/v1/cast/commands', (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (command.action === 'resume' && rejectNextResume) {
        rejectNextResume = false;
        return route.fulfill({ status: 502, json: { detail: 'dlna_initial_seek_timeout' } });
      }
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect.poll(() => commands.at(-1)?.action).toBe('resume');
    await expect(compact.getByRole('alert')).toContainText('跳转到原进度时超时');
    await expect(compact.getByRole('button', { name: '暂停', exact: true })).toBeVisible();

    await report('playing', 1212);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1210, intent: 'resume' });
    await report('paused', 1225);
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-6', event: 'pause', position_seconds: 1225 });
    await report('stopped', 1800, 'ended');
    await expect
      .poll(() => writes.at(-1))
      .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
    await expect
      .poll(() => commands.at(-1))
      .toMatchObject({ action: 'play_queue', track_ids: ['podcast_ep_radio-5'] });
  });

  test('R5 P1-01 切集 play_queue(B) 在途未 ACK 期间暂停仍协调绑定 B 并可定位恢复', async ({
    page,
  }) => {
    const { compact, commands, writes, report } = await setup(page);
    let releaseSwitchAck!: () => void;
    const switchAckGate = new Promise<void>((resolve) => {
      releaseSwitchAck = resolve;
    });
    let switchedCommands = 0;
    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
        ++switchedCommands === 1
      ) {
        await switchAckGate;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    try {
      await compact.getByRole('button', { name: '下一集', exact: true }).click();
      await expect.poll(() => switchedCommands).toBe(1);
      expect(commands.at(-1)).toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-6', 'podcast_ep_radio-5'],
        start_index: 1,
        position_ms: 900000,
      });

      await compact.getByRole('button', { name: '暂停', exact: true }).click();
      await expect.poll(() => commands.at(-1)?.action).toBe('pause');

      releaseSwitchAck();
      await report('paused', 900, undefined, 'radio-5', 1);

      await expect(compact).toContainText('第 5 集');
      await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
      expect(commands.some((c) => c.action === 'resume')).toBe(false);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-5', event: 'pause', position_seconds: 900 });
      expect(writes.some((w) => w.id === 'radio-6' && w.position_seconds === 900)).toBe(false);

      await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('960');
      await expect
        .poll(() => commands.at(-1))
        .toMatchObject({ action: 'seek', position_ms: 960000 });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-5', event: 'seek', position_seconds: 960 });
      await report('paused', 960, undefined, 'radio-5', 1);

      await compact.getByRole('button', { name: '播放', exact: true }).click();
      await expect.poll(() => commands.at(-1)?.action).toBe('resume');
      await report('playing', 960, undefined, 'radio-5', 1);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-5', event: 'play', position_seconds: 960, intent: 'resume' });
    } finally {
      releaseSwitchAck();
    }
  });

  test('R5 P1-01 切集 ACK 失败但音箱已停在 B 暂停态时按播放可清理旧 A 绑定并恢复 B', async ({
    page,
  }) => {
    const { compact, commands, writes, report } = await setup(page);
    let failSwitch = true;
    await page.route('**/api/v1/cast/commands', (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        failSwitch &&
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5'
      ) {
        failSwitch = false;
        return route.fulfill({ status: 500, json: { detail: 'bridge_timeout' } });
      }
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    await compact.getByRole('button', { name: '下一集', exact: true }).click();
    await expect.poll(() => failSwitch).toBe(false);
    await report('paused', 900, undefined, 'radio-5', 1);
    await expect(compact).toContainText('第 5 集');
    await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();

    await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('960');
    await expect.poll(() => commands.at(-1)).toMatchObject({ action: 'seek', position_ms: 960000 });
    await compact.getByRole('button', { name: '播放', exact: true }).click();
    await expect.poll(() => commands.at(-1)?.action).toBe('resume');

    await report('playing', 960, undefined, 'radio-5', 1);
    // A later progress flush can arrive before the assertion polls the first write for B.
    await expect
      .poll(() => writes.find((write) => write.id === 'radio-5'))
      .toMatchObject({ id: 'radio-5', event: 'play', position_seconds: 960, intent: 'resume' });
    expect(writes.some((w) => w.id === 'radio-6' && w.position_seconds === 960)).toBe(false);
  });

  for (const hasNext of [true, false] as const) {
    test(`R5 P2-01 自动续播在途 GET B 期间删除 B ${hasNext ? '顺延起播 C' : '无后续时干净停止'}`, async ({
      page,
    }) => {
      const { trigger, speaker, compact, state } = await openCastFixture(page);
      const commands: CastCommandPayload[] = [];
      const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
      const initialIds = hasNext ? ['radio-6', 'radio-5', 'radio-4'] : ['radio-6', 'radio-5'];
      let items = initialIds.map((episode_id) => ({ episode_id, origin: 'manual' }));
      let queueVersion = 1;
      await page.route('**/api/v1/podcasts/queue', (route) => {
        if (route.request().method() === 'PUT') {
          items = route.request().postDataJSON().items;
          queueVersion += 1;
        }
        return route.fulfill({ json: { version: queueVersion, items } });
      });
      await page.route('**/api/v1/cast/commands', (route) => {
        commands.push(route.request().postDataJSON());
        return route.fulfill({ json: { ok: true, command_id: commands.length } });
      });

      await login(page);
      await podcastCatalog(page);
      await page
        .getByRole('button', { name: `播放待播列表 (${initialIds.length})`, exact: true })
        .click();
      await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
      await pauseLocalEpisode(page, compact);

      const bookmark = (id: string, position: number) => ({
        episode_id: id,
        version: 12,
        session_id: 'other-session',
        device_id: 'other',
        sequence: 1,
        position_seconds: position,
        duration_seconds: 1800,
        completed: false,
      });
      const remote = new Map([
        ['radio-6', bookmark('radio-6', 1200)],
        ['radio-5', bookmark('radio-5', 900)],
        ['radio-4', bookmark('radio-4', 300)],
      ]);
      let releaseB!: () => void;
      const gateB = new Promise<void>((resolve) => {
        releaseB = resolve;
      });
      let radio5Reads = 0;
      await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
        const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
        const current = remote.get(id) ?? bookmark(id, 0);
        if (route.request().method() === 'GET') {
          if (id === 'radio-5' && ++radio5Reads === 1) await gateB;
          await route.fulfill({ json: current }).catch(() => {});
          return;
        }
        const body = route.request().postDataJSON();
        writes.push({ id, ...body });
        const saved = {
          ...current,
          ...body,
          version: current.version + 1,
          completed: body.event === 'ended',
        };
        remote.set(id, saved);
        await route.fulfill({ json: saved });
      });

      try {
        await trigger.click();
        await speaker.click();
        await page.keyboard.press('Escape');
        await expect
          .poll(() => commands[0])
          .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
        await sendCastState(page, {
          ...state,
          state: 'playing',
          track_id: 'podcast_ep_radio-6',
          queue_index: 0,
          duration_ms: 1800000,
          position_ms: 1200000,
        });
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

        await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
        const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
        await expect(row5.getByRole('button', { name: '已待播', exact: true })).toBeVisible();

        await sendCastState(page, {
          ...state,
          state: 'stopped',
          stop_reason: 'ended',
          track_id: 'podcast_ep_radio-6',
          queue_index: null,
          duration_ms: 1800000,
          position_ms: 1800000,
        });
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
        await expect.poll(() => radio5Reads).toBe(1);

        await row5.getByRole('button', { name: '已待播', exact: true }).click();
        await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

        releaseB();
        if (hasNext) {
          await expect
            .poll(() => commands[1])
            .toMatchObject({
              action: 'play_queue',
              track_ids: ['podcast_ep_radio-4'],
              start_index: 0,
              position_ms: 300000,
            });
          expect(commands.slice(1).some((c) => c.track_ids?.includes('podcast_ep_radio-5'))).toBe(
            false,
          );
          expect(writes.some((w) => w.id === 'radio-5')).toBe(false);
          await sendCastState(page, {
            ...state,
            state: 'playing',
            track_id: 'podcast_ep_radio-4',
            queue_index: 0,
            duration_ms: 1800000,
            position_ms: 300000,
          });
          await expect
            .poll(() => writes.at(-1))
            .toMatchObject({
              id: 'radio-4',
              event: 'play',
              position_seconds: 300,
              intent: 'resume',
            });
          await expect(compact).toContainText('第 4 集');
        } else {
          await page.waitForTimeout(150);
          expect(commands).toHaveLength(1);
          expect(writes.some((w) => w.id === 'radio-5')).toBe(false);
        }
      } finally {
        releaseB();
      }
    });
  }

  test('R6 P1-02 音乐 EOF 重播 ACK 延迟返回不破坏已选播客 B 的进度会话', async ({ page }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: {
      id: string;
      position_seconds: number;
      event: string;
      intent: string;
      session_id: string;
    }[] = [];
    let holdMusicReplay = false;
    let musicReplayCommands = 0;
    let replayAckSent = false;
    let releaseMusicReplayAck!: () => void;
    const gateMusicReplayAck = new Promise<void>((resolve) => {
      releaseMusicReplayAck = resolve;
    });
    let radio5Reads = 0;
    let releasePodcastRead!: () => void;
    const gatePodcastRead = new Promise<void>((resolve) => {
      releasePodcastRead = resolve;
    });
    const remote = new Map([
      [
        'radio-5',
        {
          episode_id: 'radio-5',
          version: 12,
          session_id: 'other-session',
          device_id: 'other',
          sequence: 1,
          position_seconds: 900,
          duration_seconds: 1800,
          completed: false,
        },
      ],
    ]);

    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (holdMusicReplay && command.action === 'play_queue' && ++musicReplayCommands === 1) {
        await gateMusicReplayAck;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
      if (holdMusicReplay && command.action === 'play_queue' && musicReplayCommands === 1) {
        replayAckSent = true;
      }
    });
    await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? {
        episode_id: id,
        version: 1,
        session_id: 'other-session',
        device_id: 'other',
        sequence: 1,
        position_seconds: 0,
        duration_seconds: 1800,
        completed: false,
      };
      if (route.request().method() === 'GET') {
        if (id === 'radio-5' && ++radio5Reads === 1) await gatePodcastRead;
        await route.fulfill({ json: current }).catch(() => {});
        return;
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      await route.fulfill({ json: saved });
    });

    try {
      await login(page);
      await podcastCatalog(page);
      await section(page, '歌曲');
      const search = page.getByRole('searchbox', { name: '搜索曲库' });
      const table = page.getByRole('table', { name: '歌曲列表' });
      await search.fill('晴天测试曲');
      await search.press('Enter');
      await expect(table.getByRole('row')).toHaveCount(2);
      await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
      await expect.poll(async () => (await audio(page)).paused).toBe(false);

      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect.poll(() => commands[0]).toMatchObject({ action: 'play_queue', start_index: 0 });
      const musicId = commands[0].track_ids![0];
      expect(commands[0].track_ids).toEqual([musicId]);

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: musicId,
        queue_index: 0,
        duration_ms: 180000,
        position_ms: 5000,
      });

      await section(page, '播客');
      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      await expect(row5).toBeVisible();

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: musicId,
        queue_index: null,
        duration_ms: 180000,
        position_ms: 180000,
      });
      await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();

      holdMusicReplay = true;
      await compact.getByRole('button', { name: '播放', exact: true }).click();
      await expect.poll(() => musicReplayCommands).toBe(1);
      expect(commands[1]).toMatchObject({
        action: 'play_queue',
        track_ids: [musicId],
        start_index: 0,
        position_ms: 0,
      });

      await row5.locator('.episode-play-btn').click();
      await expect.poll(() => radio5Reads).toBe(1);

      releaseMusicReplayAck();
      await expect.poll(() => replayAckSent).toBe(true);
      await page.waitForTimeout(80);
      releasePodcastRead();

      await expect
        .poll(() => commands[2])
        .toMatchObject({
          action: 'play_queue',
          track_ids: ['podcast_ep_radio-5'],
          start_index: 0,
          position_ms: 900000,
        });
      await expect(compact).toContainText('第 5 集');

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-5',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 900000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'play',
          position_seconds: 900,
          intent: 'resume',
        });
      const sessionId = writes.at(-1)!.session_id;

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-5',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 930000,
      });
      await expect
        .poll(() =>
          page.evaluate(() => {
            const key = Object.keys(localStorage).find(
              (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-5'),
            );
            const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
            return rec?.event === 'progress' && rec?.position_seconds === 930;
          }),
        )
        .toBe(true);
      await page.evaluate(() => window.dispatchEvent(new Event('online')));
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'progress',
          position_seconds: 930,
          session_id: sessionId,
        });

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: 'podcast_ep_radio-5',
        queue_index: null,
        duration_ms: 1800000,
        position_ms: 1800000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'ended',
          position_seconds: 1800,
          session_id: sessionId,
        });
    } finally {
      releaseMusicReplayAck();
      releasePodcastRead();
    }
  });

  for (const failure of ['completed', 'forbidden'] as const) {
    test(`R6 P1-03 自动续播在途 play_queue(B) 删除 B 且候选 C 失败(${failure})时补发 stop 停掉 B`, async ({
      page,
    }) => {
      const { trigger, speaker, compact, state } = await openCastFixture(page);
      const commands: CastCommandPayload[] = [];
      const reads: string[] = [];
      const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
      let items = ['radio-6', 'radio-5', 'radio-4'].map((episode_id) => ({
        episode_id,
        origin: 'manual',
      }));
      let queueVersion = 1;
      await page.route('**/api/v1/podcasts/queue', (route) => {
        if (route.request().method() === 'PUT') {
          items = route.request().postDataJSON().items;
          queueVersion += 1;
        }
        return route.fulfill({ json: { version: queueVersion, items } });
      });

      let releaseBAck!: () => void;
      const gateBAck = new Promise<void>((resolve) => {
        releaseBAck = resolve;
      });
      let bPlayCommands = 0;
      await page.route('**/api/v1/cast/commands', async (route) => {
        const command: CastCommandPayload = route.request().postDataJSON();
        commands.push(command);
        if (
          command.action === 'play_queue' &&
          command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
          ++bPlayCommands === 1
        ) {
          await gateBAck;
        }
        await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
      });

      await login(page);
      await podcastCatalog(page);
      await page.getByRole('button', { name: '播放待播列表 (3)', exact: true }).click();
      await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
      await pauseLocalEpisode(page, compact);

      const bookmark = (id: string, position: number, completed = false) => ({
        episode_id: id,
        version: 12,
        session_id: 'other-session',
        device_id: 'other',
        sequence: 1,
        position_seconds: position,
        duration_seconds: 1800,
        completed,
      });
      const remote = new Map([
        ['radio-6', bookmark('radio-6', 1200)],
        ['radio-5', bookmark('radio-5', 900)],
        ['radio-4', bookmark('radio-4', 1800, failure === 'completed')],
      ]);
      await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
        const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
        const current = remote.get(id) ?? bookmark(id, 0);
        if (route.request().method() === 'GET') {
          reads.push(id);
          if (id === 'radio-4' && failure === 'forbidden') {
            return route.fulfill({ status: 403, json: { detail: 'forbidden' } });
          }
          return route.fulfill({ json: current });
        }
        const body = route.request().postDataJSON();
        writes.push({ id, ...body });
        const saved = {
          ...current,
          ...body,
          version: current.version + 1,
          completed: body.event === 'ended',
        };
        remote.set(id, saved);
        return route.fulfill({ json: saved });
      });

      try {
        await trigger.click();
        await speaker.click();
        await page.keyboard.press('Escape');
        await expect
          .poll(() => commands[0])
          .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
        await sendCastState(page, {
          ...state,
          state: 'playing',
          track_id: 'podcast_ep_radio-6',
          queue_index: 0,
          duration_ms: 1800000,
          position_ms: 1200000,
        });
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

        await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
        const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
        await expect(row5.getByRole('button', { name: '已待播', exact: true })).toBeVisible();

        await sendCastState(page, {
          ...state,
          state: 'stopped',
          stop_reason: 'ended',
          track_id: 'podcast_ep_radio-6',
          queue_index: null,
          duration_ms: 1800000,
          position_ms: 1800000,
        });
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
        await expect.poll(() => bPlayCommands).toBe(1);
        expect(commands[1]).toMatchObject({
          action: 'play_queue',
          track_ids: ['podcast_ep_radio-5', 'podcast_ep_radio-4'],
          start_index: 0,
          position_ms: 900000,
        });

        await row5.getByRole('button', { name: '已待播', exact: true }).click();
        await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

        releaseBAck();
        await expect.poll(() => reads.includes('radio-4')).toBe(true);
        await expect.poll(() => commands[2]).toMatchObject({ action: 'stop' });
        expect(commands).toHaveLength(3);
        expect(writes.some((w) => w.id === 'radio-5' || w.id === 'radio-4')).toBe(false);
      } finally {
        releaseBAck();
      }
    });
  }

  test('R6 P2-03 自动续播 GET B 期间重排 [A, B, C] -> [A, C, B] 后改为播放 C', async ({ page }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
    const queueWrites: string[][] = [];
    let items = ['radio-6', 'radio-5', 'radio-4'].map((episode_id) => ({
      episode_id,
      origin: 'manual',
    }));
    let queueVersion = 1;
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') {
        items = route.request().postDataJSON().items;
        queueVersion += 1;
        queueWrites.push(items.map((item) => item.episode_id));
      }
      return route.fulfill({ json: { version: queueVersion, items } });
    });
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    await login(page);
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (3)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
    await pauseLocalEpisode(page, compact);

    const bookmark = (id: string, position: number) => ({
      episode_id: id,
      version: 12,
      session_id: 'other-session',
      device_id: 'other',
      sequence: 1,
      position_seconds: position,
      duration_seconds: 1800,
      completed: false,
    });
    const remote = new Map([
      ['radio-6', bookmark('radio-6', 1200)],
      ['radio-5', bookmark('radio-5', 900)],
      ['radio-4', bookmark('radio-4', 300)],
    ]);
    let releaseB!: () => void;
    const gateB = new Promise<void>((resolve) => {
      releaseB = resolve;
    });
    let radio5Reads = 0;
    await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? bookmark(id, 0);
      if (route.request().method() === 'GET') {
        if (id === 'radio-5' && ++radio5Reads === 1) await gateB;
        await route.fulfill({ json: current }).catch(() => {});
        return;
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      await route.fulfill({ json: saved });
    });

    try {
      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect
        .poll(() => commands[0])
        .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1200000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: 'podcast_ep_radio-6',
        queue_index: null,
        duration_ms: 1800000,
        position_ms: 1800000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
      await expect.poll(() => radio5Reads).toBe(1);
      await expect.poll(() => queueWrites.at(-1)).toEqual(['radio-5', 'radio-4']);

      await page.getByRole('button', { name: '待播列表', exact: true }).click();
      const dialog = page.getByRole('dialog', { name: '待播列表' });
      const pendingRegion = dialog.getByRole('region', { name: '待播单集' });
      await expect(pendingRegion.locator('.podcast-inbox-item strong')).toHaveText([
        '第 5 集：给午后的一封声音来信',
        '第 4 集：给午后的一封声音来信',
      ]);
      await pendingRegion.getByRole('button', { name: /上移.*第 4 集/ }).click();
      await expect(pendingRegion.locator('.podcast-inbox-item strong')).toHaveText([
        '第 4 集：给午后的一封声音来信',
        '第 5 集：给午后的一封声音来信',
      ]);
      await expect.poll(() => queueWrites.at(-1)).toEqual(['radio-4', 'radio-5']);

      releaseB();
      await expect
        .poll(() => commands[1])
        .toMatchObject({
          action: 'play_queue',
          track_ids: ['podcast_ep_radio-4', 'podcast_ep_radio-5'],
          start_index: 0,
          position_ms: 300000,
        });
      expect(
        commands.slice(1).some((c) => c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-5'),
      ).toBe(false);
      expect(writes.some((w) => w.id === 'radio-5')).toBe(false);

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-4',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 300000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-4',
          event: 'play',
          position_seconds: 300,
          intent: 'resume',
        });
      await expect(compact).toContainText('第 4 集');
    } finally {
      releaseB();
    }
  });

  test('R6 P2-03 手动下一集读取 B 期间删除 B 后中止且不发 play_queue(B)', async ({ page }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
    let items = ['radio-6', 'radio-5', 'radio-4'].map((episode_id) => ({
      episode_id,
      origin: 'manual',
    }));
    let queueVersion = 1;
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') {
        items = route.request().postDataJSON().items;
        queueVersion += 1;
      }
      return route.fulfill({ json: { version: queueVersion, items } });
    });
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });

    await login(page);
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (3)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
    await pauseLocalEpisode(page, compact);

    const bookmark = (id: string, position: number) => ({
      episode_id: id,
      version: 12,
      session_id: 'other-session',
      device_id: 'other',
      sequence: 1,
      position_seconds: position,
      duration_seconds: 1800,
      completed: false,
    });
    const remote = new Map([
      ['radio-6', bookmark('radio-6', 1200)],
      ['radio-5', bookmark('radio-5', 900)],
      ['radio-4', bookmark('radio-4', 300)],
    ]);
    let releaseB!: () => void;
    const gateB = new Promise<void>((resolve) => {
      releaseB = resolve;
    });
    let radio5Reads = 0;
    await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? bookmark(id, 0);
      if (route.request().method() === 'GET') {
        if (id === 'radio-5' && ++radio5Reads === 1) await gateB;
        await route.fulfill({ json: current }).catch(() => {});
        return;
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      await route.fulfill({ json: saved });
    });

    try {
      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect
        .poll(() => commands[0])
        .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1200000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      await expect(row5.getByRole('button', { name: '已待播', exact: true })).toBeVisible();

      await compact.getByRole('button', { name: '下一集', exact: true }).click();
      await expect.poll(() => radio5Reads).toBe(1);
      expect(commands).toHaveLength(1);

      await row5.getByRole('button', { name: '已待播', exact: true }).click();
      await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

      releaseB();
      await page.waitForTimeout(150);
      expect(commands).toHaveLength(1);
      expect(writes.some((w) => w.id === 'radio-5')).toBe(false);
      await expect(compact).toContainText('第 6 集');

      await sendCastState(page, {
        ...state,
        state: 'paused',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1215000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'pause', position_seconds: 1215 });
    } finally {
      releaseB();
    }
  });

  for (const prepAbort of ['forbidden', 'ask_cancel'] as const) {
    test(`R7 P1-01 点选 B 已发令待 ACK 期间点选 C 准备失败(${prepAbort})不作废 B 会话与同步`, async ({
      page,
    }) => {
      const { compact, commands, writes, report } = await setup(page);
      const reads: string[] = [];
      let releaseBAck!: () => void;
      const gateBAck = new Promise<void>((resolve) => {
        releaseBAck = resolve;
      });
      let bPlayCommands = 0;

      await page.route('**/api/v1/cast/commands', async (route) => {
        const command: CastCommandPayload = route.request().postDataJSON();
        commands.push(command);
        if (
          command.action === 'play_queue' &&
          command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
          ++bPlayCommands === 1
        ) {
          await gateBAck;
        }
        await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
      });

      await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
        const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
        if (route.request().method() === 'GET') {
          reads.push(id);
          if (id === 'radio-4') {
            if (prepAbort === 'forbidden') {
              await route.fulfill({ status: 403, json: { detail: 'forbidden' } });
              return;
            }
            await route.fulfill({
              json: {
                episode_id: 'radio-4',
                version: 12,
                session_id: 'other-session',
                device_id: 'other',
                sequence: 1,
                position_seconds: 300,
                duration_seconds: 1800,
                completed: false,
              },
            });
            return;
          }
        }
        await route.fallback();
      });

      try {
        await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
        const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
        const row4 = page.locator('.podcast-episode-row').filter({ hasText: '第 4 集' });
        await expect(row5).toBeVisible();
        await expect(row4).toBeVisible();

        await row5.locator('.episode-play-btn').click();
        await expect.poll(() => bPlayCommands).toBe(1);
        expect(commands).toHaveLength(2);
        expect(commands[1]).toMatchObject({
          action: 'play_queue',
          track_ids: ['podcast_ep_radio-5'],
          start_index: 0,
          position_ms: 900000,
        });

        if (prepAbort === 'ask_cancel') {
          await page.route('**/api/v1/podcasts/resume-mode', (route) =>
            route.fulfill({ json: { resume_mode: 'ask' } }),
          );
          const mode = page.waitForResponse('**/api/v1/podcasts/resume-mode');
          await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
          await mode;

          await row4.locator('.episode-play-btn').click();
          const dialog = page.getByRole('dialog', { name: '播客单集进度' });
          await expect(dialog).toBeVisible();
          await expect(dialog).toContainText('5:00');
          await dialog.getByRole('button', { name: '取消接续', exact: true }).click();
          await expect(dialog).toBeHidden();
        } else {
          await row4.locator('.episode-play-btn').click();
          await expect.poll(() => reads.includes('radio-4')).toBe(true);
          await expect(compact.getByRole('alert')).toBeVisible();
        }

        expect(commands).toHaveLength(2);

        releaseBAck();
        await expect(compact).toContainText('第 5 集');

        await report('playing', 900, undefined, 'radio-5', 0);
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({
            id: 'radio-5',
            event: 'play',
            position_seconds: 900,
            intent: 'resume',
          });
        const sessionId = writes.at(-1)!.session_id;

        await report('playing', 930, undefined, 'radio-5', 0);
        await expect
          .poll(() =>
            page.evaluate(() => {
              const key = Object.keys(localStorage).find(
                (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-5'),
              );
              const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
              return rec?.event === 'progress' && rec?.position_seconds === 930;
            }),
          )
          .toBe(true);
        await page.evaluate(() => window.dispatchEvent(new Event('online')));
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({
            id: 'radio-5',
            event: 'progress',
            position_seconds: 930,
            session_id: sessionId,
          });

        await report('stopped', 1800, 'ended', 'radio-5', 0);
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({
            id: 'radio-5',
            event: 'ended',
            position_seconds: 1800,
            session_id: sessionId,
          });
        expect(writes.some((w) => w.id === 'radio-6' && w.position_seconds !== 1200)).toBe(false);
      } finally {
        releaseBAck();
      }
    });
  }

  test('R7 P1-01 C 真发令接管后迟到 B ACK 被忽略不覆盖 C', async ({ page }) => {
    const { compact, commands, writes, report } = await setup(page);
    let releaseBAck!: () => void;
    const gateBAck = new Promise<void>((resolve) => {
      releaseBAck = resolve;
    });
    let bPlayCommands = 0;

    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
        ++bPlayCommands === 1
      ) {
        await gateBAck;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      if (route.request().method() === 'GET' && id === 'radio-4') {
        await route.fulfill({
          json: {
            episode_id: 'radio-4',
            version: 12,
            session_id: 'other-session',
            device_id: 'other',
            sequence: 1,
            position_seconds: 300,
            duration_seconds: 1800,
            completed: false,
          },
        });
        return;
      }
      await route.fallback();
    });

    try {
      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      const row4 = page.locator('.podcast-episode-row').filter({ hasText: '第 4 集' });
      await expect(row5).toBeVisible();
      await expect(row4).toBeVisible();

      await row5.locator('.episode-play-btn').click();
      await expect.poll(() => bPlayCommands).toBe(1);

      await row4.locator('.episode-play-btn').click();
      await expect
        .poll(() => commands[2])
        .toMatchObject({
          action: 'play_queue',
          track_ids: ['podcast_ep_radio-4'],
          start_index: 0,
          position_ms: 300000,
        });
      await expect(compact).toContainText('第 4 集');

      releaseBAck();
      await page.waitForTimeout(80);
      await expect(compact).toContainText('第 4 集');

      await report('playing', 300, undefined, 'radio-4', 0);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-4',
          event: 'play',
          position_seconds: 300,
          intent: 'resume',
        });
      expect(writes.some((w) => w.id === 'radio-5')).toBe(false);
    } finally {
      releaseBAck();
    }
  });

  test('R7 P1-01 音乐 M 迟到 ACK 不破坏已发令播客 B 的会话绑定', async ({ page }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: {
      id: string;
      position_seconds: number;
      event: string;
      intent: string;
      session_id: string;
    }[] = [];
    let holdMusicReplay = false;
    let musicReplayCommands = 0;
    let releaseMusicReplayAck!: () => void;
    const gateMusicReplayAck = new Promise<void>((resolve) => {
      releaseMusicReplayAck = resolve;
    });
    const remote = new Map([
      [
        'radio-5',
        {
          episode_id: 'radio-5',
          version: 12,
          session_id: 'other-session',
          device_id: 'other',
          sequence: 1,
          position_seconds: 900,
          duration_seconds: 1800,
          completed: false,
        },
      ],
    ]);

    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (holdMusicReplay && command.action === 'play_queue' && ++musicReplayCommands === 1) {
        await gateMusicReplayAck;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });
    await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? {
        episode_id: id,
        version: 1,
        session_id: 'other-session',
        device_id: 'other',
        sequence: 1,
        position_seconds: 0,
        duration_seconds: 1800,
        completed: false,
      };
      if (route.request().method() === 'GET') {
        await route.fulfill({ json: current });
        return;
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      await route.fulfill({ json: saved });
    });

    try {
      await login(page);
      await podcastCatalog(page);
      await section(page, '歌曲');
      const search = page.getByRole('searchbox', { name: '搜索曲库' });
      const table = page.getByRole('table', { name: '歌曲列表' });
      await search.fill('晴天测试曲');
      await search.press('Enter');
      await expect(table.getByRole('row')).toHaveCount(2);
      await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
      await expect.poll(async () => (await audio(page)).paused).toBe(false);

      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect.poll(() => commands[0]).toMatchObject({ action: 'play_queue', start_index: 0 });
      const musicId = commands[0].track_ids![0];

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: musicId,
        queue_index: 0,
        duration_ms: 180000,
        position_ms: 5000,
      });

      await section(page, '播客');
      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      await expect(row5).toBeVisible();

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: musicId,
        queue_index: null,
        duration_ms: 180000,
        position_ms: 180000,
      });
      await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();

      holdMusicReplay = true;
      await compact.getByRole('button', { name: '播放', exact: true }).click();
      await expect.poll(() => musicReplayCommands).toBe(1);

      await row5.locator('.episode-play-btn').click();
      await expect
        .poll(() => commands[2])
        .toMatchObject({
          action: 'play_queue',
          track_ids: ['podcast_ep_radio-5'],
          start_index: 0,
          position_ms: 900000,
        });
      await expect(compact).toContainText('第 5 集');

      releaseMusicReplayAck();
      await page.waitForTimeout(80);
      await expect(compact).toContainText('第 5 集');

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-5',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 900000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'play',
          position_seconds: 900,
          intent: 'resume',
        });
      const sessionId = writes.at(-1)!.session_id;

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-5',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 930000,
      });
      await expect
        .poll(() =>
          page.evaluate(() => {
            const key = Object.keys(localStorage).find(
              (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-5'),
            );
            const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
            return rec?.event === 'progress' && rec?.position_seconds === 930;
          }),
        )
        .toBe(true);
      await page.evaluate(() => window.dispatchEvent(new Event('online')));
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'progress',
          position_seconds: 930,
          session_id: sessionId,
        });

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: 'podcast_ep_radio-5',
        queue_index: null,
        duration_ms: 1800000,
        position_ms: 1800000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'ended',
          position_seconds: 1800,
          session_id: sessionId,
        });
    } finally {
      releaseMusicReplayAck();
    }
  });

  test('R7 P1-02 自动续播删除 B 后候选 C 发令失败(track_not_found/502)补发 stop 停掉 B', async ({
    page,
  }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
    let items = ['radio-6', 'radio-5', 'radio-4'].map((episode_id) => ({
      episode_id,
      origin: 'manual',
    }));
    let queueVersion = 1;
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') {
        items = route.request().postDataJSON().items;
        queueVersion += 1;
      }
      return route.fulfill({ json: { version: queueVersion, items } });
    });

    let releaseBAck!: () => void;
    const gateBAck = new Promise<void>((resolve) => {
      releaseBAck = resolve;
    });
    let bPlayCommands = 0;
    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
        ++bPlayCommands === 1
      ) {
        await gateBAck;
      }
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-4'
      ) {
        await route.fulfill({ status: 502, json: { detail: 'track_not_found' } }).catch(() => {});
        return;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    await login(page);
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (3)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
    await pauseLocalEpisode(page, compact);

    const bookmark = (id: string, position: number) => ({
      episode_id: id,
      version: 12,
      session_id: 'other-session',
      device_id: 'other',
      sequence: 1,
      position_seconds: position,
      duration_seconds: 1800,
      completed: false,
    });
    const remote = new Map([
      ['radio-6', bookmark('radio-6', 1200)],
      ['radio-5', bookmark('radio-5', 900)],
      ['radio-4', bookmark('radio-4', 300)],
    ]);
    await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? bookmark(id, 0);
      if (route.request().method() === 'GET') {
        return route.fulfill({ json: current });
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      return route.fulfill({ json: saved });
    });

    try {
      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect
        .poll(() => commands[0])
        .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1200000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      await expect(row5.getByRole('button', { name: '已待播', exact: true })).toBeVisible();

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: 'podcast_ep_radio-6',
        queue_index: null,
        duration_ms: 1800000,
        position_ms: 1800000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
      await expect.poll(() => bPlayCommands).toBe(1);

      await row5.getByRole('button', { name: '已待播', exact: true }).click();
      await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

      releaseBAck();
      await expect
        .poll(() => commands[2])
        .toMatchObject({
          action: 'play_queue',
          track_ids: ['podcast_ep_radio-4'],
          start_index: 0,
          position_ms: 300000,
        });
      await expect.poll(() => commands[3]).toMatchObject({ action: 'stop' });
      expect(commands).toHaveLength(4);
      expect(writes.some((w) => w.id === 'radio-5' || w.id === 'radio-4')).toBe(false);
    } finally {
      releaseBAck();
    }
  });

  for (const takeover of ['podcast', 'music'] as const) {
    test(`R7 P1-02 自动续播删除 B 后候选 C 发令在途期间外部切换(${takeover})不误发补偿 stop`, async ({
      page,
    }) => {
      const { trigger, speaker, compact, state } = await openCastFixture(page);
      const commands: CastCommandPayload[] = [];
      const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
      let items = ['radio-6', 'radio-5', 'radio-4'].map((episode_id) => ({
        episode_id,
        origin: 'manual',
      }));
      let queueVersion = 1;
      await page.route('**/api/v1/podcasts/queue', (route) => {
        if (route.request().method() === 'PUT') {
          items = route.request().postDataJSON().items;
          queueVersion += 1;
        }
        return route.fulfill({ json: { version: queueVersion, items } });
      });

      let releaseBAck!: () => void;
      const gateBAck = new Promise<void>((resolve) => {
        releaseBAck = resolve;
      });
      let releaseCFail!: () => void;
      const gateCFail = new Promise<void>((resolve) => {
        releaseCFail = resolve;
      });
      let bPlayCommands = 0;
      let cPlayCommands = 0;
      await page.route('**/api/v1/cast/commands', async (route) => {
        const command: CastCommandPayload = route.request().postDataJSON();
        commands.push(command);
        if (
          command.action === 'play_queue' &&
          command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
          ++bPlayCommands === 1
        ) {
          await gateBAck;
        }
        if (
          command.action === 'play_queue' &&
          command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-4' &&
          ++cPlayCommands === 1
        ) {
          await gateCFail;
          await route.fulfill({ status: 502, json: { detail: 'track_not_found' } }).catch(() => {});
          return;
        }
        await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
      });

      await login(page);
      await podcastCatalog(page);
      await page.getByRole('button', { name: '播放待播列表 (3)', exact: true }).click();
      await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
      await pauseLocalEpisode(page, compact);

      const bookmark = (id: string, position: number) => ({
        episode_id: id,
        version: 12,
        session_id: 'other-session',
        device_id: 'other',
        sequence: 1,
        position_seconds: position,
        duration_seconds: 1800,
        completed: false,
      });
      const remote = new Map([
        ['radio-6', bookmark('radio-6', 1200)],
        ['radio-5', bookmark('radio-5', 900)],
        ['radio-4', bookmark('radio-4', 300)],
        ['radio-3', bookmark('radio-3', 600)],
      ]);
      await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
        const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
        const current = remote.get(id) ?? bookmark(id, 0);
        if (route.request().method() === 'GET') {
          return route.fulfill({ json: current });
        }
        const body = route.request().postDataJSON();
        writes.push({ id, ...body });
        const saved = {
          ...current,
          ...body,
          version: current.version + 1,
          completed: body.event === 'ended',
        };
        remote.set(id, saved);
        return route.fulfill({ json: saved });
      });

      try {
        await trigger.click();
        await speaker.click();
        await page.keyboard.press('Escape');
        await expect
          .poll(() => commands[0])
          .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
        await sendCastState(page, {
          ...state,
          state: 'playing',
          track_id: 'podcast_ep_radio-6',
          queue_index: 0,
          duration_ms: 1800000,
          position_ms: 1200000,
        });
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

        await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
        const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
        const row3 = page.locator('.podcast-episode-row').filter({ hasText: '第 3 集' });
        await expect(row5.getByRole('button', { name: '已待播', exact: true })).toBeVisible();
        await expect(row3).toBeVisible();

        await sendCastState(page, {
          ...state,
          state: 'stopped',
          stop_reason: 'ended',
          track_id: 'podcast_ep_radio-6',
          queue_index: null,
          duration_ms: 1800000,
          position_ms: 1800000,
        });
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
        await expect.poll(() => bPlayCommands).toBe(1);

        await row5.getByRole('button', { name: '已待播', exact: true }).click();
        await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

        if (takeover === 'music') {
          await section(page, '歌曲');
          await expect(
            page.getByRole('button', { name: '播放 晴天测试曲', exact: true }),
          ).toBeVisible();
        }

        releaseBAck();
        await expect.poll(() => cPlayCommands).toBe(1);

        if (takeover === 'podcast') {
          await row3.locator('.episode-play-btn').click();
          await expect
            .poll(() =>
              commands.find(
                (c) =>
                  c.action === 'play_queue' &&
                  c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-3',
              ),
            )
            .toBeTruthy();
          await expect(compact).toContainText('第 3 集');
        } else {
          await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
          let musicTrackId = '';
          await expect
            .poll(() => {
              const found = commands
                .slice(3)
                .find(
                  (c) => c.action === 'play_queue' && !c.track_ids?.[0]?.startsWith('podcast_ep_'),
                );
              musicTrackId = found?.track_ids?.[0] ?? '';
              return musicTrackId;
            })
            .not.toBe('');
          await sendCastState(page, {
            ...state,
            state: 'playing',
            track_id: musicTrackId,
            queue_index: 0,
            duration_ms: 180000,
            position_ms: 0,
          });
          await expect(compact).toContainText('晴天测试曲');
        }

        releaseCFail();
        await page.waitForTimeout(150);

        expect(commands.some((c) => c.action === 'stop')).toBe(false);
        expect(writes.some((w) => w.id === 'radio-5' || w.id === 'radio-4')).toBe(false);

        if (takeover === 'podcast') {
          await sendCastState(page, {
            ...state,
            state: 'playing',
            track_id: 'podcast_ep_radio-3',
            queue_index: 0,
            duration_ms: 1800000,
            position_ms: 600000,
          });
          await expect
            .poll(() => writes.at(-1))
            .toMatchObject({
              id: 'radio-3',
              event: 'play',
              position_seconds: 600,
              intent: 'resume',
            });
          await expect(compact).toContainText('第 3 集');
        } else {
          await expect(compact).toContainText('晴天测试曲');
        }
      } finally {
        releaseBAck();
        releaseCFail();
      }
    });
  }

  for (const dOutcome of ['success', 'forbidden'] as const) {
    test(`R8 P1-01 自动续播删除 B 且新选 D 准备期间迟到 B ACK 不触发 C 重试(${dOutcome})`, async ({
      page,
    }) => {
      const { trigger, speaker, compact, state } = await openCastFixture(page);
      const commands: CastCommandPayload[] = [];
      const reads: string[] = [];
      const writes: {
        id: string;
        event: string;
        intent: string;
        position_seconds: number;
        session_id: string;
      }[] = [];
      let items = ['radio-6', 'radio-5', 'radio-4'].map((episode_id) => ({
        episode_id,
        origin: 'manual',
      }));
      let queueVersion = 1;
      await page.route('**/api/v1/podcasts/queue', (route) => {
        if (route.request().method() === 'PUT') {
          items = route.request().postDataJSON().items;
          queueVersion += 1;
        }
        return route.fulfill({ json: { version: queueVersion, items } });
      });

      let releaseBAck!: () => void;
      const gateBAck = new Promise<void>((resolve) => {
        releaseBAck = resolve;
      });
      let releaseDGet!: () => void;
      const gateDGet = new Promise<void>((resolve) => {
        releaseDGet = resolve;
      });
      let bPlayCommands = 0;
      let dGetRequests = 0;

      await page.route('**/api/v1/cast/commands', async (route) => {
        const command: CastCommandPayload = route.request().postDataJSON();
        commands.push(command);
        if (
          command.action === 'play_queue' &&
          command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
          ++bPlayCommands === 1
        ) {
          await gateBAck;
        }
        await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
      });

      await login(page);
      await podcastCatalog(page);
      await page.getByRole('button', { name: '播放待播列表 (3)', exact: true }).click();
      await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
      await pauseLocalEpisode(page, compact);

      const bookmark = (id: string, position: number) => ({
        episode_id: id,
        version: 12,
        session_id: 'other-session',
        device_id: 'other',
        sequence: 1,
        position_seconds: position,
        duration_seconds: 1800,
        completed: false,
      });
      const remote = new Map([
        ['radio-6', bookmark('radio-6', 1200)],
        ['radio-5', bookmark('radio-5', 900)],
        ['radio-4', bookmark('radio-4', 300)],
        ['radio-3', bookmark('radio-3', 600)],
      ]);
      await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
        const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
        const current = remote.get(id) ?? bookmark(id, 0);
        if (route.request().method() === 'GET') {
          reads.push(id);
          if (id === 'radio-3' && ++dGetRequests === 1) {
            await gateDGet;
            if (dOutcome === 'forbidden') {
              await route.fulfill({ status: 403, json: { detail: 'forbidden' } }).catch(() => {});
              return;
            }
          }
          await route.fulfill({ json: current }).catch(() => {});
          return;
        }
        const body = route.request().postDataJSON();
        writes.push({ id, ...body });
        const saved = {
          ...current,
          ...body,
          version: current.version + 1,
          completed: body.event === 'ended',
        };
        remote.set(id, saved);
        await route.fulfill({ json: saved });
      });

      try {
        await trigger.click();
        await speaker.click();
        await page.keyboard.press('Escape');
        await expect
          .poll(() => commands[0])
          .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
        await sendCastState(page, {
          ...state,
          state: 'playing',
          track_id: 'podcast_ep_radio-6',
          queue_index: 0,
          duration_ms: 1800000,
          position_ms: 1200000,
        });
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

        await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
        const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
        const row3 = page.locator('.podcast-episode-row').filter({ hasText: '第 3 集' });
        await expect(row5.getByRole('button', { name: '已待播', exact: true })).toBeVisible();
        await expect(row3).toBeVisible();

        await sendCastState(page, {
          ...state,
          state: 'stopped',
          stop_reason: 'ended',
          track_id: 'podcast_ep_radio-6',
          queue_index: null,
          duration_ms: 1800000,
          position_ms: 1800000,
        });
        await expect
          .poll(() => writes.at(-1))
          .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
        await expect.poll(() => bPlayCommands).toBe(1);

        await row5.getByRole('button', { name: '已待播', exact: true }).click();
        await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

        await row3.locator('.episode-play-btn').click();
        await expect.poll(() => dGetRequests).toBe(1);

        const bAckResp = page.waitForResponse((res) => {
          if (!res.url().includes('/api/v1/cast/commands') || res.status() !== 200) return false;
          const payload = res.request().postDataJSON() as CastCommandPayload | null;
          return (
            payload?.action === 'play_queue' &&
            payload.track_ids?.[payload.start_index ?? 0] === 'podcast_ep_radio-5'
          );
        });
        releaseBAck();
        await bAckResp;
        await page.waitForTimeout(80);

        expect(reads.includes('radio-4')).toBe(false);
        expect(
          commands.some(
            (c) =>
              c.action === 'play_queue' &&
              c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-4',
          ),
        ).toBe(false);
        expect(commands.some((c) => c.action === 'stop')).toBe(false);

        releaseDGet();

        if (dOutcome === 'success') {
          await expect
            .poll(() =>
              commands.find(
                (c) =>
                  c.action === 'play_queue' &&
                  c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-3',
              ),
            )
            .toMatchObject({
              action: 'play_queue',
              track_ids: ['podcast_ep_radio-3'],
              start_index: 0,
              position_ms: 600000,
            });
          await expect(compact).toContainText('第 3 集');
          expect(commands.some((c) => c.action === 'stop')).toBe(false);
          expect(reads.includes('radio-4')).toBe(false);
          expect(
            commands.some(
              (c) =>
                c.action === 'play_queue' &&
                c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-4',
            ),
          ).toBe(false);

          await sendCastState(page, {
            ...state,
            state: 'playing',
            track_id: 'podcast_ep_radio-3',
            queue_index: 0,
            duration_ms: 1800000,
            position_ms: 600000,
          });
          await expect
            .poll(() => writes.at(-1))
            .toMatchObject({
              id: 'radio-3',
              event: 'play',
              position_seconds: 600,
              intent: 'resume',
            });
          const sessionId = writes.at(-1)!.session_id;

          await sendCastState(page, {
            ...state,
            state: 'playing',
            track_id: 'podcast_ep_radio-3',
            queue_index: 0,
            duration_ms: 1800000,
            position_ms: 630000,
          });
          await expect
            .poll(() =>
              page.evaluate(() => {
                const key = Object.keys(localStorage).find(
                  (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-3'),
                );
                const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
                return rec?.event === 'progress' && rec?.position_seconds === 630;
              }),
            )
            .toBe(true);
          await page.evaluate(() => window.dispatchEvent(new Event('online')));
          await expect
            .poll(() => writes.at(-1))
            .toMatchObject({
              id: 'radio-3',
              event: 'progress',
              position_seconds: 630,
              session_id: sessionId,
            });

          await sendCastState(page, {
            ...state,
            state: 'stopped',
            stop_reason: 'ended',
            track_id: 'podcast_ep_radio-3',
            queue_index: null,
            duration_ms: 1800000,
            position_ms: 1800000,
          });
          await expect
            .poll(() => writes.at(-1))
            .toMatchObject({
              id: 'radio-3',
              event: 'ended',
              position_seconds: 1800,
              session_id: sessionId,
            });
          expect(writes.some((w) => w.id === 'radio-5' || w.id === 'radio-4')).toBe(false);
        } else {
          await expect(compact.getByRole('alert')).toBeVisible();
          await expect.poll(() => commands.filter((c) => c.action === 'stop').length).toBe(1);
          expect(
            commands.some(
              (c) =>
                c.action === 'play_queue' &&
                c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-4',
            ),
          ).toBe(false);
          expect(reads.includes('radio-4')).toBe(false);
          expect(commands).toHaveLength(3);

          await sendCastState(page, {
            ...state,
            state: 'playing',
            track_id: 'podcast_ep_radio-5',
            queue_index: 0,
            duration_ms: 1800000,
            position_ms: 910000,
          });
          await page.waitForTimeout(80);
          expect(
            writes.some((w) => w.id === 'radio-5' || w.id === 'radio-4' || w.id === 'radio-3'),
          ).toBe(false);
          expect(commands.filter((c) => c.action === 'stop')).toHaveLength(1);
        }
      } finally {
        releaseBAck();
        releaseDGet();
      }
    });
  }

  test('R8 P1-02 C 先返回 404 track_not_found 后有效 B 迟到 ACK 仍提交会话与进度同步', async ({
    page,
  }) => {
    const { compact, commands, writes, report } = await setup(page);
    let releaseBAck!: () => void;
    const gateBAck = new Promise<void>((resolve) => {
      releaseBAck = resolve;
    });
    let bPlayCommands = 0;
    let cPlayCommands = 0;

    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
        ++bPlayCommands === 1
      ) {
        await gateBAck;
      }
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-4' &&
        ++cPlayCommands === 1
      ) {
        await route.fulfill({ status: 404, json: { detail: 'track_not_found' } }).catch(() => {});
        return;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      if (route.request().method() === 'GET' && id === 'radio-4') {
        await route.fulfill({
          json: {
            episode_id: 'radio-4',
            version: 12,
            session_id: 'other-session',
            device_id: 'other',
            sequence: 1,
            position_seconds: 300,
            duration_seconds: 1800,
            completed: false,
          },
        });
        return;
      }
      await route.fallback();
    });

    try {
      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      const row4 = page.locator('.podcast-episode-row').filter({ hasText: '第 4 集' });
      await expect(row5).toBeVisible();
      await expect(row4).toBeVisible();

      await row5.locator('.episode-play-btn').click();
      await expect.poll(() => bPlayCommands).toBe(1);

      const cFailResp = page.waitForResponse(
        (res) => res.url().includes('/api/v1/cast/commands') && res.status() === 404,
      );
      await row4.locator('.episode-play-btn').click();
      await cFailResp;
      await expect.poll(() => cPlayCommands).toBe(1);

      releaseBAck();
      await expect(compact).toContainText('第 5 集');
      await expect(compact.getByRole('button', { name: '接下来播放', exact: true })).toContainText(
        '1',
      );
      expect(commands.some((c) => c.action === 'stop')).toBe(false);

      await report('playing', 900, undefined, 'radio-5', 0);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'play',
          position_seconds: 900,
          intent: 'resume',
        });
      const sessionId = writes.at(-1)!.session_id;

      await report('playing', 930, undefined, 'radio-5', 0);
      await expect
        .poll(() =>
          page.evaluate(() => {
            const key = Object.keys(localStorage).find(
              (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-5'),
            );
            const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
            return rec?.event === 'progress' && rec?.position_seconds === 930;
          }),
        )
        .toBe(true);
      await page.evaluate(() => window.dispatchEvent(new Event('online')));
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'progress',
          position_seconds: 930,
          session_id: sessionId,
        });

      await report('stopped', 1800, 'ended', 'radio-5', 0);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'ended',
          position_seconds: 1800,
          session_id: sessionId,
        });
      expect(writes.some((w) => w.id === 'radio-4')).toBe(false);
    } finally {
      releaseBAck();
    }
  });

  test('R8 P1-02 有效 B 在 C 发令在途期间先 ACK 后 C 返回 404 track_not_found 补提交 B 并同步进度', async ({
    page,
  }) => {
    const { compact, commands, writes, report } = await setup(page);
    let releaseBAck!: () => void;
    const gateBAck = new Promise<void>((resolve) => {
      releaseBAck = resolve;
    });
    let releaseCFail!: () => void;
    const gateCFail = new Promise<void>((resolve) => {
      releaseCFail = resolve;
    });
    let bPlayCommands = 0;
    let cPlayCommands = 0;

    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
        ++bPlayCommands === 1
      ) {
        await gateBAck;
      }
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-4' &&
        ++cPlayCommands === 1
      ) {
        await gateCFail;
        await route.fulfill({ status: 404, json: { detail: 'track_not_found' } }).catch(() => {});
        return;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    await page.route('**/api/v1/podcasts/episodes/*/progress', async (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      if (route.request().method() === 'GET' && id === 'radio-4') {
        await route.fulfill({
          json: {
            episode_id: 'radio-4',
            version: 12,
            session_id: 'other-session',
            device_id: 'other',
            sequence: 1,
            position_seconds: 300,
            duration_seconds: 1800,
            completed: false,
          },
        });
        return;
      }
      await route.fallback();
    });

    try {
      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      const row4 = page.locator('.podcast-episode-row').filter({ hasText: '第 4 集' });
      await expect(row5).toBeVisible();
      await expect(row4).toBeVisible();

      await row5.locator('.episode-play-btn').click();
      await expect.poll(() => bPlayCommands).toBe(1);

      await row4.locator('.episode-play-btn').click();
      await expect.poll(() => cPlayCommands).toBe(1);

      const bAckResp = page.waitForResponse((res) => {
        if (!res.url().includes('/api/v1/cast/commands') || res.status() !== 200) return false;
        const payload = res.request().postDataJSON() as CastCommandPayload | null;
        return (
          payload?.action === 'play_queue' &&
          payload.track_ids?.[payload.start_index ?? 0] === 'podcast_ep_radio-5'
        );
      });
      releaseBAck();
      await bAckResp;
      await page.waitForTimeout(80);

      releaseCFail();
      await expect(compact).toContainText('第 5 集');
      await expect(compact.getByRole('button', { name: '接下来播放', exact: true })).toContainText(
        '1',
      );
      expect(commands.some((c) => c.action === 'stop')).toBe(false);

      await report('playing', 900, undefined, 'radio-5', 0);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'play',
          position_seconds: 900,
          intent: 'resume',
        });
      const sessionId = writes.at(-1)!.session_id;

      await report('playing', 930, undefined, 'radio-5', 0);
      await expect
        .poll(() =>
          page.evaluate(() => {
            const key = Object.keys(localStorage).find(
              (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-5'),
            );
            const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
            return rec?.event === 'progress' && rec?.position_seconds === 930;
          }),
        )
        .toBe(true);
      await page.evaluate(() => window.dispatchEvent(new Event('online')));
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'progress',
          position_seconds: 930,
          session_id: sessionId,
        });

      await report('stopped', 1800, 'ended', 'radio-5', 0);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'ended',
          position_seconds: 1800,
          session_id: sessionId,
        });
      expect(writes.some((w) => w.id === 'radio-4')).toBe(false);
    } finally {
      releaseBAck();
      releaseCFail();
    }
  });

  test('R8 P1-02 已删除 B 在 C 发令在途期间先 ACK 后 C 返回 404 track_not_found 补发唯一 stop', async ({
    page,
  }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
    let items = ['radio-6', 'radio-5', 'radio-4'].map((episode_id) => ({
      episode_id,
      origin: 'manual',
    }));
    let queueVersion = 1;
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') {
        items = route.request().postDataJSON().items;
        queueVersion += 1;
      }
      return route.fulfill({ json: { version: queueVersion, items } });
    });

    let releaseBAck!: () => void;
    const gateBAck = new Promise<void>((resolve) => {
      releaseBAck = resolve;
    });
    let releaseCFail!: () => void;
    const gateCFail = new Promise<void>((resolve) => {
      releaseCFail = resolve;
    });
    let bPlayCommands = 0;
    let cPlayCommands = 0;
    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
        ++bPlayCommands === 1
      ) {
        await gateBAck;
      }
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-3' &&
        ++cPlayCommands === 1
      ) {
        await gateCFail;
        await route.fulfill({ status: 404, json: { detail: 'track_not_found' } }).catch(() => {});
        return;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    await login(page);
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (3)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
    await pauseLocalEpisode(page, compact);

    const bookmark = (id: string, position: number) => ({
      episode_id: id,
      version: 12,
      session_id: 'other-session',
      device_id: 'other',
      sequence: 1,
      position_seconds: position,
      duration_seconds: 1800,
      completed: false,
    });
    const remote = new Map([
      ['radio-6', bookmark('radio-6', 1200)],
      ['radio-5', bookmark('radio-5', 900)],
      ['radio-4', bookmark('radio-4', 300)],
      ['radio-3', bookmark('radio-3', 600)],
    ]);
    await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? bookmark(id, 0);
      if (route.request().method() === 'GET') {
        return route.fulfill({ json: current });
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      return route.fulfill({ json: saved });
    });

    try {
      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect
        .poll(() => commands[0])
        .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1200000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      const row3 = page.locator('.podcast-episode-row').filter({ hasText: '第 3 集' });
      await expect(row5.getByRole('button', { name: '已待播', exact: true })).toBeVisible();
      await expect(row3).toBeVisible();

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: 'podcast_ep_radio-6',
        queue_index: null,
        duration_ms: 1800000,
        position_ms: 1800000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
      await expect.poll(() => bPlayCommands).toBe(1);

      await row5.getByRole('button', { name: '已待播', exact: true }).click();
      await expect(row5.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

      await row3.locator('.episode-play-btn').click();
      await expect.poll(() => cPlayCommands).toBe(1);

      const bAckResp = page.waitForResponse((res) => {
        if (!res.url().includes('/api/v1/cast/commands') || res.status() !== 200) return false;
        const payload = res.request().postDataJSON() as CastCommandPayload | null;
        return (
          payload?.action === 'play_queue' &&
          payload.track_ids?.[payload.start_index ?? 0] === 'podcast_ep_radio-5'
        );
      });
      releaseBAck();
      await bAckResp;
      await page.waitForTimeout(80);

      expect(commands.some((c) => c.action === 'stop')).toBe(false);
      expect(
        commands.some(
          (c) =>
            c.action === 'play_queue' && c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-4',
        ),
      ).toBe(false);

      releaseCFail();
      await expect.poll(() => commands.filter((c) => c.action === 'stop').length).toBe(1);
      expect(
        commands.some(
          (c) =>
            c.action === 'play_queue' && c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-4',
        ),
      ).toBe(false);

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-5',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 910000,
      });
      await page.waitForTimeout(80);
      expect(
        writes.some((w) => w.id === 'radio-5' || w.id === 'radio-4' || w.id === 'radio-3'),
      ).toBe(false);
      expect(commands.filter((c) => c.action === 'stop')).toHaveLength(1);
    } finally {
      releaseBAck();
      releaseCFail();
    }
  });

  test('R9 P1-01a 自动续播跳过已完播 X 后删除 B 且顺延 C 读进度 403 仍补发唯一 stop', async ({
    page,
  }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const reads: string[] = [];
    const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
    let items = ['radio-6', 'radio-5', 'radio-4', 'radio-3'].map((episode_id) => ({
      episode_id,
      origin: 'manual',
    }));
    let queueVersion = 1;
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') {
        items = route.request().postDataJSON().items;
        queueVersion += 1;
      }
      return route.fulfill({ json: { version: queueVersion, items } });
    });

    let releaseBAck!: () => void;
    const gateBAck = new Promise<void>((resolve) => {
      releaseBAck = resolve;
    });
    let bPlayCommands = 0;
    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-4' &&
        ++bPlayCommands === 1
      ) {
        await gateBAck;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    await login(page);
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (4)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
    await pauseLocalEpisode(page, compact);

    const bookmark = (id: string, position: number, completed = false) => ({
      episode_id: id,
      version: 12,
      session_id: 'other-session',
      device_id: 'other',
      sequence: 1,
      position_seconds: position,
      duration_seconds: 1800,
      completed,
    });
    const remote = new Map([
      ['radio-6', bookmark('radio-6', 1200)],
      ['radio-5', bookmark('radio-5', 1800, true)],
      ['radio-4', bookmark('radio-4', 900)],
      ['radio-3', bookmark('radio-3', 300)],
    ]);
    await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? bookmark(id, 0);
      if (route.request().method() === 'GET') {
        reads.push(id);
        if (id === 'radio-3') {
          return route.fulfill({ status: 403, json: { detail: 'forbidden' } });
        }
        return route.fulfill({ json: current });
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      return route.fulfill({ json: saved });
    });

    try {
      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect
        .poll(() => commands[0])
        .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1200000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row4 = page.locator('.podcast-episode-row').filter({ hasText: '第 4 集' });
      await expect(row4.getByRole('button', { name: '已待播', exact: true })).toBeVisible();

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: 'podcast_ep_radio-6',
        queue_index: null,
        duration_ms: 1800000,
        position_ms: 1800000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
      await expect.poll(() => bPlayCommands).toBe(1);
      expect(reads.includes('radio-5')).toBe(true);
      expect(commands[1]?.action).toBe('play_queue');
      expect(commands[1]?.track_ids?.[commands[1].start_index ?? 0]).toBe('podcast_ep_radio-4');
      expect(commands[1]?.position_ms).toBe(900000);
      expect(
        commands.some(
          (c) =>
            c.action === 'play_queue' && c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-5',
        ),
      ).toBe(false);

      await row4.getByRole('button', { name: '已待播', exact: true }).click();
      await expect(row4.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

      releaseBAck();
      await expect.poll(() => reads.includes('radio-3')).toBe(true);
      await expect(compact.getByRole('alert')).toBeVisible();
      await expect.poll(() => commands.filter((c) => c.action === 'stop').length).toBe(1);
      expect(commands).toHaveLength(3);
      expect(
        commands.some(
          (c) =>
            c.action === 'play_queue' && c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-3',
        ),
      ).toBe(false);

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-4',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 910000,
      });
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-3',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 310000,
      });
      await page.waitForTimeout(80);
      expect(
        writes.some((w) => w.id === 'radio-5' || w.id === 'radio-4' || w.id === 'radio-3'),
      ).toBe(false);
      const hasSessionKey = await page.evaluate(() =>
        Object.keys(localStorage).some(
          (k) =>
            k.startsWith('wildstring:podcast-progress:') &&
            (k.endsWith(':radio-5') || k.endsWith(':radio-4') || k.endsWith(':radio-3')),
        ),
      );
      expect(hasSessionKey).toBe(false);
      expect(commands.filter((c) => c.action === 'stop')).toHaveLength(1);
    } finally {
      releaseBAck();
    }
  });

  test('R9 P1-01b 自动续播跳过已完播 X 后删除 B 且顺延 C 发令 404 track_not_found 仍补发唯一 stop', async ({
    page,
  }) => {
    const { trigger, speaker, compact, state } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    const reads: string[] = [];
    const writes: { id: string; event: string; intent: string; position_seconds: number }[] = [];
    let items = ['radio-6', 'radio-5', 'radio-4', 'radio-3'].map((episode_id) => ({
      episode_id,
      origin: 'manual',
    }));
    let queueVersion = 1;
    await page.route('**/api/v1/podcasts/queue', (route) => {
      if (route.request().method() === 'PUT') {
        items = route.request().postDataJSON().items;
        queueVersion += 1;
      }
      return route.fulfill({ json: { version: queueVersion, items } });
    });

    let releaseBAck!: () => void;
    const gateBAck = new Promise<void>((resolve) => {
      releaseBAck = resolve;
    });
    let bPlayCommands = 0;
    let cPlayCommands = 0;
    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-4' &&
        ++bPlayCommands === 1
      ) {
        await gateBAck;
      }
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-3' &&
        ++cPlayCommands === 1
      ) {
        await route.fulfill({ status: 404, json: { detail: 'track_not_found' } }).catch(() => {});
        return;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    await login(page);
    await podcastCatalog(page);
    await page.getByRole('button', { name: '播放待播列表 (4)', exact: true }).click();
    await expect.poll(async () => (await audio(page)).paused, { timeout: 30000 }).toBe(false);
    await pauseLocalEpisode(page, compact);

    const bookmark = (id: string, position: number, completed = false) => ({
      episode_id: id,
      version: 12,
      session_id: 'other-session',
      device_id: 'other',
      sequence: 1,
      position_seconds: position,
      duration_seconds: 1800,
      completed,
    });
    const remote = new Map([
      ['radio-6', bookmark('radio-6', 1200)],
      ['radio-5', bookmark('radio-5', 1800, true)],
      ['radio-4', bookmark('radio-4', 900)],
      ['radio-3', bookmark('radio-3', 300)],
    ]);
    await page.route('**/api/v1/podcasts/episodes/*/progress', (route) => {
      const id = new URL(route.request().url()).pathname.split('/').at(-2)!;
      const current = remote.get(id) ?? bookmark(id, 0);
      if (route.request().method() === 'GET') {
        reads.push(id);
        return route.fulfill({ json: current });
      }
      const body = route.request().postDataJSON();
      writes.push({ id, ...body });
      const saved = {
        ...current,
        ...body,
        version: current.version + 1,
        completed: body.event === 'ended',
      };
      remote.set(id, saved);
      return route.fulfill({ json: saved });
    });

    try {
      await trigger.click();
      await speaker.click();
      await page.keyboard.press('Escape');
      await expect
        .poll(() => commands[0])
        .toMatchObject({ action: 'play_queue', start_index: 0, position_ms: 1200000 });
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-6',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 1200000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'play', position_seconds: 1200 });

      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row4 = page.locator('.podcast-episode-row').filter({ hasText: '第 4 集' });
      await expect(row4.getByRole('button', { name: '已待播', exact: true })).toBeVisible();

      await sendCastState(page, {
        ...state,
        state: 'stopped',
        stop_reason: 'ended',
        track_id: 'podcast_ep_radio-6',
        queue_index: null,
        duration_ms: 1800000,
        position_ms: 1800000,
      });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'ended', position_seconds: 1800 });
      await expect.poll(() => bPlayCommands).toBe(1);
      expect(reads.includes('radio-5')).toBe(true);
      expect(commands[1]?.action).toBe('play_queue');
      expect(commands[1]?.track_ids?.[commands[1].start_index ?? 0]).toBe('podcast_ep_radio-4');
      expect(commands[1]?.position_ms).toBe(900000);
      expect(
        commands.some(
          (c) =>
            c.action === 'play_queue' && c.track_ids?.[c.start_index ?? 0] === 'podcast_ep_radio-5',
        ),
      ).toBe(false);

      await row4.getByRole('button', { name: '已待播', exact: true }).click();
      await expect(row4.getByRole('button', { name: '+ 待播', exact: true })).toBeVisible();

      releaseBAck();
      await expect.poll(() => cPlayCommands).toBe(1);
      expect(commands[2]?.action).toBe('play_queue');
      expect(commands[2]?.track_ids?.[commands[2].start_index ?? 0]).toBe('podcast_ep_radio-3');
      expect(commands[2]?.position_ms).toBe(300000);
      await expect.poll(() => commands.filter((c) => c.action === 'stop').length).toBe(1);
      expect(commands).toHaveLength(4);

      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-4',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 910000,
      });
      await sendCastState(page, {
        ...state,
        state: 'playing',
        track_id: 'podcast_ep_radio-3',
        queue_index: 0,
        duration_ms: 1800000,
        position_ms: 310000,
      });
      await page.waitForTimeout(80);
      expect(
        writes.some((w) => w.id === 'radio-5' || w.id === 'radio-4' || w.id === 'radio-3'),
      ).toBe(false);
      const hasSessionKey = await page.evaluate(() =>
        Object.keys(localStorage).some(
          (k) =>
            k.startsWith('wildstring:podcast-progress:') &&
            (k.endsWith(':radio-5') || k.endsWith(':radio-4') || k.endsWith(':radio-3')),
        ),
      );
      expect(hasSessionKey).toBe(false);
      expect(commands.filter((c) => c.action === 'stop')).toHaveLength(1);
    } finally {
      releaseBAck();
    }
  });

  test('R10 P1-01a 暂停 A 期间 play_queue(B) 在途拖动进度条不向 B 错发 seek 且 B 正常提交并同步', async ({
    page,
  }) => {
    const { compact, commands, writes, report } = await setup(page);
    let releaseBAck!: () => void;
    const gateBAck = new Promise<void>((resolve) => {
      releaseBAck = resolve;
    });
    let bPlayCommands = 0;

    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
        ++bPlayCommands === 1
      ) {
        await gateBAck;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    try {
      await report('paused', 1210);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'pause', position_seconds: 1210 });
      await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
      await expect(compact.getByRole('slider', { name: '播放进度', exact: true })).toHaveValue(
        '1210',
      );

      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      await expect(row5).toBeVisible();
      await row5.locator('.episode-play-btn').click();

      await expect.poll(() => bPlayCommands).toBe(1);
      expect(commands).toHaveLength(2);
      expect(commands[1]).toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-5'],
        start_index: 0,
        position_ms: 900000,
      });
      await expect(compact).toContainText('第 6 集');

      await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('300');
      await page.waitForTimeout(80);
      expect(commands.some((c) => c.action === 'seek')).toBe(false);
      expect(writes.some((w) => w.id === 'radio-6' && w.event === 'seek')).toBe(false);

      const bAckResp = page.waitForResponse((res) => {
        if (!res.url().includes('/api/v1/cast/commands') || res.status() !== 200) return false;
        const payload = res.request().postDataJSON() as CastCommandPayload | null;
        return (
          payload?.action === 'play_queue' &&
          payload.track_ids?.[payload.start_index ?? 0] === 'podcast_ep_radio-5'
        );
      });
      releaseBAck();
      await bAckResp;
      await expect(compact).toContainText('第 5 集');
      await page.waitForTimeout(80);

      expect(commands.some((c) => c.action === 'seek')).toBe(false);
      expect(writes.some((w) => w.id === 'radio-6' && w.event === 'seek')).toBe(false);

      await report('playing', 900, undefined, 'radio-5', 0);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'play',
          position_seconds: 900,
          intent: 'resume',
        });
      const sessionId = writes.at(-1)!.session_id;

      await report('playing', 930, undefined, 'radio-5', 0);
      await expect
        .poll(() =>
          page.evaluate(() => {
            const key = Object.keys(localStorage).find(
              (k) => k.startsWith('wildstring:podcast-progress:') && k.endsWith(':radio-5'),
            );
            const rec = key ? JSON.parse(localStorage.getItem(key)!) : null;
            return rec?.event === 'progress' && rec?.position_seconds === 930;
          }),
        )
        .toBe(true);
      await page.evaluate(() => window.dispatchEvent(new Event('online')));
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({
          id: 'radio-5',
          event: 'progress',
          position_seconds: 930,
          session_id: sessionId,
        });

      expect(commands.some((c) => c.action === 'seek')).toBe(false);
      expect(writes.some((w) => w.id === 'radio-6' && w.event === 'seek')).toBe(false);
    } finally {
      releaseBAck();
    }
  });

  test('R10 P1-01b 暂停 A 期间 play_queue(B) 在途拖动进度条后 B 返回 404 仍向 A 补发 seek 并写入暂停书签', async ({
    page,
  }) => {
    const { compact, commands, writes, report } = await setup(page);
    let releaseBFail!: () => void;
    const gateBFail = new Promise<void>((resolve) => {
      releaseBFail = resolve;
    });
    let bPlayCommands = 0;

    await page.route('**/api/v1/cast/commands', async (route) => {
      const command: CastCommandPayload = route.request().postDataJSON();
      commands.push(command);
      if (
        command.action === 'play_queue' &&
        command.track_ids?.[command.start_index ?? 0] === 'podcast_ep_radio-5' &&
        ++bPlayCommands === 1
      ) {
        await gateBFail;
        await route.fulfill({ status: 404, json: { detail: 'track_not_found' } }).catch(() => {});
        return;
      }
      await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
    });

    try {
      await report('paused', 1210);
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'pause', position_seconds: 1210 });
      await expect(compact.getByRole('button', { name: '播放', exact: true })).toBeVisible();
      await expect(compact.getByRole('slider', { name: '播放进度', exact: true })).toHaveValue(
        '1210',
      );

      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      const row5 = page.locator('.podcast-episode-row').filter({ hasText: '第 5 集' });
      await expect(row5).toBeVisible();
      await row5.locator('.episode-play-btn').click();

      await expect.poll(() => bPlayCommands).toBe(1);
      expect(commands).toHaveLength(2);
      expect(commands[1]).toMatchObject({
        action: 'play_queue',
        track_ids: ['podcast_ep_radio-5'],
        start_index: 0,
        position_ms: 900000,
      });

      await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('300');
      await page.waitForTimeout(80);
      expect(commands.some((c) => c.action === 'seek')).toBe(false);
      expect(writes.some((w) => w.id === 'radio-6' && w.event === 'seek')).toBe(false);

      releaseBFail();
      await expect.poll(() => commands[2]).toMatchObject({ action: 'seek', position_ms: 300000 });
      await expect
        .poll(() => writes.at(-1))
        .toMatchObject({ id: 'radio-6', event: 'seek', position_seconds: 300 });
      expect(commands.map((c) => c.action)).toEqual(['play_queue', 'play_queue', 'seek']);
      expect(writes.some((w) => w.id === 'radio-5')).toBe(false);
      await expect(compact).toContainText('第 6 集');

      await report('paused', 300);
      await expect(compact.getByRole('slider', { name: '播放进度', exact: true })).toHaveValue(
        '300',
      );
      await page.waitForTimeout(80);
      expect(writes.filter((w) => w.id === 'radio-6' && w.position_seconds === 300)).toHaveLength(
        1,
      );
      expect(writes.at(-1)).toMatchObject({
        id: 'radio-6',
        event: 'seek',
        position_seconds: 300,
      });
    } finally {
      releaseBFail();
    }
  });
});

async function setupTwoTrackMusicCast(page: Page, commands: CastCommandPayload[]) {
  const { trigger, speaker, compact, state } = await openCastFixture(page);
  await login(page);
  const search = page.getByRole('searchbox', { name: '搜索曲库' });
  const table = page.getByRole('table', { name: '歌曲列表' });
  await search.fill('晴天测试曲');
  await search.press('Enter');
  await expect(table.getByRole('row')).toHaveCount(2);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect(compact).toContainText('晴天测试曲');
  await search.fill('');
  await search.press('Enter');
  await expect(table.getByRole('row')).toHaveCount(3);
  await page.getByRole('button', { name: '歌曲操作 夜晚测试曲' }).click();
  await page.getByRole('button', { name: '将 夜晚测试曲 加入队列', exact: true }).click();

  await trigger.click();
  await speaker.click();
  await page.keyboard.press('Escape');
  await expect.poll(() => commands[0]).toMatchObject({ action: 'play_queue', start_index: 0 });
  const ids = commands[0].track_ids!;
  expect(ids).toHaveLength(2);
  const [m1Id, m2Id] = ids;

  await sendCastState(page, {
    ...state,
    state: 'playing',
    track_id: m1Id,
    queue_index: 0,
    duration_ms: 180000,
    position_ms: 15000,
  });
  await expect(compact).toContainText('晴天测试曲');
  await expect(compact.getByRole('slider', { name: '播放进度', exact: true })).toHaveAttribute(
    'max',
    '180',
  );
  return { compact, m1Id, m2Id };
}

test('R11 P1-01a 音乐队列裸 next 成功后在 SSE 延迟停留在 M1 时拦截跨曲 seek', async ({ page }) => {
  const commands: CastCommandPayload[] = [];
  let releaseNextAck!: () => void;
  const gateNextAck = new Promise<void>((resolve) => {
    releaseNextAck = resolve;
  });
  let nextCommands = 0;

  await page.route('**/api/v1/cast/commands', async (route) => {
    const command: CastCommandPayload = route.request().postDataJSON();
    commands.push(command);
    if (command.action === 'next' && ++nextCommands === 1) {
      await gateNextAck;
    }
    await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
  });

  try {
    const { compact } = await setupTwoTrackMusicCast(page, commands);

    await compact.getByRole('button', { name: '下一首', exact: true }).click();
    await expect.poll(() => nextCommands).toBe(1);
    expect(commands.map((c) => c.action)).toEqual(['play_queue', 'next']);

    await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('90');
    await page.waitForTimeout(80);
    expect(commands.some((c) => c.action === 'seek')).toBe(false);

    const nextAckResp = page.waitForResponse((res) => {
      if (!res.url().includes('/api/v1/cast/commands') || res.status() !== 200) return false;
      const payload = res.request().postDataJSON() as CastCommandPayload | null;
      return payload?.action === 'next';
    });
    releaseNextAck();
    await nextAckResp;
    await page.waitForTimeout(80);

    expect(commands.some((c) => c.action === 'seek')).toBe(false);
    expect(commands.map((c) => c.action)).toEqual(['play_queue', 'next']);

    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    const queueRows = page.getByRole('complementary', { name: '播放队列' }).locator('li');
    await expect(queueRows.nth(1)).toHaveAttribute('aria-current', 'true');
    await expect(queueRows.nth(1)).toContainText('夜晚测试曲');
    await expect(queueRows.nth(0)).not.toHaveAttribute('aria-current', 'true');
  } finally {
    releaseNextAck();
  }
});

test('R11 P1-01b 音乐队列 play_queue(M2) 成功后在 SSE 延迟停留在 M1 时拦截跨曲 seek', async ({
  page,
}) => {
  const commands: CastCommandPayload[] = [];
  let releaseM2Ack!: () => void;
  const gateM2Ack = new Promise<void>((resolve) => {
    releaseM2Ack = resolve;
  });
  let m2PlayCommands = 0;

  await page.route('**/api/v1/cast/commands', async (route) => {
    const command: CastCommandPayload = route.request().postDataJSON();
    commands.push(command);
    if (command.action === 'play_queue' && command.start_index === 1 && ++m2PlayCommands === 1) {
      await gateM2Ack;
    }
    await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
  });

  try {
    const { compact, m1Id, m2Id } = await setupTwoTrackMusicCast(page, commands);

    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    const queueRows = page.getByRole('complementary', { name: '播放队列' }).locator('li');
    await expect(queueRows.nth(0)).toHaveAttribute('aria-current', 'true');
    await queueRows.nth(1).getByRole('button').click();

    await expect.poll(() => m2PlayCommands).toBe(1);
    expect(commands[1]).toMatchObject({
      action: 'play_queue',
      track_ids: [m1Id, m2Id],
      start_index: 1,
      position_ms: 0,
    });
    await expect(compact).toContainText('晴天测试曲');

    await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('90');
    await page.waitForTimeout(80);
    expect(commands.some((c) => c.action === 'seek')).toBe(false);

    const m2AckResp = page.waitForResponse((res) => {
      if (!res.url().includes('/api/v1/cast/commands') || res.status() !== 200) return false;
      const payload = res.request().postDataJSON() as CastCommandPayload | null;
      return payload?.action === 'play_queue' && payload.start_index === 1;
    });
    releaseM2Ack();
    await m2AckResp;

    await expect(queueRows.nth(1)).toHaveAttribute('aria-current', 'true');
    await expect(queueRows.nth(1)).toContainText('夜晚测试曲');
    await expect(queueRows.nth(0)).not.toHaveAttribute('aria-current', 'true');
    await page.waitForTimeout(80);

    expect(commands.some((c) => c.action === 'seek')).toBe(false);
    expect(commands.map((c) => c.action)).toEqual(['play_queue', 'play_queue']);
  } finally {
    releaseM2Ack();
  }
});

test('R11 P1-01c 音乐队列裸 next 返回 502 失败后仍向原曲 M1 下发 seek', async ({ page }) => {
  const commands: CastCommandPayload[] = [];
  let releaseNextFail!: () => void;
  const gateNextFail = new Promise<void>((resolve) => {
    releaseNextFail = resolve;
  });
  let nextCommands = 0;

  await page.route('**/api/v1/cast/commands', async (route) => {
    const command: CastCommandPayload = route.request().postDataJSON();
    commands.push(command);
    if (command.action === 'next' && ++nextCommands === 1) {
      await gateNextFail;
      await route.fulfill({ status: 502, json: { detail: 'cast_command_failed' } }).catch(() => {});
      return;
    }
    await route.fulfill({ json: { ok: true, command_id: commands.length } }).catch(() => {});
  });

  try {
    const { compact } = await setupTwoTrackMusicCast(page, commands);

    await compact.getByRole('button', { name: '下一首', exact: true }).click();
    await expect.poll(() => nextCommands).toBe(1);

    await compact.getByRole('slider', { name: '播放进度', exact: true }).fill('90');
    await page.waitForTimeout(80);
    expect(commands.some((c) => c.action === 'seek')).toBe(false);

    releaseNextFail();
    await expect.poll(() => commands[2]).toMatchObject({ action: 'seek', position_ms: 90000 });
    expect(commands.map((c) => c.action)).toEqual(['play_queue', 'next', 'seek']);

    await compact.getByRole('button', { name: '播放队列', exact: true }).click();
    const queueRows = page.getByRole('complementary', { name: '播放队列' }).locator('li');
    await expect(queueRows.nth(0)).toHaveAttribute('aria-current', 'true');
    await expect(queueRows.nth(0)).toContainText('晴天测试曲');
  } finally {
    releaseNextFail();
  }
});

test('不支持定位的投放设备保留时间码文本，禁止文章跳转', async ({ page }, info) => {
  test.skip(process.env.WILDSTRING_TEST_PODCAST !== '1', '需要隔离播客夹具');
  const { deviceA, trigger, speaker, state } = await openCastFixture(page);
  deviceA.capabilities.can_seek = false;
  deviceA.capabilities.can_set_volume = false;
  deviceA.capabilities.can_mute = false;
  state.volume = null;
  const commands: CastCommandPayload[] = [];
  await page.route('**/api/v1/cast/commands', (route) => {
    commands.push(route.request().postDataJSON());
    return route.fulfill({ json: { ok: true, command_id: commands.length } });
  });
  await login(page);
  await podcastCatalog(page);
  await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
  await page.locator('.episode-play-btn').first().click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
  await trigger.click();
  await speaker.click();
  await expect.poll(() => commands[0]?.action).toBe('play_queue');
  await sendCastState(page, {
    ...state,
    state: 'playing',
    track_id: commands[0].track_ids![0],
    queue_index: 0,
    duration_ms: 25000,
    position_ms: 4000,
  });
  await expect(page.locator('.cast-volume-readout')).toHaveText('—');
  await expect(page.locator('.player .volume')).toContainText('—');
  await expect(
    page.locator('.player').getByRole('button', { name: '静音', exact: true }),
  ).toBeDisabled();
  await expect(page.locator('.player').getByRole('slider', { name: '设备音量' })).toBeDisabled();
  await expect(page.locator('[data-sonner-toast]')).toHaveCount(0);
  const volume = page
    .getByTestId('cast-output-popover')
    .getByRole('slider', { name: '设备音量', exact: true });
  await expect(volume).toBeDisabled();
  await volume.click({ force: true });
  await expect(page.getByText('当前设备不支持调节音量。')).toBeVisible();
  await page.keyboard.press('Escape');
  await captureThemes(page, page.locator('.player'), info, 'cast-restricted-volume');
  await page.getByRole('button', { name: '全屏播放', exact: true }).click();
  await expect(page.locator('.episode-notes-body')).toContainText('00:05');
  await expect(page.locator('.podcast-timecode')).toHaveCount(0);
  await expect(page.locator('.episode-content')).not.toContainText('当前设备不支持跳转');
  const tuner = page
    .locator('.fullscreen-controls')
    .getByRole('slider', { name: '播放进度', exact: true });
  await expect(tuner).toBeDisabled();
  await expect(tuner).toBeInViewport({ ratio: 1 });
  await tuner.press('ArrowRight');
  const seekHint = page.getByText('当前设备不支持跳转。');
  await expect(seekHint).toBeVisible();
  await tuner.click({ force: true });
  await expect(seekHint).toHaveCount(1);
  await expect(page.getByText('当前设备不支持调节音量。')).toHaveCount(0);
  await expect(page.locator('[data-sonner-toast]')).toHaveCount(1);
  expect(commands.map((command) => command.action)).toEqual(['play_queue']);
  await expect(page.locator('.episode-content')).not.toContainText('点击时间码跳转');
  await captureExperience(page, 'cast-no-seek', [1360, 900]);
});

test('全屏投放可以 Tab 进入设备列表，Escape 逐层关闭并归还焦点', async ({ page }) => {
  const { popover, local, speaker } = await openCastFixture(page);
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  const enter = page.getByRole('button', { name: '全屏播放', exact: true });
  await enter.click();
  const full = page.locator('.fullscreen-player');
  const output = full.getByTestId('fullscreen-cast-output');
  await output.press('Enter');
  await expect(popover.getByRole('button', { name: '关闭' })).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(local).toBeFocused();
  await page.keyboard.press('Tab');
  await page.keyboard.press('Tab');
  await expect(speaker).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(popover).toBeHidden();
  await expect(output).toBeFocused();
  await output.evaluate((el) => {
    el.addEventListener('keydown', (event) => event.preventDefault(), { once: true });
  });
  await page.keyboard.press('Escape');
  await expect(output).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(full).toBeHidden();
  await expect(enter).toBeFocused();
});

for (const podcast of [false, true]) {
  test(`全屏切换音箱与本机，保留${podcast ? '播客文章位置' : '音乐播放器'}`, async ({ page }) => {
    test.skip(podcast && process.env.WILDSTRING_TEST_PODCAST !== '1', '需要隔离播客夹具');
    const { speaker, local, state, popover } = await openCastFixture(page);
    const commands: CastCommandPayload[] = [];
    await page.route('**/api/v1/cast/commands', (route) => {
      commands.push(route.request().postDataJSON());
      return route.fulfill({ json: { ok: true, command_id: commands.length } });
    });
    await login(page);
    if (podcast) {
      await podcastCatalog(page);
      await page.locator('.podcast-card').filter({ hasText: '午后广播测试' }).click();
      await page.locator('.episode-play-btn').first().click();
    } else {
      await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    }
    await expect.poll(async () => (await audio(page)).paused).toBe(false);
    await page.getByRole('button', { name: '全屏播放', exact: true }).click();
    const full = page.locator('.fullscreen-player');
    const output = full.getByTestId('fullscreen-cast-output');
    const reader = full.locator('.episode-notes-reader');
    const jump = full.getByRole('button', { name: '回到当前段落' });
    const current = reader.locator('[aria-current="time"]');
    const scroll = () => reader.evaluate((el) => el.scrollTop);
    let top = 0;
    if (podcast) {
      await expect(full.getByText('顺着《午后广播测试》播放')).toBeVisible();
      await full.getByRole('slider', { name: '播放进度' }).fill('6');
      await expect(current).toContainText('[00:05]');
      await current.evaluate((el) => el.scrollIntoView({ block: 'center' }));
      if (process.env.WILDSTRING_EXPERIENCE_SHOTS) {
        await expect(page.locator('[data-sonner-toast]')).toHaveCount(0, { timeout: 8000 });
      }
      await expect(jump).toHaveCount(0);
      await captureExperience(page, 'podcast-highlight');
      await reader.evaluate((el) => (el.scrollTop = 920));
      await expect(jump).toBeVisible();
      top = await scroll();
      expect(top).toBeGreaterThan(0);
    }
    await output.press('Enter');
    await expect(popover.getByRole('button', { name: '关闭' })).toBeFocused();
    await expect(speaker).toBeVisible();
    await speaker.click();
    await expect.poll(() => commands[0]?.action).toBe('play_queue');
    await sendCastState(page, {
      ...state,
      state: 'paused',
      track_id: commands[0].track_ids![commands[0].start_index ?? 0],
      queue_index: 0,
      duration_ms: 25000,
      position_ms: 7000,
    });
    await expect(output).toContainText('合成音箱 A');
    if (podcast) {
      await expect.poll(scroll).toBe(top);
      await expect(jump).toBeVisible();
      await captureExperience(page, 'podcast-cast');
    }
    await page.keyboard.press('Escape');
    await expect(popover).toBeHidden();
    await expect(output).toBeFocused();
    if (podcast) await captureExperience(page, 'podcast-return');
    const localVolume = (await audio(page)).volume;
    await full.getByRole('button', { name: '静音', exact: true }).click();
    await expect.poll(() => commands.at(-1)).toMatchObject({ action: 'set_mute', muted: true });
    await full.getByRole('button', { name: '取消静音', exact: true }).click();
    await expect.poll(() => commands.at(-1)).toMatchObject({ action: 'set_mute', muted: false });
    expect((await audio(page)).volume).toBe(localVolume);
    await output.click();
    await local.click();
    await expect(output).toContainText('本机浏览器');
    await page.keyboard.press('Escape');
    await expect(full).toBeVisible();
    if (podcast) {
      await expect.poll(scroll).toBe(top);
      await jump.click();
      await expect(current).toBeInViewport();
      await expect(jump).toHaveCount(0);
    }
  });
}

test('有声书按章交接、定位、跳过隐藏章、系列连播和进度冲突', async ({ page }) => {
  const { node, deviceA, state, trigger, popover, speaker, local, compact } =
    await openCastFixture(page);
  const commands: CastCommandPayload[] = [];
  const saves: {
    chapter_index: number;
    chapter_position_ms: number;
    completed: boolean;
    playback_rate: number;
  }[] = [];
  const first = {
    id: 'rain_book_1',
    title: '海上夜航 · 第一卷',
    library_id: 'cast-books',
    metadata_version: 1,
    series_name: '海上夜航',
    series_index: 1,
    narrators: ['林晓'],
    has_ebook: false,
    has_audiobook: true,
    audiobook_summary: { chapter_count: 3, total_duration_ms: 180000 },
  };
  const second = { ...first, id: 'rain_book_2', title: '海上夜航 · 第二卷', series_index: 2 };
  const chapters = ['雨夜来信', '片花', '长街回声'].map((title, index) => ({
    chapter_index: index,
    title,
    duration_ms: 60000,
    file_index: 0,
    start_file_ms: 2000,
    end_file_ms: 62000,
    start_book_ms: 60000 * index,
    hidden: index === 1,
  }));
  await page.route('**/api/v1/book-libraries', (route) =>
    route.fulfill({ json: { items: [{ id: first.library_id, name: '听书' }] } }),
  );
  await page.route('**/api/v1/books?*', (route) =>
    route.fulfill({ json: { items: [first, second], total: 2, has_more: false } }),
  );
  await page.route('**/api/v1/books/' + first.id, (route) => route.fulfill({ json: first }));
  await page.route('**/api/v1/books/*/audiobook', (route) =>
    route.fulfill({ json: { chapters, files: [], total_duration_ms: 180000 } }),
  );
  await page.route('**/api/v1/books/*/audiobook/files/*/stream', (route) =>
    route.fulfill({
      path: path.resolve(import.meta.dirname, '../../../tests/fixtures/audio/playback.mp3'),
      contentType: 'audio/mpeg',
      headers: { 'Accept-Ranges': 'bytes' },
    }),
  );
  let conflict = false;
  await page.route('**/api/v1/books/*/listening-progress', (route) => {
    if (route.request().method() === 'GET') return route.fulfill({ json: { version: 0 } });
    const save = route.request().postDataJSON();
    saves.push(save);
    return conflict
      ? route.fulfill({ status: 409, json: { detail: { code: 'book_progress_conflict' } } })
      : route.fulfill({ json: { ...save, version: saves.length, updated_at: 1 } });
  });
  await page.route('**/api/v1/cast/commands', (route) => {
    const command = route.request().postDataJSON() as CastCommandPayload;
    commands.push(command);
    return route.fulfill({ json: { ok: true, command_id: commands.length } });
  });
  const report = (
    id: string,
    index: number,
    position_ms: number,
    status: CastPlaybackState['state'],
    ended = false,
  ) =>
    sendCastState(page, {
      ...state,
      track_id: `book_ch_${id}_${index}`,
      position_ms,
      duration_ms: 60000,
      state: status,
      stop_reason: ended ? 'ended' : null,
    });
  await page.clock.install();
  await login(page);
  await section(page, '书架');
  await page
    .locator('.bookshelf-grid')
    .getByRole('button', { name: /海上夜航 · 第一卷/ })
    .click();
  await page.getByRole('button', { name: '收听', exact: true }).click();
  const media = page.locator('audio[src*="/audiobook/files/"]');
  const progress = compact.getByRole('slider', { name: '播放进度' });
  const play = compact.getByRole('button', { name: '播放', exact: true });
  const pause = compact.getByRole('button', { name: '暂停', exact: true });
  await pause.click();
  await chooseOption(compact.getByRole('combobox', { name: '播放倍速' }), '1.5');
  await progress.fill('3.5');
  await expect
    .poll(() => media.evaluate((el: HTMLAudioElement) => el.currentTime))
    .toBeCloseTo(5.5);
  await trigger.click();
  await speaker.click();
  await expect
    .poll(() => commands[0])
    .toMatchObject({
      action: 'play_queue',
      track_ids: [`book_ch_${first.id}_0`],
      start_index: 0,
      position_ms: 3500,
    });
  await expect.poll(() => commands[1]?.action).toBe('pause');
  await expect(play).toBeVisible();
  await expect(media).toHaveCount(0);
  await page.keyboard.press('Escape');
  await expect(popover).not.toBeVisible();
  await report(first.id, 0, 22000, 'playing');
  await expect(progress).toHaveValue('22');
  await compact.getByRole('button', { name: /后退15秒/ }).click();
  await expect.poll(() => commands.at(-1)).toMatchObject({ action: 'seek', position_ms: 7000 });
  await report(first.id, 0, 7000, 'playing');
  await compact.getByRole('button', { name: /前进30秒/ }).click();
  await expect.poll(() => commands.at(-1)).toMatchObject({ action: 'seek', position_ms: 37000 });
  await pause.click();
  await expect.poll(() => commands.at(-1)?.action).toBe('pause');
  await expect(play).toBeVisible();
  await progress.fill('4');
  await expect.poll(() => commands.at(-1)).toMatchObject({ action: 'seek', position_ms: 4000 });
  await expect
    .poll(() => saves.at(-1))
    .toMatchObject({ chapter_index: 0, chapter_position_ms: 4000, playback_rate: 1 });
  const speed = compact.getByRole('button', { name: /播放倍速 1×/ });
  await speed.click();
  await expect(page.getByText('投放时仅支持 1×，切回本机可调速。')).toBeVisible();
  if (SHOTS_DIR) {
    for (const width of [1360, 980]) {
      await page.setViewportSize({ width, height: 900 });
      for (const theme of ['light', 'dark'] as const) {
        await setTheme(page, theme);
        await page.screenshot({
          path: `${SHOTS_DIR}/book-cast-${width}-${theme}.png`,
          animations: 'disabled',
        });
      }
    }
    await page.setViewportSize({ width: 1360, height: 900 });
  }
  await play.click();
  await expect.poll(() => commands.at(-1)?.action).toBe('resume');
  await expect(pause).toBeVisible();
  await compact.getByRole('button', { name: '睡眠定时设置' }).click();
  await chooseOption(compact.getByRole('combobox', { name: '睡眠定时', exact: true }), '15');
  await page.clock.fastForward(901000);
  await expect.poll(() => commands.at(-1)?.action).toBe('pause');
  await report(first.id, 0, 4000, 'paused');
  await expect(play).toBeVisible();
  await trigger.click();
  await local.click();
  await expect.poll(() => commands.at(-1)?.action).toBe('stop');
  await expect
    .poll(() =>
      media.evaluate((el: HTMLAudioElement) => [el.currentTime, el.playbackRate, el.paused]),
    )
    .toEqual([6, 1.5, true]);
  await play.click();
  await trigger.click();
  await speaker.click();
  await page.keyboard.press('Escape');
  await expect(speed).toBeVisible();
  await expect(pause).toBeVisible();
  deviceA.capabilities.can_seek = false;
  await page.evaluate(
    ({ node, device, state }) =>
      window.dispatchEvent(
        new CustomEvent('test-sse-devices', {
          detail: {
            nodes: [node],
            devices: [device],
            states: { [device.target_id]: state },
          },
        }),
      ),
    {
      node,
      device: deviceA,
      state: { ...state, track_id: `book_ch_${first.id}_0`, state: 'playing' },
    },
  );
  await expect(progress).toBeDisabled();
  await progress.click({ force: true });
  await expect(page.getByText('当前设备不支持跳转。')).toBeVisible();
  await expect(compact.getByRole('button', { name: /后退15秒/ })).toBeDisabled();
  await report(first.id, 0, 60000, 'stopped');
  await expect(play).toBeVisible();
  expect(commands.at(-1)?.track_ids).toEqual([`book_ch_${first.id}_0`]);
  await report(first.id, 0, 60000, 'stopped', true);
  await expect.poll(() => commands.at(-1)?.track_ids).toEqual([`book_ch_${first.id}_2`]);
  await expect(compact).toContainText('长街回声');
  await report(first.id, 0, 60000, 'stopped', true);
  await report(first.id, 2, 60000, 'stopped', true);
  await expect.poll(() => commands.at(-1)?.track_ids).toEqual([`book_ch_${second.id}_0`]);
  expect(saves).toContainEqual(
    expect.objectContaining({ chapter_index: 2, chapter_position_ms: 60000, completed: true }),
  );
  await compact.getByRole('button', { name: '下一章' }).click();
  await expect.poll(() => commands.at(-1)?.track_ids).toEqual([`book_ch_${second.id}_2`]);
  conflict = true;
  await report(second.id, 2, 8000, 'paused');
  await expect(compact.getByRole('alert')).toContainText('另一台设备更新了进度');
  const count = saves.length;
  await report(second.id, 2, 60000, 'stopped', true);
  await expect(progress).toHaveValue('60');
  expect(saves).toHaveLength(count);
  await play.click();
  await expect(pause).toBeVisible();
  await section(page, '歌曲');
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect(compact).not.toHaveClass(/book-player-bar/);
  await expect.poll(() => commands.at(-1)?.track_ids?.[0]).toMatch(/^(?!book_ch_).+/);
  expect(
    commands.filter((command) => command.track_ids?.[0] === `book_ch_${first.id}_2`),
  ).toHaveLength(1);
});

test('投屏期间支持全局音量快捷键和静音，能力受限时提示', async ({ page }) => {
  const { node, deviceA, trigger, speaker, state } = await openCastFixture(page);
  const commands: CastCommandPayload[] = [];
  await page.route('**/api/v1/cast/commands', (route) => {
    const cmd = route.request().postDataJSON() as CastCommandPayload;
    commands.push(cmd);
    if (cmd.action === 'set_volume' && typeof cmd.volume === 'number') state.volume = cmd.volume;
    if (cmd.action === 'set_mute' && typeof cmd.muted === 'boolean') state.muted = cmd.muted;
    return route.fulfill({ json: { ok: true, command_id: commands.length } });
  });
  await login(page);
  await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
  await expect.poll(async () => (await audio(page)).paused).toBe(false);

  await trigger.click();
  await speaker.click();
  await expect.poll(() => commands.some((c) => c.action === 'play_queue')).toBe(true);
  await expect(page.getByTestId('cast-active-chip')).toBeVisible();
  const trackId = commands.find((c) => c.action === 'play_queue')!.track_ids![0];
  state.track_id = trackId;
  state.queue_index = 0;
  state.position_ms = 1000;
  state.state = 'playing';
  await page.keyboard.press('Escape');
  await sendCastState(page, { ...state, volume: 62, muted: false });
  await expect(page.locator('.player .volume')).toContainText('62%');

  await page.evaluate(() => (document.activeElement as HTMLElement | null)?.blur());
  await page.keyboard.press('Shift+ArrowUp');
  await expect
    .poll(() => commands.filter((c) => c.action === 'set_volume').at(-1)?.volume)
    .toBe(67);
  await page.keyboard.press('Alt+ArrowDown');
  await expect
    .poll(() => commands.filter((c) => c.action === 'set_volume').at(-1)?.volume)
    .toBe(66);
  await page.keyboard.press('m');
  await expect.poll(() => commands.filter((c) => c.action === 'set_mute').at(-1)?.muted).toBe(true);
  await expect(
    page.locator('.player').getByRole('button', { name: '取消静音', exact: true }),
  ).toBeVisible();

  state.volume = null;
  state.muted = null;
  deviceA.capabilities.can_set_volume = false;
  deviceA.capabilities.can_mute = false;
  await page.evaluate(
    ({ node, device, state }) =>
      window.dispatchEvent(
        new CustomEvent('test-sse-devices', {
          detail: {
            nodes: [node],
            devices: [device],
            states: { [device.target_id]: state },
          },
        }),
      ),
    { node, device: deviceA, state: { ...state } },
  );
  await sendCastState(page, { ...state });
  await expect(page.locator('.player .volume')).toContainText('—');
  const countBeforeRestricted = commands.length;
  await page.keyboard.press('Shift+ArrowUp');
  await expect(page.getByText('当前设备不支持调节音量。')).toBeVisible();
  await page.keyboard.press('m');
  await expect(page.getByText('当前设备不支持静音。')).toBeVisible();
  expect(commands).toHaveLength(countBeforeRestricted);
});
