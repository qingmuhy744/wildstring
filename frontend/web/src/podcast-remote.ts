import { api, ApiError, type Track } from './api';
import type { PodcastEpisode, PodcastSummary } from './podcasts';
import type { PodcastPreference } from './podcast-continuation';
import { podcastEpisodeToTrack, type PodcastEpisodeTrackSource } from './podcast-track';

export type QueueOrigin = 'manual' | 'rule';
export type NewEpisodeAction = 'queue_last' | 'queue_next' | 'ignore';

export interface RemoteQueueItem {
  episode_id: string;
  origin: QueueOrigin;
  added_at?: string;
}

export interface QueueWriteResult {
  version: number;
  items: RemoteQueueItem[];
  notice: string;
}

export interface RemoteQueue extends Omit<QueueWriteResult, 'notice'> {
  device_id: string;
  updated_at: string | null;
  /** `queue_full` when an automatic batch was refused because the queue is at the cap. */
  notice?: string;
}

export interface ShowQueuePreference {
  action: NewEpisodeAction;
  auto_limit: number;
  order: PodcastPreference['order'];
  skip_completed: boolean;
  auto_continue: boolean;
}

export interface QueuePreferences {
  default_action: NewEpisodeAction;
  auto_limit: number;
  auto_continue?: boolean;
  shows: Record<string, ShowQueuePreference>;
}

const deviceKey = 'wildstring:device-id';

/** Stored `inbox` from older servers is the tail of the queue. */
export function normalizeDeliveryAction(action: string | undefined): NewEpisodeAction {
  if (action === 'queue_next' || action === 'ignore' || action === 'queue_last') return action;
  return 'queue_last';
}

/**
 * Append, or insert for play-next. An episode already in the queue stays put on append.
 * Play-next of the loaded episode does nothing. Otherwise play-next inserts after that
 * episode when it is queued, or at the front. A newly placed row is manual.
 * Returns the same array when nothing changes.
 */
export function placeQueuedEpisode(
  items: RemoteQueueItem[],
  episodeId: string,
  next: boolean,
  currentEpisodeId?: string | null,
): RemoteQueueItem[] {
  if (!episodeId || (next && currentEpisodeId && episodeId === currentEpisodeId)) return items;
  const existing = items.find((item) => item.episode_id === episodeId);
  if (!next && existing) return items;
  const rest = items.filter((item) => item.episode_id !== episodeId);
  const entry: RemoteQueueItem = existing
    ? { ...existing, origin: 'manual' }
    : { episode_id: episodeId, origin: 'manual' };
  if (!next) return [...rest, entry];
  const at = currentEpisodeId ? rest.findIndex((item) => item.episode_id === currentEpisodeId) : -1;
  const index = at >= 0 ? at + 1 : 0;
  return [...rest.slice(0, index), entry, ...rest.slice(index)];
}

export function podcastDeviceId() {
  try {
    const existing = localStorage.getItem(deviceKey);
    if (existing) return existing;
    const created = crypto.randomUUID();
    localStorage.setItem(deviceKey, created);
    return created;
  } catch {
    return 'web';
  }
}

export function getPodcastQueue() {
  return api<RemoteQueue>('/podcasts/queue');
}

export async function putPodcastQueue(version: number, items: RemoteQueueItem[]) {
  const normalized = items.map((item) =>
    item.added_at
      ? { episode_id: item.episode_id, origin: item.origin, added_at: item.added_at }
      : { episode_id: item.episode_id, origin: item.origin },
  );
  try {
    return await api<QueueWriteResult>('/podcasts/queue', {
      method: 'PUT',
      body: JSON.stringify({ version, device_id: podcastDeviceId(), items: normalized }),
    });
  } catch (error) {
    if (
      error instanceof ApiError &&
      error.status === 422 &&
      normalized.some((item) => 'added_at' in item)
    ) {
      const legacy = normalized.map(({ episode_id, origin }) => ({ episode_id, origin }));
      return api<QueueWriteResult>('/podcasts/queue', {
        method: 'PUT',
        body: JSON.stringify({ version, device_id: podcastDeviceId(), items: legacy }),
      });
    }
    throw error;
  }
}

export interface EpisodeFavoriteResponse {
  episode_id: string;
  favorite: boolean;
  loved: boolean;
}

export function favoritePodcastEpisode(id: string, loved: boolean) {
  return api<EpisodeFavoriteResponse>(`/podcasts/episodes/${encodeURIComponent(id)}/favorite`, {
    method: 'PUT',
    body: JSON.stringify({ favorite: loved, loved }),
  });
}

