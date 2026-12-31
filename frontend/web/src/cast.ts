import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  api,
  ApiError,
  localizedErrorCodeMessage,
  trackUnavailableReason,
  type Track,
} from './api';
import { subscribeAccountEvents, type AccountEventStatus } from './event-stream';
import i18n from './i18n';
import { playbackPosition } from './playback-state';
import type { AutoAdvanceResolution, Player, PodcastStartIntent } from './player';
import { episodeId } from './podcast-progress';
import { readPodcastTrack } from './podcast-remote';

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
  stop_reason?: 'ended' | null;
  queue_index?: number | null;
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

const INITIAL_SEEK_WARNINGS = ['dlna_initial_seek_failed', 'dlna_initial_seek_timeout'] as const;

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
  try {
    return await api<CastSnapshot>('/cast/devices', { signal });
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) return EMPTY_SNAPSHOT;
    throw error;
  }
}

export async function sendCastCommand(
  body: CastCommandPayload,
): Promise<{ ok: boolean; command_id: number }> {
  return api<{ ok: boolean; command_id: number }>('/cast/commands', {
    method: 'POST',
    body: JSON.stringify(body),
  });
}

function withOptimisticAudio(
  snapshot: CastSnapshot,
  device: CastDevice,
  change: { volume: number } | { muted: boolean },
): CastSnapshot {
  const current = snapshot.states[device.target_id] ?? {
    node_id: device.node_id,
    device_id: device.id,
    target_id: device.target_id,
    state: 'stopped',
    track_id: null,
    position_ms: 0,
    duration_ms: null,
    volume: 25,
    muted: false,
    error: null,
  };
  return {
    ...snapshot,
    states: { ...snapshot.states, [device.target_id]: { ...current, ...change } },
  };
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

async function getCastTrack(trackId: string, signal?: AbortSignal): Promise<Track> {
  const epId = episodeId(trackId);
  if (epId) return readPodcastTrack(epId, signal);
  return api<Track>(`/tracks/${encodeURIComponent(trackId)}`, {
    signal,
  });
}

const CAST_QUEUE_LIMIT = 500;
type QueueCursor = {
  tracks: Track[];
  index: number;
  entryIds?: number[];
  windowStart?: number;
};
type Handoff = QueueCursor & { positionMs: number };
type UncommittedCastPlayback = {
  targetId: string;
  dispatchEpoch: number;
  pauseBefore: number;
  finalize: () => Promise<boolean>;
};

function castQueue(queueEntries: Player['queueEntries'], index: number): QueueCursor {
  return {
    tracks: queueEntries.map((item) => item.track),
    index,
    entryIds: queueEntries.map((item) => item.id),
  };
}

function deriveLiveQueue(
  sent: QueueCursor | null,
  playerEntries: Player['queueEntries'],
  playerIndex: number,
): QueueCursor | null {
  if (!sent) return null;
  if (!sent.entryIds) return sent;
  const activeTrack = sent.tracks[sent.index];
  if (!playerEntries.length) {
    return activeTrack ? { tracks: [activeTrack], index: 0 } : null;
  }
  const activeEntryId = sent.entryIds[sent.index];
  let liveIndex =
    activeEntryId === undefined ? -1 : playerEntries.findIndex((item) => item.id === activeEntryId);
  if (liveIndex < 0 && activeTrack) {
    if (playerEntries[playerIndex]?.track.id === activeTrack.id) liveIndex = playerIndex;
    else liveIndex = playerEntries.findIndex((item) => item.track.id === activeTrack.id);
  }
  if (liveIndex < 0) return activeTrack ? { tracks: [activeTrack], index: 0 } : sent;
  return {
    ...castQueue(playerEntries, liveIndex),
    windowStart: sent.windowStart,
  };
}

function remoteQueueIndex(queue: QueueCursor, state: CastPlaybackState) {
  const id = state.track_id;
  if (state.queue_index != null) {
    const index = (queue.windowStart ?? 0) + state.queue_index;
    if (queue.tracks[index]?.id === id) return index;
  }
  if (queue.tracks[queue.index]?.id === id) return queue.index;
  const next = queue.tracks.findIndex((track, index) => index > queue.index && track.id === id);
  return next >= 0 ? next : queue.tracks.map((track) => track.id).lastIndexOf(id ?? '');
}

function matchesCommitted(
  reported: CastPlaybackState | undefined,
  expected: Pick<CastPlaybackState, 'track_id' | 'queue_index'>,
  requirePlaying: boolean,
) {
  return (
    reported?.track_id === expected.track_id &&
    (reported.queue_index == null || reported.queue_index === expected.queue_index) &&
    (!requirePlaying || reported.state === 'playing' || reported.state === 'buffering')
  );
}

function hasPlaybackChangeFrom(reported: CastPlaybackState, before: CastPlaybackState | null) {
  return (
    before == null ||
    reported.track_id !== before.track_id ||
    reported.queue_index !== before.queue_index ||
    reported.state !== before.state ||
    reported.position_ms !== before.position_ms
  );
}

function confirmsCommitted(
  reported: CastPlaybackState | undefined,
  expected: CastPlaybackState,
  before: CastPlaybackState | null,
) {
  return (
    reported != null &&
    matchesCommitted(reported, expected, true) &&
    hasPlaybackChangeFrom(reported, before)
  );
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
  const recoveryPlayback = useRef<CastPlaybackState | null>(null);
  const queueRef = useRef<QueueCursor | null>(null);
  const [remoteQueue, setRemoteQueue] = useState<QueueCursor | null>(null);
  const episode = useRef<{
    track: Track;
    session: string;
    startMs: number;
    pausedSeek: number | null;
    stopped: boolean;
    ignorePausedRev?: number;
  } | null>(null);
  const pendingHandoff = useRef<Handoff | null>(null);
  const pendingSeek = useRef<{
    targetId: string;
    episodeId: string;
    seconds: number;
  } | null>(null);
  const snapshotEpoch = useRef(0);
  const deviceListEpoch = useRef(0);
  const stateRevision = useRef(0);
  const pauseEpoch = useRef(0);
  const busyCount = useRef(0);
  const uncommittedSuccess = useRef<UncommittedCastPlayback | null>(null);
  const inFlightMediaSwitches = useRef<Map<number, Promise<void>>>(new Map());
  const inFlightMediaSwitchResolvers = useRef<Map<number, () => void>>(new Map());
  const seekRequestSeq = useRef(0);
  const mediaSwitchSettledSeq = useRef(0);
  const stateDeltas = useRef(
    new Map<
      string,
      {
        revision: number;
        state: CastPlaybackState;
        awaitingConfirmation: boolean;
        before: CastPlaybackState | null;
      }
    >(),
  );

  const getPendingSeek = useCallback(
    (targetId: string, trackId: string | null | undefined): number | null => {
      const epId = episodeId(trackId ?? undefined);
      if (
        !epId ||
        !pendingSeek.current ||
        pendingSeek.current.targetId !== targetId ||
        pendingSeek.current.episodeId !== epId
      ) {
        return null;
      }
      return pendingSeek.current.seconds;
    },
    [],
  );

  const reconcilePendingSeek = useCallback((state: CastPlaybackState) => {
    const pending = pendingSeek.current;
    if (!pending || state.target_id !== pending.targetId) return;
    if (
      state.state === 'playing' ||
      state.state === 'stopped' ||
      state.track_id !== `podcast_ep_${pending.episodeId}`
    ) {
      pendingSeek.current = null;
    }
  }, []);

  const publishQueue = useCallback((queue: QueueCursor | null) => {
    queueRef.current = queue;
    const entry = queue?.entryIds?.[queue.index];
    if (entry !== undefined) playerRef.current.followCastMusic(entry);
    setRemoteQueue(queue);
  }, []);

  const recordUncommittedSuccess = useCallback((entry: UncommittedCastPlayback) => {
    if (
      !uncommittedSuccess.current ||
      uncommittedSuccess.current.targetId !== entry.targetId ||
      uncommittedSuccess.current.dispatchEpoch <= entry.dispatchEpoch
    ) {
      uncommittedSuccess.current = entry;
    }
  }, []);

  const clearUncommittedSuccess = useCallback((maxEpoch?: number) => {
    if (
      uncommittedSuccess.current &&
      (maxEpoch === undefined || uncommittedSuccess.current.dispatchEpoch <= maxEpoch)
    ) {
      uncommittedSuccess.current = null;
    }
  }, []);

  const beginInFlightMediaSwitch = useCallback((dispatchEpoch: number) => {
    let resolve!: () => void;
    const promise = new Promise<void>((done) => {
      resolve = done;
    });
    inFlightMediaSwitches.current.set(dispatchEpoch, promise);
    inFlightMediaSwitchResolvers.current.set(dispatchEpoch, resolve);
    return () => {
      resolve();
      if (inFlightMediaSwitches.current.get(dispatchEpoch) === promise) {
        inFlightMediaSwitches.current.delete(dispatchEpoch);
      }
      if (inFlightMediaSwitchResolvers.current.get(dispatchEpoch) === resolve) {
        inFlightMediaSwitchResolvers.current.delete(dispatchEpoch);
      }
    };
  }, []);

  const clearInFlightMediaSwitches = useCallback(() => {
    mediaSwitchSettledSeq.current += 1;
    const resolvers = [...inFlightMediaSwitchResolvers.current.values()];
    for (const resolve of resolvers) resolve();
    inFlightMediaSwitches.current.clear();
    inFlightMediaSwitchResolvers.current.clear();
  }, []);

  const reconcilePendingPlayback = useCallback(async () => {
    const pending = uncommittedSuccess.current;
    if (!pending) return;
    if (activeTargetRef.current !== pending.targetId) {
      uncommittedSuccess.current = null;
      return;
    }
    if (playerRef.current.hasNewerSettledDispatch(pending.dispatchEpoch)) {
      uncommittedSuccess.current = null;
      return;
    }
    if (
      !playerRef.current.isDeviceDispatchAuthoritative(pending.dispatchEpoch) ||
      playerRef.current.hasActivePreparation()
    ) {
      return;
    }
    uncommittedSuccess.current = null;
    await pending.finalize();
  }, []);

  const reportPlayback = useCallback(
    (state: CastPlaybackState) => {
      reconcilePendingSeek(state);
      if (state.track_id) recoveryPlayback.current = state;
      const queue = queueRef.current;
      if (!queue || !state.track_id) return;
      const index = remoteQueueIndex(queue, state);
      if (index !== queue.index) publishQueue({ ...queue, index });
    },
    [publishQueue, reconcilePendingSeek],
  );
  const handingOff = useRef(false);
  const musicEndHandled = useRef(false);
  const [episodeTick, setEpisodeTick] = useState(0);
  const position = useMemo(() => playbackPosition(0), []);

  const snapshotRef = useRef<CastSnapshot>(snapshot);

  const lastForwardRef = useRef('');

  const applySnapshot = useCallback(
    (next: CastSnapshot) => {
      snapshotRef.current = next;
      setSnapshot(next);
      setLoaded(true);
      const activeId = activeTargetRef.current;
      if (activeId) {
        if (next.states[activeId]) reportPlayback(next.states[activeId]);
        const offlineMsg = i18n.t('cast.deviceOffline');
        if (!availableDevice(next, activeId)) {
          clearInFlightMediaSwitches();
          setError(offlineMsg);
        } else {
          setError((prev) => (prev === offlineMsg ? '' : prev));
        }
      }
    },
    [clearInFlightMediaSwitches, reportPlayback],
  );

  const refresh = useCallback(
    async (silent = false, signal?: AbortSignal) => {
      const epoch = ++snapshotEpoch.current;
      const startDeviceListEpoch = deviceListEpoch.current;
      const startRev = stateRevision.current;
      try {
        const next = await getCastSnapshot(signal);
        if (signal?.aborted || epoch !== snapshotEpoch.current) return;
        if (!silent) {
          setError((prev) =>
            INITIAL_SEEK_WARNINGS.some((code) => localizedErrorCodeMessage(code) === prev)
              ? prev
              : '',
          );
        }
        const states = { ...next.states };
        // Only reports and commands committed after this REST read started take precedence.
        for (const [targetId, delta] of stateDeltas.current) {
          if (delta.revision > startRev) {
            states[targetId] = delta.state;
          } else {
            stateDeltas.current.delete(targetId);
          }
        }
        // A device event can supersede the list without confirming playback.
        const keepLiveDevices = deviceListEpoch.current !== startDeviceListEpoch;
        const { nodes, devices } = keepLiveDevices ? snapshotRef.current : next;
        if (keepLiveDevices) {
          const liveTargets = new Set(devices.map((device) => device.target_id));
          for (const targetId of Object.keys(states)) {
            if (!liveTargets.has(targetId)) delete states[targetId];
          }
        }
        applySnapshot({ nodes, devices, states });
      } catch (reason) {
        if (!silent && !signal?.aborted && epoch === snapshotEpoch.current) {
          setError(reason instanceof Error ? reason.message : i18n.t('cast.commandFailed'));
        }
      }
    },
    [applySnapshot],
  );

  useEffect(() => {
    activeDeviceRef.current = null;
    playerRef.current.castOutput.current = null;
    episode.current = null;
    pendingSeek.current = null;
    uncommittedSuccess.current = null;
    clearInFlightMediaSwitches();
    playerRef.current.cancelPodcastIntent();
    playerRef.current.claimDeviceDispatch();
    pauseEpoch.current += 1;
    musicEndHandled.current = false;
    recoveryPlayback.current = null;
    stateDeltas.current.clear();
    publishQueue(null);
    pendingHandoff.current = null;
    activeTargetRef.current = null;
    setActiveTargetId(null);
    setResolvedTrack(null);
    setError('');
    snapshotRef.current = EMPTY_SNAPSHOT;
    setSnapshot(EMPTY_SNAPSHOT);
    setLoaded(false);
    if (!userId) return;

    let cancelled = false;
    let request: AbortController | null = null;
    const loadSnapshot = () => {
      request?.abort();
      const controller = new AbortController();
      request = controller;
      void refresh(true, controller.signal).finally(() => {
        if (!controller.signal.aborted) setLoaded(true);
      });
    };

    loadSnapshot();
    const unsubscribe = subscribeAccountEvents(userId, {
      onCastDevices: (next) => {
        if (cancelled) return;
        ++deviceListEpoch.current;
        const activeId = activeTargetRef.current;
        const delta = activeId ? stateDeltas.current.get(activeId) : undefined;
        if (
          activeId &&
          delta?.awaitingConfirmation &&
          availableDevice(next, activeId) &&
          !confirmsCommitted(next.states[activeId], delta.state, delta.before)
        ) {
          // An unconfirmed device event must leave a post-ACK REST read in flight.
          next = { ...next, states: { ...next.states, [activeId]: delta.state } };
        } else {
          ++snapshotEpoch.current;
          stateDeltas.current.clear();
        }
        applySnapshot(next);
      },
      onCastState: (state) => {
        if (cancelled) return;
        reconcilePendingSeek(state);
        stateDeltas.current.set(state.target_id, {
          revision: ++stateRevision.current,
          state,
          awaitingConfirmation: false,
          before: null,
        });
        const previous = snapshotRef.current;
        const next = { ...previous, states: { ...previous.states, [state.target_id]: state } };
        snapshotRef.current = next;
        setSnapshot(next);
        if (state.target_id === activeTargetRef.current) {
          reportPlayback(state);
          if (state.error) setError(localizedErrorCodeMessage(state.error) || state.error);
        }
      },
      onStatusChange: (status) => {
        if (!cancelled) setConnectionStatus(status);
      },
      onOpen: loadSnapshot,
    });

    return () => {
      cancelled = true;
      clearInFlightMediaSwitches();
      ++snapshotEpoch.current;
      ++deviceListEpoch.current;
      request?.abort();
      unsubscribe();
    };
  }, [
    userId,
    applySnapshot,
    clearInFlightMediaSwitches,
    publishQueue,
    reconcilePendingSeek,
    refresh,
    reportPlayback,
  ]);

  const activeDevice = useMemo(
    () => availableDevice(snapshot, activeTargetId),
    [snapshot, activeTargetId],
  );

  const liveRemoteQueue = useMemo(
    () => deriveLiveQueue(remoteQueue, player.queueEntries, player.index),
    [remoteQueue, player.queueEntries, player.index],
  );
  const getLiveQueue = useCallback(
    () =>
      deriveLiveQueue(queueRef.current, playerRef.current.queueEntries, playerRef.current.index),
    [],
  );

  const activeState =
    activeTargetId && !pendingHandoff.current ? (snapshot.states[activeTargetId] ?? null) : null;
  const trackId = activeState?.track_id;
  const activeQueueTrackId = liveRemoteQueue?.tracks[liveRemoteQueue.index]?.id ?? null;
  const activeTrack =
    (liveRemoteQueue?.tracks[liveRemoteQueue.index]?.id === trackId
      ? liveRemoteQueue?.tracks[liveRemoteQueue.index]
      : null) ??
    player.queue.find((track) => track.id === trackId) ??
    (resolvedTrack?.id === trackId ? resolvedTrack : null);
  useEffect(() => {
    if (!trackId || activeTrack || trackId.startsWith('book_ch_')) return;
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

  // A later speaker report can clear the flag before this render's effect runs.
  const awaitingConfirmation =
    activeState && stateDeltas.current.get(activeState.target_id)?.awaitingConfirmation;

  // A speaker report can confirm an existing session, never create one.
  useEffect(() => {
    if (
      !activeDevice ||
      !activeState ||
      awaitingConfirmation ||
      activeState.state === 'error' ||
      activeState.state === 'buffering'
    )
      return;
    const current = episode.current;
    if (!current) {
      if (
        activeState.state === 'stopped' &&
        activeState.stop_reason === 'ended' &&
        activeState.track_id &&
        !activeState.track_id.startsWith('podcast_ep_') &&
        !musicEndHandled.current
      ) {
        const live = getLiveQueue();
        if (live && live.tracks[live.index]?.id === activeState.track_id) {
          const sent = queueRef.current;
          const nextIndex = live.index + 1;
          const nextTrack = live.tracks[nextIndex];
          if (nextTrack?.podcast_id) {
            musicEndHandled.current = true;
            const entries = live.entryIds
              ? live.tracks.map((track, idx) => ({ id: live.entryIds![idx], track }))
              : undefined;
            void playerRef.current.advanceCastMixedEpisode(live.tracks, nextIndex, entries);
          } else if (
            sent &&
            (nextTrack || playerRef.current.fillingQueue) &&
            sent.index === sent.tracks.length - 1 &&
            sent.entryIds?.[sent.index] === live.entryIds?.[live.index]
          ) {
            // The bridge still owns the window we sent. Keep it playing until
            // confirmed EOF, then continue from the matching live entry.
            musicEndHandled.current = true;
            void stepRemote(1, true);
          }
        }
      }
      return;
    }
    if (
      current.stopped ||
      activeState.track_id !== current.track.id ||
      activeQueueTrackId !== current.track.id
    )
      return;
    if (current.ignorePausedRev !== undefined) {
      if (activeState.state === 'paused' && stateRevision.current <= current.ignorePausedRev)
        return;
      current.ignorePausedRev = undefined;
    }
    const seconds = activeState.position_ms / 1000;
    const stopped = activeState.state === 'stopped';
    const ended = stopped && activeState.stop_reason === 'ended';
    if (stopped) current.stopped = true;
    // Older bridges may zero their clock at EOF. A stop near the end also
    // implies completion on the server, so only save a non-terminal checkpoint.
    if (stopped && !ended && !seconds) return;
    if (!stopped && current.startMs > 0 && activeState.position_ms === 0) return;
    current.startMs = 0;
    if (activeState.state === 'paused' && current.pausedSeek !== null) return;
    void playerRef.current.syncCastEpisode(
      current.track,
      current.session,
      seconds,
      duration,
      ended ? 'ended' : activeState.state === 'paused' ? 'pause' : 'progress',
      stopped,
    );
  }, [
    activeQueueTrackId,
    player.fillingQueue,
    activeState,
    activeDevice,
    awaitingConfirmation,
    duration,
    episodeTick,
    getLiveQueue,
  ]);

  const hasOnlineNodes = useMemo(
    () => snapshot.nodes.some((node) => node.online),
    [snapshot.nodes],
  );

  const dispatchFor = useCallback(async (body: CastCommandPayload) => {
    busyCount.current += 1;
    setBusy(true);
    setError('');
    try {
      if (!(await sendCastCommand(body)).ok) throw new Error(i18n.t('cast.commandFailed'));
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
      if (
        (body.action === 'play_queue' || body.action === 'resume') &&
        reason instanceof ApiError
      ) {
        const warning = INITIAL_SEEK_WARNINGS.find((code) => code === reason.code);
        if (warning) return warning;
      }
      return false;
    } finally {
      busyCount.current = Math.max(0, busyCount.current - 1);
      setBusy(busyCount.current > 0);
    }
  }, []);

  const applyResumeSeekWarning = useCallback(
    (
      device: CastDevice,
      warning: (typeof INITIAL_SEEK_WARNINGS)[number],
      before: CastPlaybackState | null,
      revision: number,
    ) => {
      const latest = snapshotRef.current.states[device.target_id];
      const latestDelta = stateDeltas.current.get(device.target_id);
      const alreadyPlaying =
        latest?.state === 'playing' && !!latestDelta && latestDelta.revision > revision;
      const base = latest ?? before;
      if (alreadyPlaying || !base) return;
      const committed: CastPlaybackState = {
        ...base,
        state: 'playing',
        error: warning,
      };
      stateDeltas.current.set(device.target_id, {
        revision: ++stateRevision.current,
        state: committed,
        awaitingConfirmation: true,
        before,
      });
      recoveryPlayback.current = committed;
      const next = {
        ...snapshotRef.current,
        states: { ...snapshotRef.current.states, [device.target_id]: committed },
      };
      snapshotRef.current = next;
      setSnapshot(next);
    },
    [],
  );

  const playQueueOnDevice = useCallback(
    async (
      device: CastDevice,
      queue: QueueCursor,
      positionMs: number | undefined,
      commit?: (
        dispatchEpoch: number,
        override?: {
          entries: Player['queueEntries'];
          index: number;
        },
      ) => string | undefined,
      intent: PodcastStartIntent = 'user_select',
      isCurrent?: () => boolean,
      canCommit?: (dispatchEpoch: number) => boolean,
      reconcileAutoAdvance?: () => AutoAdvanceResolution,
      onDispatchClaimed?: (dispatchEpoch: number) => void,
    ): Promise<boolean> => {
      const { tracks, index } = queue;
      const track = tracks[index];
      if (!track) return false;
      if (track.podcast_id && !commit) {
        // Selection (including a handoff) returns here through playEpisode
        // only after the player has resolved the bookmark and session intent.
        const entries = queue.entryIds
          ? tracks.map((item, idx) => ({ id: queue.entryIds![idx], track: item }))
          : undefined;
        return !!(await playerRef.current.start(
          tracks,
          index,
          undefined,
          true,
          intent === 'auto_advance',
          false,
          null,
          {
            intent,
            fallbackSeconds:
              (intent === 'device_handoff' || intent === 'active_resume') &&
              positionMs !== undefined
                ? positionMs / 1000
                : undefined,
            queueEntries: entries,
            requireLiveQueueEntry: intent === 'user_select' && !!entries,
          },
        ));
      }
      let musicIntent: number | null = null;
      if (!commit) {
        musicIntent = playerRef.current.cancelPodcastIntent();
      }
      const isPhase1Valid = () =>
        activeTargetRef.current === device.target_id &&
        (isCurrent ? isCurrent() : true) &&
        (musicIntent === null || playerRef.current.isPodcastIntentCurrent(musicIntent));
      if (!isPhase1Valid()) return false;
      let activeQueue = queue;
      if (reconcileAutoAdvance) {
        const live = reconcileAutoAdvance();
        if (!live.valid) return await live.retry();
        activeQueue = castQueue(live.entries, live.index);
      }
      const sendTracks = activeQueue.tracks;
      const sendIndex = activeQueue.index;
      const sendTrack = sendTracks[sendIndex];
      if (!sendTrack) return false;
      const windowStart = Math.max(
        0,
        Math.min(
          sendIndex - Math.floor(CAST_QUEUE_LIMIT / 2),
          sendTracks.length - CAST_QUEUE_LIMIT,
        ),
      );
      const startIndex = sendIndex - windowStart;
      const before = snapshotRef.current.states[device.target_id] ?? null;
      const revision = stateRevision.current;
      const targetMs = Math.max(0, Math.round(positionMs ?? 0));
      const dispatchIntent = playerRef.current.currentPodcastIntent();
      const dispatchEpoch = playerRef.current.claimPendingDeviceDispatch();
      const finishMediaSwitch = beginInFlightMediaSwitch(dispatchEpoch);
      try {
        onDispatchClaimed?.(dispatchEpoch);
        const pauseBefore = pauseEpoch.current;
        const result = await dispatchFor({
          node_id: device.node_id,
          device_id: device.id,
          action: 'play_queue',
          track_ids: sendTracks
            .slice(windowStart, windowStart + CAST_QUEUE_LIMIT)
            .map((item) => item.id),
          start_index: startIndex,
          position_ms: targetMs,
        });
        if (!result) {
          playerRef.current.abandonDeviceDispatch(dispatchEpoch);
          await reconcilePendingPlayback();
          return false;
        }
        if (
          activeTargetRef.current !== device.target_id ||
          playerRef.current.hasNewerSettledDispatch(dispatchEpoch)
        ) {
          playerRef.current.abandonDeviceDispatch(dispatchEpoch);
          return false;
        }
        playerRef.current.settleDeviceDispatch(dispatchEpoch);
        if (intent !== 'active_resume') mediaSwitchSettledSeq.current += 1;

        const stopDeletedPlayback = async (markCompensated?: () => void): Promise<boolean> => {
          if (
            activeTargetRef.current !== device.target_id ||
            !playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch)
          ) {
            return false;
          }
          clearUncommittedSuccess(dispatchEpoch);
          markCompensated?.();
          mediaSwitchSettledSeq.current += 1;
          if (pauseEpoch.current !== pauseBefore) {
            playerRef.current.leaveCastPodcast();
            episode.current = null;
            return false;
          }
          playerRef.current.claimDeviceDispatch();
          playerRef.current.leaveCastPodcast();
          episode.current = null;
          await dispatchFor({
            node_id: device.node_id,
            device_id: device.id,
            action: 'stop',
          });
          return false;
        };

        const finalize = async (): Promise<boolean> => {
          if (
            activeTargetRef.current !== device.target_id ||
            !playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch) ||
            (canCommit && !canCommit(dispatchEpoch))
          ) {
            return false;
          }
          const pausedInFlight = pauseEpoch.current !== pauseBefore;
          let commitQueue = activeQueue;
          let commitOverride: { entries: Player['queueEntries']; index: number } | undefined;
          if (reconcileAutoAdvance) {
            const live = reconcileAutoAdvance();
            if (!live.valid) {
              if (pausedInFlight) {
                clearUncommittedSuccess(dispatchEpoch);
                live.markCompensated?.();
                playerRef.current.leaveCastPodcast();
                episode.current = null;
                return false;
              }
              const chainStillOwned = live.isOwned
                ? live.isOwned()
                : playerRef.current.isPodcastIntentCurrent(dispatchIntent) &&
                  playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch);
              if (chainStillOwned && live.hasNext) {
                recordUncommittedSuccess({
                  targetId: device.target_id,
                  dispatchEpoch,
                  pauseBefore,
                  finalize: () => stopDeletedPlayback(live.markCompensated),
                });
                const recovered = await live.retry();
                if (recovered) return true;
                const stillOwnedAfter = live.isOwned
                  ? live.isOwned()
                  : playerRef.current.isPodcastIntentCurrent(dispatchIntent) &&
                    playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch);
                if (
                  stillOwnedAfter &&
                  activeTargetRef.current === device.target_id &&
                  pauseEpoch.current === pauseBefore &&
                  !playerRef.current.hasActivePreparation()
                ) {
                  clearUncommittedSuccess(dispatchEpoch);
                  live.markCompensated?.();
                  playerRef.current.claimDeviceDispatch();
                  mediaSwitchSettledSeq.current += 1;
                  playerRef.current.leaveCastPodcast();
                  episode.current = null;
                  await dispatchFor({
                    node_id: device.node_id,
                    device_id: device.id,
                    action: 'stop',
                  });
                }
                return false;
              }
              if (!chainStillOwned) {
                if (playerRef.current.hasActivePreparation()) {
                  recordUncommittedSuccess({
                    targetId: device.target_id,
                    dispatchEpoch,
                    pauseBefore,
                    finalize,
                  });
                  return false;
                }
                return await stopDeletedPlayback(live.markCompensated);
              }
              return await stopDeletedPlayback(live.markCompensated);
            }
            commitOverride = { entries: live.entries, index: live.index };
            commitQueue = castQueue(live.entries, live.index);
          }
          clearUncommittedSuccess(dispatchEpoch);
          const commitTrack = commitQueue.tracks[commitQueue.index] ?? sendTrack;
          let session: string | undefined;
          if (commit) {
            session = commit(dispatchEpoch, commitOverride);
            if (!session) return false;
          } else {
            playerRef.current.leaveCastPodcast();
          }
          const preservedSeek = pausedInFlight
            ? getPendingSeek(device.target_id, commitTrack.id)
            : null;
          if (preservedSeek === null) pendingSeek.current = null;
          musicEndHandled.current = false;
          episode.current = session
            ? {
                track: commitTrack,
                session,
                startMs: targetMs,
                pausedSeek: preservedSeek,
                stopped: false,
              }
            : null;
          if (session) setEpisodeTick((n) => n + 1);
          pendingHandoff.current = null;
          const snapshot = snapshotRef.current;
          const reported = snapshot.states[device.target_id];
          const started = result !== true;
          const expectPlaying = started && !pausedInFlight;
          const delta = stateDeltas.current.get(device.target_id);
          const expected = {
            track_id: commitTrack.id,
            queue_index: startIndex,
            error: started ? result : null,
          };
          const matches =
            matchesCommitted(reported, expected, expectPlaying) &&
            (!pausedInFlight || reported?.state === 'paused') &&
            ((delta && delta.revision > revision && delta.state === reported) ||
              hasPlaybackChangeFrom(reported, before));
          const committed: CastPlaybackState = matches
            ? reported
            : {
                target_id: device.target_id,
                node_id: device.node_id,
                device_id: device.id,
                state: expectPlaying ? 'playing' : 'paused',
                ...expected,
                position_ms: expectPlaying ? 0 : targetMs,
                duration_ms: commitTrack.duration_ms,
                volume: reported?.volume ?? null,
                muted: reported?.muted ?? null,
              };
          stateDeltas.current.set(device.target_id, {
            revision: ++stateRevision.current,
            state: committed,
            awaitingConfirmation: !matches,
            before,
          });
          recoveryPlayback.current = committed;
          if (!matches && (started || commitTrack.podcast_id || pausedInFlight)) {
            const next = {
              ...snapshot,
              states: { ...snapshot.states, [device.target_id]: committed },
            };
            snapshotRef.current = next;
            setSnapshot(next);
          }
          const sameWindow =
            commitQueue.index === windowStart + startIndex &&
            commitQueue.tracks[commitQueue.index]?.id === commitTrack.id;
          publishQueue(sameWindow ? { ...commitQueue, windowStart } : commitQueue);
          return true;
        };

        if (!playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch)) {
          recordUncommittedSuccess({
            targetId: device.target_id,
            dispatchEpoch,
            pauseBefore,
            finalize,
          });
          return false;
        }
        clearUncommittedSuccess(dispatchEpoch);
        return await finalize();
      } finally {
        finishMediaSwitch();
      }
    },
    [
      beginInFlightMediaSwitch,
      clearUncommittedSuccess,
      dispatchFor,
      getPendingSeek,
      publishQueue,
      reconcilePendingPlayback,
      recordUncommittedSuccess,
    ],
  );

  // Book chapters share the device and event stream, never the music/podcast queue.
  const bookCommand = useCallback(
    async (
      action: 'play_queue' | 'resume' | 'pause' | 'seek' | 'stop',
      trackId: string,
      positionMs: number,
      durationMs: number,
    ) => {
      const device = activeDevice;
      if (!device || (action === 'seek' && !device.capabilities.can_seek)) return false;
      const target = device.target_id;
      const before = snapshotRef.current.states[target];
      if (action !== 'play_queue' && before?.track_id !== trackId) return false;
      const player = playerRef.current;
      const epoch =
        action === 'play_queue' ? player.claimDeviceDispatch() : player.currentDeviceDispatch();
      const result = await dispatchFor({
        node_id: device.node_id,
        device_id: device.id,
        action,
        ...(action === 'play_queue' && { track_ids: [trackId], start_index: 0 }),
        ...((action === 'play_queue' || action === 'seek') && { position_ms: positionMs }),
      });
      if (!result || activeTargetRef.current !== target || !player.isDeviceDispatchCurrent(epoch))
        return false;
      if (action === 'play_queue') {
        player.leaveCastPodcast();
        episode.current = null;
        pendingHandoff.current = null;
        pendingSeek.current = null;
        lastForwardRef.current = '';
        publishQueue(null);
      }
      const snapshot = snapshotRef.current;
      const reported = snapshot.states[target];
      // A speaker may report its actual position before the HTTP acknowledgement.
      if (reported !== before && reported?.track_id === trackId) return true;
      const state: CastPlaybackState = {
        node_id: device.node_id,
        device_id: device.id,
        target_id: target,
        track_id: action === 'stop' ? null : trackId,
        state:
          action === 'stop'
            ? 'stopped'
            : action === 'pause'
              ? 'paused'
              : action === 'seek'
                ? before.state
                : 'playing',
        position_ms: positionMs,
        duration_ms: durationMs,
        volume: reported?.volume ?? null,
        muted: reported?.muted ?? null,
        error: result === true ? null : result,
        updated_at: new Date().toISOString(),
      };
      stateDeltas.current.set(target, {
        revision: ++stateRevision.current,
        state,
        awaitingConfirmation: true,
        before: before ?? null,
      });
      const next = { ...snapshot, states: { ...snapshot.states, [target]: state } };
      snapshotRef.current = next;
      setSnapshot(next);
      return true;
    },
    [activeDevice, dispatchFor, publishQueue],
  );

  const selectOutput = useCallback(
    async (device: CastDevice | null, forBook = false) => {
      const previous = activeDeviceRef.current;
      if (handingOff.current || previous?.target_id === device?.target_id) return;
      uncommittedSuccess.current = null;
      clearInFlightMediaSwitches();
      playerRef.current.cancelPodcastIntent();
      playerRef.current.claimDeviceDispatch();
      pendingSeek.current = null;
      handingOff.current = true;
      try {
        const previousAvailable =
          previous && availableDevice(snapshotRef.current, previous.target_id);
        const displayed = previous && snapshotRef.current.states[previous.target_id];
        const remote = previous && !forBook ? recoveryPlayback.current : null;
        let handoff = forBook ? null : pendingHandoff.current;
        let lookupError = '';
        if (!handoff && previous && remote?.track_id && !remote.track_id.startsWith('book_ch_')) {
          const forwarded = queueRef.current;
          const index = forwarded ? remoteQueueIndex(forwarded, remote) : -1;
          let queue = forwarded && index >= 0 ? { ...forwarded, index } : null;
          if (!queue) {
            try {
              const track =
                playerRef.current.queue.find((item) => item.id === remote.track_id) ??
                (resolvedTrack?.id === remote.track_id
                  ? resolvedTrack
                  : await getCastTrack(remote.track_id));
              if (track.id !== remote.track_id || trackUnavailableReason(track)) {
                throw new Error(i18n.t('cast.commandFailed'));
              }
              queue = { tracks: [track], index: 0 };
            } catch (reason) {
              if (device && availableDevice(snapshotRef.current, previous.target_id)) throw reason;
              if (availableDevice(snapshotRef.current, previous.target_id)) {
                lookupError =
                  reason instanceof Error ? reason.message : i18n.t('cast.commandFailed');
              }
            }
          }
          if (queue) {
            handoff = {
              ...queue,
              positionMs:
                positionSeconds(
                  remote,
                  !!previousAvailable && displayed === remote && remote.state === 'playing',
                ) * 1000,
            };
          }
        }
        let stopFailed = false;
        const source = previous && availableDevice(snapshotRef.current, previous.target_id);
        if (source) {
          const stopped = await dispatchFor({
            node_id: source.node_id,
            device_id: source.id,
            action: 'stop',
          });
          if (!stopped) {
            if (device || forBook) return;
            stopFailed = true;
          }
        }

        const curPlayer = playerRef.current;
        if (handoff && curPlayer.current) {
          const track = handoff.tracks[handoff.index];
          const entryId = handoff.entryIds?.[handoff.index];
          let index =
            entryId === undefined
              ? curPlayer.queue.findIndex((item) => item.id === track.id)
              : curPlayer.queueEntries.findIndex((item) => item.id === entryId);
          if (index < 0 && entryId !== undefined) {
            index =
              curPlayer.queue[curPlayer.index]?.id === track.id
                ? curPlayer.index
                : curPlayer.queue.findIndex((item) => item.id === track.id);
          }
          if (index >= 0) {
            handoff = {
              ...(device
                ? castQueue(curPlayer.queueEntries, index)
                : { tracks: curPlayer.queue, index }),
              positionMs: handoff.positionMs,
            };
          } else if (entryId !== undefined) {
            handoff = {
              ...(device
                ? castQueue(curPlayer.queueEntries, curPlayer.index)
                : { tracks: curPlayer.queue, index: curPlayer.index }),
              positionMs: 0,
            };
          }
        }
        episode.current = null;
        uncommittedSuccess.current = null;
        clearInFlightMediaSwitches();
        playerRef.current.claimDeviceDispatch();
        musicEndHandled.current = false;
        curPlayer.castOutput.current = device
          ? {
              playEpisode: (
                entries,
                index,
                seconds,
                commit,
                isCurrent,
                canCommit,
                reconcileAutoAdvance,
                onDispatchClaimed,
              ) =>
                playQueueOnDevice(
                  device,
                  castQueue(entries, index),
                  seconds * 1000,
                  commit,
                  'user_select',
                  isCurrent,
                  canCommit,
                  reconcileAutoAdvance,
                  onDispatchClaimed,
                ),
              musicPosition: (entryId) => {
                const sent = queueRef.current;
                const state = snapshotRef.current.states[device.target_id];
                if (
                  sent &&
                  sent.entryIds?.[sent.index] === entryId &&
                  state?.track_id === sent.tracks[sent.index]?.id
                )
                  return positionSeconds(state, state.state === 'playing');
              },
              takeOver: (session) => {
                if (episode.current) episode.current.session = session;
              },
              pause: () => {
                playerRef.current.cancelPodcastIntent();
                const state = snapshotRef.current.states[device.target_id]?.state;
                if (state === 'playing' || state === 'buffering') {
                  pauseEpoch.current += 1;
                  void dispatchFor({
                    node_id: device.node_id,
                    device_id: device.id,
                    action: 'pause',
                  }).then((ok) => {
                    if (ok) void reconcilePendingPlayback();
                  });
                } else {
                  void reconcilePendingPlayback();
                }
              },
              reconcilePendingPlayback,
            }
          : null;
        activeDeviceRef.current = device;
        const nextPlayback = device && snapshotRef.current.states[device.target_id];
        recoveryPlayback.current = nextPlayback?.track_id && !handoff ? nextPlayback : null;
        publishQueue(null);
        activeTargetRef.current = device?.target_id ?? null;
        lastForwardRef.current = '';
        setActiveTargetId(activeTargetRef.current);
        if (!stopFailed) setError(lookupError);
        if (!device) {
          pendingHandoff.current = null;
          if (handoff) {
            curPlayer.start(handoff.tracks, handoff.index, handoff.positionMs / 1000, false);
          }
          return;
        }

        curPlayer.pause();
        if (!forBook && !handoff && curPlayer.current) {
          handoff = {
            ...castQueue(curPlayer.queueEntries, curPlayer.index),
            positionMs: curPlayer.position.read() * 1000,
          };
        }
        pendingHandoff.current = handoff;
        if (handoff) {
          await playQueueOnDevice(device, handoff, handoff.positionMs, undefined, 'device_handoff');
        }
      } catch (reason) {
        setError(reason instanceof Error ? reason.message : i18n.t('cast.commandFailed'));
      } finally {
        handingOff.current = false;
      }
    },
    [
      clearInFlightMediaSwitches,
      dispatchFor,
      playQueueOnDevice,
      publishQueue,
      reconcilePendingPlayback,
      resolvedTrack,
    ],
  );

  useEffect(() => {
    if (handingOff.current || !activeDevice || !player.playing || !player.current) return;
    playerRef.current.pause();
    const key = `${activeDevice.target_id}:${player.queueEntries[player.index].id}`;
    if (lastForwardRef.current === key) return;
    lastForwardRef.current = key;
    void playQueueOnDevice(
      activeDevice,
      castQueue(player.queueEntries, player.index),
      player.current.podcast_id ? player.position.read() * 1000 : 0,
      undefined,
      'device_handoff',
    );
  }, [
    activeDevice,
    player.playing,
    player.current,
    player.queueEntries,
    player.index,
    playQueueOnDevice,
  ]);

  const toggleRemote = useCallback(async () => {
    if (handingOff.current) return;
    if (!activeDevice) {
      setError(i18n.t('cast.deviceOffline'));
      return;
    }
    const handoff = pendingHandoff.current;
    if (handoff) {
      await playQueueOnDevice(
        activeDevice,
        handoff,
        handoff.positionMs,
        undefined,
        'device_handoff',
      );
      return;
    }
    const state = activeState?.state;
    const current = episode.current;
    if (activeState?.state === 'paused' && activeState.track_id?.startsWith('podcast_ep_')) {
      if (playerRef.current.isPreparingCastResume()) return;
      const targetId = activeDevice.target_id;
      const pausedTrackId = activeState.track_id;
      const matchedCurrent =
        current && current.track.id === pausedTrackId && !current.stopped ? current : null;
      const resumeEpoch = playerRef.current.currentDeviceDispatch();
      let track = matchedCurrent?.track ?? activeTrack;
      if (!track) {
        const lookupIntent = playerRef.current.cancelPodcastIntent();
        track = await getCastTrack(pausedTrackId).catch(() => null);
        if (
          !track ||
          !playerRef.current.isPodcastIntentCurrent(lookupIntent) ||
          !playerRef.current.isDeviceDispatchCurrent(resumeEpoch)
        ) {
          return;
        }
        const latestState = snapshotRef.current.states[targetId];
        if (
          activeTargetRef.current !== targetId ||
          latestState?.state !== 'paused' ||
          latestState.track_id !== pausedTrackId
        ) {
          return;
        }
      }
      const pausedSeek = matchedCurrent?.pausedSeek ?? getPendingSeek(targetId, track.id);
      const prepared = await playerRef.current.prepareCastResume(
        track,
        (activeState.position_ms || matchedCurrent?.startMs || 0) / 1000,
        pausedSeek,
      );
      if (!prepared) return;
      let dispatched = false;
      try {
        if (
          !prepared.isCurrent() ||
          activeTargetRef.current !== targetId ||
          !playerRef.current.isDeviceDispatchCurrent(resumeEpoch) ||
          (matchedCurrent && (episode.current !== matchedCurrent || matchedCurrent.stopped))
        ) {
          return;
        }
        const latestBeforeSend = snapshotRef.current.states[targetId];
        if (latestBeforeSend?.track_id !== track.id || latestBeforeSend.state !== 'paused') return;
        const liveQueue = getLiveQueue();
        const matchedLiveIndex = liveQueue
          ? liveQueue.tracks[liveQueue.index]?.id === track.id
            ? liveQueue.index
            : liveQueue.tracks.findIndex((item) => item.id === track.id)
          : -1;
        const queue =
          liveQueue && matchedLiveIndex >= 0
            ? { ...liveQueue, index: matchedLiveIndex }
            : { tracks: [track], index: 0 };
        const positionMs = prepared.target * 1000;
        if (Math.abs(positionMs - activeState.position_ms) > 1000 && pausedSeek === null) {
          await playQueueOnDevice(
            activeDevice,
            queue,
            positionMs,
            prepared.commit,
            'active_resume',
            prepared.isCurrent,
            prepared.canCommit,
            undefined,
            () => {
              dispatched = true;
              prepared.releasePreparation();
            },
          );
          return;
        }
        if (!prepared.isCurrent() || activeTargetRef.current !== targetId) return;
        const before = snapshotRef.current.states[targetId] ?? null;
        const revision = stateRevision.current;
        const dispatchEpoch = playerRef.current.claimPendingDeviceDispatch();
        const finishMediaSwitch = beginInFlightMediaSwitch(dispatchEpoch);
        try {
          dispatched = true;
          prepared.releasePreparation();
          const pauseBefore = pauseEpoch.current;
          const result = await dispatchFor({
            node_id: activeDevice.node_id,
            device_id: activeDevice.id,
            action: 'resume',
          });
          if (!result) {
            playerRef.current.abandonDeviceDispatch(dispatchEpoch);
            await reconcilePendingPlayback();
            return;
          }
          if (
            activeTargetRef.current !== targetId ||
            playerRef.current.hasNewerSettledDispatch(dispatchEpoch)
          ) {
            playerRef.current.abandonDeviceDispatch(dispatchEpoch);
            return;
          }
          playerRef.current.settleDeviceDispatch(dispatchEpoch);
          const finalizeResume = async (): Promise<boolean> => {
            if (
              activeTargetRef.current !== targetId ||
              !playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch) ||
              !prepared.canCommit(dispatchEpoch)
            ) {
              return false;
            }
            const pausedInFlight = pauseEpoch.current !== pauseBefore;
            const session = prepared.commit(dispatchEpoch);
            if (!session) return false;
            const preservedSeek = pausedInFlight ? getPendingSeek(targetId, track.id) : null;
            if (preservedSeek === null) pendingSeek.current = null;
            const latest = snapshotRef.current.states[targetId];
            const hadPaused = latest?.state === 'paused';
            if (!pausedInFlight && result !== true) {
              applyResumeSeekWarning(activeDevice, result, before, revision);
            }
            episode.current = {
              track,
              session,
              startMs: positionMs,
              pausedSeek: preservedSeek,
              stopped: false,
              ignorePausedRev: !pausedInFlight && hadPaused ? stateRevision.current : undefined,
            };
            setEpisodeTick((n) => n + 1);
            if (
              !queueRef.current ||
              queueRef.current.tracks[queueRef.current.index]?.id !== track.id
            ) {
              publishQueue(queue);
            }
            return true;
          };
          if (!playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch)) {
            recordUncommittedSuccess({
              targetId,
              dispatchEpoch,
              pauseBefore,
              finalize: finalizeResume,
            });
            return;
          }
          clearUncommittedSuccess(dispatchEpoch);
          await finalizeResume();
          return;
        } finally {
          finishMediaSwitch();
        }
      } finally {
        prepared.releasePreparation();
        if (
          !dispatched &&
          activeTargetRef.current === targetId &&
          playerRef.current.isPodcastIntentCurrent(prepared.intent)
        ) {
          await reconcilePendingPlayback();
        }
      }
    }
    if (state === 'playing' || state === 'buffering' || state === 'paused') {
      playerRef.current.cancelPodcastIntent();
      if (state !== 'paused') pauseEpoch.current += 1;
      const targetId = activeDevice.target_id;
      const before = snapshotRef.current.states[targetId] ?? null;
      const revision = stateRevision.current;
      const result = await dispatchFor({
        node_id: activeDevice.node_id,
        device_id: activeDevice.id,
        action: state === 'paused' ? 'resume' : 'pause',
      });
      if (state === 'paused' && result && result !== true && activeTargetRef.current === targetId) {
        applyResumeSeekWarning(activeDevice, result, before, revision);
      }
      if (state !== 'paused' && result) {
        await reconcilePendingPlayback();
      }
      return;
    }
    const liveQueue = getLiveQueue();
    const curPlayer = playerRef.current;
    const resumeTarget =
      liveQueue ??
      (curPlayer.current
        ? castQueue(curPlayer.queueEntries, curPlayer.index)
        : activeTrack
          ? { tracks: [activeTrack], index: 0 }
          : null);
    if (resumeTarget) {
      const targetTrack = resumeTarget.tracks[resumeTarget.index];
      const matchingState =
        activeState?.track_id === targetTrack.id
          ? activeState
          : recoveryPlayback.current?.target_id === activeDevice.target_id &&
              recoveryPlayback.current.track_id === targetTrack.id
            ? recoveryPlayback.current
            : null;
      const musicEnded =
        !targetTrack.podcast_id &&
        matchingState?.state === 'stopped' &&
        matchingState.stop_reason === 'ended';
      const matchingCastMs =
        !musicEnded && matchingState && matchingState.position_ms > 0
          ? matchingState.position_ms
          : undefined;
      const positionMs = targetTrack.podcast_id
        ? matchingCastMs
        : musicEnded
          ? 0
          : (matchingCastMs ?? (curPlayer.current ? curPlayer.position.read() * 1000 : 0));
      await playQueueOnDevice(activeDevice, resumeTarget, positionMs, undefined, 'active_resume');
    }
  }, [
    activeDevice,
    activeState,
    activeTrack,
    applyResumeSeekWarning,
    beginInFlightMediaSwitch,
    clearUncommittedSuccess,
    dispatchFor,
    getLiveQueue,
    getPendingSeek,
    playQueueOnDevice,
    publishQueue,
    reconcilePendingPlayback,
    recordUncommittedSuccess,
  ]);

  const seekRemote = useCallback(
    async (seconds: number) => {
      if (!activeDevice?.capabilities.can_seek) return;
      const targetId = activeDevice.target_id;
      const device = activeDevice;
      const beforeEpisode = episode.current;
      const beforeReported = snapshotRef.current.states[targetId];
      const beforeQueueIndex = queueRef.current?.index ?? null;
      const beforeQueueTrack = queueRef.current?.tracks[queueRef.current.index];
      const expectedTrackId =
        beforeReported?.track_id ??
        beforeQueueTrack?.id ??
        beforeEpisode?.track.id ??
        activeTrack?.id ??
        null;
      const beforeEpisodeMatches =
        beforeEpisode !== null &&
        (expectedTrackId === null || beforeEpisode.track.id === expectedTrackId);
      const expectedSession = beforeEpisodeMatches ? beforeEpisode.session : null;
      const clamped = Math.max(0, seconds);
      const seekSeq = ++seekRequestSeq.current;
      const startDispatchEpoch = playerRef.current.currentDeviceDispatch();
      const startSwitchSeq = mediaSwitchSettledSeq.current;
      const seekIntent = playerRef.current.cancelPodcastIntent();

      while (inFlightMediaSwitches.current.size > 0) {
        await Promise.all([...inFlightMediaSwitches.current.values()]);
      }
      if (uncommittedSuccess.current && playerRef.current.hasActivePreparation()) {
        await Promise.resolve();
      }
      await reconcilePendingPlayback();

      if (seekSeq !== seekRequestSeq.current) return;
      if (
        activeTargetRef.current !== targetId ||
        activeDeviceRef.current?.target_id !== targetId ||
        !availableDevice(snapshotRef.current, targetId)?.capabilities.can_seek
      )
        return;
      if (!playerRef.current.isPodcastIntentCurrent(seekIntent)) return;
      if (playerRef.current.hasNewerSettledDispatch(startDispatchEpoch)) return;
      if (mediaSwitchSettledSeq.current !== startSwitchSeq) return;

      const afterEpisode = episode.current;
      const afterReported = snapshotRef.current.states[targetId];
      const afterQueueTrack = queueRef.current?.tracks[queueRef.current.index];
      const afterRecoveryTrackId = recoveryPlayback.current?.track_id ?? null;
      const switchedReported =
        expectedTrackId !== null &&
        afterReported?.track_id != null &&
        afterReported.track_id !== expectedTrackId;
      const switchedQueueTrack =
        expectedTrackId !== null &&
        afterQueueTrack != null &&
        afterQueueTrack.id !== expectedTrackId;
      const switchedQueueIndex =
        beforeQueueIndex !== null &&
        queueRef.current !== null &&
        queueRef.current.index !== beforeQueueIndex;
      const switchedRecovery =
        expectedTrackId !== null &&
        afterRecoveryTrackId !== null &&
        afterRecoveryTrackId !== expectedTrackId;
      const switchedEpisode =
        expectedTrackId !== null &&
        afterEpisode !== null &&
        afterEpisode !== beforeEpisode &&
        afterEpisode.track.id !== expectedTrackId;
      const switchedSession = expectedSession !== null && afterEpisode?.session !== expectedSession;
      const startedNewEpisode =
        expectedSession === null &&
        afterEpisode !== null &&
        afterEpisode !== beforeEpisode &&
        (expectedTrackId === null || afterEpisode.track.id !== expectedTrackId);
      if (
        switchedReported ||
        switchedQueueTrack ||
        switchedQueueIndex ||
        switchedRecovery ||
        switchedEpisode ||
        switchedSession ||
        startedNewEpisode
      )
        return;

      const trackId = afterReported?.track_id ?? afterEpisode?.track.id ?? activeTrack?.id ?? null;
      const epId = episodeId(trackId ?? undefined);
      const paused = afterReported?.state === 'paused';
      const seekEntry = paused && epId ? { targetId, episodeId: epId, seconds: clamped } : null;
      if (seekEntry) pendingSeek.current = seekEntry;
      const pausedEpisode = paused && afterEpisode?.track.id === afterReported?.track_id;
      if (afterEpisode && pausedEpisode) afterEpisode.pausedSeek = clamped;
      const ok = await dispatchFor({
        node_id: device.node_id,
        device_id: device.id,
        action: 'seek',
        position_ms: Math.round(clamped * 1000),
      });
      if (!ok) {
        if (seekEntry && pendingSeek.current === seekEntry) pendingSeek.current = null;
        if (
          afterEpisode &&
          episode.current === afterEpisode &&
          pausedEpisode &&
          afterEpisode.pausedSeek === clamped
        )
          afterEpisode.pausedSeek = null;
        return;
      }
      if (
        !afterEpisode ||
        episode.current !== afterEpisode ||
        activeTargetRef.current !== targetId ||
        !pausedEpisode ||
        afterEpisode.pausedSeek !== clamped
      )
        return;
      void playerRef.current.syncCastEpisode(
        afterEpisode.track,
        afterEpisode.session,
        clamped,
        (afterReported?.duration_ms || afterEpisode.track.duration_ms || 0) / 1000 || duration,
        'seek',
      );
    },
    [activeDevice, activeTrack, dispatchFor, duration, reconcilePendingPlayback],
  );

  const stepRemote = useCallback(
    async (delta: -1 | 1, automatic = false): Promise<void> => {
      if (!activeDevice || (automatic && playerRef.current.stopAfterCurrent())) return;
      const sent = queueRef.current;
      const live = getLiveQueue();
      if (live) {
        const curTrack = live.tracks[live.index];
        const targetIndex = live.tracks.some((track) => track.podcast_id)
          ? live.index + delta
          : playerRef.current.musicStep(
              live.tracks,
              live.index,
              delta,
              automatic,
              () => void stepRemote(delta, automatic),
            );
        if (targetIndex === undefined) return;
        const targetTrack = live.tracks[targetIndex];
        if (targetTrack?.podcast_id) {
          await playQueueOnDevice(
            activeDevice,
            { ...live, index: targetIndex },
            0,
            undefined,
            'user_select',
          );
          return;
        }
        if (curTrack?.podcast_id) {
          if (targetTrack) {
            await playQueueOnDevice(activeDevice, { ...live, index: targetIndex }, 0);
            return;
          }
          playerRef.current.step(delta);
          return;
        }
        if (!targetTrack) return;
        const windowStart = sent?.windowStart ?? 0;
        const sentTargetIndex = sent ? sent.index + delta : -1;
        const sentTarget = sent?.tracks[sentTargetIndex];
        const inWindow =
          sentTargetIndex >= windowStart && sentTargetIndex < windowStart + CAST_QUEUE_LIMIT;
        const canUseBareStep =
          !!sent &&
          sent.index === live.index &&
          sentTargetIndex === targetIndex &&
          sent.tracks.length === live.tracks.length &&
          live.tracks.every((item, idx) => sent.tracks[idx]?.id === item.id) &&
          inWindow &&
          sentTarget?.id === targetTrack.id &&
          !sentTarget.podcast_id &&
          !targetTrack.podcast_id;
        if (!canUseBareStep) {
          await playQueueOnDevice(activeDevice, { ...live, index: targetIndex }, 0);
          return;
        }
      } else if (activeState?.track_id?.startsWith('podcast_ep_')) {
        return;
      }
      playerRef.current.cancelPodcastIntent();
      const targetId = activeDevice.target_id;
      const dispatchEpoch = playerRef.current.claimPendingDeviceDispatch();
      const finishMediaSwitch = beginInFlightMediaSwitch(dispatchEpoch);
      try {
        const pauseBefore = pauseEpoch.current;
        const ok = await dispatchFor({
          node_id: activeDevice.node_id,
          device_id: activeDevice.id,
          action: delta > 0 ? 'next' : 'previous',
        });
        if (!ok) {
          playerRef.current.abandonDeviceDispatch(dispatchEpoch);
          await reconcilePendingPlayback();
          return;
        }
        if (
          activeTargetRef.current !== targetId ||
          playerRef.current.hasNewerSettledDispatch(dispatchEpoch)
        ) {
          playerRef.current.abandonDeviceDispatch(dispatchEpoch);
          return;
        }
        playerRef.current.settleDeviceDispatch(dispatchEpoch);
        mediaSwitchSettledSeq.current += 1;
        const finalizeStep = async (): Promise<boolean> => {
          if (
            activeTargetRef.current !== targetId ||
            !playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch) ||
            !sent ||
            queueRef.current?.tracks !== sent.tracks
          ) {
            return false;
          }
          const index = sent.index + delta;
          const expected = sent.tracks[index];
          const reported = snapshotRef.current.states[targetId];
          if (
            expected &&
            (queueRef.current === sent ||
              (reported?.queue_index == null && reported?.track_id === expected.id))
          ) {
            publishQueue({ ...sent, index });
          }
          return true;
        };
        if (!playerRef.current.isDeviceDispatchAuthoritative(dispatchEpoch)) {
          recordUncommittedSuccess({
            targetId,
            dispatchEpoch,
            pauseBefore,
            finalize: finalizeStep,
          });
          return;
        }
        clearUncommittedSuccess(dispatchEpoch);
        await finalizeStep();
      } finally {
        finishMediaSwitch();
      }
    },
    [
      activeDevice,
      activeState?.track_id,
      beginInFlightMediaSwitch,
      clearUncommittedSuccess,
      dispatchFor,
      getLiveQueue,
      playQueueOnDevice,
      publishQueue,
      reconcilePendingPlayback,
      recordUncommittedSuccess,
    ],
  );

  const setRemoteVolume = useCallback(
    async (volumePct: number) => {
      if (!activeDevice?.capabilities.can_set_volume) return;
      const clamped = Math.max(0, Math.min(100, Math.round(volumePct)));
      setSnapshot((prev) => withOptimisticAudio(prev, activeDevice, { volume: clamped }));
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
      setSnapshot((prev) => withOptimisticAudio(prev, activeDevice, { muted }));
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
    remoteQueue: liveRemoteQueue,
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
    selectBookOutput: (device: CastDevice | null) => selectOutput(device, true),
    bookCommand,
    selectRemoteQueueItem: (index: number) => {
      const live = getLiveQueue();
      if (activeDevice && live && index >= 0 && index < live.tracks.length)
        void playQueueOnDevice(activeDevice, { ...live, index }, 0, undefined, 'user_select');
    },
    toggleRemote,
    seekRemote,
    stepRemote,
    setRemoteVolume,
    setRemoteMute,
    refreshNodeDevices,
  };
}

export type CastController = ReturnType<typeof useCast>;
