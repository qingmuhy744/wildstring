import { HoldButton } from './ui/confirmation';
import { LoadingPlaceholder, Progress } from './ui/feedback';
import { Button, ControlRow, Input } from './ui/controls';
import { LyricsAlignment } from './lyrics-alignment';
import { useSingleTrackSources, type SourceOption } from './single-track-sources';
import { hints } from './help-content';
import { HelpLabel } from './desktop-help';
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { usePlaybackPosition } from './playback-state';
import { ApiError, api, time, type Track } from './api';
import { Icon } from './icons';
import type { Player } from './player';
import { PluginZipUpload } from './plugin-zip-upload';
import { PluginQrLogin } from './plugin-qr';
import './source-plugins.css';

type Plugin = {
  id: string;
  name: string;
  version: number;
  plugin_version: string;
  api_version: number;
  runtime: string;
  available: boolean;
  request_pacing?: boolean;
  enabled: boolean;
  metadata_enabled: boolean;
  lyrics_enabled: boolean;
  priority: number;
  upstream: string;
  license: string;
  config: Record<string, string>;
  configured_secrets: string[];
  capabilities: string[];
  auth_status: 'ok' | 'expired';
  settings: { key: string; label: string; type: string; required?: boolean }[];
};
type Feedback = { text: string; kind: 'pending' | 'success' | 'error'; retry?: boolean };
function PluginFeedback({ value, className = '' }: { value?: Feedback; className?: string }) {
  return value ? (
    <p
      className={`plugin-feedback ${className}`}
      data-kind={value.kind}
      role={value.kind === 'error' ? 'alert' : 'status'}
      aria-live="polite"
    >
      {value.text}
    </p>
  ) : null;
}

