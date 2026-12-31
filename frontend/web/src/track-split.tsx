import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, artist, streamUrl, time, type Track } from './api';
import i18n from './i18n';
import { Icon } from './icons';
import {
  Button,
  ControlRow,
  Input,
  ModalShell,
  SegmentedControl,
  Select,
  confirmAction,
} from './ui';
import './track-split.css';

type Numbering = 'subtrack' | 'sequential';
type Span = { start_ms: number; end_ms: number };
type Segment = Span & { title: string; version: string };
type Analysis = {
  duration_ms: number;
  numbering_default: Numbering;
  waveform: number[];
  trimmed_silences: Span[];
  segments: Segment[];
};

export function splitError(error: unknown) {
  if (error instanceof ApiError && error.code)
    return i18n.t(`trackSplit.errors.${error.code}`, { defaultValue: error.message });
  return error instanceof Error ? error.message : i18n.t('common.actionError');
}

// An audition never becomes a queue item or a source of progress events for the player.
function CutPreview({
  track,
  cut,
  duration,
  stop,
}: {
  track: Track;
  cut: number;
  duration: number;
  stop: (failed?: boolean) => void;
}) {
  const audio = useRef<HTMLAudioElement>(null);
  useLayoutEffect(() => {
    const sample = audio.current!;
    const end = Math.min(duration, cut + 3000);
    let timer: number;
    sample.src = streamUrl(track);
    sample.currentTime = Math.max(0, cut - 3000) / 1000;
    sample.onplaying = () => {
      clearTimeout(timer);
      timer = window.setTimeout(() => stop(), end - sample.currentTime * 1000);
    };
    sample.onwaiting = () => clearTimeout(timer);
    sample.onended = () => stop();
    sample.onerror = () => stop(true);
    void sample.play().catch((error) => {
      // Releasing a preview also aborts its pending play() request.
      if (error.name !== 'AbortError') stop(true);
    });
    return () => {
      clearTimeout(timer);
      sample.onplaying = sample.onwaiting = sample.onended = sample.onerror = null;
      sample.pause();
      sample.removeAttribute('src');
      sample.load();
    };
  }, [cut, duration, track, stop]);
  return <audio ref={audio} />;
}

function Waveform({ analysis, segments }: { analysis: Analysis; segments: Segment[] }) {
  const { t } = useTranslation();
  const { duration_ms: duration, waveform, trimmed_silences: silence } = analysis;
  const x = (ms: number) => 960 * Math.min(1, Math.max(0, ms / duration));
  return (
    <figure className="split-wave">
      <svg
        viewBox="0 0 960 112"
        preserveAspectRatio="none"
        role="img"
        aria-label={t('trackSplit.wave', { count: segments.length })}
      >
        <defs>
          <pattern id="split-stripes" width="8" height="8" patternUnits="userSpaceOnUse">
            <path d="M-2 2 2-2 M0 8 8 0 M6 10 10 6" stroke="currentColor" strokeOpacity=".24" />
          </pattern>
        </defs>
        {silence.map(({ start_ms, end_ms }) => (
          <rect
            key={start_ms}
            x={x(start_ms)}
            width={x(end_ms) - x(start_ms)}
            height="112"
            fill="url(#split-stripes)"
          />
        ))}
        {segments.map(
          ({ start_ms, end_ms }, i) =>
            Number.isFinite(start_ms + end_ms) &&
            start_ms < end_ms && (
              <g key={i} className="split-region">
                <rect
                  x={x(start_ms)}
                  width={x(end_ms) - x(start_ms)}
                  height="112"
                  fill="currentColor"
                  opacity=".09"
                />
                <path
                  d={`M${x(start_ms)} 0v112 M${x(end_ms)} 0v112`}
                  stroke="currentColor"
                  strokeWidth="1.5"
                />
              </g>
            ),
        )}
        {waveform.map((level, i) => {
          const height = Math.max(2, level * 94);
          const at = ((i + 0.5) * duration) / waveform.length;
          const index = segments.findIndex((s) => s.start_ms <= at && at < s.end_ms);
          return (
            <rect
              key={i}
              className="split-bar"
              data-tone={index < 0 ? 'gap' : index % 2 ? 'second' : 'first'}
              x={i * 8 + 1.5}
              y={56 - height / 2}
              width={5}
              height={height}
              rx={2.5}
              fill="currentColor"
            />
          );
        })}
      </svg>
      <figcaption>
        <span>0:00</span>
        <span>
          {silence.length
            ? t('trackSplit.trimmed', { count: silence.length })
            : t('trackSplit.parts', { count: segments.length })}
        </span>
        <span>{time(duration / 1000)}</span>
      </figcaption>
    </figure>
  );
}

