import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { time } from './api';
import { PodcastPeople } from './podcast-people';
import type { PlaybackPosition } from './playback-state';
import {
  cancelEpisodeTranscription,
  fetchEpisodeTranscript,
  PODCAST_TRANSCRIPTION_EVENT,
  startEpisodeTranscription,
  type EpisodeTranscriptResponse,
  type TranscriptionEventPayload,
} from './podcast-transcription';

import { visibleInterval } from './visible-interval';

export interface Segment {
  start: number;
  end: number;
  speaker: string;
  text: string;
}

async function readSegments(file: File): Promise<Segment[]> {
  if (file.size > 5 * 1024 * 1024) throw new Error('size');
  const rows: unknown = JSON.parse(await file.text());
  if (
    !Array.isArray(rows) ||
    !rows.length ||
    !rows.every(
      (row) =>
        row &&
        Number.isFinite(row.start) &&
        row.start >= 0 &&
        Number.isFinite(row.end) &&
        row.end > row.start &&
        typeof row.speaker === 'string' &&
        typeof row.text === 'string' &&
        row.text.trim(),
    )
  )
    throw new Error('format');
  return rows.sort((a, b) => a.start - b.start);
}

// The dialog and player observe just the open episode. Neither owns the server job.
export function useEpisodeTranscript(episodeId: string | null) {
  const { t } = useTranslation();
  const [data, setData] = useState<EpisodeTranscriptResponse | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const request = useRef(0);
  const remote = data?.episode_id === episodeId ? data : null;
  const refresh = useCallback(async () => {
    if (!episodeId) return;
    const seq = ++request.current;
    try {
      const result = await fetchEpisodeTranscript(episodeId);
      if (seq !== request.current) return;
      setData(result);
      setError('');
    } catch {
      if (seq === request.current) setError(t('podcastStage.loadTranscriptFailed'));
    }
  }, [episodeId, t]);

  useEffect(() => {
    setError('');
    setData(null);
    setBusy(false);
    if (!episodeId) return;
    void refresh();
    const onEvent = (event: Event) => {
      const detail = (event as CustomEvent<TranscriptionEventPayload>).detail;
      if (
        'episode_ids' in detail
          ? detail.episode_ids.includes(episodeId)
          : detail.episode_id === episodeId
      )
        void refresh();
    };
    window.addEventListener(PODCAST_TRANSCRIPTION_EVENT, onEvent);
    return () => {
      request.current++;
      window.removeEventListener(PODCAST_TRANSCRIPTION_EVENT, onEvent);
    };
  }, [episodeId, refresh]);

  const pending = remote?.status === 'queued' || remote?.status === 'running';
  useEffect(() => {
    if (pending && !busy) return visibleInterval(refresh, 5000);
  }, [pending, busy, refresh]);

  async function submit(action: 'generate' | 'cancel') {
    if (!episodeId || busy) return;
    const seq = ++request.current;
    setBusy(true);
    setError('');
    try {
      const response =
        action === 'cancel'
          ? await cancelEpisodeTranscription(episodeId)
          : await startEpisodeTranscription(episodeId, { force: remote?.status === 'failed' });
      if (seq === request.current) setData(response);
    } catch (reason) {
      if (seq === request.current)
        setError(reason instanceof Error ? reason.message : t('common.actionError'));
    } finally {
      setBusy(false);
    }
  }
  return { remote, error, busy, refresh, submit };
}

