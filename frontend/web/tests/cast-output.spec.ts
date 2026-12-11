import { spawn, type ChildProcess } from 'node:child_process';
import path from 'node:path';
import { expect, type Page } from '@playwright/test';
import { leaveSettings, login, personalSettings, test } from './helpers';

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
                        state["state"] = "playing"
                        state["track_id"] = track.get("track_id")
                        state["position_ms"] = int(msg.get("position_ms") or 6000)
                        state["duration_ms"] = int(track.get("duration_ms") or 210000)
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
  const pythonBin = path.resolve(process.cwd(), '../../backend/.venv/bin/python');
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

test('投放节点配对、SSE 实时发现、输出切换与远程音量控制', async ({ page }, testInfo) => {
  test.skip(testInfo.project.name !== 'desktop', 'Runs in desktop browser project');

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
    });
  }

  await leaveSettings(page);
  await expect(page.getByRole('table', { name: '歌曲列表' })).toBeVisible();
  await expect(page.getByTestId('cast-output-trigger')).toHaveCount(0);

  // Start playing a real track first so PlayerBar has active media before switching output.
  await page.getByRole('button', { name: '播放全部', exact: true }).click();
  await expect(page.getByRole('button', { name: '暂停', exact: true })).toBeVisible();

  const origin = new URL(page.url());
  const wsProto = origin.protocol === 'https:' ? 'wss:' : 'ws:';
  const wsUrl = `${wsProto}//${origin.host}/api/cast/ws`;
  const mockNode = startMockCastNode(wsUrl, token);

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
    await progress.click({ position: { x: bounds.width / 4, y: bounds.height / 2 } });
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

    if (SHOTS_DIR) {
      for (const [kind, width, height] of [
        ['desktop', 1360, 900],
        ['mobile', 390, 844],
      ] as const) {
        await page.setViewportSize({ width, height });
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

    await edifier.click();
    await expect(edifier).toHaveAttribute('aria-pressed', 'true');
    await expect
      .poll(() => mockNode.commands.slice(handoffStart).map((c) => [c.action, c.device_id]))
      .toEqual([
        ['stop', 'dlna:xiaoai-7972'],
        ['play_queue', 'airplay2:edifier-s260'],
      ]);
    const local = popover.getByRole('button', { name: /本机浏览器/ });
    await local.click();
    await expect(local).toHaveAttribute('aria-pressed', 'true');
    expect(mockNode.commands.at(-1)).toMatchObject({
      action: 'stop',
      device_id: 'airplay2:edifier-s260',
    });
    await page.keyboard.press('Escape');

    const settingsAgain = await personalSettings(page, 'playback');
    const rowOnline = settingsAgain.getByTestId(`cast-node-row-${nodeName}`);
    await expect(rowOnline).toContainText('在线');
    await expect(rowOnline).toContainText('192.168.21.1');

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
  }
});
