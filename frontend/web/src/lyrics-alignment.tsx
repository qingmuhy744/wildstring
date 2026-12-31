import { Icon } from './icons';
import { ControlRow, Select } from './ui/controls';
import { useContext, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, type Lyrics } from './api';
import { libraryUser, ServerOwner } from './library-context';
import './lyrics-alignment.css';

type Mode = 'after_episode' | 'after_chunk' | 'dedicated';
type Worker = { id: string; name: string; online: boolean; after_chunk: boolean };
type Revision = { draft_id: string; draft_version: number; preview_digest: string };
type Base = { version: number; file_version: string; source_digest: string };
type Source = Base & { text: string; effective: Lyrics };
type Job = {
  status: 'queued' | 'running' | 'completed' | 'failed' | 'cancelled';
  version: number;
  requested_mode: Mode;
  waiting_reason: string | null;
  estimated_start_at: string | null;
  switch_chunk: number | null;
  target_worker: string | null;
  stage: string;
  worker_name: string | null;
  error_code: string | null;
};
type Preview = Base & {
  strategy: 'align' | 'shift';
  offset_ms: number | null;
  suggested_offset_ms: number | null;
  median_absolute_error_ms: number | null;
  corrected_error_ms: number | null;
  preview_digest: string;
  removed_lines: { text: string; time_ms: number | null }[];
  lines: {
    line_id: string;
    text: string;
    before_text: string | null;
    time_ms: number | null;
    new_time_ms: number;
    listen_start_ms: number;
    listen_end_ms: number;
    low_confidence: boolean;
    confidence: number | null;
    words: { text: string; start_ms: number; end_ms: number }[];
  }[];
};

const seconds = (at: number | null) => (at === null ? '—' : (at / 1000).toFixed(3));