export function SourcePlugins() {
  const { t } = useTranslation();
  const [apiVersion, setApiVersion] = useState<number>();
  const [plugins, setPlugins] = useState<Plugin[]>([]);
  const [operation, setOperation] = useState<string | null>(null);
  const pending = useRef(false);
  const busy = operation !== null;
  const [message, setMessage] = useState<Feedback>();
  const [notices, setNotices] = useState<Record<string, Feedback>>({});
  const [values, setValues] = useState<Record<string, Record<string, string>>>({});
  const [saved, setSaved] = useState<Record<string, string>>({});
  const [results, setResults] = useState<Record<string, Feedback>>({});
  async function load(resetId?: string) {
    const result = await api<{ api_version: number; items: Plugin[] }>('/manage/source-plugins');
    setApiVersion(result.api_version);
    const drafts = new Map(
      plugins.filter((p) => p.id !== resetId && dirty(p)).map((p) => [p.id, p]),
    );
    setPlugins(result.items.map((p) => drafts.get(p.id) || p));
    setValues(
      Object.fromEntries(
        result.items.map((p) => [p.id, drafts.has(p.id) ? values[p.id] : p.config]),
      ),
    );
    setSaved(
      Object.fromEntries(
        result.items.map((p) => [
          p.id,
          JSON.stringify({
            enabled: p.enabled,
            metadata_enabled: p.metadata_enabled,
            lyrics_enabled: p.lyrics_enabled,
            priority: p.priority,
            config: p.config,
          }),
        ]),
      ),
    );
  }
  function loadList() {
    setMessage(undefined);
    void load().catch((error) => {
      const denied = error instanceof ApiError && error.status === 403;
      setMessage({
        kind: 'error',
        text: denied ? t('sourcePlugins.ownerRequired') : t('sourcePlugins.loadError'),
        retry: !denied,
      });
    });
  }
  useEffect(loadList, [t]);
  const needsReplacement = (p: Plugin) => apiVersion === 3 && p.api_version === 2;
  function dirty(p: Plugin) {
    return (
      saved[p.id] !==
      JSON.stringify({
        enabled: p.enabled,
        metadata_enabled: p.metadata_enabled,
        lyrics_enabled: p.lyrics_enabled,
        priority: p.priority,
        config: values[p.id] || {},
      })
    );
  }
  async function testPlugin(p: Plugin) {
    if (pending.current || dirty(p)) return;
    pending.current = true;
    setOperation(`test:${p.id}`);
    setResults((prior) => ({
      ...prior,
      [p.id]: { kind: 'pending', text: t('sourcePlugins.testing') },
    }));
    try {
      const result = await api<{ count: number }>(`/manage/source-plugins/${p.id}/test`, {
        method: 'POST',
      });
      setResults((prior) => ({
        ...prior,
        [p.id]: {
          kind: 'success',
          text: t('sourcePlugins.testSuccess', { count: result.count }),
        },
      }));
    } catch (error) {
      setResults((prior) => ({
        ...prior,
        [p.id]: {
          kind: 'error',
          text: error instanceof Error ? error.message : t('sourcePlugins.testFailed'),
        },
      }));
    } finally {
      pending.current = false;
      setOperation(null);
      if (p.configured_secrets.length) loadList();
    }
  }
  async function run(
    work: () => Promise<unknown>,
    success: string,
    action: string,
    pluginId?: string,
  ) {
    if (pending.current) return false;
    pending.current = true;
    setOperation(action);
    if (pluginId)
      setResults((prior) =>
        Object.fromEntries(Object.entries(prior).filter(([id]) => id !== pluginId)),
      );
    const feedback = (value: Feedback) =>
      pluginId ? setNotices((prior) => ({ ...prior, [pluginId]: value })) : setMessage(value);
    feedback({ kind: 'pending', text: t('sourcePlugins.processing') });
    try {
      await work();
      await load(pluginId);
      feedback({ kind: 'success', text: success });
      return true;
    } catch (error) {
      feedback({
        kind: 'error',
        text: error instanceof Error ? error.message : t('sourcePlugins.actionFailed'),
      });
      return false;
    } finally {
      pending.current = false;
      setOperation(null);
    }
  }
  return (
    <section className="source-plugins" aria-labelledby="source-plugins-heading">
      <header className="source-plugins-heading">
        <h3 id="source-plugins-heading">{t('sourcePlugins.title')}</h3>
        {apiVersion && <p className="muted">{t('sourcePlugins.serverProtocol', { apiVersion })}</p>}
      </header>
      <section className="plugin-import" aria-labelledby="plugin-import-heading">
        <div className="plugin-import-heading">
          <h4 id="plugin-import-heading">{t('sourcePlugins.importTitle')}</h4>
          {apiVersion === 3 && (
            <a
              href="https://github.com/qingmuhy744/wildstring-plugin/releases"
              target="_blank"
              rel="noreferrer"
            >
              {t('sourcePlugins.download')}
            </a>
          )}
        </div>
        <p className="muted">{t('sourcePlugins.importDescription')}</p>
        <PluginZipUpload
          inputLabel={t('sourcePlugins.zipInputLabel')}
          actionLabel={t('sourcePlugins.importAction')}
          disabled={busy || !apiVersion}
          working={operation === 'import'}
          onUpload={(file) =>
            run(
              async () =>
                api('/manage/source-plugins/import', {
                  method: 'POST',
                  headers: { 'Content-Type': 'application/zip' },
                  body: await file.arrayBuffer(),
                }),
              t('sourcePlugins.importSuccess'),
              'import',
            )
          }
        />
        <PluginFeedback value={message} className="plugin-import-result" />
        {message?.retry && (
          <button type="button" onClick={loadList}>
            {t('sourcePlugins.retry')}
          </button>
        )}
      </section>
      <div className="plugin-list-heading">
        <h4>{t('sourcePlugins.installedTitle')}</h4>
        {apiVersion && <span>{t('sourcePlugins.sourcesCount', { count: plugins.length })}</span>}
      </div>
      <div className="plugin-list" aria-busy={!apiVersion && !message}>
        {!apiVersion && !message && (
          <LoadingPlaceholder as="p" className="plugin-empty" role="status">
            {t('sourcePlugins.loading')}
          </LoadingPlaceholder>
        )}
        {apiVersion && !plugins.length && (
          <p className="plugin-empty">{t('sourcePlugins.empty')}</p>
        )}
        {plugins.map((p) => (
          <article
            className="source-plugin-card"
            key={p.id}
            aria-labelledby={`plugin-name-${p.id}`}
          >
            <header className="source-plugin-header">
              <div>
                <h4 id={`plugin-name-${p.id}`}>{p.name}</h4>
                <p className="plugin-version">
                  {t('sourcePlugins.versionInfo', {
                    pluginVersion: p.plugin_version,
                    apiVersion: p.api_version,
                    runtime:
                      p.api_version === 2 ? 'Python' : p.runtime === 'wasm' ? 'WASM' : p.runtime,
                    version: p.version,
                  })}
                </p>
                {p.upstream && (
                  <a href={p.upstream} target="_blank" rel="noreferrer">
                    {t('sourcePlugins.upstreamLink')}
                  </a>
                )}
                {p.license && <span className="plugin-license">{p.license}</span>}
              </div>
              <span className={`plugin-state${p.enabled ? ' is-enabled' : ''}`}>
                {dirty(p)
                  ? t('sourcePlugins.statusUnsaved')
                  : p.enabled
                    ? t('sourcePlugins.statusEnabled')
                    : t('sourcePlugins.statusDisabled')}
              </span>
            </header>
            {p.auth_status === 'expired' && (
              <p className="plugin-feedback" data-kind="error" role="status">
                <strong>
                  {t(
                    p.capabilities.includes('qr_login')
                      ? 'sourcePlugins.loginExpired'
                      : 'sourcePlugins.credentialsExpired',
                  )}
                </strong>
              </p>
            )}
            {(!p.available || needsReplacement(p)) && (
              <p className="plugin-feedback" data-kind="error" role="status">
                {needsReplacement(p)
                  ? t('sourcePlugins.replaceLegacy', { id: p.id })
                  : t('sourcePlugins.missingDependencies')}
              </p>
            )}
            <fieldset disabled={busy} hidden={needsReplacement(p)}>
              <legend className="plugin-sr-only">
                {t('sourcePlugins.configLegend', { name: p.name })}
              </legend>
              <div className="plugin-capabilities">
                {(['enabled', 'metadata_enabled', 'lyrics_enabled'] as const).map(
                  (field, index) => (
                    <label className="check-label" key={field}>
                      <input
                        type="checkbox"
                        checked={p[field]}
                        onChange={(e) =>
                          setPlugins(
                            plugins.map((value) =>
                              value.id === p.id ? { ...value, [field]: e.target.checked } : value,
                            ),
                          )
                        }
                      />
                      {index === 0 ? (
                        <HelpLabel hint="pluginEnabled">
                          {t('sourcePlugins.enablePlugin')}
                        </HelpLabel>
                      ) : (
                        [
                          t('sourcePlugins.enablePlugin'),
                          t('sourcePlugins.provideMetadata'),
                          t('sourcePlugins.provideLyrics'),
                        ][index]
                      )}
                    </label>
                  ),
                )}
              </div>
              <div className="plugin-config-grid">
                <label>
                  <HelpLabel hint="sourcePriority">{t('sourcePlugins.sourcePriority')}</HelpLabel>
                  <input
                    type="number"
                    min="0"
                    max="100"
                    value={p.priority}
                    onChange={(e) =>
                      setPlugins(
                        plugins.map((value) =>
                          value.id === p.id
                            ? { ...value, priority: Number(e.target.value) }
                            : value,
                        ),
                      )
                    }
                  />
                </label>
                {p.settings.map((field) => (
                  <div className="plugin-setting" key={field.key}>
                    <label>
                      {field.type === 'secret' || field.type === 'url' ? (
                        <HelpLabel hint={field.type === 'secret' ? 'savedSecret' : 'pluginUrl'}>
                          {field.label}
                        </HelpLabel>
                      ) : (
                        field.label
                      )}
                      <Input
                        type={
                          field.type === 'secret'
                            ? 'password'
                            : field.type === 'url'
                              ? 'url'
                              : 'text'
                        }
                        value={values[p.id]?.[field.key] || ''}
                        placeholder={
                          p.configured_secrets.includes(field.key)
                            ? t('sourcePlugins.secretPlaceholder')
                            : ''
                        }
                        onChange={(e) =>
                          setValues({
                            ...values,
                            [p.id]: { ...values[p.id], [field.key]: e.target.value },
                          })
                        }
                      />
                    </label>
                    {p.capabilities?.includes('qr_login') &&
                      field ===
                        (p.settings.find((s) => s.key === 'cookie') ??
                          p.settings.find((s) => s.type === 'secret')) && (
                        <PluginQrLogin
                          id={p.id}
                          name={p.name}
                          disabled={busy || !p.available || dirty(p)}
                          onAuthorized={() => {
                            setResults(({ [p.id]: _, ...rest }) => rest);
                            setNotices((old) => ({
                              ...old,
                              [p.id]: { kind: 'success', text: t('sourcePlugins.qrSuccess') },
                            }));
                            loadList();
                          }}
                        />
                      )}
                  </div>
                ))}
              </div>
              <ControlRow className="plugin-main-actions">
                <button
                  className="primary"
                  aria-label={t('sourcePlugins.savePluginAria', { name: p.name })}
                  onClick={() =>
                    void run(
                      () =>
                        api(`/manage/source-plugins/${p.id}`, {
                          method: 'PUT',
                          body: JSON.stringify({
                            version: p.version,
                            enabled: p.enabled,
                            metadata_enabled: p.metadata_enabled,
                            lyrics_enabled: p.lyrics_enabled,
                            priority: p.priority,
                            config: values[p.id] || {},
                          }),
                        }),
                      t('sourcePlugins.savedNotice'),
                      `save:${p.id}`,
                      p.id,
                    )
                  }
                >
                  {operation === `save:${p.id}`
                    ? t('sourcePlugins.saving')
                    : t('sourcePlugins.saveSettings')}
                </button>
                <button
                  aria-label={t('sourcePlugins.testPluginAria', { name: p.name })}
                  disabled={!p.enabled || dirty(p)}
                  onClick={() => void testPlugin(p)}
                >
                  {operation === `test:${p.id}`
                    ? t('sourcePlugins.testingButton')
                    : t('sourcePlugins.testConnection')}
                </button>
              </ControlRow>
              {dirty(p) && (
                <p className="muted plugin-unsaved">{t('sourcePlugins.unsavedSettings')}</p>
              )}
            </fieldset>
            <PluginFeedback value={notices[p.id]} className="plugin-operation-result" />
            <PluginFeedback value={results[p.id]} className="plugin-test-result" />
            <details className="plugin-maintenance" open={needsReplacement(p) || undefined}>
              <summary data-help={hints.pluginMaintenance}>
                <strong>{t('sourcePlugins.maintenanceTitle')}</strong>
                <span>{t('sourcePlugins.maintenanceSubtitle')}</span>
                <Icon name="chevron" />
              </summary>
              <div className="plugin-maintenance-content">
                <h5>{t('sourcePlugins.upgradeTitle', { name: p.name })}</h5>
                <p className="muted">{t('sourcePlugins.upgradeDescription')}</p>
                <PluginZipUpload
                  inputLabel={t('sourcePlugins.upgradeZipInput', { name: p.name })}
                  actionLabel={t('sourcePlugins.confirmUpgrade')}
                  disabled={busy || dirty(p)}
                  working={operation === `upgrade:${p.id}`}
                  onUpload={(file) =>
                    run(
                      async () =>
                        api(
                          `/manage/source-plugins/import?expected_version=${p.version}&expected_id=${encodeURIComponent(p.id)}`,
                          {
                            method: 'POST',
                            headers: { 'Content-Type': 'application/zip' },
                            body: await file.arrayBuffer(),
                          },
                        ),
                      t('sourcePlugins.upgradeSuccess'),
                      `upgrade:${p.id}`,
                      p.id,
                    )
                  }
                />
                <ControlRow className="plugin-maintenance-actions">
                  <a
                    className="plugin-export"
                    href={`/api/v1/manage/source-plugins/${p.id}/export`}
                  >
                    <Icon name="download" />
                    {t('sourcePlugins.exportZip')}
                  </a>
                  <div>
                    <HoldButton
                      aria-label={t('sourcePlugins.uninstallPluginAria', { name: p.name })}
                      disabled={busy || p.enabled || dirty(p)}
                      onConfirm={() =>
                        void run(
                          () =>
                            api(`/manage/source-plugins/${p.id}?version=${p.version}`, {
                              method: 'DELETE',
                            }),
                          t('sourcePlugins.uninstallSuccess', { name: p.name }),
                          `uninstall:${p.id}`,
                        )
                      }
                    >
                      {t('sourcePlugins.uninstallPlugin')}
                    </HoldButton>
                    <small>
                      {p.enabled || dirty(p)
                        ? t('sourcePlugins.uninstallDisabledHint')
                        : t('sourcePlugins.uninstallHint')}
                    </small>
                  </div>
                </ControlRow>
              </div>
            </details>
          </article>
        ))}
      </div>
    </section>
  );
}