export async function getQueuePreferences() {
  const body = await api<QueuePreferences>('/podcasts/queue/preferences');
  const shows = Object.fromEntries(
    Object.entries(body.shows || {}).map(([id, pref]) => [
      id,
      { ...pref, action: normalizeDeliveryAction(pref.action) },
    ]),
  );
  return { ...body, default_action: normalizeDeliveryAction(body.default_action), shows };
}

export function putQueuePreferences(body: QueuePreferences) {
  return api<QueuePreferences>('/podcasts/queue/preferences', {
    method: 'PUT',
    body: JSON.stringify(body),
  });
}

let preferenceWriteChain: Promise<unknown> = Promise.resolve();

function serializePreferenceWrite<T>(task: () => Promise<T>): Promise<T> {
  const next = preferenceWriteChain.then(task, task);
  preferenceWriteChain = next.catch(() => {});
  return next;
}

export function saveShowPlaybackPreference(showId: string, preference: PodcastPreference) {
  return serializePreferenceWrite(async () => {
    const current = await getQueuePreferences();
    const previous = current.shows[showId];
    current.shows[showId] = {
      action: previous?.action ?? current.default_action,
      auto_limit: previous?.auto_limit ?? current.auto_limit,
      order: preference.order,
      skip_completed: preference.skipCompleted,
      auto_continue: preference.order !== 'off',
    };
    return putQueuePreferences(current);
  });
}

function deliveryDefaults(current: QueuePreferences): ShowQueuePreference {
  const autoContinue = current.auto_continue !== false;
  return {
    action: current.default_action,
    auto_limit: current.auto_limit,
    order: autoContinue ? 'follow' : 'off',
    skip_completed: true,
    auto_continue: autoContinue,
  };
}

export function saveShowDelivery(showId: string, action: NewEpisodeAction, autoLimit?: number) {
  return serializePreferenceWrite(async () => {
    const current = await getQueuePreferences();
    const previous = current.shows[showId] ?? deliveryDefaults(current);
    current.shows[showId] = { ...previous, action, auto_limit: autoLimit ?? previous.auto_limit };
    return putQueuePreferences(current);
  });
}

export function isQueueConflict(error: unknown): error is ApiError {
  return (
    error instanceof ApiError && error.status === 409 && error.code === 'podcast_queue_conflict'
  );
}

export function queueConflictVersion(error: unknown) {
  if (!isQueueConflict(error)) return undefined;
  const version = (error.detail as { current?: { version?: unknown } } | undefined)?.current
    ?.version;
  return typeof version === 'number' ? version : null;
}

export function saveQueueDefaults(action: NewEpisodeAction, followed: PodcastSummary[]) {
  return serializePreferenceWrite(async () => {
    const current = await getQueuePreferences();
    // The API applies the account fallback dynamically. Keep existing follows on their old rule
    // in the same preferences write that changes the default for future follows.
    for (const { id } of followed) {
      current.shows[id] ??= deliveryDefaults(current);
    }
    current.default_action = action;
    return putQueuePreferences(current);
  });
}

export function readPodcastEpisode(id: string, signal?: AbortSignal) {
  return api<PodcastEpisode & { podcast_title: string; author: string; cover_url: string }>(
    `/podcasts/episodes/${encodeURIComponent(id)}`,
    { signal },
  );
}

type QueueEpisode = PodcastEpisodeTrackSource & {
  podcast_id: string;
  podcast_title: string;
  author: string;
  cover_url: string;
};

function queueTrack(episode: QueueEpisode) {
  return podcastEpisodeToTrack(episode, {
    id: episode.podcast_id,
    title: episode.podcast_title,
    author: episode.author,
    cover_url: episode.cover_url,
  });
}

export async function readPodcastTrack(id: string, signal?: AbortSignal) {
  return queueTrack(await readPodcastEpisode(id, signal));
}

export async function readQueueEpisodes(items: RemoteQueueItem[], signal?: AbortSignal) {
  if (!items.length) return new Map<string, QueueEpisode>();
  const episodes = await api<QueueEpisode[]>('/podcasts/queue/resolve', {
    method: 'POST',
    body: JSON.stringify({ episode_ids: items.map((item) => item.episode_id) }),
    signal,
  });
  return new Map(episodes.map((episode) => [episode.id, episode]));
}

export async function resolveQueuedTracks(
  items: RemoteQueueItem[],
  signal?: AbortSignal,
): Promise<Track[]> {
  const episodes = await readQueueEpisodes(items, signal);
  return items.map((item) => {
    const episode = episodes.get(item.episode_id);
    if (!episode) throw new Error('episode_not_found');
    return { ...queueTrack(episode), podcast_queue_origin: item.origin };
  });
}
