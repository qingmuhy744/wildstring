import type { Player } from './player';
import { Menu } from '@base-ui/react/menu';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { Icon } from './icons';
import type { PodcastEpisode, PodcastSummary } from './podcasts';
import {
  getPodcastQueue,
  getQueuePreferences,
  isQueueConflict,
  normalizeDeliveryAction,
  putPodcastQueue,
  queueConflictVersion,
  saveQueueDefaults,
  saveShowDelivery,
  type NewEpisodeAction,
  type QueueWriteResult,
  type RemoteQueue,
} from './podcast-remote';

const ACTION_KEYS: { value: NewEpisodeAction; key: string }[] = [
  { value: 'ignore', key: 'actionIgnore' },
  { value: 'queue_last', key: 'actionQueueLast' },
  { value: 'queue_next', key: 'actionQueueNext' },
];

function ActionSelect({
  label,
  ariaLabel,
  hideLabel,
  value,
  disabled,
  onChange,
}: {
  label: string;
  ariaLabel?: string;
  hideLabel?: boolean;
  value: NewEpisodeAction;
  disabled?: boolean;
  onChange: (value: NewEpisodeAction) => void;
}) {
  const { t } = useTranslation();
  const normalizedValue = normalizeDeliveryAction(value);
  const selectNode = (
    <select
      className="podcast-select"
      aria-label={ariaLabel || label}
      value={normalizedValue}
      disabled={disabled}
      onChange={(event) => onChange(event.target.value as NewEpisodeAction)}
    >
      {ACTION_KEYS.map((item) => (
        <option key={item.value} value={item.value}>
          {t(`podcastInbox.${item.key}`)}
        </option>
      ))}
    </select>
  );
  if (hideLabel) return selectNode;
  return (
    <label>
      {label}
      {selectNode}
    </label>
  );
}

export function PodcastFollowMenu({
  showId,
  onAutoDownload,
}: {
  showId: string;
  onAutoDownload: () => void;
}) {
  const { t } = useTranslation();
  const [action, setAction] = useState<NewEpisodeAction | null>(null);
  const [status, setStatus] = useState<'loading' | 'ready' | 'error'>('loading');
  const [reloadKey, setReloadKey] = useState(0);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    const controller = new AbortController();
    setStatus('loading');
    void getQueuePreferences()
      .then((prefs) => {
        if (controller.signal.aborted) return;
        const show = prefs.shows[showId];
        setAction(show?.action ?? prefs.default_action);
        setStatus('ready');
      })
      .catch(() => {
        if (!controller.signal.aborted) setStatus('error');
      });
    return () => controller.abort();
  }, [showId, reloadKey]);

  async function save(nextAction: NewEpisodeAction) {
    if (saving || nextAction === action) return;
    const previous = action;
    setSaving(true);
    setAction(nextAction);
    try {
      await saveShowDelivery(showId, nextAction);
      setStatus('ready');
    } catch {
      setAction(previous);
      setStatus('error');
    } finally {
      setSaving(false);
    }
  }

  return (
    <>
      <Menu.Root modal={false}>
        <Menu.Trigger
          className="podcast-follow-btn"
          aria-busy={status === 'loading' || saving}
          disabled={status === 'loading'}
        >
          {action === 'queue_last'
            ? t('podcastInbox.followingLast')
            : action === 'queue_next'
              ? t('podcastInbox.followingNext')
              : t('podcastInbox.followedStatus')}
          <Icon name="down" />
        </Menu.Trigger>
        <Menu.Portal>
          <Menu.Positioner
            className="menu-positioner"
            align="start"
            sideOffset={4}
            collisionPadding={8}
          >
            <Menu.Popup
              className="row-action-menu podcast-follow-menu"
              aria-label={t('podcastInbox.followedStatus')}
            >
              {action && (
                <Menu.RadioGroup
                  aria-label={t('podcastInbox.deliveryLabel')}
                  value={action}
                  onValueChange={save}
                  disabled={saving}
                >
                  <div className="podcast-rule-heading">{t('podcastInbox.deliveryLabel')}</div>
                  {ACTION_KEYS.map((item) => (
                    <Menu.RadioItem key={item.value} value={item.value} closeOnClick>
                      {item.value === 'ignore'
                        ? t('podcastInbox.followOnly')
                        : t(`podcastInbox.${item.key}`)}
                      <Menu.RadioItemIndicator aria-hidden="true">✓</Menu.RadioItemIndicator>
                    </Menu.RadioItem>
                  ))}
                </Menu.RadioGroup>
              )}
              <Menu.Item nativeButton render={<button type="button" />} onClick={onAutoDownload}>
                {t('podcasts.autoDownload')}
              </Menu.Item>
            </Menu.Popup>
          </Menu.Positioner>
        </Menu.Portal>
      </Menu.Root>
      {status === 'error' && (
        <p className="podcast-settings-error podcast-rule-error" role="alert">
          {action ? t('podcastInbox.saveDeliveryFailed') : t('podcastInbox.readDeliveryFailed')}
          <button
            type="button"
            disabled={saving}
            onClick={() => setReloadKey((value) => value + 1)}
          >
            {t('podcastInbox.retry')}
          </button>
        </p>
      )}
    </>
  );
}