type LyricCandidate = {
  id: string;
  plugin_id: string;
  source_url: string;
  source_id: string;
  line_count: number;
  lyrics_version: number;
  file_version: string;
  quality?: {
    level: number;
    label: string;
    word_timed: boolean;
    bilingual: boolean;
    word_coverage: number;
    translation_coverage: number;
    lines: number;
  };
  match: {
    title: string;
    artists: string[];
    score: number;
    version_mismatch: boolean;
    duration_difference_ms: number | null;
  };
  normalized: {
    kind: string;
    lines: {
      text: string;
      time_ms: number | null;
      words?: { text: string; start_ms?: number | null; end_ms?: number | null }[];
      translation?: string;
      romanization?: string;
    }[];
    format: string;
    layers?: Record<string, unknown[]>;
  };
};

function inferCandidateQuality(candidate: LyricCandidate) {
  const romanized = candidate.normalized.lines.some((line) => Boolean(line.romanization?.trim()));
  if (candidate.quality) return { ...candidate.quality, romanized };

  const lines = candidate.normalized.lines.filter((line) => line.text.trim().length > 0);
  const count = Math.max(1, lines.length);
  const timedRatio = lines.filter((line) => line.time_ms !== null).length / count;
  const wordRatio = lines.filter((line) => (line.words?.length ?? 0) > 0).length / count;
  const transRatio = lines.filter((line) => Boolean(line.translation?.trim())).length / count;
  const synced = candidate.normalized.kind === 'synced' && timedRatio >= 0.8;
  return {
    word_timed: synced && wordRatio >= 0.8,
    bilingual: synced && transRatio >= 0.8,
    level: synced ? 2 : 1,
    word_coverage: wordRatio,
    translation_coverage: transRatio,
    romanized,
  };
}

