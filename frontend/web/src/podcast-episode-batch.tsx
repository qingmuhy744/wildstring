import { TranscriptionMode } from './transcription-mode';
import type { ContentMode } from './podcast-transcription';
import { Menu } from '@base-ui/react/menu';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError } from './api';
import { Icon } from './icons';
import { COLLECTION_LIMIT } from './playback-state';
import type { EpisodeFavorites } from './podcast-favorites';
import { getPodcastQueue, putPodcastQueue, isQueueConflict } from './podcast-remote';
import { progressDeviceId, storeManualProgress, type EpisodeProgress } from './podcast-progress';
import {
  BatchConfirmation,
  TranscriptSummary,
  type TranscriptPreview,
} from './podcast-transcript-batch';

type Item = { id: string; version: number; saved: boolean; completed: boolean; favorite: boolean };
export type EpisodeSelection = { ids: Set<string>; locked: boolean };
type Action =
  | 'queue'
  | 'transcribe'
  | 'save'
  | 'release'
  | 'complete'
  | 'uncomplete'
  | 'favorite'
  | 'unfavorite';
type Confirmation = 'release' | 'save' | TranscriptPreview;

export function EpisodeBatchBar({
  podcastId,
  query,
  userId,
  canTranscribe,
  selection,
  setSelection,
  favorites,
  onNotice,
  onRefresh,
  onExit,
}: {
  podcastId: string;
  query: string;
  userId: string;
  canTranscribe: boolean;
  selection: EpisodeSelection;
  setSelection: (next: EpisodeSelection) => void;
  favorites: EpisodeFavorites;
  onNotice: (message: string) => void;
  onRefresh: (downloads: boolean) => void;
  onExit: () => void;
}) {
  const { t } = useTranslation();
  const base = '/podcasts/' + encodeURIComponent(podcastId);
  const [items, setItems] = useState<Item[]>();
  const [attempt, setAttempt] = useState(0);
  const [error, setError] = useState('');
  const [mode, setMode] = useState<ContentMode>('podcast');
  const [confirm, setConfirm] = useState<Confirmation>();
  const transcriptButton = useRef<HTMLButtonElement>(null);
  const saveButton = useRef<HTMLButtonElement>(null);
  const moreButton = useRef<HTMLButtonElement>(null);
  const { ids, locked } = selection;
  const choose = (next: Set<string>) => {
    setError('');
    setSelection({ ids: next, locked: false });
  };
  useEffect(() => {
    const controller = new AbortController();
    api<Item[]>(base + '/episode-selection?' + query, { signal: controller.signal })
      .then((rows) => {
        if (controller.signal.aborted) return;
        setItems(rows);
        setSelection({ ids: new Set(), locked: false });
      })
      .catch((reason) => {
        if (!controller.signal.aborted)
          setError(
            t(
              reason instanceof ApiError && reason.status === 403
                ? 'podcasts.accessDenied'
                : 'episodeBatch.loadError',
            ),
          );
      });
    return () => controller.abort();
  }, [base, query, attempt, setSelection, t]);

  const chosen = items?.filter((item) => ids.has(item.id)) ?? [];
  const saved = chosen.filter((item) => item.saved);
  const labels = {
    queue: t('podcasts.addToQueue'),
    transcribe: t('podcastStage.generateTranscript'),
    complete: t('podcasts.markCompleted'),
    uncomplete: t('episodeBatch.uncomplete'),
    favorite: t('episodeBatch.favorite'),
    unfavorite: t('podcasts.unfavorite'),
    save: t('podcasts.saveToServer'),
    release: t('podcasts.unsave'),
  };
  const actions: (keyof typeof blocked)[] = [
    'complete',
    'uncomplete',
    'favorite',
    'unfavorite',
    'release',
  ];
  const disabled = !chosen.length || locked || favorites.pending.size > 0;
  const blocked = {
    complete: chosen.every((item) => item.completed),
    uncomplete: chosen.every((item) => !item.completed),
    favorite: chosen.every((item) => favorites.isFavorite(item)),
    unfavorite: chosen.every((item) => !favorites.isFavorite(item)),
    release: !saved.length,
  };
  const close = () => {
    const trigger =
      confirm === 'save' ? saveButton : confirm === 'release' ? moreButton : transcriptButton;
    setConfirm(undefined);
    requestAnimationFrame(() => trigger.current?.focus({ preventScroll: true }));
    setError('');
  };
  async function run(action: Action) {
    const preview = typeof confirm === 'object' ? confirm : undefined;
    const targets = action === 'release' ? saved : chosen;
    const episode_ids = preview?.episode_ids ?? targets.map((item) => item.id);
    setError('');
    setSelection({ ids, locked: true });
    try {
      let total = episode_ids.length;
      let skipped = 0;
      if (action === 'queue') {
        const queue = await getPodcastQueue();
        const existing = new Set(queue.items.map((item) => item.episode_id));
        const additions = episode_ids
          .filter((id) => !existing.has(id))
          .map((episode_id) => ({ episode_id, origin: 'manual' as const }));
        if (queue.items.length + additions.length > COLLECTION_LIMIT) {
          setError(t('episodeBatch.full', { limit: COLLECTION_LIMIT }));
          setSelection({ ids, locked: false });
          return;
        }
        total = additions.length;
        skipped = episode_ids.length - total;
        const result = total
          ? await putPodcastQueue(queue.version, queue.items.concat(additions))
          : queue;
        window.dispatchEvent(
          new CustomEvent('wildstring:podcast-queue-updated', {
            detail: result,
          }),
        );
      } else if (action === 'transcribe') {
        const request = {
          method: 'POST',
          body: JSON.stringify({ episode_ids, content_mode: mode }),
        };
        if (!preview) {
          setConfirm(await api<TranscriptPreview>(base + '/transcription-batch/preview', request));
          setSelection({ ids, locked: false });
          return;
        }
        const result = await api<{ queued: number; skipped: number }>(
          base + '/transcription-batch',
          request,
        );
        total = result.queued;
        skipped = result.skipped;
      } else {
        const marking = action === 'complete' || action === 'uncomplete';
        const result = await api<{
          progress: EpisodeProgress[];
          conflicts: Record<string, number>;
        }>(base + '/episode-actions', {
          method: 'POST',
          body: JSON.stringify({
            action,
            episode_ids,
            ...(marking
              ? {
                  versions: Object.fromEntries(chosen.map((item) => [item.id, item.version])),
                  device_id: progressDeviceId(userId),
                }
              : {}),
          }),
        });
        if (action === 'favorite' || action === 'unfavorite')
          favorites.applyMany(episode_ids, action === 'favorite');
        if (marking) {
          total = result.progress.length;
          for (const progress of result.progress) storeManualProgress(userId, progress);
          window.dispatchEvent(
            new CustomEvent('wildstring:podcast-progress-batch', { detail: result.progress }),
          );
          const conflicts = new Set(Object.keys(result.conflicts));
          if (conflicts.size) {
            setItems(
              items?.map((item) =>
                conflicts.has(item.id) ? { ...item, version: result.conflicts[item.id] } : item,
              ),
            );
            setSelection({ ids: conflicts, locked: false });
            setError(t('episodeBatch.conflict', { total, failed: conflicts.size }));
            onRefresh(false);
            return;
          }
        }
        onRefresh(action === 'save' || action === 'release');
      }
      onNotice(
        (action === 'transcribe'
          ? t('episodeBatch.queued', { total })
          : t('episodeBatch.done', { action: labels[action], total })) +
          (skipped ? t('episodeBatch.skipped', { total: skipped }) : ''),
      );
      onExit();
    } catch (reason) {
      setSelection({ ids, locked: false });
      if (isQueueConflict(reason)) setError(t('episodeBatch.queueConflict'));
      else if (reason instanceof ApiError && reason.status === 403)
        setError(t('episodeBatch.denied'));
      else if (reason instanceof ApiError && reason.status === 404)
        setError(t('episodeBatch.stale'));
      else if (reason instanceof ApiError && reason.code === 'transcription_worker_required')
        setError(t('podcastStage.transcriptNoWorkers'));
      else setError(t('episodeBatch.failed'));
    }
  }
  const confirmAction = typeof confirm === 'object' ? 'transcribe' : confirm;
  return (
    <div className="episode-batch" role="group" aria-label={t('episodeBatch.actions')}>
      {items ? (
        <>
          <label>
            <input
              type="checkbox"
              checked={chosen.length === items.length && !!items.length}
              disabled={locked || !items.length}
              ref={(node) => {
                if (node) node.indeterminate = chosen.length > 0 && chosen.length < items.length;
              }}
              onChange={(event) =>
                choose(new Set(event.target.checked ? items.map((item) => item.id) : []))
              }
            />
            {t('episodeBatch.all', { total: items.length })}
          </label>
          <span role="status">
            {locked && !confirm
              ? t('episodeBatch.submitting')
              : t('episodeBatch.selected', { total: chosen.length })}
          </span>
          <div className="episode-batch-actions">
            <button type="button" disabled={disabled} onClick={() => void run('queue')}>
              {labels.queue}
            </button>
            {canTranscribe && (
              <button
                type="button"
                ref={transcriptButton}
                disabled={disabled}
                onClick={() => void run('transcribe')}
              >
                {labels.transcribe}
              </button>
            )}
            <button
              type="button"
              ref={saveButton}
              disabled={disabled}
              onClick={() => setConfirm('save')}
            >
              {labels.save}
            </button>
            <Menu.Root modal={false}>
              <Menu.Trigger
                ref={moreButton}
                disabled={disabled}
                aria-label={t('episodeBatch.more')}
              >
                <Icon name="more" />
              </Menu.Trigger>
              <Menu.Portal>
                <Menu.Positioner className="menu-positioner" align="end" sideOffset={6}>
                  <Menu.Popup className="row-action-menu" aria-label={t('episodeBatch.more')}>
                    {actions
                      .filter((action) => !blocked[action])
                      .map((action) => (
                        <Menu.Item
                          key={action}
                          nativeButton
                          render={<button type="button" />}
                          onClick={() =>
                            action === 'release' ? setConfirm('release') : void run(action)
                          }
                        >
                          {labels[action]}
                        </Menu.Item>
                      ))}
                  </Menu.Popup>
                </Menu.Positioner>
              </Menu.Portal>
            </Menu.Root>
          </div>
        </>
      ) : error ? (
        <button
          type="button"
          onClick={() => {
            setError('');
            setAttempt(attempt + 1);
          }}
        >
          {t('podcasts.retry')}
        </button>
      ) : (
        <span role="status">{t('common.loading')}</span>
      )}
      <button
        type="button"
        className="episode-batch-exit"
        disabled={!!items && locked}
        onClick={onExit}
      >
        {t('common.cancel')}
      </button>
      {!confirm && error && <div role="alert">{error}</div>}
      {confirm && confirmAction && (
        <BatchConfirmation
          title={labels[confirmAction]}
          error={error}
          pending={locked}
          onClose={close}
          onSubmit={() => void run(confirmAction)}
          submit={
            typeof confirm === 'object'
              ? confirm.transcription_available && confirm.episode_ids.length
                ? t('episodeBatch.submit')
                : ''
              : labels[confirm]
          }
        >
          {typeof confirm === 'object' ? (
            <>
              {confirm.transcription_available && confirm.episode_ids.length > 0 && (
                <TranscriptionMode value={mode} change={setMode} disabled={locked} />
              )}
              <TranscriptSummary preview={confirm} />
            </>
          ) : (
            <p>
              {confirm === 'save'
                ? t('episodeBatch.save', { total: chosen.length })
                : t('episodeBatch.release', { total: saved.length })}
            </p>
          )}
        </BatchConfirmation>
      )}
    </div>
  );
}
