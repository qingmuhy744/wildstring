import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, artist, time, type PlaybackPlan, type Track } from './api';
import { CutPreview } from './cut-preview';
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
type Segment = Span & {
  title: string;
  version: string;
  fade_in_ms?: number;
  fade_out_ms?: number;
};
type Part = Segment & { id: number };
const fades = [
  ['fade_in_ms', 'trackSplit.fadeIn', [0, 1000, 2000, 3000]],
  ['fade_out_ms', 'trackSplit.fadeOut', [0, 1500, 3000, 5000]],
] as const;
const boundaries = ['start_ms', 'end_ms'] as const;
type Boundary = (typeof boundaries)[number];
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

function isCut(segments: Part[], index: number, key: Boundary, duration: number) {
  const at = segments[index][key];
  return at > 0 && at < duration && (key === 'end_ms' || at !== segments[index - 1]?.end_ms);
}

function Waveform({
  analysis,
  segments,
  disabled,
  edit,
  children,
}: {
  analysis: Analysis;
  segments: Part[];
  disabled: boolean;
  edit: (next: Part[]) => void;
  children: ReactNode;
}) {
  const [drag, setDrag] = useState<{ id: string; move: (x: number) => void }>();
  const { t } = useTranslation();
  const { duration_ms: duration, waveform, trimmed_silences: silence } = analysis;
  const x = (ms: number) => 960 * Math.min(1, Math.max(0, ms / duration));
  return (
    <figure className="split-wave">
      <div className="split-timeline">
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
            ({ id, start_ms, end_ms }) =>
              Number.isFinite(start_ms + end_ms) &&
              start_ms < end_ms && (
                <g key={id} className="split-region">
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
        {segments.map((part, index) =>
          boundaries.map((key) => {
            const id = part.id + key;
            // Keep the captured handle mounted when a gap closes, so dragging can reverse.
            if (drag?.id !== id && !isCut(segments, index, key, duration)) return null;
            const at = part[key];
            const start = key === 'start_ms';
            const next = segments[index + 1];
            const shared = !start && next?.start_ms === at;
            if (shared && drag?.id === next.id + 'start_ms') return null;
            const min = start ? (segments[index - 1]?.end_ms ?? 0) : part.start_ms + 5000;
            const max = start
              ? part.end_ms - 5000
              : shared
                ? next.end_ms - 5000
                : (next?.start_ms ?? duration);
            if (!(min <= at && at <= max)) return null;
            const label = t(start ? 'trackSplit.startFor' : 'trackSplit.endFor', {
              index: index + 1,
            });
            function move(ms: number) {
              const value = Math.max(min, Math.min(max, Math.round(ms)));
              const parts = segments.slice();
              parts[index] = { ...part, [key]: value };
              if (shared) parts[index + 1] = { ...next, start_ms: value };
              edit(parts);
            }
            return (
              <span
                key={id}
                className="split-handle"
                data-edge={key}
                role="slider"
                tabIndex={disabled ? -1 : 0}
                aria-disabled={disabled}
                aria-label={t('trackSplit.handle', { label })}
                aria-description={t('trackSplit.adjust')}
                aria-keyshortcuts="Shift+ArrowLeft Shift+ArrowRight"
                aria-valuemin={min / 1000}
                aria-valuemax={max / 1000}
                aria-valuenow={at / 1000}
                style={{ left: (at / duration) * 100 + '%' }}
                onKeyDown={(event) => {
                  if (disabled) return;
                  const step = event.shiftKey ? 1000 : 100;
                  const values: Record<string, number> = {
                    ArrowLeft: at - step,
                    ArrowDown: at - step,
                    ArrowRight: at + step,
                    ArrowUp: at + step,
                    Home: min,
                    End: max,
                  };
                  if (!Object.hasOwn(values, event.key)) return;
                  event.preventDefault();
                  if (start && index > 0 && values[event.key] <= min) {
                    // A joined cut is represented by the preceding end handle.
                    const end = event.currentTarget.previousElementSibling;
                    if (end instanceof HTMLElement) end.focus({ preventScroll: true });
                  }
                  move(values[event.key]);
                }}
                onPointerDown={(event) => {
                  if (disabled || !event.isPrimary || event.button !== 0) return;
                  const handle = event.currentTarget;
                  handle.focus({ preventScroll: true });
                  handle.setPointerCapture(event.pointerId);
                  const width = handle.parentElement!.getBoundingClientRect().width;
                  const origin = event.clientX;
                  setDrag({ id, move: (x) => move(at + ((x - origin) / width) * duration) });
                }}
                onPointerMove={(event) => {
                  if (event.currentTarget.hasPointerCapture(event.pointerId))
                    drag?.move(event.clientX);
                }}
                onLostPointerCapture={() => setDrag(undefined)}
              />
            );
          }),
        )}
        {children}
      </div>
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
  const nextId = useRef(0);
  const [segments, setSegments] = useState<Part[]>([]);
  const [numbering, setNumbering] = useState<Numbering>('subtrack');
  const [analyzing, setAnalyzing] = useState(true);
  const [saving, setSaving] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [error, setError] = useState('');
  const [cut, setCut] = useState<number>();
  const [losslessM4a, setLosslessM4a] = useState(false);
  const path = `/manage/tracks/${encodeURIComponent(track.id)}/split`;
  const busy = analyzing || saving;
  const duration = analysis?.duration_ms ?? track.duration_ms;
  const first = track.track_number;
  const sequential = !!first && first + segments.length - 1 <= 99999;
  const reencode =
    (track.format === 'mp3' || (track.format === 'm4a' && !losslessM4a)) &&
    segments.some((part) => part.fade_in_ms || part.fade_out_ms);
  const stopPreview = useCallback(
    (failed = false) => {
      setCut(undefined);
      if (failed) setError(t('trackSplit.previewFailed'));
    },
    [t],
  );

  useEffect(() => {
    if (track.format !== 'm4a') return;
    // M4A may contain lossless ALAC. Keep the warning if the codec is unknown.
    const controller = new AbortController();
    api<PlaybackPlan>(`/tracks/${encodeURIComponent(track.id)}/playback`, {
      libraryId: track.library_id,
      signal: controller.signal,
    }).then(
      ({ source }) => setLosslessM4a(source.lossless),
      () => setLosslessM4a(false),
    );
    return () => controller.abort();
  }, [track.format, track.id, track.library_id]);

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
        setSegments(result.segments.map((part) => ({ ...part, id: ++nextId.current })));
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
  async function close() {
    stopPreview();
    if (!dirty || (await confirmAction(t('trackSplit.discard')))) onClose();
  }
  function edit(next: Part[]) {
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
    for (const [i, part] of segments.entries()) {
      const { start_ms, end_ms, title, version, fade_in_ms = 0, fade_out_ms = 0 } = part;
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
      if (fade_in_ms + fade_out_ms > end_ms - start_ms)
        return t('trackSplit.invalidFade', { index });
    }
    return '';
  }
  const issue = validationMessage();
  const status = analyzing
    ? t('trackSplit.analyzing')
    : issue || (!reencode && t('trackSplit.preserve'));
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
          segments: segments.map(
            ({ title, version, start_ms, end_ms, fade_in_ms, fade_out_ms }) => ({
              title: title.trim(),
              version: version.trim(),
              start_ms,
              end_ms,
              fade_in_ms,
              fade_out_ms,
            }),
          ),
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
      onClose={close}
      onEscape={close}
      closeDisabled={saving}
      footer={
        <>
          <div className="split-feedback">
            {error && (
              <span role="alert" className="error">
                {error}
              </span>
            )}
            <div role="status">
              {!error && status}
              {reencode && <div>{t('trackSplit.reencode')}</div>}
            </div>
          </div>
          <Button disabled={saving} onClick={close}>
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
          <Waveform analysis={analysis} segments={segments} disabled={busy} edit={edit}>
            {cut !== undefined && (
              <CutPreview
                key={cut}
                track={track}
                duration={duration}
                cut={cut}
                stop={stopPreview}
              />
            )}
          </Waveform>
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
                <li key={part.id} className="split-segment">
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
                  {boundaries.map((key) => {
                    const at = part[key];
                    const start = key === 'start_ms';
                    const preview = isCut(segments, index, key, duration);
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
                          { ...part, end_ms: mid, fade_out_ms: undefined },
                          {
                            ...part,
                            id: ++nextId.current,
                            start_ms: mid,
                            fade_in_ms: undefined,
                            title: `${part.title} ${index + 2}`,
                          },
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
                  <div className="split-fades">
                    {fades.map(([key, label, presets]) => (
                      <div key={key}>
                        {t(label)}
                        <SegmentedControl
                          label={t('trackSplit.fadeFor', { index: index + 1, fade: t(label) })}
                          value={String(part[key] ?? 0)}
                          onValueChange={(value) => update({ [key]: Number(value) || undefined })}
                          items={presets.map((ms) => ({
                            value: String(ms),
                            label: ms ? `${ms / 1000}s` : t('trackSplit.none'),
                            disabled: busy,
                          }))}
                        />
                      </div>
                    ))}
                  </div>
                </li>
              );
            })}
          </ol>
        </>
      )}
    </ModalShell>
  );
}