export function PodcastQueueDefaults() {
  const { t } = useTranslation();
  const [action, setAction] = useState<NewEpisodeAction>('queue_last');
  const [status, setStatus] = useState<'loading' | 'ready' | 'error'>('loading');
  const [reloadKey, setReloadKey] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    setStatus('loading');
    void getQueuePreferences()
      .then((prefs) => {
        if (controller.signal.aborted) return;
        setAction(normalizeDeliveryAction(prefs.default_action));
        setStatus('ready');
      })
      .catch(() => {
        if (!controller.signal.aborted) setStatus('error');
      });
    return () => controller.abort();
  }, [reloadKey]);

  async function save(nextAction: NewEpisodeAction) {
    const previous = action;
    setAction(nextAction);
    try {
      await saveQueueDefaults(nextAction);
      setStatus('ready');
    } catch {
      setAction(previous);
      setStatus('error');
    }
  }

  return (
    <div className="podcast-settings-section podcast-queue-defaults">
      {status === 'loading' ? (
        <p role="status">{t('podcastInbox.readingDelivery')}</p>
      ) : (
        <ActionSelect
          label={t('podcastInbox.defaultDeliveryLabel')}
          value={action}
          onChange={(value) => void save(value)}
        />
      )}
      {status === 'error' && (
        <p className="podcast-settings-error" role="alert">
          {t('podcastInbox.readDeliveryFailed')}
          <button type="button" onClick={() => setReloadKey((value) => value + 1)}>
            {t('podcastInbox.retry')}
          </button>
        </p>
      )}
    </div>
  );
}

interface UnifiedPendingRow {
  episode_id: string;
  addedAt: string;
  origin: 'manual' | 'rule';
  title: string;
  showTitle?: string;
  episode?: PodcastEpisode;
  show?: PodcastSummary;
}