// Keep the first sung line consistent with sourceLyricLines in lyrics_alignment.go.
const alignmentCredit =
  /^(?:(?:作?词|作?曲|编曲|制作|出品|监制|录音|混音|母带|和声|合声|和音|配唱|电?吉他|木吉他|电?贝斯|贝司|爵士?鼓|鼓手?|弦乐|键盘|钢琴|笛|箫|琵琶|古筝|二胡|唢呐|打击乐|采样|合成器|企划|统筹|发行|版权|宣发|视觉|封面|文案|演唱|原唱|翻唱|人声|声乐|OP|SP|Lyrics?|Composed|Arranged|Producer|Produced|Mixed|Mastered|Recorded|Vocal|Music|Bass|Guitar|Drums?)[^:：]{0,48}[:：]|[\[(【]?\s*(?:hook|verse|chorus|bridge|intro|outro|pre-?chorus|interlude|solo)\s*(?:\d+\s*)?(?:[\])】]\s*)?[:：]?$|纯音乐[，,\s]*请欣赏$|instrumental$)|工作室|录音棚|Copyright|版权所有/i;

function formatCandidateMs(ms: number | null): string {
  if (ms === null || ms === undefined) return '--:--';
  const totalSeconds = ms / 1000;
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = (totalSeconds % 60).toFixed(2);
  return `${String(minutes).padStart(2, '0')}:${seconds.padStart(5, '0')}`;
}

