import { Icon } from './icons';
import { confirmAction } from './ui/confirmation';
import { ControlRow } from './ui/controls';
import { useTranslation } from 'react-i18next';
import { usePlaybackPosition } from './playback-state';
import { useSeekPreview } from './seek-preview';
import { HelpLabel } from './desktop-help';
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { api, NetworkError, time, type Lyrics, type Track } from './api';
import type { Player } from './player';
import { LyricsAlignment } from './lyrics-alignment';
import { OnlineLyrics } from './source-plugins';
import { needsRecovery, RecoveryPanel, type Recovery } from './edit-recovery';

type Line = Lyrics['lines'][number];
interface Record {
  track_id: string;
  version: number;
  file_version: string;
  source_digest: string;
  override: string | null;
  observed: Lyrics;
  observed_text: string;
  selected_candidate: string | null;
  text: string;
  effective: Lyrics;
}
function lrc(lines: Line[]) {
  return lines
    .map((line) => {
      const value = Math.round(line.time_ms ?? 0);
      return `[${Math.floor(value / 60000)
        .toString()
        .padStart(2, '0')}:${Math.floor((value % 60000) / 1000)
        .toString()
        .padStart(2, '0')}.${(value % 1000).toString().padStart(3, '0')}]${line.text}`;
    })
    .join('\n');
}
export function LyricsEditor({
  track,
  player,
  active,
  onEditState,
}: {
  track: Track;
  player: Player;
  active: boolean;
  onEditState: (state: { dirty: boolean; busy: boolean }) => void;
}) {
  const { t } = useTranslation();
  const [record, setRecord] = useState<Record | null>(null),
    [text, setText] = useState('');
  const [restore, setRestore] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(''),
    [notice, setNotice] = useState('');
  const [mode, setMode] = useState<'text' | 'timing' | 'preview'>('text');
  const [aligning, setAligning] = useState(false);
  const [reloading, setReloading] = useState(false);
  const formBusy = busy || reloading;
  const [previewFrom, setPreviewFrom] = useState<'text' | 'timing'>('text');
  const [serverPreview, setServerPreview] = useState(false);
  const [recovery, setRecovery] = useState<Recovery<Record>>();
  const [checkAgain, setCheckAgain] = useState<() => void>();
  const latest = recovery?.kind === 'conflict' ? recovery.latest : undefined;
  const [lines, setLines] = useState<Line[]>([]),
    [selected, setSelected] = useState(0),
    [preview, setPreview] = useState<Lyrics | null>(null);
  const [history, setHistory] = useState<{ lines: Line[]; selected: number }[]>([]),
    [shift, setShift] = useState('0');
  const workspace = useRef<HTMLDivElement>(null),
    selectedRow = useRef<HTMLLIElement>(null);
  const mine = player.current?.id === track.id;
  const { position, input } = useSeekPreview(
    usePlaybackPosition(player.position, active && mine),
    player.current?.id ?? '',
    player.seek,
  );
  const endpoint = `/manage/tracks/${encodeURIComponent(track.id)}/lyrics`;
  const allTimed = lines.length > 0 && lines.every((line) => line.time_ms !== null);
  const validTiming =
    allTimed &&
    !lines.some((line, index) => index > 0 && line.time_ms! < lines[index - 1].time_ms!);
  const request = useRef<AbortController | null>(null);
  function loadRecord(result: Record) {
    setRecord(result);
    setAligning(false);
    setText(result.text);
    setRestore(false);
    setMode('text');
    setLines([]);
    setSelected(0);
    setHistory([]);
    setPreview(null);
    setRecovery(undefined);
    setCheckAgain(undefined);
    setServerPreview(false);
    setError('');
  }
  async function load() {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setError('');
    setReloading(true);
    try {
      const result = await api<Record>(endpoint, { signal: controller.signal });
      if (!controller.signal.aborted) loadRecord(result);
    } catch (reason) {
      if (!controller.signal.aborted)
        setError(reason instanceof Error ? reason.message : t('lyricsEditor.loadError'));
    } finally {
      if (!controller.signal.aborted) setReloading(false);
    }
  }
  useEffect(() => {
    if (active && !record) void load();
  }, [active, track.id]);
  useEffect(() => () => request.current?.abort(), [track.id]);
  useEffect(() => {
    if (mode === 'timing' && !serverPreview)
      selectedRow.current?.scrollIntoView({ block: 'nearest' });
  }, [selected, mode, serverPreview]);
  const timingDraft = mode === 'timing' || (mode === 'preview' && previewFrom === 'timing');
  const content = timingDraft ? lrc(lines) : text;
  const dirty =
    !!record &&
    (restore
      ? record.override !== null || record.selected_candidate != null
      : text !== record.text || (timingDraft && history.length > 0));
  // Escape can reach the parent dialog before a passive effect reports the first edit.
  useLayoutEffect(() => onEditState({ dirty, busy }), [dirty, busy, onEditState]);
  function change(next: Line[], target: number) {
    setHistory((items) => [...items.slice(-19), { lines, selected }]);
    setLines(next);
    setSelected(target);
    setNotice('');
    setError('');
    setRestore(false);
  }
  function stamp() {
    const audio = player.audio.current;
    if (
      formBusy ||
      recovery?.kind === 'unchecked' ||
      serverPreview ||
      !mine ||
      !audio ||
      audio.paused ||
      audio.seeking ||
      player.buffering ||
      selected >= lines.length
    )
      return;
    const milliseconds = Math.round(player.playbackTime() * 1000);
    const previous = selected > 0 ? lines[selected - 1].time_ms : null;
    if (previous !== null && milliseconds < previous) {
      setError(t('lyricsEditor.timeEarlierThanPrev'));
      return;
    }
    const nextTime = lines[selected + 1]?.time_ms;
    if (nextTime !== null && nextTime !== undefined && milliseconds > nextTime) {
      setError(t('lyricsEditor.timeLaterThanNext'));
      return;
    }
    change(
      lines.map((line, index) => (index === selected ? { ...line, time_ms: milliseconds } : line)),
      selected + 1,
    );
  }
  async function perform(work: () => Promise<void>) {
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await work();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('lyricsEditor.actionFailed'));
    } finally {
      setBusy(false);
    }
  }
  function prepare() {
    void perform(async () => {
      const parsed = await api<Lyrics>(`${endpoint}/preview`, {
        method: 'POST',
        body: JSON.stringify({ text }),
      });
      const next = lines.length
        ? lines
        : parsed.kind === 'plain'
          ? text
              .trim()
              .split(/\r?\n/)
              .map((text) => ({ time_ms: null, text: text.trim() }))
          : parsed.lines.flatMap((line) =>
              line.text.split('\n').map((text) => ({ time_ms: line.time_ms, text })),
            );
      if (!next.length) {
        setError(t('lyricsEditor.emptyLyricsError'));
        return;
      }
      setLines(next);
      setSelected(
        Math.max(
          0,
          next.findIndex((line) => line.time_ms === null),
        ),
      );
      setMode('timing');
      setRestore(false);
      requestAnimationFrame(() => workspace.current?.focus());
    });
  }
  function checkPreview() {
    void perform(async () => {
      setPreview(
        await api<Lyrics>(`${endpoint}/preview`, {
          method: 'POST',
          body: JSON.stringify({ text: restore ? null : content }),
        }),
      );
      if (mode !== 'preview') setPreviewFrom(mode);
      setMode('preview');
    });
  }
  async function save(base: Record) {
    const desired = restore
      ? null
      : (mode === 'preview' && previewFrom === 'timing' ? lrc(lines) : content).replace(
          /\r\n?/g,
          '\n',
        );
    function finish(result: Record) {
      setRecord(result);
      setText(result.text);
      setPreview(result.effective);
      setRestore(false);
      setRecovery(undefined);
      setCheckAgain(undefined);
      setServerPreview(false);
      setHistory([]);
      setMode('preview');
      setPreviewFrom('text');
      setNotice(t('lyricsEditor.savedNotice'));
      window.dispatchEvent(new CustomEvent('wildstring:lyrics-updated', { detail: track.id }));
    }
    async function inspect(uncertain: boolean) {
      let current: Record;
      try {
        current = await api<Record>(endpoint);
      } catch {
        setRecovery({ kind: 'unchecked' });
        setCheckAgain(() => () => void perform(() => inspect(uncertain)));
        return;
      }
      setCheckAgain(undefined);
      const sameFile = current.file_version === base.file_version;
      if (
        sameFile &&
        current.override === desired &&
        (desired !== null ||
          (current.selected_candidate == null &&
            JSON.stringify(current.effective) === JSON.stringify(current.observed)))
      ) {
        finish(current);
        return;
      }
      if (uncertain && sameFile && current.version === base.version) {
        setRecovery(latest ? { kind: 'conflict', latest: current } : undefined);
        setError(t('editRecovery.retry'));
        return;
      }
      if (mode === 'preview') setMode(previewFrom);
      setServerPreview(false);
      setRecovery({ kind: 'conflict', latest: current });
    }
    await perform(async () => {
      let result: Record;
      try {
        result = await api<Record>(endpoint, {
          method: 'PUT',
          body: JSON.stringify({
            version: base.version,
            file_version: base.file_version,
            text: desired,
          }),
        });
      } catch (reason) {
        if (!needsRecovery(reason, 'lyrics_version_conflict')) throw reason;
        await inspect(reason instanceof NetworkError);
        return;
      }
      finish(result);
    });
  }
  function exportLrc() {
    if (!preview || preview.kind !== 'synced') return;
    const url = URL.createObjectURL(
      new Blob(
        [
          lrc(
            preview.lines.flatMap((line) =>
              line.text.split('\n').map((text) => ({ ...line, text })),
            ),
          ),
        ],
        { type: 'text/plain;charset=utf-8' },
      ),
    );
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = `${track.title.replace(/[\\/:*?"<>|]/g, '_')}.lrc`;
    anchor.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
  function play() {
    if (mine) player.toggle();
    else player.start([track], 0);
  }
  let activeLine = -1;
  if (preview?.kind === 'synced' && mine)
    preview.lines.forEach((line, index) => {
      if (line.time_ms! <= position * 1000) activeLine = index;
    });
  return (
    <section
      hidden={!active}
      className="lyrics-editor"
      aria-label={t('lyricsEditor.sectionAria')}
      onKeyDown={(event) => {
        const target = event.target as HTMLElement;
        if (
          active &&
          !serverPreview &&
          !target.closest('.edit-recovery') &&
          mode === 'timing' &&
          event.code === 'Space' &&
          !event.nativeEvent.isComposing &&
          !['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName) &&
          !target.isContentEditable
        ) {
          event.preventDefault();
          if (!event.repeat) stamp();
        }
      }}
    >
      {!record ? (
        <p role={error ? 'alert' : 'status'}>
          {error || t('lyricsEditor.loading')}
          {error && <button onClick={() => void load()}>{t('lyricsEditor.reloadLyrics')}</button>}
        </p>
      ) : (
        <>
          <div hidden={serverPreview} inert={formBusy || recovery?.kind === 'unchecked'}>
            {!aligning && (
              <div className="lyrics-edit-heading">
                <div>
                  <h3>
                    {mode === 'timing'
                      ? t('lyricsEditor.modeTimingTitle')
                      : mode === 'preview'
                        ? t('lyricsEditor.modePreviewTitle')
                        : t('lyricsEditor.modeTextTitle')}
                  </h3>
                  <p className="muted">
                    {mode === 'timing'
                      ? t('lyricsEditor.modeTimingHelp')
                      : t('lyricsEditor.modeTextHelp')}
                  </p>
                </div>
                <span className="metadata-source">
                  {record.override !== null
                    ? t('lyricsEditor.sourceManual')
                    : t('lyricsEditor.sourceFile')}
                </span>
              </div>
            )}
            <div className="lyric-editor-player">
              <button
                type="button"
                disabled={formBusy}
                onClick={play}
                aria-label={
                  mine && player.playing
                    ? t('lyricsEditor.pauseTrackAria')
                    : t('lyricsEditor.playTrackAria')
                }
              >
                {mine && player.playing
                  ? t('lyricsEditor.pauseLabel')
                  : t('lyricsEditor.playLabel')}
              </button>
              <span>
                {time(mine ? position : 0)} /{' '}
                {time(mine ? player.duration : track.duration_ms / 1000)}
              </span>
              <input
                type="range"
                aria-label={t('lyricsEditor.progressAria')}
                min={0}
                max={mine ? player.duration || 0 : 0}
                step={0.01}
                value={mine ? position : 0}
                disabled={!mine || !player.duration}
                {...input}
              />
            </div>
            {mine && player.error && (
              <p className="error" role="alert">
                {player.error}
              </p>
            )}
            {mode === 'text' && !aligning && (
              <label className="metadata-field">
                {t('lyricsEditor.fieldContent')}
                <textarea
                  aria-label={t('lyricsEditor.fieldContent')}
                  rows={11}
                  maxLength={524288}
                  value={text}
                  onChange={(event) => {
                    setText(event.target.value);
                    setRestore(false);
                    setLines([]);
                    setHistory([]);
                    setPreview(null);
                    setNotice('');
                  }}
                  placeholder={t('lyricsEditor.contentPlaceholder')}
                />
              </label>
            )}
            {mode === 'timing' && (
              <div
                ref={workspace}
                className="lyric-timing-workspace"
                tabIndex={0}
                aria-label={t('lyricsEditor.timingWorkspaceAria')}
              >
                <div className="lyric-cue" aria-live="polite">
                  <small>{t('lyricsEditor.currentLine')}</small>
                  <p>
                    {selected > 0
                      ? lines[selected - 1].text || <Icon name="music" />
                      : t('lyricsEditor.introCue')}
                  </p>
                  <small>{t('lyricsEditor.nextLine')}</small>
                  <p className="lyric-cue-next">
                    {lines[selected]?.text ||
                      (selected >= lines.length ? (
                        t('lyricsEditor.allCompleted')
                      ) : (
                        <Icon name="music" />
                      ))}
                  </p>
                </div>
                <ControlRow className="lyric-timing-actions">
                  <button
                    className="primary"
                    disabled={
                      busy ||
                      !mine ||
                      !player.playing ||
                      player.buffering ||
                      selected >= lines.length
                    }
                    onClick={stamp}
                  >
                    {t('lyricsEditor.stampNext')}
                  </button>
                  <button
                    disabled={!history.length || busy}
                    onClick={() => {
                      const previous = history.at(-1)!;
                      setLines(previous.lines);
                      setSelected(previous.selected);
                      setHistory((items) => items.slice(0, -1));
                      setError('');
                    }}
                  >
                    {t('lyricsEditor.undoStamp')}
                  </button>
                  <span role="status">
                    {t('lyricsEditor.markedCount', {
                      timed: lines.filter((line) => line.time_ms !== null).length,
                      total: lines.length,
                    })}
                  </span>
                </ControlRow>
                <ol className="lyric-timing-lines" aria-label={t('lyricsEditor.timingLinesAria')}>
                  {lines.map((line, index) => (
                    <li
                      key={index}
                      ref={index === selected ? selectedRow : null}
                      className={index === selected ? 'timing-current' : ''}
                    >
                      <button
                        className="lyric-select"
                        aria-current={index === selected ? 'step' : undefined}
                        aria-label={t('lyricsEditor.selectLineAria', {
                          index: index + 1,
                          text: line.text || t('lyricsEditor.interlude'),
                        })}
                        onClick={() => setSelected(index)}
                      >
                        <small>{String(index + 1).padStart(2, '0')}</small>
                        <span>{line.text || <Icon name="music" />}</span>
                      </button>
                      <input
                        type="number"
                        aria-label={t('lyricsEditor.lineTimeAria', { index: index + 1 })}
                        min={0}
                        step={0.01}
                        placeholder={t('lyricsEditor.unmarked')}
                        value={line.time_ms === null ? '' : line.time_ms / 1000}
                        onChange={(event) => {
                          const raw = event.target.value,
                            value = raw === '' ? null : Math.round(Number(raw) * 1000);
                          if (value !== null && (!Number.isFinite(value) || value < 0)) return;
                          change(
                            lines.map((item, i) =>
                              i === index ? { ...item, time_ms: value } : item,
                            ),
                            selected,
                          );
                        }}
                      />
                      <button
                        className="text-button"
                        aria-label={t('lyricsEditor.previewLineAria', { index: index + 1 })}
                        disabled={!mine || !player.duration || line.time_ms === null}
                        onClick={() => {
                          player.seek(line.time_ms! / 1000);
                          if (!player.playing) player.toggle();
                        }}
                      >
                        {t('lyricsEditor.previewLine')}
                      </button>
                    </li>
                  ))}
                </ol>
                <div className="lyric-shift">
                  <label>
                    <HelpLabel hint="lyricOffset">{t('lyricsEditor.shiftLabel')}</HelpLabel>
                    <input
                      type="number"
                      step={0.1}
                      value={shift}
                      onChange={(event) => setShift(event.target.value)}
                    />
                  </label>
                  <button
                    disabled={!lines.some((line) => line.time_ms !== null) || busy}
                    onClick={() => {
                      const offset = Number(shift) * 1000;
                      if (
                        !Number.isFinite(offset) ||
                        lines.some((line) => line.time_ms !== null && line.time_ms + offset < 0)
                      ) {
                        setError(t('lyricsEditor.negativeTimeError'));
                        return;
                      }
                      change(
                        lines.map((line) => ({
                          ...line,
                          time_ms: line.time_ms === null ? null : Math.round(line.time_ms + offset),
                        })),
                        selected,
                      );
                    }}
                  >
                    {t('lyricsEditor.applyShift')}
                  </button>
                </div>
              </div>
            )}
            {mode === 'preview' && (
              <div className="lyric-edit-preview" aria-label={t('lyricsEditor.previewAria')}>
                <p className="muted">
                  {restore
                    ? t('lyricsEditor.previewRestore')
                    : preview?.kind === 'synced'
                      ? t('lyricsEditor.previewSynced')
                      : preview?.kind === 'plain'
                        ? t('lyricsEditor.previewPlain')
                        : t('lyricsEditor.previewEmpty')}
                </p>
                <ol>
                  {preview?.lines.map((line, index) => (
                    <li key={index} className={index === activeLine ? 'timing-current' : ''}>
                      <span>{line.time_ms === null ? '—' : time(line.time_ms / 1000)}</span>
                      <p>{line.text || <Icon name="music" />}</p>
                    </li>
                  ))}
                </ol>
              </div>
            )}
            {error && (
              <p className="error" role="alert">
                {error}{' '}
                {!recovery && (
                  <button
                    className="text-button"
                    disabled={formBusy}
                    onClick={async () => {
                      if (await confirmAction(t('common.discardUnsavedChanges'))) void load();
                    }}
                  >
                    {t('lyricsEditor.reloadLyrics')}
                  </button>
                )}
              </p>
            )}
            {notice && (
              <p className="ai-status" role="status" aria-label={t('lyricsEditor.statusAria')}>
                {notice}
              </p>
            )}
            <div className={aligning ? undefined : 'editor-footer lyric-editor-footer'}>
              {mode === 'text' && !restore && !recovery && (
                <LyricsAlignment
                  trackId={track.id}
                  record={record}
                  text={text}
                  onOpen={setAligning}
                  onListen={(at) => {
                    if (mine) {
                      player.seek(at / 1000);
                      if (!player.playing) player.toggle();
                    } else void player.start([track], 0, at / 1000);
                  }}
                  onApplied={() => {
                    setNotice(t('lyricsEditor.savedNotice'));
                    void load();
                  }}
                />
              )}
              {!aligning && (
                <>
                  <button
                    disabled={formBusy}
                    onClick={() => {
                      if (timingDraft && allTimed) setText(content);
                      setMode('text');
                      setError('');
                    }}
                  >
                    {t('lyricsEditor.textEditMode')}
                  </button>
                  <button disabled={formBusy || !text.trim()} onClick={prepare}>
                    {t('lyricsEditor.timingMode')}
                  </button>
                  {mode === 'text' && (
                    <button
                      className="text-button"
                      disabled={formBusy}
                      onClick={() => {
                        setText((latest ?? record).observed_text);
                        setRestore(true);
                        setLines([]);
                        setHistory([]);
                        setNotice('');
                      }}
                    >
                      {t('lyricsEditor.restoreFileLyrics')}
                    </button>
                  )}
                  {mode === 'preview' && preview?.kind === 'synced' && (
                    <button disabled={formBusy} onClick={exportLrc}>
                      {t('lyricsEditor.exportLrc')}
                    </button>
                  )}
                  <button
                    className="primary"
                    disabled={formBusy || !!recovery || (mode === 'timing' && !validTiming)}
                    onClick={() => (mode === 'preview' ? void save(record) : checkPreview())}
                  >
                    {busy
                      ? t('lyricsEditor.processing')
                      : mode === 'preview'
                        ? t('lyricsEditor.saveLyrics')
                        : t('lyricsEditor.previewLyrics')}
                  </button>
                </>
              )}
            </div>
          </div>
          {recovery && (
            <RecoveryPanel
              busy={formBusy}
              onCheck={checkAgain}
              message={
                latest
                  ? t(
                      latest.file_version === record.file_version
                        ? 'editRecovery.lyricsChanged'
                        : 'editRecovery.fileChanged',
                    )
                  : undefined
              }
            >
              {latest && (
                <>
                  {serverPreview && (
                    <pre
                      className="edit-recovery-lyrics"
                      tabIndex={0}
                      aria-label={t('editRecovery.server')}
                    >
                      {latest.text || t('editRecovery.empty')}
                    </pre>
                  )}
                  {restore && (
                    <div>
                      <strong>{t('editRecovery.applyFileLyrics')}</strong>
                      <pre className="edit-recovery-lyrics" tabIndex={0}>
                        {latest.observed_text || t('editRecovery.empty')}
                      </pre>
                    </div>
                  )}
                  <ControlRow size="lg" className="edit-recovery-actions">
                    <button
                      type="button"
                      disabled={formBusy}
                      onClick={() => setServerPreview(!serverPreview)}
                    >
                      {t(serverPreview ? 'editRecovery.backToLyrics' : 'editRecovery.viewLyrics')}
                    </button>
                    {!serverPreview && (
                      <>
                        <button
                          type="button"
                          className="primary"
                          disabled={formBusy || (mode === 'timing' && !validTiming)}
                          onClick={() => void save(latest)}
                        >
                          {t(restore ? 'editRecovery.applyFileLyrics' : 'editRecovery.saveLyrics')}
                        </button>
                        <button
                          type="button"
                          disabled={formBusy}
                          onClick={async () => {
                            if (await confirmAction(t('common.discardUnsavedChanges')))
                              loadRecord(latest);
                          }}
                        >
                          {t('editRecovery.discard')}
                        </button>
                      </>
                    )}
                  </ControlRow>
                </>
              )}
            </RecoveryPanel>
          )}
        </>
      )}
      <div hidden={!!recovery || aligning} inert={reloading}>
        <OnlineLyrics
          trackId={track.id}
          track={track}
          player={player}
          applied={() => {
            void load();
          }}
        />
      </div>
    </section>
  );
}
