import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api, ApiError, type Track } from './api';
import { subscribeAccountEvents, type AccountEventStatus } from './event-stream';
import i18n from './i18n';
import { playbackPosition } from './playback-state';
import type { Player } from './player';

export type CastProtocol = 'dlna' | 'airplay2';

export interface CastCapabilities {
  can_seek: boolean;
  can_pause: boolean;
  can_set_volume: boolean;
  can_mute: boolean;
  can_next_uri: boolean;
  codecs: string[];
}

export interface CastNode {
  id: string;
  name: string;
  token_prefix: string;
  online: boolean;
  lan_ip: string;
  version: string;
  protocols: string[];
  capabilities: string[];
  created_at: string;
  last_seen_at: string | null;
}

export interface CastDevice {
  target_id: string;
  node_id: string;
  node_name: string;
  id: string;
  protocol: CastProtocol;
  name: string;
  manufacturer: string;
  model: string;
  host: string;
  port: number;
  capabilities: CastCapabilities;
}

export interface CastPlaybackState {
  node_id: string;
  device_id: string;
  target_id: string;
  state: 'playing' | 'paused' | 'buffering' | 'stopped' | 'error';
  track_id: string | null;
  position_ms: number;
  duration_ms: number | null;
  volume: number | null;
  muted: boolean | null;
  error: string | null;
  updated_at?: string;
}

export interface CastSnapshot {
  nodes: CastNode[];
  devices: CastDevice[];
  states: Record<string, CastPlaybackState>;
}

export interface CastCommandPayload {
  node_id: string;
  device_id: string;
  action:
    | 'play_queue'
    | 'seek'
    | 'pause'
    | 'resume'
    | 'next'
    | 'previous'
    | 'set_volume'
    | 'set_mute'
    | 'stop'
    | 'refresh_devices';
  track_ids?: string[];
  start_index?: number;
  position_ms?: number;
  volume?: number;
  muted?: boolean;
}

const EMPTY_SNAPSHOT: CastSnapshot = {
  nodes: [],
  devices: [],
  states: {},
};

export async function listCastNodes(): Promise<CastNode[]> {
  const res = await api<{ items: CastNode[] }>('/cast/nodes');
  return res.items;
}

export async function createCastNode(name: string): Promise<{ node: CastNode; token: string }> {
  return api<{ node: CastNode; token: string }>('/cast/nodes', {
    method: 'POST',
    body: JSON.stringify({ name }),
  });
}

export async function revokeCastNode(nodeId: string): Promise<void> {
  await api<void>(`/cast/nodes/${encodeURIComponent(nodeId)}`, { method: 'DELETE' });
}

export async function getCastSnapshot(signal?: AbortSignal): Promise<CastSnapshot> {
  return api<CastSnapshot>('/cast/devices', { signal });
}

export async function sendCastCommand(
  body: CastCommandPayload,
): Promise<{ ok: boolean; command_id: number }> {
  return api<{ ok: boolean; command_id: number }>('/cast/commands', {
    method: 'POST',
    body: JSON.stringify(body),
  });
}

function availableDevice(snapshot: CastSnapshot, targetId: string | null) {
  const device = snapshot.devices.find((item) => item.target_id === targetId);
  return device && snapshot.nodes.some((node) => node.id === device.node_id && node.online)
    ? device
    : null;
}

function positionSeconds(state: CastPlaybackState, playing: boolean) {
  const updated = state.updated_at ? Date.parse(state.updated_at) : Number.NaN;
  const elapsed = playing && Number.isFinite(updated) ? Math.max(0, Date.now() - updated) : 0;
  return Math.min(state.position_ms + elapsed, state.duration_ms || Infinity) / 1000;
}

function getCastTrack(trackId: string, signal?: AbortSignal) {
  return api<Track>(`/tracks/${encodeURIComponent(trackId)}`, {
    signal,
    headers: { 'X-Wildstring-Library': 'all' },
  });
}