function InteractiveCandidateAudition({
  candidate,
  offset,
  onOffsetChange,
  trackId,
  track,
  player,
}: {
  candidate: LyricCandidate;
  offset: number;
  onOffsetChange: (offset: number) => void;
  trackId: string;
  track?: Track;
  player: Player;
}) {
  const { t } = useTranslation();
  const isCurrentTrack = player.current?.id === trackId;
  const position = usePlaybackPosition(player.position, isCurrentTrack);
  const currentPosMs = isCurrentTrack ? Math.round(position * 1000) : null;
  const firstTime = useMemo(
    () =>
      candidate.normalized.lines.find((line) => {
        const primary = line.text.split('\n', 1)[0].trim();
        return line.time_ms !== null && /\p{L}/u.test(primary) && !alignmentCredit.test(primary);
      })?.time_ms,
    [candidate.normalized.lines],
  );

  const activeIndex = useMemo(() => {
    if (currentPosMs === null) return -1;
    let found = -1;
    for (let i = 0; i < candidate.normalized.lines.length; i++) {
      const line = candidate.normalized.lines[i];
      if (line.time_ms !== null && Math.max(0, line.time_ms + offset) <= currentPosMs) {
        found = i;
      } else if (line.time_ms !== null && line.time_ms + offset > currentPosMs) {
        break;
      }
    }
    return found;
  }, [currentPosMs, candidate.normalized.lines, offset]);

  const listRef = useRef<HTMLDivElement>(null);
  const activeRowRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const list = listRef.current;
    const row = activeRowRef.current;
    if (!isCurrentTrack || !list || !row) return;
    const rowTop = row.getBoundingClientRect().top - list.getBoundingClientRect().top;
    list.scrollTop += rowTop - (list.clientHeight - row.offsetHeight) / 2;
  }, [activeIndex, isCurrentTrack]);

  function handleSeek(lineTimeMs: number | null) {
    if (lineTimeMs === null) return;
    const targetSeconds = Math.max(0, (lineTimeMs + offset) / 1000);
    if (player.current?.id !== trackId) {
      if (track) {
        player.start([track], 0);
        setTimeout(() => player.seek(targetSeconds), 250);
      } else {
        api<Track>(`/tracks/${trackId}`)
          .then((t) => {
            player.start([t], 0);
            setTimeout(() => player.seek(targetSeconds), 250);
          })
          .catch(() => {});
      }
      return;
    }
    player.seek(targetSeconds);
    if (!player.playing) {
      player.toggle();
    }
  }

  function handleStartTrack() {
    if (track) {
      player.start([track], 0);
    } else {
      api<Track>(`/tracks/${trackId}`)
        .then((t) => player.start([t], 0))
        .catch(() => {});
    }
  }

  return (
    <div className="candidate-audition-container">
      {isCurrentTrack ? (
        <div className="status-playing-pill">
          <span
            aria-hidden="true"
            className={`audition-dot ${player.playing ? 'playing' : 'paused'}`}
          />
          <span>
            {player.playing
              ? t('sourcePlugins.auditionPlaying')
              : t('sourcePlugins.auditionPaused')}
          </span>
          <span className="audition-time">({time(position)})</span>
          <button type="button" className="text-button" onClick={player.toggle}>
            {player.playing ? t('sourcePlugins.pause') : t('sourcePlugins.play')}
          </button>
        </div>
      ) : (
        <button type="button" className="text-button" onClick={handleStartTrack}>
          {t('sourcePlugins.startAudition')}
        </button>
      )}

      <ControlRow
        className="audition-offset-controls"
        role="group"
        aria-label={t('sourcePlugins.fineTune')}
      >
        <label className="manual-offset-input">
          <span>{t('sourcePlugins.fineTune')}</span>
          <span className="manual-offset-value">
            <Input
              type="number"
              aria-label={t('sourcePlugins.offsetMilliseconds')}
              min={-900000}
              max={900000}
              step="1"
              value={offset}
              onChange={(e) => onOffsetChange(Number(e.target.value))}
            />
            <span aria-hidden="true">ms</span>
          </span>
        </label>
        {isCurrentTrack && firstTime != null && (
          <Button
            onClick={() => onOffsetChange(Math.round(player.playbackTime() * 1000) - firstTime)}
          >
            {t('sourcePlugins.alignFirstLine')}
          </Button>
        )}
        <div className="nudge-btn-group">
          <button
            type="button"
            onClick={() => onOffsetChange(offset - 500)}
            title={t('sourcePlugins.earlier500ms')}
          >
            -500ms
          </button>
          <button
            type="button"
            onClick={() => onOffsetChange(offset - 200)}
            title={t('sourcePlugins.earlier200ms')}
          >
            -200ms
          </button>
          <button
            type="button"
            onClick={() => onOffsetChange(0)}
            title={t('sourcePlugins.resetOffset')}
            aria-label={t('sourcePlugins.resetOffset')}
          >
            0
          </button>
          <button
            type="button"
            onClick={() => onOffsetChange(offset + 200)}
            title={t('sourcePlugins.later200ms')}
          >
            +200ms
          </button>
          <button
            type="button"
            onClick={() => onOffsetChange(offset + 500)}
            title={t('sourcePlugins.later500ms')}
          >
            +500ms
          </button>
        </div>
      </ControlRow>
      <div
        ref={listRef}
        className="candidate-lyric-list"
        role="list"
        aria-label={t('sourcePlugins.previewLyrics')}
        tabIndex={0}
      >
        {candidate.normalized.lines.slice(0, 300).map((line, idx) => {
          const isActive = idx === activeIndex;
          const seekable = line.time_ms !== null;
          const RowContent = seekable ? 'button' : 'div';
          return (
            <div
              key={idx}
              ref={isActive ? activeRowRef : null}
              role="listitem"
              aria-current={isActive ? 'true' : undefined}
              className={`candidate-lyric-row ${isActive ? 'active' : ''}`}
            >
              <RowContent
                className="candidate-lyric-content"
                type={seekable ? 'button' : undefined}
                onClick={seekable ? () => handleSeek(line.time_ms) : undefined}
                title={seekable ? t('sourcePlugins.seekLineTitle') : undefined}
              >
                <span className="candidate-lyric-time">
                  {formatCandidateMs(
                    line.time_ms === null ? null : Math.max(0, line.time_ms + offset),
                  )}
                </span>
                <span className="candidate-lyric-body">
                  <span className="candidate-lyric-text">
                    {line.text || t('sourcePlugins.interlude')}
                  </span>
                  {line.translation && (
                    <span className="candidate-lyric-trans">{line.translation}</span>
                  )}
                  {line.romanization && (
                    <span className="candidate-lyric-roman">{line.romanization}</span>
                  )}
                </span>
              </RowContent>
            </div>
          );
        })}
      </div>
    </div>
  );
}

