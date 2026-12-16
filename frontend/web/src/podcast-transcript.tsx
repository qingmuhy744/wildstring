import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { time } from './api';
import type { PlaybackPosition } from './playback-state';
import type { EpisodeTranscriptResponse } from './podcast-transcription';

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

export function PodcastTranscript({
  segments,
  hasLocalOverride = false,
  remote,
  remoteLoading = false,
  remoteError = '',
  actionBusy = false,
  onStartTranscription,
  onCancelTranscription,
  onReloadRemote,
  onLoad,
  position,
  seek,
  timeline,
}: {
  segments: Segment[] | null;
  hasLocalOverride?: boolean;
  remote?: EpisodeTranscriptResponse | null;
  remoteLoading?: boolean;
  remoteError?: string;
  actionBusy?: boolean;
  onStartTranscription?: (force?: boolean) => void;
  onCancelTranscription?: () => void;
  onReloadRemote?: () => void;
  onLoad: (segments: Segment[] | null) => void;
  position: PlaybackPosition;
  seek?: (seconds: number) => void;
  timeline: Map<number, string>;
}) {
  const { t } = useTranslation();
  const file = useRef<HTMLInputElement>(null);
  const list = useRef<HTMLOListElement>(null);
  const speakers = useMemo(
    () => new Set(segments?.map((row) => row.speaker).filter(Boolean)).size,
    [segments],
  );
  const [error, setError] = useState(false);
  const [following, setFollowing] = useState(true);
  const [loading, setLoading] = useState(false);
  const job = remote?.job ?? null;
  const status = remote?.status ?? 'none';
  const canStart = Boolean(
    remote?.can_transcribe && remote.configured_workers > 0 && onStartTranscription,
  );
  const canCancel = Boolean(
    remote?.can_transcribe &&
    (status === 'queued' || status === 'running') &&
    onCancelTranscription,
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
    if (!segments || !list.current) return;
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
      const firstLine = root.children[Math.min(...current)];
      const first = firstLine.getBoundingClientRect();
      const last = root.children[Math.max(...current)].getBoundingClientRect();
      const area = reader.getBoundingClientRect();
      const top = area.top + toolbar.offsetHeight;
      if (first.top < top || last.bottom > area.bottom) {
        const previousLine = firstLine.previousElementSibling?.getBoundingClientRect();
        const showPrevious = previousLine && last.bottom - previousLine.top <= area.bottom - top;
        reader.scrollTop += (showPrevious ? previousLine.top : first.top) - top;
      }
    };
    const stop = () => setFollowing(false);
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
      reader.removeEventListener('pointerdown', scrollbar);
      reader.removeEventListener('wheel', stop);
      reader.removeEventListener('touchmove', stop);
      reader.removeEventListener('keydown', key);
    };
  }, [segments, position, following]);
  return (
    <section className="episode-transcript" aria-label={t('podcastStage.transcript')}>
      <div className="transcript-toolbar">
        <strong>
          {segments ? t('podcastStage.speakers', { count: speakers }) : t('podcastStage.timeline')}
        </strong>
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
        {segments && (
          <button type="button" aria-pressed={following} onClick={() => setFollowing(!following)}>
            {t(following ? 'podcastStage.follow' : 'podcastStage.return')}
          </button>
        )}
        {!hasLocalOverride && canStart && status === 'none' && (
          <button type="button" disabled={actionBusy} onClick={() => onStartTranscription?.(false)}>
            {t('podcastStage.generateTranscript')}
          </button>
        )}
        {!hasLocalOverride && canStart && status === 'failed' && (
          <button type="button" disabled={actionBusy} onClick={() => onStartTranscription?.(true)}>
            {t('podcastStage.retry')}
          </button>
        )}
        {!hasLocalOverride && canCancel && (
          <button type="button" disabled={actionBusy} onClick={() => onCancelTranscription?.()}>
            {t('podcastStage.cancelTranscript')}
          </button>
        )}
        <button type="button" disabled={loading} onClick={() => file.current?.click()}>
          {t(loading ? 'podcastStage.readingFile' : 'podcastStage.openFile')}
        </button>
        {hasLocalOverride && (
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
          {onReloadRemote && (
            <>
              {' '}
              <button type="button" className="text-button" onClick={onReloadRemote}>
                {t('podcastStage.retry')}
              </button>
            </>
          )}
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
      {!segments && !progressText && status !== 'failed' && (
        <p className="transcript-help">
          {remoteLoading ? t('podcastStage.loadingTranscript') : t('podcastStage.transcriptEmpty')}
          {!remoteLoading &&
            remote?.can_transcribe &&
            remote.configured_workers === 0 &&
            ` ${t('podcastStage.transcriptNoWorkers')}`}
        </p>
      )}
      {segments ? (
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
      ) : timeline.size ? (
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
      ) : (
        <p>{t('podcastStage.noTimeline')}</p>
      )}
    </section>
  );
}
