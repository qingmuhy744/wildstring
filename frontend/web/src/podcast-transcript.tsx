import { confirmAction } from './ui/confirmation';
import { LoadingPlaceholder, Progress } from './ui/feedback';
import { Button, ControlRow, Select } from './ui/controls';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, time } from './api';
import { SharingDialog } from './sharing';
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

import { TranscriptionMode } from './transcription-mode';
import type { ContentMode } from './podcast-transcription';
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
  const [hotwords, setHotwords] = useState<string>();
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
    } catch (reason) {
      if (seq !== request.current) return;
      if (reason instanceof ApiError && [403, 404].includes(reason.status)) {
        setData(null);
        setHotwords(undefined);
      }
      setError(t('podcastStage.loadTranscriptFailed'));
    }
  }, [episodeId, t]);

  useEffect(() => {
    setError('');
    setData(null);
    setHotwords(undefined);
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

  async function submit(action: 'generate' | 'cancel', mode: ContentMode = 'podcast') {
    if (!episodeId || busy) return;
    const seq = ++request.current;
    setBusy(true);
    setError('');
    try {
      const response =
        action === 'cancel'
          ? await cancelEpisodeTranscription(episodeId)
          : await startEpisodeTranscription(episodeId, {
              force: remote?.status === 'failed',
              content_mode: mode,
              ...(hotwords !== undefined && {
                hotwords: hotwords.split('\n'),
                replace_hotwords: true,
              }),
            });
      if (seq === request.current) {
        setData(response);
        setHotwords(undefined);
      }
    } catch (reason) {
      if (seq !== request.current) return;
      if (reason instanceof ApiError && [403, 404].includes(reason.status)) {
        setData(null);
        setHotwords(undefined);
      }
      setError(reason instanceof Error ? reason.message : t('common.actionError'));
    } finally {
      setBusy(false);
    }
  }
  return { remote, error, busy, refresh, submit, setData, hotwords, setHotwords };
}

export function PodcastTranscript({
  segments: source,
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
    () => Array.from(new Set(source?.map((row) => row.speaker).filter(Boolean))),
    [source],
  );
  const [mode, setMode] = useState<ContentMode>('podcast');
  const [finding, setFinding] = useState(false);
  const [query, setQuery] = useState('');
  const [speaker, setSpeaker] = useState('');
  const segments = useMemo(() => {
    if (!source || !finding) return source;
    const term = query.trim().toLocaleLowerCase();
    return source.filter(
      (row) =>
        (!speaker || row.speaker === speaker) &&
        (!term || row.text.toLocaleLowerCase().includes(term)),
    );
  }, [source, finding, query, speaker]);
  function closeSearch() {
    setFinding(false);
    setQuery('');
    setSpeaker('');
  }
  const [error, setError] = useState(false);
  const [peopleOpen, setPeopleOpen] = useState(false);
  const [correcting, setCorrecting] = useState(false);
  const [draft, setDraft] = useState<{
    index: number;
    original: string;
    version: number;
    start: number;
  }>();
  const [text, setText] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState('');
  const closeEditor = async () => {
    if (text === draft?.original || (await confirmAction(t('common.discardUnsavedChanges'))))
      setDraft(undefined);
  };
  async function saveCorrection() {
    if (!draft || !remote) return;
    setSaving(true);
    setSaveError('');
    try {
      const updated = await api<EpisodeTranscriptResponse>(
        '/podcasts/episodes/' + encodeURIComponent(remote.episode_id) + '/transcript',
        {
          method: 'PATCH',
          body: JSON.stringify({
            transcript_version: draft.version,
            index: draft.index,
            text: text.trim(),
          }),
        },
      );
      session.setData(updated);
      setDraft(undefined);
    } catch (error) {
      setSaveError((error as Error).message);
    } finally {
      setSaving(false);
    }
  }
  const [following, setFollowing] = useState(true);
  const [loading, setLoading] = useState(false);
  useEffect(() => {
    if (finding)
      list.current?.closest('.episode-notes-reader')?.scrollTo({ top: 0, behavior: 'instant' });
  }, [finding, query, speaker]);
  const job = remote?.job ?? null;
  const status = remote?.status ?? 'none';
  const canStart = Boolean(remote?.can_transcribe && remote.transcription_available);
  const canGenerate = !hasLocalOverride && canStart && (status === 'none' || status === 'failed');
  const words =
    canGenerate && session.hotwords !== undefined
      ? session.hotwords
      : (remote?.hotwords?.join('\n') ?? '');
  const entries = [
    ...new Set(
      words
        .split('\n')
        .map((word) => word.trim().toLowerCase())
        .filter(Boolean),
    ),
  ];
  const invalidWords =
    canGenerate && (entries.length > 80 || entries.some((word) => [...word].length > 80));
  const canCancel = Boolean(
    remote?.can_transcribe && (status === 'queued' || status === 'running'),
  );
  const chunks = status === 'running' && job && job.total_chunks > 0 ? job : null;
  const progressText =
    status === 'queued'
      ? remote && !remote.transcription_online
        ? t('podcastStage.transcriptQueuedOffline')
        : t('podcastStage.transcriptQueued')
      : status === 'running'
        ? t('workerLoad.stages.' + job?.stage, {
            defaultValue: t('podcastStage.transcriptRunning'),
          })
        : '';
  useEffect(() => {
    if (!position || !segments || !list.current) return;
    const root = list.current;
    const reader = root.closest<HTMLElement>('.episode-notes-reader')!;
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
      <ControlRow className="transcript-toolbar" aria-busy={actionBusy}>
        {segments && <strong>{t('podcastStage.speakers', { count: speakers.length })}</strong>}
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
                  closeSearch();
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
        {!hasLocalOverride && remote?.can_edit && remote.transcript && (
          <>
            {!position && (
              <button
                type="button"
                aria-pressed={correcting}
                onClick={() => setCorrecting(!correcting)}
              >
                {t('podcasts.correctText')}
              </button>
            )}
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
        {source && (
          <button
            type="button"
            aria-expanded={finding}
            onClick={() => {
              if (finding) {
                closeSearch();
                return;
              }
              setFollowing(false);
              setFinding(true);
            }}
          >
            {t('podcastStage.search')}
          </button>
        )}
        {position && segments && (
          <button
            type="button"
            aria-pressed={following}
            onClick={() => {
              closeSearch();
              setFollowing(!following);
            }}
          >
            {t(following ? 'podcastStage.follow' : 'podcastStage.return')}
          </button>
        )}
        {canGenerate && (
          <>
            <TranscriptionMode value={mode} change={setMode} disabled={actionBusy} />
            <button
              type="button"
              className={position ? undefined : 'primary'}
              disabled={actionBusy || invalidWords}
              onClick={() => void submit('generate', mode)}
            >
              {t(status === 'failed' ? 'podcastStage.retry' : 'podcastStage.generateTranscript')}
            </button>
          </>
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
              closeSearch();
              onLoad(null);
              setError(false);
            }}
          >
            {t('podcastStage.removeFile')}
          </button>
        )}
        {finding && segments && (
          <div className="transcript-search">
            <input
              type="search"
              autoFocus
              placeholder={t('podcastStage.searchInput')}
              aria-label={t('podcastStage.searchInput')}
              value={query}
              onChange={(e) => setQuery(e.target.value)}
            />
            {speakers.length > 1 && (
              <Select
                aria-label={t('podcastStage.speakerFilter')}
                value={speaker}
                onValueChange={setSpeaker}
                items={[
                  { value: '', label: t('podcastStage.allSpeakers') },
                  ...speakers.map((s) => ({ value: s, label: s })),
                ]}
              />
            )}
            <span className="tnum" role="status">
              {t('podcastStage.matches', { count: segments.length })}
            </span>
          </div>
        )}
      </ControlRow>
      {(canGenerate || (canCancel && !hasLocalOverride && entries.length > 0)) && (
        <details className="transcript-hotwords" key={remote?.episode_id}>
          <summary>{t('podcastGlossary.words', { count: entries.length })}</summary>
          {canGenerate ? (
            <>
              <label>
                {t('podcastGlossary.hint')}
                <textarea
                  rows={4}
                  aria-invalid={invalidWords}
                  disabled={actionBusy}
                  value={words}
                  onChange={(event) => session.setHotwords(event.target.value)}
                />
              </label>
              {session.hotwords !== undefined && (
                <Button
                  variant="ghost"
                  size="sm"
                  disabled={actionBusy}
                  onClick={() => session.setHotwords(undefined)}
                >
                  {t('podcastGlossary.reset')}
                </Button>
              )}
            </>
          ) : (
            <p>{remote?.hotwords?.join(' · ')}</p>
          )}
        </details>
      )}
      {invalidWords && <p role="alert">{t('podcastGlossary.limit')}</p>}
      {finding && segments?.length === 0 && <p>{t('podcastStage.noneFound')}</p>}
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
        <div role="status" className="transcript-help">
          {progressText}
          {chunks && (
            <>
              {' · '}
              {t('podcastStage.transcriptRunningChunks', {
                done: chunks.progress_chunk,
                total: chunks.total_chunks,
                percent: Math.floor((100 * chunks.progress_chunk) / chunks.total_chunks),
              })}
              <Progress
                label={progressText}
                value={chunks.progress_chunk}
                max={chunks.total_chunks}
              />
            </>
          )}
          <div>{t('podcastStage.backgroundTask')}</div>
        </div>
      )}
      {!hasLocalOverride && status === 'failed' && !segments && (
        <p role="alert" className="transcript-help">
          {t('podcastStage.transcriptFailed', {
            detail: job?.error_detail || job?.error_code || t('common.actionError'),
          })}
        </p>
      )}
      {!segments &&
        !progressText &&
        status !== 'failed' &&
        !remoteError &&
        (!remote ? (
          <LoadingPlaceholder as="p" className="transcript-help" role="status">
            {t('podcastStage.loadingTranscript')}
          </LoadingPlaceholder>
        ) : (
          <p className="transcript-help" role="status">
            {position
              ? t('podcastStage.transcriptEmpty')
              : !remote.can_transcribe
                ? t('podcastEpisodeDialog.transcriptRestricted')
                : canStart
                  ? t('podcastEpisodeDialog.prepareTranscript')
                  : null}
            {remote.can_transcribe &&
              !remote.transcription_available &&
              ` ${t('podcastStage.transcriptNoWorkers')}`}
          </p>
        ))}
      {segments && !position ? (
        <ol className="episode-reading-lines">
          {segments.map((segment, i) => (
            <li key={i}>
              <time>{time(segment.start)}</time>
              <span>{segment.speaker}</span>
              {correcting && remote?.can_edit && remote.transcript && (
                <button
                  type="button"
                  className="text-button"
                  aria-label={t('podcasts.correctLine', { time: time(segment.start) })}
                  onClick={() => {
                    setDraft({
                      index: source!.indexOf(segment),
                      original: segment.text,
                      version: remote.transcript!.transcript_version,
                      start: segment.start,
                    });
                    setText(segment.text);
                    setSaveError('');
                  }}
                >
                  {t('podcasts.correctText')}
                </button>
              )}
              <p>{segment.text}</p>
            </li>
          ))}
        </ol>
      ) : segments ? (
        <ol ref={list} className="transcript-lines">
          {segments.map(({ start, end, speaker, text }, i) => (
            <li key={i}>
              <button type="button" disabled={!seek} onClick={() => seek?.(start)}>
                <time title={time(start) + ' – ' + time(end)}>{time(start)}</time>
                <span className="transcript-author" title={speaker}>
                  {speaker}
                </span>
                <span>{text}</span>
              </button>
            </li>
          ))}
        </ol>
      ) : timeline?.size ? (
        <>
          <h4>{t('podcastStage.timeline')}</h4>
          <NotesTimeline timeline={timeline} seek={seek} />
        </>
      ) : timeline ? (
        <p>{t('podcastStage.noTimeline')}</p>
      ) : null}
      {draft && remote?.can_edit && (
        <SharingDialog
          title={t('podcasts.correctLine', { time: time(draft.start) })}
          busy={saving}
          onClose={closeEditor}
          footer={
            <>
              <button disabled={saving} onClick={closeEditor}>
                {t('common.cancel')}
              </button>
              <button
                className="primary"
                disabled={saving || !text.trim() || text.trim() === draft.original}
                onClick={() => void saveCorrection()}
              >
                {t('podcasts.saveText')}
              </button>
            </>
          }
        >
          <textarea
            maxLength={2000}
            rows={6}
            data-initial-focus
            aria-label={t('podcasts.correctText')}
            value={text}
            disabled={saving}
            onChange={(event) => setText(event.target.value)}
          />
          {saveError && <p role="alert">{saveError}</p>}
        </SharingDialog>
      )}
    </section>
  );
}

export function NotesTimeline({
  timeline,
  seek,
}: {
  timeline: Map<number, string>;
  seek?: (seconds: number) => void;
}) {
  return (
    <ol className="notes-timeline transcript-lines">
      {[...timeline]
        .sort(([a], [b]) => a - b)
        .map(([start, text]) => (
          <li key={start} data-timecode={start} className={text ? '' : 'time-only'}>
            <button
              type="button"
              className="podcast-timecode"
              disabled={!seek}
              onClick={() => seek?.(start)}
            >
              <time>{time(start)}</time>
              {text && <span>{text}</span>}
            </button>
          </li>
        ))}
    </ol>
  );
}