export function PodcastInboxDialog({
  onClose,
  onBrowse,
  onPlayQueue,
}: {
  onClose: () => void;
  onBrowse: () => void;
  onPlayQueue: Player['playPodcastQueue'];
}) {
  const { t } = useTranslation();
  const [tab, setTab] = useState<'episodes' | 'rules'>('episodes');
  const [rows, setRows] = useState<UnifiedPendingRow[]>([]);
  const [queueVersion, setQueueVersion] = useState(0);
  const [followedShows, setFollowedShows] = useState<PodcastSummary[]>([]);
  const [defaultAction, setDefaultAction] = useState<NewEpisodeAction>('queue_last');
  const [showActions, setShowActions] = useState<Record<string, NewEpisodeAction>>({});
  const [prefsError, setPrefsError] = useState(false);
  const [selectedShows, setSelectedShows] = useState<string[]>([]);
  const [bulkBusy, setBulkBusy] = useState(false);
  const [savingShow, setSavingShow] = useState(false);
  const [conflict, setConflict] = useState<{
    serverVersion: number | null;
    localRows: UnifiedPendingRow[];
  } | null>(null);
  const [conflictBusy, setConflictBusy] = useState(false);
  const [status, setStatus] = useState<'loading' | 'ready' | 'error'>('loading');
  const [problem, setProblem] = useState('');
  const [queueFull, setQueueFull] = useState(false);
  const pointerDrag = useRef<number | null>(null);
  const loadGeneration = useRef(0);

  async function load(savedQueue?: RemoteQueue | QueueWriteResult) {
    const generation = ++loadGeneration.current;
    if (!savedQueue) setStatus('loading');
    setProblem('');
    try {
      const [remoteQueue, prefsResult, followedResult] = await Promise.all([
        savedQueue ?? getPodcastQueue(),
        getQueuePreferences().then(
          (value) => ({ ok: true as const, value }),
          () => ({ ok: false as const }),
        ),
        api<PodcastSummary[]>('/podcasts').then(
          (value) => ({ ok: true as const, value }),
          () => ({ ok: false as const }),
        ),
      ]);
      const followed = followedResult.ok ? followedResult.value : [];
      const podcastCache = new Map<string, Promise<PodcastSummary>>();
      for (const show of followed) {
        podcastCache.set(show.id, Promise.resolve(show));
      }
      const fetchShow = (podcastId: string) => {
        const cached = podcastCache.get(podcastId);
        if (cached) return cached;
        const request = api<{ podcast: PodcastSummary }>(
          `/podcasts/${encodeURIComponent(podcastId)}`,
        ).then((detail) => detail.podcast);
        podcastCache.set(podcastId, request);
        return request;
      };
      const resolvedQueue = await Promise.all(
        remoteQueue.items.map(async (item): Promise<UnifiedPendingRow> => {
          try {
            const episode = await api<PodcastEpisode>(
              `/podcasts/episodes/${encodeURIComponent(item.episode_id)}`,
            );
            const show = await fetchShow(episode.podcast_id);
            return {
              episode_id: item.episode_id,
              addedAt: item.added_at ?? '',
              origin: item.origin,
              title: episode.title,
              showTitle: show.title,
              episode,
              show,
            };
          } catch {
            return {
              episode_id: item.episode_id,
              addedAt: item.added_at ?? '',
              origin: item.origin,
              title: t('podcastInbox.unreadableEpisode'),
            };
          }
        }),
      );
      if (generation !== loadGeneration.current) return;
      setRows(resolvedQueue);
      setQueueVersion(remoteQueue.version);
      setQueueFull(remoteQueue.notice === 'queue_full');
      setConflict(null);
      if (prefsResult.ok && followedResult.ok) {
        const prefs = prefsResult.value;
        const nextShowActions: Record<string, NewEpisodeAction> = {};
        for (const show of followed) {
          nextShowActions[show.id] = normalizeDeliveryAction(
            prefs.shows?.[show.id]?.action ?? prefs.default_action,
          );
        }
        for (const [id, pref] of Object.entries(prefs.shows || {})) {
          nextShowActions[id] = normalizeDeliveryAction(pref.action);
        }
        const sortedShows = [...followed].sort((a, b) =>
          Boolean(a.followed) === Boolean(b.followed) ? 0 : a.followed ? -1 : 1,
        );
        setFollowedShows(sortedShows);
        setDefaultAction(normalizeDeliveryAction(prefs.default_action));
        setShowActions(nextShowActions);
        setPrefsError(false);
      } else {
        setFollowedShows([]);
        setPrefsError(true);
      }
      setStatus('ready');
    } catch {
      if (generation === loadGeneration.current) setStatus('error');
    }
  }

  useEffect(() => {
    void load();
  }, []);

  useEffect(() => {
    const synced = (event: Event) => {
      void load((event as CustomEvent<QueueWriteResult>).detail);
    };
    window.addEventListener('wildstring:podcast-queue-saved', synced);
    return () => window.removeEventListener('wildstring:podcast-queue-saved', synced);
  }, []);

  const [starting, setStarting] = useState<string | null>(null);
  async function playPending(episodeId?: string) {
    setStarting(episodeId ?? 'all');
    setProblem('');
    try {
      const result = await onPlayQueue(episodeId);
      if (result === 'started') onClose();
      if (result === 'empty') setProblem(t('podcastInbox.noPlayableEpisodes'));
      if (result === 'failed') setProblem(t('podcastInbox.queueReadFailed'));
    } catch {
      setProblem(t(episodeId ? 'podcastInbox.playEpisodeFailed' : 'podcastInbox.playQueueFailed'));
    } finally {
      setStarting(null);
    }
  }

  function serializeQueueRows(list: UnifiedPendingRow[]) {
    return list.map((entry) => ({
      episode_id: entry.episode_id,
      origin: entry.origin,
      added_at: entry.addedAt,
    }));
  }

  async function removeRow(item: UnifiedPendingRow) {
    if (conflict || conflictBusy) return;
    const remaining = rows.filter((entry) => entry.episode_id !== item.episode_id);
    setProblem('');
    try {
      const saved = await putPodcastQueue(queueVersion, serializeQueueRows(remaining));
      setQueueVersion(saved.version);
      setQueueFull(saved.notice === 'queue_full');
      window.dispatchEvent(new CustomEvent('wildstring:podcast-queue-updated', { detail: saved }));
      setRows(remaining);
    } catch (error) {
      if (isQueueConflict(error)) {
        setRows(remaining);
        setConflict({
          serverVersion: queueConflictVersion(error) ?? null,
          localRows: remaining,
        });
        return;
      }
      setProblem(t('podcastInbox.removeFailed'));
    }
  }

  async function moveRow(from: number, to: number) {
    if (conflict || conflictBusy || from === to || to < 0 || to >= rows.length) return;
    const previous = rows;
    const next = [...rows];
    const [moved] = next.splice(from, 1);
    next.splice(to, 0, { ...moved, origin: 'manual' });
    setRows(next);
    setProblem('');
    try {
      const saved = await putPodcastQueue(queueVersion, serializeQueueRows(next));
      setQueueVersion(saved.version);
      window.dispatchEvent(new CustomEvent('wildstring:podcast-queue-updated', { detail: saved }));
    } catch (error) {
      if (isQueueConflict(error)) {
        setConflict({
          serverVersion: queueConflictVersion(error) ?? null,
          localRows: next,
        });
        return;
      }
      setRows(previous);
      setProblem(t('podcastInbox.reorderFailed'));
    }
  }

  async function useServerQueue() {
    if (!conflict || conflictBusy) return;
    setConflictBusy(true);
    setProblem('');
    try {
      const fresh = await getPodcastQueue();
      window.dispatchEvent(new CustomEvent('wildstring:podcast-queue-updated', { detail: fresh }));
      await load(fresh);
      setConflict(null);
    } catch {
      setProblem(t('podcastInbox.readInboxFailed'));
    } finally {
      setConflictBusy(false);
    }
  }

  async function overwriteWithLocalQueue() {
    if (!conflict || conflictBusy) return;
    setConflictBusy(true);
    setProblem('');
    try {
      const targetVersion = conflict.serverVersion ?? (await getPodcastQueue()).version;
      const saved = await putPodcastQueue(targetVersion, serializeQueueRows(conflict.localRows));
      setQueueVersion(saved.version);
      setQueueFull(saved.notice === 'queue_full');
      setRows(conflict.localRows);
      setConflict(null);
      window.dispatchEvent(new CustomEvent('wildstring:podcast-queue-updated', { detail: saved }));
    } catch (error) {
      if (isQueueConflict(error)) {
        setConflict({
          serverVersion: queueConflictVersion(error) ?? null,
          localRows: conflict.localRows,
        });
        return;
      }
      setProblem(t('podcastInbox.reorderFailed'));
    } finally {
      setConflictBusy(false);
    }
  }

  function keepLocalQueue() {
    if (!conflict || conflictBusy) return;
    setRows(conflict.localRows);
    setConflict(null);
    setProblem(t('podcastInbox.localOrderRetained'));
  }

  async function updateShowDelivery(showId: string, nextAction: NewEpisodeAction) {
    if (savingShow || bulkBusy) return;
    const previous = showActions[showId] ?? defaultAction;
    setSavingShow(true);
    setProblem('');
    setShowActions((current) => ({ ...current, [showId]: nextAction }));
    try {
      await saveShowDelivery(showId, nextAction);
    } catch {
      setShowActions((current) => ({ ...current, [showId]: previous }));
      setProblem(t('podcastInbox.saveShowDeliveryFailed'));
    } finally {
      setSavingShow(false);
    }
  }

  /** Applies one action to every selected show at once; rows that fail roll back individually. */
  async function updateSelectedDelivery(nextAction: NewEpisodeAction) {
    if (!selectedShows.length || bulkBusy || savingShow) return;
    const targets = [...selectedShows];
    const previous = { ...showActions };
    setBulkBusy(true);
    setProblem('');
    setShowActions((current) => {
      const next = { ...current };
      for (const id of targets) next[id] = nextAction;
      return next;
    });
    const results = await Promise.allSettled(targets.map((id) => saveShowDelivery(id, nextAction)));
    const failed = targets.filter((_, index) => results[index].status === 'rejected');
    setShowActions((current) => {
      const next = { ...current };
      for (const id of failed) {
        if (previous[id]) next[id] = previous[id];
        else delete next[id];
      }
      return next;
    });
    setBulkBusy(false);
    if (failed.length) setProblem(t('podcastInbox.bulkDeliveryFailed', { count: failed.length }));
    else setSelectedShows([]);
  }

  function toggleShowSelection(showId: string) {
    setSelectedShows((current) =>
      current.includes(showId) ? current.filter((id) => id !== showId) : [...current, showId],
    );
  }

  const playableCount = rows.filter((item) => item.episode && item.show).length;
  const sortedRuleShows = [...followedShows].sort((a, b) => {
    const actionA = showActions[a.id] ?? defaultAction;
    const actionB = showActions[b.id] ?? defaultAction;
    const activeA = actionA !== 'ignore' ? 0 : 1;
    const activeB = actionB !== 'ignore' ? 0 : 1;
    if (activeA !== activeB) return activeA - activeB;
    return Boolean(a.followed) === Boolean(b.followed) ? 0 : a.followed ? -1 : 1;
  });

  return (
    <div className="podcasts-modal-backdrop" onClick={onClose}>
      <div
        className="podcasts-modal podcast-inbox"
        role="dialog"
        aria-modal="true"
        aria-labelledby="podcast-inbox-title"
        onClick={(event) => event.stopPropagation()}
      >
        <div className="podcast-inbox-header">
          <h3 id="podcast-inbox-title">{t('podcastInbox.inboxTitle')}</h3>
          {status === 'ready' && playableCount > 0 && (
            <button
              type="button"
              className="podcasts-action-btn primary"
              disabled={starting !== null}
              onClick={() => void playPending()}
            >
              {t(starting === 'all' ? 'podcastInbox.preparing' : 'podcastInbox.playAll')}
            </button>
          )}
        </div>
        {status === 'ready' && (
          <div
            className="podcast-inbox-tabs"
            role="tablist"
            aria-label={t('podcastInbox.inboxTitle')}
          >
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'episodes'}
              className={`podcast-inbox-tab${tab === 'episodes' ? ' active' : ''}`}
              onClick={() => setTab('episodes')}
            >
              {t('podcastInbox.pendingEpisodesTitle')} <small>{rows.length}</small>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'rules'}
              className={`podcast-inbox-tab${tab === 'rules' ? ' active' : ''}`}
              onClick={() => setTab('rules')}
            >
              {t('podcastInbox.autoQueueSectionTitle')}
              {!prefsError && <small>{followedShows.length}</small>}
            </button>
          </div>
        )}
        {status === 'loading' && (
          <div
            className="podcast-inbox-list"
            role="status"
            aria-label={t('podcastInbox.readingInboxAria')}
          >
            <span className="podcast-inbox-skeleton" />
            <span className="podcast-inbox-skeleton" />
            <span className="podcast-inbox-skeleton" />
          </div>
        )}
        {status === 'error' && (
          <div role="alert">
            <p>{t('podcastInbox.readInboxFailed')}</p>
            <button type="button" className="podcasts-action-btn" onClick={() => void load()}>
              {t('podcastInbox.retry')}
            </button>
          </div>
        )}
        {problem && (
          <p className="podcast-inbox-problem" role="alert">
            {problem}
          </p>
        )}
        {status === 'ready' && conflict && tab === 'episodes' && (
          <div className="podcast-inbox-conflict" role="alert">
            <p>{t('podcastInbox.queueConflict')}</p>
            <div className="podcast-inbox-conflict-actions">
              <button
                type="button"
                className="podcasts-action-btn primary"
                disabled={conflictBusy}
                onClick={() => void useServerQueue()}
              >
                {t('podcastInbox.useServerQueue')}
              </button>
              <button
                type="button"
                className="podcasts-action-btn"
                disabled={conflictBusy}
                onClick={() => void overwriteWithLocalQueue()}
              >
                {t('podcastInbox.overwriteWithLocalQueue')}
              </button>
              <button
                type="button"
                className="podcasts-action-btn"
                disabled={conflictBusy}
                onClick={keepLocalQueue}
              >
                {t('podcastInbox.keepLocalQueue')}
              </button>
            </div>
          </div>
        )}
        {status === 'ready' && queueFull && (
          <p className="podcast-inbox-problem" role="status">
            {t('podcastInbox.queueFull')}
          </p>
        )}
        {status === 'ready' && tab === 'episodes' && !rows.length && (
          <div className="podcasts-empty" role="status">
            <p>{t('podcastInbox.emptyInbox')}</p>
            <button type="button" className="podcasts-action-btn" onClick={onBrowse}>
              {t('podcastInbox.browseShows')}
            </button>
          </div>
        )}
        {status === 'ready' && tab === 'episodes' && rows.length > 0 && (
          <section
            className="podcast-inbox-section"
            aria-label={t('podcastInbox.pendingSectionAria')}
          >
            <ul className="podcast-inbox-list">
              {rows.map((item, index) => (
                <li className="podcast-inbox-item" key={item.episode_id} data-pending-index={index}>
                  <span
                    className="podcast-inbox-handle"
                    aria-hidden="true"
                    onPointerDown={(event) => {
                      if (event.pointerType === 'mouse') return;
                      pointerDrag.current = index;
                      event.currentTarget.setPointerCapture(event.pointerId);
                    }}
                    onPointerUp={(event) => {
                      const from = pointerDrag.current;
                      pointerDrag.current = null;
                      if (from === null) return;
                      const target = document
                        .elementFromPoint(event.clientX, event.clientY)
                        ?.closest<HTMLElement>('[data-pending-index]');
                      const to = Number(target?.dataset.pendingIndex);
                      if (Number.isInteger(to) && to !== from) void moveRow(from, to);
                    }}
                    onPointerCancel={() => {
                      pointerDrag.current = null;
                    }}
                  >
                    ⠿
                  </span>
                  <div className="podcast-inbox-copy">
                    <strong>{item.title}</strong>
                    {item.showTitle && <span>{item.showTitle}</span>}
                  </div>
                  <div className="podcast-inbox-actions">
                    <span
                      className="podcast-inbox-reorder"
                      role="group"
                      aria-label={t('podcastInbox.reorderAria', { title: item.title })}
                    >
                      <button
                        type="button"
                        aria-label={t('podcastInbox.moveUp', { title: item.title })}
                        disabled={Boolean(conflict) || conflictBusy || index === 0}
                        onClick={() => void moveRow(index, index - 1)}
                      >
                        ↑
                      </button>
                      <button
                        type="button"
                        aria-label={t('podcastInbox.moveDown', { title: item.title })}
                        disabled={Boolean(conflict) || conflictBusy || index === rows.length - 1}
                        onClick={() => void moveRow(index, index + 1)}
                      >
                        ↓
                      </button>
                    </span>
                    {item.episode && item.show && (
                      <button
                        type="button"
                        className="podcasts-action-btn"
                        disabled={starting !== null}
                        onClick={() => void playPending(item.episode_id)}
                      >
                        {t(
                          starting === item.episode_id
                            ? 'podcastInbox.preparing'
                            : 'podcastInbox.play',
                        )}
                      </button>
                    )}
                    <button
                      type="button"
                      className="podcasts-action-btn"
                      disabled={Boolean(conflict) || conflictBusy}
                      onClick={() => void removeRow(item)}
                    >
                      {t('podcastInbox.remove')}
                    </button>
                  </div>
                </li>
              ))}
            </ul>
          </section>
        )}
        {status === 'ready' && tab === 'rules' && (
          <section
            className="podcast-inbox-section"
            aria-label={t('podcastInbox.autoQueueSectionAria')}
          >
            {prefsError ? (
              <div className="podcast-inbox-rules-error" role="alert">
                <p>{t('podcastInbox.readDeliveryFailed')}</p>
                <button type="button" className="podcasts-action-btn" onClick={() => void load()}>
                  {t('podcastInbox.retry')}
                </button>
              </div>
            ) : sortedRuleShows.length === 0 ? (
              <div className="podcasts-empty" role="status">
                <p>{t('podcastInbox.emptyInbox')}</p>
                <button type="button" className="podcasts-action-btn" onClick={onBrowse}>
                  {t('podcastInbox.browseShows')}
                </button>
              </div>
            ) : (
              <>
                <div className="podcast-inbox-bulk-bar">
                  <label className="podcast-inbox-select-all">
                    <input
                      type="checkbox"
                      checked={
                        selectedShows.length > 0 && selectedShows.length === sortedRuleShows.length
                      }
                      onChange={(event) =>
                        setSelectedShows(
                          event.target.checked ? sortedRuleShows.map((show) => show.id) : [],
                        )
                      }
                    />
                    {t('podcastInbox.selectAllShows')}
                  </label>
                  {selectedShows.length > 0 && (
                    <div className="podcast-inbox-bulk-actions" role="group">
                      <span className="podcast-inbox-bulk-count">
                        {t('podcastInbox.selectedShows', { count: selectedShows.length })}
                      </span>
                      <button
                        type="button"
                        disabled={bulkBusy || savingShow}
                        onClick={() => void updateSelectedDelivery('queue_last')}
                      >
                        {t('podcastInbox.actionQueueLast')}
                      </button>
                      <button
                        type="button"
                        disabled={bulkBusy || savingShow}
                        onClick={() => void updateSelectedDelivery('ignore')}
                      >
                        {t('podcastInbox.actionIgnore')}
                      </button>
                      <button
                        type="button"
                        className="podcast-inbox-bulk-clear"
                        disabled={bulkBusy || savingShow}
                        onClick={() => setSelectedShows([])}
                      >
                        {t('podcastInbox.clearSelection')}
                      </button>
                    </div>
                  )}
                </div>
                <ul className="podcast-inbox-list">
                  {sortedRuleShows.map((show) => {
                    const currentAction = showActions[show.id] ?? defaultAction;
                    const selected = selectedShows.includes(show.id);
                    return (
                      <li
                        className={`podcast-inbox-item compact${selected ? ' selected' : ''}`}
                        key={`delivery-${show.id}`}
                      >
                        <input
                          type="checkbox"
                          className="podcast-inbox-select"
                          checked={selected}
                          aria-label={t('podcastInbox.selectShowAria', { title: show.title })}
                          onChange={() => toggleShowSelection(show.id)}
                        />
                        <div className="podcast-inbox-copy">
                          <strong>{show.title}</strong>
                        </div>
                        <div className="podcast-inbox-actions">
                          <ActionSelect
                            label={t('podcastInbox.deliveryLabel')}
                            ariaLabel={t('podcastInbox.showDeliveryAria', { title: show.title })}
                            hideLabel
                            disabled={selected || bulkBusy || savingShow}
                            value={currentAction}
                            onChange={(value) => void updateShowDelivery(show.id, value)}
                          />
                        </div>
                      </li>
                    );
                  })}
                </ul>
              </>
            )}
          </section>
        )}
        <button type="button" className="modal-cancel-btn" onClick={onClose}>
          {t('podcastInbox.close')}
        </button>
      </div>
    </div>
  );
}