export function OnlineLyrics({
  trackId,
  track,
  player,
  applied,
  showHeading = true,
}: {
  trackId: string;
  track?: Track;
  player: Player;
  applied: () => void;
  showHeading?: boolean;
}) {
  const { t } = useTranslation();
  const [result, setResult] = useState<{
    items: LyricCandidate[];
    jobs: { status: string; warnings: string[] }[];
    sources?: SourceOption[];
  } | null>(null);
  const previewId = useId();
  const [selectedId, setSelectedId] = useState<string | null>(null),
    [offset, setOffset] = useState(0);
  const [alignmentVersion, setAlignmentVersion] = useState<number>();
  const [filterMode, setFilterMode] = useState<'all' | 'word' | 'bilingual'>('all');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [notice, setNotice] = useState<Feedback & { id: string }>();
  const candidates = (result?.items ?? []).map((candidate) => ({
    candidate,
    quality: inferCandidateQuality(candidate),
  }));
  const words = candidates.filter(({ quality }) => quality.word_timed);
  const bilingual = candidates.filter(({ quality }) => quality.bilingual);
  const filters = { all: candidates, word: words, bilingual };
  const visibleCandidates = filters[filterMode];

  function changeFilter(mode: typeof filterMode) {
    setFilterMode(mode);
    if (!filters[mode].some(({ candidate }) => candidate.id === selectedId)) {
      setSelectedId(null);
    }
  }

  async function load() {
    setResult(await api(`/manage/tracks/${trackId}/online-lyrics`));
  }
  function readCandidates() {
    setMessage('');
    void load().catch((error) =>
      setMessage(
        t(
          error instanceof ApiError && error.status === 403
            ? 'errors.permission_required'
            : 'sourcePlugins.loadLyricsError',
        ),
      ),
    );
  }
  useEffect(readCandidates, [trackId, t]);
  const running = result?.jobs.some((job) => ['queued', 'running'].includes(job.status));
  const { activeSelection, sourceSelector } = useSingleTrackSources(result?.sources ?? [], {
    disabled: busy || running,
    className: 'button-row lyric-source-selector',
    label: t('sourcePlugins.sourceSelectorAria'),
    allLabel: t('sourcePlugins.allSources'),
  });
  useEffect(() => {
    if (!running) return;
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const delays = [250, 500, 1000, 2000];
    let attempt = 0;
    const schedule = () => {
      const delay = delays[Math.min(attempt, delays.length - 1)];
      attempt += 1;
      timer = setTimeout(() => {
        void load()
          .catch(() => {})
          .finally(() => {
            if (!cancelled) schedule();
          });
      }, delay);
    };
    schedule();
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [running, trackId]);
  async function search() {
    setBusy(true);
    setMessage('');
    setNotice(undefined);
    try {
      await api(`/manage/tracks/${trackId}/online-lyrics`, {
        method: 'POST',
        body: activeSelection ? JSON.stringify({ plugin_ids: activeSelection }) : undefined,
      });
      await load();
    } catch (error) {
      setMessage(error instanceof Error ? error.message : t('sourcePlugins.lyricsActionFailed'));
    } finally {
      setBusy(false);
    }
  }

  async function applyCandidate(candidate: LyricCandidate, align = false) {
    const { id } = candidate;
    setBusy(true);
    setMessage('');
    setNotice({ id, kind: 'pending', text: t('sourcePlugins.applyingLyrics') });
    try {
      const { version } = await api<{ version: number }>(`/manage/lyric-candidates/${id}/apply`, {
        method: 'POST',
        body: JSON.stringify({
          version: candidate.lyrics_version,
          file_version: candidate.file_version,
          offset_ms: selectedId === id ? offset : 0,
        }),
      });
      if (align) setAlignmentVersion(version);
    } catch (error) {
      setNotice({
        id,
        kind: 'error',
        text:
          error instanceof ApiError &&
          ['lyrics_version_conflict', 'track_changed', 'lyric_candidate_not_found'].includes(
            error.code ?? '',
          )
            ? t('sourcePlugins.lyricsNeedSearch')
            : error instanceof Error
              ? error.message
              : t('sourcePlugins.lyricsActionFailed'),
      });
      setBusy(false);
      return;
    }

    // The write has committed. A subsequent refresh failure must not invite a second write.
    setNotice({ id, kind: 'success', text: t('sourcePlugins.lyricsSavedNotice') });
    setSelectedId(null);
    setOffset(0);
    applied();
    window.dispatchEvent(new CustomEvent('wildstring:lyrics-updated', { detail: trackId }));
    try {
      await load();
    } catch {
      setNotice({ id, kind: 'success', text: t('sourcePlugins.lyricsSavedRefreshFailed') });
    } finally {
      setBusy(false);
    }
  }
  if (alignmentVersion !== undefined)
    return (
      <section className="online-lyrics">
        <PluginFeedback value={notice} />
        <LyricsAlignment
          trackId={trackId}
          candidateVersion={alignmentVersion}
          onOpen={(open) => {
            if (!open) setAlignmentVersion(undefined);
          }}
          onApplied={applied}
        />
      </section>
    );
  const detachedNotice =
    notice && !visibleCandidates.some(({ candidate }) => candidate.id === notice.id);
  return (
    <section className="online-lyrics">
      {showHeading && <h3>{t('sourcePlugins.onlineLyricsTitle')}</h3>}
      {sourceSelector}
      {result ? (
        <button type="button" disabled={busy || running} onClick={() => void search()}>
          {t('sourcePlugins.searchOnlineLyrics')}
        </button>
      ) : message ? (
        <button type="button" onClick={readCandidates}>
          {t('sourcePlugins.retry')}
        </button>
      ) : null}
      {running && <Progress delayed label={t('sourcePlugins.queryingLyrics')} />}
      {message ? (
        <p role="status">{message}</p>
      ) : running || !result ? (
        <LoadingPlaceholder as="p" role="status">
          {t('sourcePlugins.queryingLyrics')}
        </LoadingPlaceholder>
      ) : !notice && result.jobs[0]?.status === 'no_match' ? (
        <p role="status">{t('sourcePlugins.noLyricsFound')}</p>
      ) : null}
      {result?.jobs[0]?.warnings?.map((value) => (
        <p className="muted" key={value}>
          {value}
        </p>
      ))}
      {candidates.length > 1 && (
        <ControlRow className="button-row lyric-candidate-filters">
          <button
            type="button"
            aria-pressed={filterMode === 'all'}
            disabled={busy}
            onClick={() => changeFilter('all')}
          >
            {t('sourcePlugins.filterAll', { count: candidates.length })}
          </button>
          <button
            type="button"
            aria-pressed={filterMode === 'word'}
            disabled={busy}
            onClick={() => changeFilter('word')}
          >
            {t('sourcePlugins.filterWord', { count: words.length })}
          </button>
          <button
            type="button"
            aria-pressed={filterMode === 'bilingual'}
            disabled={busy}
            onClick={() => changeFilter('bilingual')}
          >
            {t('sourcePlugins.filterBilingual', { count: bilingual.length })}
          </button>
        </ControlRow>
      )}
      {candidates.length > 0 && visibleCandidates.length === 0 && (
        <p className="muted">{t('sourcePlugins.noFilteredCandidates')}</p>
      )}
      {detachedNotice && (
        <p role="status" className="lyric-candidate-feedback" data-kind={notice.kind}>
          {notice.text}
        </p>
      )}
      {visibleCandidates.map(({ candidate, quality }) => {
        const feedback = notice?.id === candidate.id ? notice : undefined;
        const saving = feedback?.kind === 'pending';
        const saved = feedback?.kind === 'success';
        const expanded = selectedId === candidate.id;
        const match = candidate.match;
        // Use the same match criteria as the automatic lyric scan.
        const verifyVersion =
          match.version_mismatch ||
          match.score < 0.9 ||
          match.duration_difference_ms === null ||
          match.duration_difference_ms > 2500;
        const panelId = `${previewId}-${candidate.id}`;

        return (
          <article className="suggestion-card lyric-candidate" key={candidate.id}>
            <ControlRow className="lyric-candidate-toolbar">
              <div className="lyric-candidate-heading">
                <div className="lyric-candidate-title">
                  <h4>
                    <a href={candidate.source_url} target="_blank" rel="noreferrer">
                      {match.title}
                    </a>
                  </h4>
                  <p className="lyric-candidate-identity muted">
                    {match.artists.join(' / ')} · {candidate.plugin_id}
                  </p>
                </div>
                <ControlRow className="lyric-candidate-actions">
                  <button
                    type="button"
                    className="text-button"
                    disabled={busy}
                    aria-expanded={expanded}
                    aria-controls={expanded ? panelId : undefined}
                    onClick={() => {
                      setSelectedId(expanded ? null : candidate.id);
                      setOffset(0);
                    }}
                  >
                    {t(expanded ? 'sourcePlugins.collapsePreview' : 'sourcePlugins.previewLyrics')}
                  </button>
                  <button
                    type="button"
                    className={
                      saved ? 'lyric-applied' : expanded || saving ? 'primary' : 'lyric-use'
                    }
                    disabled={busy || saved}
                    aria-busy={saving}
                    aria-live="polite"
                    onClick={() => void applyCandidate(candidate)}
                  >
                    {saving
                      ? feedback.text
                      : t(saved ? 'sourcePlugins.lyricsApplied' : 'sourcePlugins.confirmLyrics')}
                  </button>
                </ControlRow>
              </div>
              {feedback && !saving && (
                <p role="status" data-kind={feedback.kind} className="lyric-candidate-feedback">
                  {feedback.text}
                </p>
              )}
            </ControlRow>
            <div className="lyric-candidate-match">
              {verifyVersion && (
                <span className="lyric-candidate-badge lyric-candidate-warning">
                  {t(
                    match.version_mismatch
                      ? 'sourcePlugins.versionMismatchNotice'
                      : 'sourcePlugins.verifyVersion',
                    {
                      diff:
                        match.duration_difference_ms === null
                          ? '—'
                          : time(match.duration_difference_ms / 1000).padStart(5, '0'),
                    },
                  )}
                </span>
              )}
              <strong>
                {t('sourcePlugins.candidateMatch', { score: Math.round(match.score * 100) })}
              </strong>
              {!match.version_mismatch && (
                <span>
                  {match.duration_difference_ms === null
                    ? t('sourcePlugins.durationDiffUnknown')
                    : t('sourcePlugins.durationDiff', {
                        diff: (match.duration_difference_ms / 1000).toFixed(1),
                      })}
                </span>
              )}
            </div>
            <div className="lyric-candidate-quality muted">
              <span>
                {quality.word_timed
                  ? t('sourcePlugins.badgeWordTimed', {
                      pct: Math.round(quality.word_coverage * 100),
                    })
                  : quality.level >= 2
                    ? t('sourcePlugins.badgeLineTimed')
                    : t('sourcePlugins.badgeStatic')}
              </span>
              {quality.bilingual && (
                <span>
                  {t('sourcePlugins.badgeBilingual', {
                    pct: Math.round(quality.translation_coverage * 100),
                  })}
                </span>
              )}
              {quality.romanized && <span>{t('sourcePlugins.badgeRomanized')}</span>}
              <span>{candidate.normalized.format.toUpperCase()}</span>
            </div>
            {expanded && (
              <div className="lyric-candidate-preview" id={panelId} inert={saving}>
                <ControlRow className="button-row">
                  <Button
                    disabled={busy || saved}
                    onClick={() => void applyCandidate(candidate, true)}
                  >
                    {t('sourcePlugins.alignOnWorker')}
                  </Button>
                  <span className="muted">{t('sourcePlugins.alignAfterApply')}</span>
                </ControlRow>
                <InteractiveCandidateAudition
                  candidate={candidate}
                  offset={offset}
                  onOffsetChange={(value) =>
                    setOffset(Math.min(900000, Math.max(-900000, Math.round(value))))
                  }
                  trackId={trackId}
                  track={track}
                  player={player}
                />
              </div>
            )}
          </article>
        );
      })}
    </section>
  );
}