export function SplitDialog({
  track,
  pausePlayback,
  onClose,
  onCreated,
}: {
  track: Track;
  pausePlayback: () => void;
  onClose: () => void;
  onCreated: (count: number) => void;
}) {
  const { t } = useTranslation();
  const [expected, setExpected] = useState('');
  const [analysis, setAnalysis] = useState<Analysis>();
  const [segments, setSegments] = useState<Segment[]>([]);
  const [numbering, setNumbering] = useState<Numbering>('subtrack');
  const [analyzing, setAnalyzing] = useState(true);
  const [saving, setSaving] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [error, setError] = useState('');
  const [cut, setCut] = useState<number>();
  const path = `/manage/tracks/${encodeURIComponent(track.id)}/split`;
  const busy = analyzing || saving;
  const duration = analysis?.duration_ms ?? track.duration_ms;
  const first = track.track_number;
  const sequential = !!first && first + segments.length - 1 <= 99999;
  const stopPreview = useCallback(
    (failed = false) => {
      setCut(undefined);
      if (failed) setError(t('trackSplit.previewFailed'));
    },
    [t],
  );

  useEffect(() => {
    if (!analyzing) return;
    const controller = new AbortController();
    api<Analysis>(path + '/analyze', {
      method: 'POST',
      libraryId: track.library_id,
      signal: controller.signal,
      timeoutMs: 35000,
      body: JSON.stringify(expected ? { expected_parts: Number(expected) } : {}),
    })
      .then((result) => {
        if (controller.signal.aborted) return;
        setAnalysis(result);
        setNumbering(result.numbering_default);
        setSegments(result.segments);
        setDirty(false);
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setError(splitError(reason));
      })
      .finally(() => {
        if (!controller.signal.aborted) setAnalyzing(false);
      });
    return () => controller.abort();
  }, [path, track.library_id, analyzing, expected]);

  async function analyze() {
    stopPreview();
    if (dirty && !(await confirmAction(t('trackSplit.replace')))) return;
    setError('');
    setAnalyzing(true);
  }
  function edit(next: Segment[]) {
    stopPreview();
    setSegments(next);
    setDirty(true);
    setError('');
  }

  function validationMessage() {
    if (!analysis) return '';
    if (segments.length < 2 || segments.length > 12) return t('trackSplit.manual');
    if (numbering === 'sequential' && !sequential)
      return t('trackSplit.errors.invalid_split_number');
    for (const [i, { start_ms, end_ms, title, version }] of segments.entries()) {
      const index = i + 1;
      if (!title.trim() || [...title.trim()].length > 1000)
        return t('trackSplit.invalidTitle', { index });
      if ([...version.trim()].length > 80) return t('trackSplit.invalidVersion', { index });
      if (
        !Number.isFinite(start_ms + end_ms) ||
        start_ms < (segments[i - 1]?.end_ms ?? 0) ||
        end_ms > duration ||
        end_ms - start_ms < 5000
      )
        return t('trackSplit.invalid', { index });
    }
    return '';
  }
  const issue = validationMessage();
  async function submit() {
    stopPreview();
    setSaving(true);
    setError('');
    try {
      const { items } = await api<{ items: Track[] }>(path, {
        method: 'POST',
        libraryId: track.library_id,
        timeoutMs: 0,
        body: JSON.stringify({
          numbering,
          segments: segments.map(({ title, version, start_ms, end_ms }) => ({
            title: title.trim(),
            version: version.trim(),
            start_ms,
            end_ms,
          })),
        }),
      });
      onCreated(items.length);
    } catch (reason) {
      setError(splitError(reason));
      setSaving(false);
    }
  }
  return (
    <ModalShell
      title={t('trackSplit.title')}
      className="split-dialog"
      style={{ width: 'min(912px, calc(100% - 24px))' }}
      onClose={onClose}
      closeDisabled={saving}
      footer={
        <>
          <div className="split-feedback">
            {error ? (
              <span role="alert" className="error">
                {error}
              </span>
            ) : (
              <span role="status">
                {analyzing ? t('trackSplit.analyzing') : issue || t('trackSplit.preserve')}
              </span>
            )}
          </div>
          <Button disabled={saving} onClick={onClose}>
            {t('common.cancel')}
          </Button>
          <Button
            variant="primary"
            loading={saving}
            disabled={busy || !analysis || !!issue}
            onClick={submit}
          >
            {t('trackSplit.create')}
          </Button>
        </>
      }
    >
      <div className="split-head">
        <div>
          <strong>{track.title}</strong>
          <small>
            {artist(track)} · {time(duration / 1000)}
          </small>
        </div>
        <ControlRow size="sm">
          <label>
            {t('trackSplit.expected')}
            <Select
              aria-label={t('trackSplit.expected')}
              value={expected}
              disabled={busy}
              onValueChange={setExpected}
              items={[
                { value: '', label: t('trackSplit.auto') },
                ...Array.from({ length: 7 }, (_, i) => ({
                  value: String(i + 2),
                  label: t('trackSplit.parts', { count: i + 2 }),
                })),
              ]}
            />
          </label>
          <Button disabled={busy} onClick={analyze}>
            <Icon name="refresh" />
            {t('trackSplit.analyze')}
          </Button>
        </ControlRow>
      </div>
      {analysis && (
        <>
          <Waveform analysis={analysis} segments={segments} />
          <div className="split-numbering">
            <strong>{t('trackSplit.numbering')}</strong>
            <SegmentedControl
              label={t('trackSplit.numbering')}
              value={numbering}
              onValueChange={(value) => {
                setNumbering(value);
                setDirty(true);
                setError('');
              }}
              items={[
                { value: 'subtrack', label: t('trackSplit.subtrack'), disabled: busy },
                {
                  value: 'sequential',
                  label: t('trackSplit.sequential'),
                  disabled: busy || !sequential,
                },
              ]}
            />
          </div>
          <ol className="split-list">
            {segments.map((part, index) => {
              const number =
                numbering === 'sequential'
                  ? String((first ?? 0) + index).padStart(2, '0')
                  : first
                    ? `${String(first).padStart(2, '0')}.${index + 1}`
                    : String(index + 1);
              function update(patch: Partial<Segment>) {
                edit(segments.map((s, i) => (i === index ? { ...s, ...patch } : s)));
              }
              const canDivide = segments.length < 12 && part.end_ms - part.start_ms >= 10000;
              return (
                <li key={index} className="split-segment">
                  <strong className="split-index">{number}</strong>
                  <label>
                    {t('trackSplit.segmentTitle')}
                    <Input
                      required
                      disabled={busy}
                      value={part.title}
                      aria-label={t('trackSplit.titleFor', { index: index + 1 })}
                      onChange={(e) => update({ title: e.target.value })}
                    />
                  </label>
                  <label>
                    {t('trackSplit.version')}
                    <Input
                      disabled={busy}
                      value={part.version}
                      placeholder={t('trackSplit.optional')}
                      aria-label={t('trackSplit.versionFor', { index: index + 1 })}
                      onChange={(e) => update({ version: e.target.value })}
                    />
                  </label>
                  {(['start_ms', 'end_ms'] as const).map((key) => {
                    const at = part[key];
                    const start = key === 'start_ms';
                    const preview =
                      Number.isFinite(at) &&
                      at >= 0 &&
                      at <= duration &&
                      (start ? at > 0 && at !== segments[index - 1]?.end_ms : at < duration);
                    const label = t(start ? 'trackSplit.startFor' : 'trackSplit.endFor', {
                      index: index + 1,
                    });
                    const hint = t('trackSplit.preview') + ' · ' + label;
                    return (
                      <div key={key} className="split-boundary">
                        <label>
                          {t(start ? 'trackSplit.start' : 'trackSplit.end')}
                          <Input
                            disabled={busy}
                            aria-label={label}
                            type="number"
                            min={0}
                            max={duration / 1000}
                            step="0.001"
                            value={Number.isFinite(at) ? at / 1000 : ''}
                            onChange={(e) =>
                              update({ [key]: Math.round(e.target.valueAsNumber * 1000) })
                            }
                          />
                        </label>
                        {preview && (
                          <Button
                            iconOnly
                            size="sm"
                            disabled={busy}
                            title={hint}
                            aria-label={hint}
                            aria-pressed={cut === at}
                            onClick={() => {
                              if (cut === at) {
                                stopPreview();
                                return;
                              }
                              pausePlayback();
                              setError('');
                              setCut(at);
                            }}
                          >
                            {cut === at ? <Icon name="stop" /> : <Icon name="play" />}
                          </Button>
                        )}
                      </div>
                    );
                  })}
                  <ControlRow size="sm" className="split-actions">
                    <Button
                      iconOnly
                      variant="ghost"
                      title={t('trackSplit.divide')}
                      aria-label={t('trackSplit.divideFor', { index: index + 1 })}
                      disabled={busy || !canDivide}
                      onClick={() => {
                        const mid = Math.floor((part.start_ms + part.end_ms) / 2);
                        const next = segments.slice();
                        next.splice(
                          index,
                          1,
                          { ...part, end_ms: mid },
                          { ...part, start_ms: mid, title: `${part.title} ${index + 2}` },
                        );
                        edit(next);
                      }}
                    >
                      <Icon name="split" />
                    </Button>
                    <Button
                      iconOnly
                      variant="ghost"
                      title={t('trackSplit.remove')}
                      aria-label={t('trackSplit.removeFor', { index: index + 1 })}
                      disabled={busy || segments.length <= 1}
                      onClick={() => edit(segments.filter((_, i) => i !== index))}
                    >
                      <Icon name="minus" />
                    </Button>
                  </ControlRow>
                </li>
              );
            })}
          </ol>
          {cut !== undefined && (
            <CutPreview key={cut} track={track} duration={duration} cut={cut} stop={stopPreview} />
          )}
        </>
      )}
    </ModalShell>
  );
}