export function LyricsAlignment({
  trackId,
  candidateVersion,
  revision,
  record,
  text,
  onOpen,
  onListen,
  onApplied,
}: {
  trackId: string;
  candidateVersion?: number;
  revision?: Revision;
  record?: Source;
  text?: string;
  onOpen?: (open: boolean) => void;
  onListen?: (milliseconds: number) => void;
  onApplied: () => void;
}) {
  const { t } = useTranslation();
  const panel = useRef<HTMLElement>(null);
  const autoStart = useRef(candidateVersion !== undefined);
  const [open, setOpen] = useState(autoStart.current);
  const [differentDraft, setDifferentDraft] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [source, setSource] = useState<Source>();
  const owner = useContext(ServerOwner);
  const [workers, setWorkers] = useState<Worker[]>([]);
  const [mode, setMode] = useState<Mode>('after_episode');
  const [worker, setWorker] = useState('');
  const [jobId, setJobId] = useState('');
  const [job, setJob] = useState<Job>();
  const [preview, setPreview] = useState<Preview>();
  const [offset, setOffset] = useState('0');
  const sample = useRef<HTMLAudioElement>(null);
  const root = `/manage/tracks/${encodeURIComponent(trackId)}/lyrics`;
  const endpoint = `${root}/alignments`;
  const pref = `wildstring:lyric-schedule:${libraryUser()}`;
  const timed =
    text !== undefined && text !== record?.text
      ? /\[\d{1,4}:[0-5]\d(?:[.:]\d{1,3})?\]/.test(text)
      : (record ?? source)?.effective.kind === 'synced';
  const active = job?.status === 'queued' || job?.status === 'running';
  const schedule = { mode, worker_id: mode === 'dedicated' ? worker : null };
  const supported =
    !owner ||
    (mode === 'after_chunk'
      ? workers.some((w) => w.after_chunk)
      : mode === 'dedicated'
        ? workers.some((w) => w.id === worker)
        : workers.length > 0);

  function failure(reason: unknown) {
    if (reason instanceof ApiError && reason.code) {
      setError(t(`lyricsAlignment.errors.${reason.code}`, { defaultValue: reason.message }));
    } else setError(reason instanceof Error ? reason.message : t('lyricsEditor.actionFailed'));
  }
  async function run(work: () => Promise<void>) {
    setBusy(true);
    setError('');
    try {
      await work();
    } catch (reason) {
      failure(reason);
    } finally {
      setBusy(false);
    }
  }
  function reset() {
    setJobId('');
    setDifferentDraft(false);
    setJob(undefined);
    setPreview(undefined);
    setError('');
    sample.current?.pause();
  }
  function close() {
    reset();
    setOpen(false);
    onOpen?.(false);
  }
  function load() {
    setOpen(true);
    onOpen?.(true);
    void run(async () => {
      const current = record ?? (await api<Source>(root));
      if (candidateVersion !== undefined && current.version !== candidateVersion)
        throw new Error(t('sourcePlugins.lyricsNeedSearch'));
      setSource(current);
      const [available, previous] = await Promise.all([
        owner
          ? api<{ workers: Worker[] }>(`/compute/workers?track_id=${encodeURIComponent(trackId)}`)
          : { workers: [] },
        api<{ job_id: string | null; draft_text: string | null }>(
          endpoint + (revision ? `?draft_id=${encodeURIComponent(revision.draft_id)}` : ''),
        ),
      ]);
      setWorkers(available.workers);
      const saved = owner ? localStorage.getItem(pref) : null;
      setMode(saved === 'after_chunk' || saved === 'dedicated' ? saved : 'after_episode');
      setWorker(localStorage.getItem(pref + ':worker') || available.workers[0]?.id || '');
      if (previous.job_id) {
        const currentJob = await api<Job>(`/compute/jobs/${previous.job_id}`);
        setDifferentDraft(
          text !== undefined &&
            text !== current.text &&
            text !== (previous.draft_text ?? current.text),
        );
        setJobId(previous.job_id);
        setJob(currentJob);
        setMode(owner ? currentJob.requested_mode : 'after_episode');
        if (currentJob.target_worker) setWorker(currentJob.target_worker);
      }
    });
  }
  useEffect(() => {
    if (candidateVersion !== undefined) panel.current?.focus();
    if (revision || candidateVersion !== undefined) load();
  }, [revision?.draft_id, revision?.draft_version, candidateVersion]);

  // Only the explicit apply-and-align action starts work. Refresh and retry stay read-only.
  useEffect(() => {
    if (!autoStart.current || !source || busy) return;
    autoStart.current = false;
    if (!jobId && !error && supported) submit();
  }, [source, busy, jobId, error, supported]);

  async function requestPreview(id: string, shift?: number) {
    const query = shift === undefined ? '' : `?strategy=shift&offset_ms=${shift}`;
    const result = await api<Preview>(`${endpoint}/${id}${query}`);
    setJobId(id);
    setPreview(result);
    setOffset(String(result.offset_ms ?? result.suggested_offset_ms ?? 0));
  }

  useEffect(() => {
    if (
      !open ||
      !jobId ||
      jobId === 'manual' ||
      preview ||
      (!active && job && job.status !== 'completed')
    )
      return;
    const controller = new AbortController();
    let next: number;
    async function poll() {
      try {
        const current = await api<Job>(`/compute/jobs/${jobId}`, { signal: controller.signal });
        if (controller.signal.aborted) return;
        setJob(current);
        if (current.status === 'completed') {
          const result = await api<Preview>(`${endpoint}/${jobId}`, { signal: controller.signal });
          if (!controller.signal.aborted) {
            setPreview(result);
            setOffset(String(result.suggested_offset_ms ?? 0));
          }
        } else if (current.status === 'queued' || current.status === 'running') {
          next = window.setTimeout(poll, 2500);
        }
      } catch (reason) {
        if (!controller.signal.aborted) failure(reason);
      }
    }
    void poll();
    return () => {
      controller.abort();
      clearTimeout(next);
    };
  }, [open, jobId, preview, endpoint]);

  function submit() {
    if (!source) return;
    void run(async () => {
      if (job?.status === 'queued') {
        await api(`/compute/jobs/${jobId}/schedule`, {
          method: 'PATCH',
          body: JSON.stringify({ ...schedule, version: job.version }),
        });
        setJob(await api<Job>(`/compute/jobs/${jobId}`));
      } else {
        const { version, file_version, source_digest } = source;
        const result = await api<{ job_id: string }>(endpoint, {
          method: 'POST',
          body: JSON.stringify({
            version,
            file_version,
            source_digest,
            text: text === source.text ? undefined : text,
            revision,
            schedule,
            mode: timed ? 'calibrate' : 'align',
          }),
        });
        setJobId(result.job_id);
      }
      localStorage.setItem(pref, mode);
      if (schedule.worker_id) localStorage.setItem(pref + ':worker', schedule.worker_id);
    });
  }
  function apply() {
    if (!preview) return;
    const { version, file_version, source_digest, strategy, offset_ms, preview_digest } = preview;
    void run(async () => {
      await api(`${endpoint}/${jobId}/apply`, {
        method: 'POST',
        body: JSON.stringify({
          version,
          file_version,
          source_digest,
          strategy,
          offset_ms,
          preview_digest,
          idempotency_key: preview_digest,
        }),
      });
      close();
      window.dispatchEvent(new CustomEvent('wildstring:lyrics-updated', { detail: trackId }));
      onApplied();
    });
  }
  if (!open)
    return !revision && !text?.trim() ? (
      <p className="muted">
        {t('lyricsAlignment.empty')}{' '}
        <button type="button" className="text-button" onClick={load}>
          {t('lyricsAlignment.resume')}
        </button>
      </p>
    ) : (
      <button type="button" onClick={load}>
        {t(
          revision
            ? 'lyricsAlignment.revise'
            : timed
              ? 'lyricsAlignment.calibrate'
              : 'lyricsAlignment.align',
        )}
      </button>
    );

  const hasText = candidateVersion !== undefined || !!text?.trim();
  const showOffset =
    (preview && preview.strategy === 'shift') ||
    (!jobId && timed && !revision && text === source?.text);
  return (
    <section
      ref={panel}
      tabIndex={-1}
      className="lyrics-alignment"
      aria-label={t('lyricsAlignment.title')}
      aria-busy={busy}
    >
      <ControlRow className="alignment-controls">
        <strong>{t('lyricsAlignment.title')}</strong>
        {preview && jobId !== 'manual' && (
          <button type="button" className="text-button" onClick={reset} disabled={busy}>
            {t('lyricsAlignment.restart')}
          </button>
        )}
        <button type="button" className="text-button" onClick={close} disabled={busy}>
          {t(preview ? 'lyricsAlignment.keep' : 'lyricsAlignment.back')}
        </button>
      </ControlRow>
      {busy && <p role="status">{t('lyricsEditor.processing')}</p>}
      {error && (
        <p role="alert" className="error">
          {error}{' '}
          <button
            type="button"
            disabled={busy}
            onClick={() => {
              reset();
              load();
            }}
          >
            {t('lyricsAlignment.refresh')}
          </button>
        </p>
      )}
      {job && !preview && (
        <ControlRow role="status" className="alignment-controls">
          <span>{t(`lyricsAlignment.${job.status}`)}</span>
          {job.worker_name && <span>{job.worker_name}</span>}
          {['separating', 'aligning'].includes(job.stage) && (
            <span>{t(`lyricsAlignment.${job.stage}`)}</span>
          )}
          {job.waiting_reason && job.waiting_reason !== 'queued' && (
            <span>
              {t(`lyricsAlignment.wait.${job.waiting_reason}`, {
                defaultValue: t('lyricsAlignment.waiting'),
              })}
            </span>
          )}
          {!!job.switch_chunk && (
            <span>{t('lyricsAlignment.switched', { chunk: job.switch_chunk })}</span>
          )}
          {job.estimated_start_at && (
            <span>
              {t('lyricsAlignment.eta', {
                time: new Date(job.estimated_start_at).toLocaleTimeString(),
              })}
            </span>
          )}
          {active ? (
            <button
              type="button"
              disabled={busy}
              onClick={() =>
                void run(async () => {
                  await api(`/compute/jobs/${jobId}/cancel`, { method: 'POST' });
                  reset();
                })
              }
            >
              {t('lyricsAlignment.cancel')}
            </button>
          ) : (
            <button type="button" disabled={busy} onClick={reset}>
              {t('lyricsAlignment.restart')}
            </button>
          )}
        </ControlRow>
      )}
      {differentDraft && <p role="alert">{t('lyricsAlignment.newDraft')}</p>}
      {source && !jobId && !revision && !hasText && !busy && <p>{t('lyricsAlignment.empty')}</p>}
      {source && (job?.status === 'queued' || (!jobId && (revision || hasText))) && (
        <ControlRow className="alignment-controls">
          {!owner || workers.length ? (
            <>
              {owner && (
                <label>
                  {t('lyricsAlignment.schedule')}
                  <Select
                    aria-label={t('lyricsAlignment.schedule')}
                    value={mode}
                    disabled={busy}
                    onValueChange={(selectedValue) => setMode(selectedValue as Mode)}
                    items={[
                      { value: 'after_episode', label: t('lyricsAlignment.after_episode') },
                      {
                        value: 'after_chunk',
                        label: t('lyricsAlignment.after_chunk'),
                        disabled: !workers.some((w) => w.after_chunk),
                      },
                      { value: 'dedicated', label: t('lyricsAlignment.dedicated') },
                    ]}
                  />
                </label>
              )}
              {owner && mode === 'dedicated' && (
                <label>
                  {t('lyricsAlignment.worker')}
                  <Select
                    aria-label={t('lyricsAlignment.worker')}
                    value={worker}
                    disabled={busy}
                    onValueChange={setWorker}
                    items={[
                      ...(!workers.some((w) => w.id === worker)
                        ? [{ value: '', label: t('lyricsAlignment.choose') }]
                        : []),
                      ...workers.map((w) => ({
                        value: w.id,
                        label: `${w.name}${!w.online ? t('lyricsAlignment.offline') : ''}`,
                      })),
                    ]}
                  />
                </label>
              )}
              {!supported && <span>{t('lyricsAlignment.unsupported')}</span>}
              <button
                type="button"
                className="primary"
                onClick={submit}
                disabled={busy || !supported}
              >
                {t(jobId ? 'lyricsAlignment.reschedule' : 'lyricsAlignment.submit')}
              </button>
            </>
          ) : (
            !busy && (
              <>
                <span>{t('lyricsAlignment.noWorker')}</span>
                {!error && (
                  <button type="button" onClick={load}>
                    {t('lyricsAlignment.refresh')}
                  </button>
                )}
              </>
            )
          )}
        </ControlRow>
      )}
      {showOffset && (
        <ControlRow className="alignment-controls">
          <label>
            {t('lyricsAlignment.offset')}
            <input
              type="number"
              value={offset}
              step={1}
              onChange={(e) => setOffset(e.target.value)}
            />
          </label>
          <button
            type="button"
            disabled={busy || !offset || !Number.isInteger(Number(offset)) || !Number(offset)}
            onClick={() => void run(() => requestPreview(jobId || 'manual', Number(offset)))}
          >
            {t('lyricsAlignment.shift')}
          </button>
        </ControlRow>
      )}
      {preview && (
        <>
          {preview.suggested_offset_ms !== null && (
            <ControlRow className="alignment-controls">
              <span>
                {t('lyricsAlignment.suggestion', { offset: preview.suggested_offset_ms })}
              </span>
              <span>
                {t('lyricsAlignment.errorsMedian', {
                  raw: preview.median_absolute_error_ms,
                  corrected: preview.corrected_error_ms,
                })}
              </span>
              <button
                type="button"
                disabled={busy}
                onClick={() =>
                  void run(() =>
                    requestPreview(
                      jobId,
                      preview.strategy === 'align' ? preview.suggested_offset_ms! : undefined,
                    ),
                  )
                }
              >
                {t(
                  preview.strategy === 'align'
                    ? 'lyricsAlignment.shift'
                    : 'lyricsAlignment.realign',
                )}
              </button>
            </ControlRow>
          )}
          <p>
            {t('lyricsAlignment.diff', {
              count: preview.lines.filter((line) => line.low_confidence).length,
            })}
          </p>
          {!onListen && (
            <audio
              preload="none"
              ref={sample}
              src={`/api/v1/tracks/${encodeURIComponent(trackId)}/stream`}
            />
          )}
          <ol>
            {preview.lines.map((line) => (
              <li key={line.line_id}>
                <span>
                  {seconds(line.time_ms)} → {seconds(line.new_time_ms)}
                </span>
                <div>
                  {line.before_text && line.text !== line.before_text && (
                    <del>{line.before_text}</del>
                  )}
                  <div>{line.text || <Icon name="music" />}</div>
                  {line.low_confidence && (
                    <strong>
                      {t('lyricsAlignment.low', { score: Math.round(100 * line.confidence!) })}
                    </strong>
                  )}
                  {line.words.length > 0 && (
                    <details>
                      <summary>{t('lyricsAlignment.words', { count: line.words.length })}</summary>
                      {line.words.map((word, i) => (
                        <span key={i}>
                          {word.text} {seconds(word.start_ms)}–{seconds(word.end_ms)}{' '}
                        </span>
                      ))}
                    </details>
                  )}
                </div>
                <button
                  type="button"
                  onClick={() => {
                    if (onListen) onListen(line.listen_start_ms);
                    else if (sample.current) {
                      const audio = sample.current;
                      audio.currentTime = line.listen_start_ms / 1000;
                      audio.ontimeupdate = () => {
                        if (audio.currentTime * 1000 >= line.listen_end_ms) audio.pause();
                      };
                      void audio.play().catch(failure);
                    }
                  }}
                >
                  {t('lyricsEditor.previewLine')}
                </button>
              </li>
            ))}
            {preview.removed_lines.map((row, index) => (
              <li key={index}>
                <span>{seconds(row.time_ms)} → —</span>
                <del>{row.text || <Icon name="music" />}</del>
              </li>
            ))}
          </ol>
          <ControlRow className="alignment-controls">
            <button
              type="button"
              className="primary"
              disabled={
                busy ||
                differentDraft ||
                (preview.strategy === 'shift' && Number(offset) !== preview.offset_ms)
              }
              onClick={apply}
            >
              {t(
                preview.strategy === 'shift'
                  ? 'lyricsAlignment.applyShift'
                  : 'lyricsAlignment.apply',
              )}
            </button>
          </ControlRow>
        </>
      )}
    </section>
  );
}