export function useCast(userId: string, player: Player) {
  const [snapshot, setSnapshot] = useState<CastSnapshot>(EMPTY_SNAPSHOT);
  const [activeTargetId, setActiveTargetId] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [connectionStatus, setConnectionStatus] = useState<AccountEventStatus>('connecting');
  const [loaded, setLoaded] = useState(false);
  const [resolvedTrack, setResolvedTrack] = useState<Track | null>(null);

  const playerRef = useRef(player);
  playerRef.current = player;

  const activeTargetRef = useRef<string | null>(activeTargetId);
  activeTargetRef.current = activeTargetId;

  const activeDeviceRef = useRef<CastDevice | null>(null);
  const activePlaybackRef = useRef<CastPlaybackState | null>(null);
  const forwardedQueue = useRef<Track[]>([]);
  const handingOff = useRef(false);
  const position = useMemo(() => playbackPosition(0), []);

  const snapshotRef = useRef<CastSnapshot>(snapshot);
  snapshotRef.current = snapshot;

  const lastForwardRef = useRef('');

  const applySnapshot = useCallback((next: CastSnapshot) => {
    snapshotRef.current = next;
    setSnapshot(next);
    setLoaded(true);
    const activeId = activeTargetRef.current;
    if (activeId) {
      activePlaybackRef.current = next.states[activeId] ?? activePlaybackRef.current;
      const offlineMsg = i18n.t('cast.deviceOffline');
      if (!availableDevice(next, activeId)) {
        setError(offlineMsg);
      } else {
        setError((prev) => (prev === offlineMsg ? '' : prev));
      }
    }
  }, []);

  const refresh = useCallback(
    async (silent = false) => {
      try {
        const next = await getCastSnapshot();
        applySnapshot(next);
        if (!silent) {
          setError('');
        }
      } catch (reason) {
        if (!silent) {
          setError(reason instanceof Error ? reason.message : i18n.t('cast.commandFailed'));
        }
      }
    },
    [applySnapshot],
  );

  useEffect(() => {
    activeDeviceRef.current = null;
    activePlaybackRef.current = null;
    forwardedQueue.current = [];
    activeTargetRef.current = null;
    setActiveTargetId(null);
    setError('');
    setSnapshot(EMPTY_SNAPSHOT);
    setLoaded(false);
    if (!userId) return;

    let cancelled = false;
    let request: AbortController | null = null;
    const loadSnapshot = () => {
      request?.abort();
      const controller = new AbortController();
      request = controller;
      void getCastSnapshot(controller.signal)
        .then((next) => {
          if (!controller.signal.aborted) applySnapshot(next);
        })
        .catch(() => {})
        .finally(() => {
          if (!controller.signal.aborted) setLoaded(true);
        });
    };

    loadSnapshot();
    const unsubscribe = subscribeAccountEvents(userId, {
      onCastDevices: (next) => {
        if (!cancelled) applySnapshot(next);
      },
      onCastState: (state) => {
        if (cancelled) return;
        setSnapshot((prev) => ({
          ...prev,
          states: { ...prev.states, [state.target_id]: state },
        }));
        if (state.target_id === activeTargetRef.current) {
          activePlaybackRef.current = state;
          if (state.error) setError(state.error);
        }
      },
      onStatusChange: (status) => {
        if (!cancelled) setConnectionStatus(status);
      },
      onOpen: loadSnapshot,
    });

    return () => {
      cancelled = true;
      request?.abort();
      unsubscribe();
    };
  }, [userId, applySnapshot]);

  const activeDevice = useMemo(
    () => availableDevice(snapshot, activeTargetId),
    [snapshot, activeTargetId],
  );

  const activeState = activeTargetId
    ? (snapshot.states[activeTargetId] ?? activePlaybackRef.current)
    : null;
  const trackId = activeState?.track_id;
  const activeTrack =
    player.queue.find((track) => track.id === trackId) ??
    forwardedQueue.current.find((track) => track.id === trackId) ??
    (resolvedTrack?.id === trackId ? resolvedTrack : null);
  useEffect(() => {
    if (!trackId || activeTrack) return;
    const controller = new AbortController();
    void getCastTrack(trackId, controller.signal)
      .then((track) => {
        if (!controller.signal.aborted) setResolvedTrack(track);
      })
      .catch(() => {});
    return () => controller.abort();
  }, [trackId, activeTrack]);
  const playing = !!activeDevice && activeState?.state === 'playing';
  const duration = (activeState?.duration_ms || activeTrack?.duration_ms || 0) / 1000;
  useEffect(() => {
    const update = () => position.set(activeState ? positionSeconds(activeState, playing) : 0);
    update();
    if (!playing) return;
    const timer = window.setInterval(update, 1000);
    return () => window.clearInterval(timer);
  }, [activeState, playing, position]);

  const hasOnlineNodes = useMemo(
    () => snapshot.nodes.some((node) => node.online),
    [snapshot.nodes],
  );

  const dispatchFor = useCallback(async (body: CastCommandPayload) => {
    setBusy(true);
    setError('');
    try {
      await sendCastCommand(body);
      return true;
    } catch (reason) {
      if (
        body.action === 'stop' &&
        reason instanceof ApiError &&
        (reason.code === 'cast_node_not_found' ||
          reason.code === 'cast_device_not_found' ||
          reason.code === 'cast_node_offline' ||
          reason.code === 'cast_node_disconnected')
      ) {
        return true;
      }
      setError(reason instanceof Error ? reason.message : i18n.t('cast.commandFailed'));
      return false;
    } finally {
      setBusy(false);
    }
  }, []);

  const playQueueOnDevice = useCallback(
    async (device: CastDevice, tracks: Track[], startIndex: number, positionMs: number) => {
      const musicTracks = tracks.filter((item) => !item.podcast_id);
      if (!musicTracks.length) return;
      const clampedIndex = Math.max(0, Math.min(startIndex, musicTracks.length - 1));
      if (
        await dispatchFor({
          node_id: device.node_id,
          device_id: device.id,
          action: 'play_queue',
          track_ids: musicTracks.map((item) => item.id),
          start_index: clampedIndex,
          position_ms: Math.max(0, Math.round(positionMs)),
        })
      ) {
        forwardedQueue.current = musicTracks;
      }
    },
    [dispatchFor],
  );

  const selectOutput = useCallback(
    async (device: CastDevice | null) => {
      const previous = activeDeviceRef.current;
      if (handingOff.current || previous?.target_id === device?.target_id) return;
      handingOff.current = true;
      try {
        const curPlayer = playerRef.current;
        const previousAvailable =
          previous && availableDevice(snapshotRef.current, previous.target_id);
        const remote = previous ? activePlaybackRef.current : null;
        const remoteId = remote?.track_id;
        const remoteSeconds = remote
          ? positionSeconds(remote, !!previousAvailable && remote.state === 'playing')
          : 0;
        let queue = curPlayer.queue;
        let remoteIndex = queue.findIndex((track) => track.id === remoteId);
        if (remoteId && remoteIndex < 0) {
          queue = forwardedQueue.current;
          remoteIndex = queue.findIndex((track) => track.id === remoteId);
          if (remoteIndex < 0) {
            const track =
              resolvedTrack?.id === remoteId
                ? resolvedTrack
                : await getCastTrack(remoteId).catch(() => null);
            if (track) {
              queue = [track];
              remoteIndex = 0;
            }
          }
        }
        const track = remoteIndex >= 0 ? queue[remoteIndex] : curPlayer.current;
        const seconds = remoteIndex >= 0 ? remoteSeconds : curPlayer.position.read();
        if (
          previousAvailable &&
          !(await dispatchFor({
            node_id: previousAvailable.node_id,
            device_id: previousAvailable.id,
            action: 'stop',
          }))
        )
          return;

        activeDeviceRef.current = device;
        activePlaybackRef.current = null;
        forwardedQueue.current = [];
        activeTargetRef.current = device?.target_id ?? null;
        lastForwardRef.current = '';
        setActiveTargetId(activeTargetRef.current);
        setError('');
        if (!device) {
          if (remoteIndex >= 0 && !curPlayer.current?.podcast_id) {
            curPlayer.start(queue, remoteIndex, seconds, false);
          }
          return;
        }

        curPlayer.pause();
        if (track && !track.podcast_id) {
          lastForwardRef.current = `${device.target_id}:${track.id}`;
          const musicTracks = (remoteIndex >= 0 ? queue : curPlayer.queue).filter(
            (item) => !item.podcast_id,
          );
          const targetIdx = musicTracks.findIndex((item) => item.id === track.id);
          await playQueueOnDevice(
            device,
            musicTracks.length ? musicTracks : [track],
            targetIdx >= 0 ? targetIdx : 0,
            seconds * 1000,
          );
        }
      } finally {
        handingOff.current = false;
      }
    },
    [dispatchFor, playQueueOnDevice, resolvedTrack],
  );

  useEffect(() => {
    if (
      handingOff.current ||
      !activeDevice ||
      !player.playing ||
      !player.current ||
      player.current.podcast_id
    )
      return;
    playerRef.current.pause();
    const key = `${activeDevice.target_id}:${player.current.id}`;
    if (lastForwardRef.current === key) return;
    lastForwardRef.current = key;
    const musicTracks = player.queue.filter((item) => !item.podcast_id);
    const idx = musicTracks.findIndex((item) => item.id === player.current?.id);
    void playQueueOnDevice(
      activeDevice,
      musicTracks.length ? musicTracks : [player.current],
      idx >= 0 ? idx : 0,
      0,
    );
  }, [activeDevice, player.playing, player.current, player.queue, playQueueOnDevice]);

  const toggleRemote = useCallback(async () => {
    if (handingOff.current) return;
    if (!activeDevice) {
      setError(i18n.t('cast.deviceOffline'));
      return;
    }
    const state = activeState?.state;
    if (state === 'playing' || state === 'buffering') {
      await dispatchFor({
        node_id: activeDevice.node_id,
        device_id: activeDevice.id,
        action: 'pause',
      });
      return;
    }
    if (state === 'paused') {
      await dispatchFor({
        node_id: activeDevice.node_id,
        device_id: activeDevice.id,
        action: 'resume',
      });
      return;
    }
    const curPlayer = playerRef.current;
    if (curPlayer.current && !curPlayer.current.podcast_id) {
      const musicTracks = curPlayer.queue.filter((item) => !item.podcast_id);
      const idx = musicTracks.findIndex((item) => item.id === curPlayer.current?.id);
      await playQueueOnDevice(
        activeDevice,
        musicTracks.length ? musicTracks : [curPlayer.current],
        idx >= 0 ? idx : 0,
        curPlayer.position.read() * 1000,
      );
    }
  }, [activeDevice, activeState?.state, dispatchFor, playQueueOnDevice]);

  const seekRemote = useCallback(
    async (seconds: number) => {
      if (!activeDevice?.capabilities.can_seek) return;
      await dispatchFor({
        node_id: activeDevice.node_id,
        device_id: activeDevice.id,
        action: 'seek',
        position_ms: Math.max(0, Math.round(seconds * 1000)),
      });
    },
    [activeDevice, dispatchFor],
  );

  const stepRemote = useCallback(
    async (delta: -1 | 1) => {
      if (!activeDevice) return;
      await dispatchFor({
        node_id: activeDevice.node_id,
        device_id: activeDevice.id,
        action: delta > 0 ? 'next' : 'previous',
      });
    },
    [activeDevice, dispatchFor],
  );

  const setRemoteVolume = useCallback(
    async (volumePct: number) => {
      if (!activeDevice) return;
      const clamped = Math.max(0, Math.min(100, Math.round(volumePct)));
      setSnapshot((prev) => {
        const existing = prev.states[activeDevice.target_id];
        return {
          ...prev,
          states: {
            ...prev.states,
            [activeDevice.target_id]: existing
              ? { ...existing, volume: clamped }
              : {
                  node_id: activeDevice.node_id,
                  device_id: activeDevice.id,
                  target_id: activeDevice.target_id,
                  state: 'stopped',
                  track_id: null,
                  position_ms: 0,
                  duration_ms: null,
                  volume: clamped,
                  muted: false,
                  error: null,
                },
          },
        };
      });
      await dispatchFor({
        node_id: activeDevice.node_id,
        device_id: activeDevice.id,
        action: 'set_volume',
        volume: clamped,
      });
    },
    [activeDevice, dispatchFor],
  );

  const setRemoteMute = useCallback(
    async (muted: boolean) => {
      if (!activeDevice) return;
      setSnapshot((prev) => {
        const existing = prev.states[activeDevice.target_id];
        return {
          ...prev,
          states: {
            ...prev.states,
            [activeDevice.target_id]: existing
              ? { ...existing, muted }
              : {
                  node_id: activeDevice.node_id,
                  device_id: activeDevice.id,
                  target_id: activeDevice.target_id,
                  state: 'stopped',
                  track_id: null,
                  position_ms: 0,
                  duration_ms: null,
                  volume: 25,
                  muted,
                  error: null,
                },
          },
        };
      });
      await dispatchFor({
        node_id: activeDevice.node_id,
        device_id: activeDevice.id,
        action: 'set_mute',
        muted,
      });
    },
    [activeDevice, dispatchFor],
  );

  const refreshNodeDevices = useCallback(
    async (nodeId: string) => {
      await dispatchFor({
        node_id: nodeId,
        device_id: '*',
        action: 'refresh_devices',
      });
      await refresh(true);
    },
    [dispatchFor, refresh],
  );

  return {
    snapshot,
    loaded,
    nodes: snapshot.nodes,
    devices: snapshot.devices,
    states: snapshot.states,
    hasOnlineNodes,
    activeTargetId,
    activeDevice,
    activeState,
    activeTrack,
    playing,
    position,
    duration,
    busy,
    error,
    connectionStatus,
    clearError: () => setError(''),
    refresh,
    selectLocal: () => selectOutput(null),
    selectDevice: selectOutput,
    playQueueOnDevice,
    toggleRemote,
    seekRemote,
    stepRemote,
    setRemoteVolume,
    setRemoteMute,
    refreshNodeDevices,
  };
}

export type CastController = ReturnType<typeof useCast>;