export function PodcastTranscript({
  segments,
  hasLocalOverride = false,
  session,
  onLoad,
  position,
  seek,
  timeline,
}: {
  segments: Segment[] | null;
  hasLocalOverride?: boolean;
  session: ReturnType<typeof useEpisodeTranscript>;
  onLoad?: (segments: Segment[] | null) => void;
  position?: PlaybackPosition;
  seek?: (seconds: number) => void;
  timeline?: Map<number, string>;
}) {
  const { remote, error: remoteError, busy: actionBusy, refresh, submit } = session;
  const { t } = useTranslation();
  const file = useRef<HTMLInputElement>(null);
  const list = useRef<HTMLOListElement>(null);
  const speakers = useMemo(
    () => new Set(segments?.map((row) => row.speaker).filter(Boolean)).size,
    [segments],
  );
  const [error, setError] = useState(false);
  const [peopleOpen, setPeopleOpen] = useState(false);
  const [following, setFollowing] = useState(true);
  const [loading, setLoading] = useState(false);
  const job = remote?.job ?? null;
  const status = remote?.status ?? 'none';
  const canStart = Boolean(remote?.can_transcribe && remote.configured_workers > 0);
  const canCancel = Boolean(
    remote?.can_transcribe && (status === 'queued' || status === 'running'),
  );
  const progressText =
    status === 'queued'
      ? remote && remote.online_workers === 0
        ? t('podcastStage.transcriptQueuedOffline')
        : t('podcastStage.transcriptQueued')
      : status === 'running'
        ? job && job.total_chunks > 0
          ? t('podcastStage.transcriptRunningChunks', {
              done: job.progress_chunk,
              total: job.total_chunks,
            })
          : t('podcastStage.transcriptRunning')
        : '';
  useEffect(() => {
    if (!position || !segments || !list.current) return;
    const root = list.current;
    const reader = root.closest<HTMLElement>('.newspaper-reader')!;
    const toolbar = reader.querySelector<HTMLElement>('.transcript-toolbar')!;
    let previous = -1,
      next = 0,
      cursor = 0;
    const current = new Set<number>();
    const update = () => {
      const now = position.read();
      if (previous <= now && now < next) return;
      if (now < previous) cursor = 0;
      previous = now;
      for (const i of current) {
        if (segments[i].end <= now || segments[i].start > now) {
          root.children[i].removeAttribute('aria-current');
          current.delete(i);
        }
      }
      while (cursor < segments.length && segments[cursor].start <= now) {
        if (segments[cursor].end > now) {
          current.add(cursor);
          root.children[cursor].setAttribute('aria-current', 'time');
        }
        cursor++;
      }
      next = segments[cursor]?.start ?? Infinity;
      for (const i of current) next = Math.min(next, segments[i].end);
      if (!following || !current.size) return;
      const first = root.children[Math.min(...current)].getBoundingClientRect();
      const last = root.children[Math.max(...current)].getBoundingClientRect();
      const area = reader.getBoundingClientRect();
      const top = area.top + toolbar.offsetHeight;
      // Center overlapping speakers together. Keep the start of a tall paragraph readable.
      const available = area.bottom - top;
      const delta = first.top - top - Math.max(0, (available - (last.bottom - first.top)) / 2);
      reader.scrollTo({
        top: reader.scrollTop + delta,
        behavior:
          Math.abs(delta) > available || matchMedia('(prefers-reduced-motion: reduce)').matches
            ? 'instant'
            : 'smooth',
      });
    };
    const stop = () => {
      if (!following) return;
      reader.scrollTo({ top: reader.scrollTop, behavior: 'instant' });
      setFollowing(false);
    };
    const key = (event: KeyboardEvent) => {
      if (['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End'].includes(event.key)) stop();
    };
    const scrollbar = (event: PointerEvent) => {
      if (event.target === reader) stop();
    };
    reader.addEventListener('pointerdown', scrollbar);
    reader.addEventListener('wheel', stop, { passive: true });
    reader.addEventListener('touchmove', stop, { passive: true });
    reader.addEventListener('keydown', key);
    update();
    const unsubscribe = position.subscribe(update);
    return () => {
      unsubscribe();
      for (const i of current) root.children[i]?.removeAttribute('aria-current');
      reader.removeEventListener('pointerdown', scrollbar);
      reader.removeEventListener('wheel', stop);
      reader.removeEventListener('touchmove', stop);
      reader.removeEventListener('keydown', key);
    };
  }, [segments, position, following]);
  return (
    <section className="episode-transcript" aria-label={t('podcastStage.transcript')}>
      <div className="transcript-toolbar" aria-busy={actionBusy}>
        {(segments || position) && (
          <strong>
            {segments
              ? t('podcastStage.speakers', { count: speakers })
              : t('podcastStage.timeline')}
          </strong>
        )}
        {onLoad && (
          <input
            hidden
            type="file"
            accept=".json,application/json"
            ref={file}
            aria-label={t('podcastStage.openFile')}
            onChange={async (event) => {
              const source = event.target.files?.[0];
              if (!source) return;
              event.target.value = '';
              setError(false);
              setLoading(true);
              try {
                const rows = await readSegments(source);
                if (file.current) {
                  onLoad(rows);
                  setFollowing(true);
                }
              } catch {
                setError(true);
              } finally {
                setLoading(false);
              }
            }}
          />
        )}
        {!hasLocalOverride && remote?.can_transcribe && remote.transcript && (
          <>
            <button type="button" onClick={() => setPeopleOpen(true)}>
              {t('podcastPeople.title')}
            </button>
            {peopleOpen && (
              <PodcastPeople
                key={remote.episode_id}
                episodeId={remote.episode_id}
                canExtract={canStart && !canCancel}
                onClose={() => setPeopleOpen(false)}
              />
            )}
          </>
        )}
        {position && segments && (
          <button type="button" aria-pressed={following} onClick={() => setFollowing(!following)}>
            {t(following ? 'podcastStage.follow' : 'podcastStage.return')}
          </button>
        )}
        {!hasLocalOverride && canStart && (status === 'none' || status === 'failed') && (
          <button
            type="button"
            className={position ? undefined : 'primary'}
            disabled={actionBusy}
            onClick={() => void submit('generate')}
          >
            {t(status === 'failed' ? 'podcastStage.retry' : 'podcastStage.generateTranscript')}
          </button>
        )}
        {!hasLocalOverride && canCancel && (
          <button type="button" disabled={actionBusy} onClick={() => void submit('cancel')}>
            {t('podcastStage.cancelTranscript')}
          </button>
        )}
        {onLoad && (
          <button type="button" disabled={loading} onClick={() => file.current?.click()}>
            {t(loading ? 'podcastStage.readingFile' : 'podcastStage.openFile')}
          </button>
        )}
        {onLoad && hasLocalOverride && (
          <button
            type="button"
            onClick={() => {
              onLoad(null);
              setError(false);
            }}
          >
            {t('podcastStage.removeFile')}
          </button>
        )}
      </div>
      {error && <p role="alert">{t('podcastStage.fileError')}</p>}
      {!error && remoteError && (
        <p role="alert">
          {remoteError}
          <button type="button" className="text-button" onClick={() => void refresh()}>
            {t('podcastStage.retry')}
          </button>
        </p>
      )}
      {!hasLocalOverride && progressText && (
        <p role="status" className="transcript-help">
          {progressText}
        </p>
      )}
      {!hasLocalOverride && status === 'failed' && !segments && (
        <p role="alert" className="transcript-help">
          {t('podcastStage.transcriptFailed', {
            detail: job?.error_detail || job?.error_code || t('common.actionError'),
          })}
        </p>
      )}
      {!segments && !progressText && status !== 'failed' && !remoteError && (
        <p className="transcript-help" role="status">
          {!remote
            ? t('podcastStage.loadingTranscript')
            : position
              ? t('podcastStage.transcriptEmpty')
              : !remote.can_transcribe
                ? t('podcastEpisodeDialog.transcriptRestricted')
                : canStart
                  ? t('podcastEpisodeDialog.prepareTranscript')
                  : null}
          {remote?.can_transcribe &&
            remote.configured_workers === 0 &&
            ` ${t('podcastStage.transcriptNoWorkers')}`}
        </p>
      )}
      {segments && !position ? (
        <ol className="episode-reading-lines">
          {segments.map(({ start, speaker, text }, i) => (
            <li key={i}>
              <time>{time(start)}</time>
              <span>{speaker}</span>
              <p>{text}</p>
            </li>
          ))}
        </ol>
      ) : segments ? (
        <ol ref={list} className="transcript-lines">
          {segments.map(({ start, end, speaker, text }, i) => (
            <li key={i}>
              <button type="button" disabled={!seek} onClick={() => seek?.(start)}>
                <span className="transcript-time">
                  <time>{time(start)}</time>
                  <time>{time(end)}</time>
                </span>
                <span className="transcript-author">{speaker}</span>
                <span>{text}</span>
              </button>
            </li>
          ))}
        </ol>
      ) : timeline?.size ? (
        <ol className="notes-timeline transcript-lines">
          {[...timeline]
            .sort(([a], [b]) => a - b)
            .map(([start, text]) => (
              <li key={start} data-timecode={start}>
                <button
                  type="button"
                  className="podcast-timecode"
                  disabled={!seek}
                  onClick={() => seek?.(start)}
                >
                  <time>{time(start)}</time>
                  <span>{text || t('podcastStage.timeline')}</span>
                </button>
              </li>
            ))}
        </ol>
      ) : timeline ? (
        <p>{t('podcastStage.noTimeline')}</p>
      ) : null}
    </section>
  );
}
