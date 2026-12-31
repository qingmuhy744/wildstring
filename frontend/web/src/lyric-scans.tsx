import { ControlRow, Select } from './ui/controls';
import { useTranslation } from 'react-i18next';
import { HelpLabel, HelpText } from './desktop-help';
import { useEffect, useState } from 'react';
import { api } from './api';
import { ModalShell } from './ui/overlays';
import type { Player } from './player';
import { OnlineLyrics } from './source-plugins';

const levelKeys = [
  'lyricScans.levelNone',
  'lyricScans.levelStatic',
  'lyricScans.levelSyncedLine',
  'lyricScans.levelBilingualLine',
  'lyricScans.levelSyncedWord',
  'lyricScans.levelBilingualWord',
];
const statusKeys: Record<string, string> = {
  running: 'lyricScans.statusRunning',
  queued: 'lyricScans.statusQueued',
  paused: 'lyricScans.statusPaused',
  completed: 'lyricScans.statusCompleted',
  cancelled: 'lyricScans.statusCancelled',
  ready: 'lyricScans.statusReady',
  review: 'lyricScans.statusReview',
  no_match: 'lyricScans.statusNoMatch',
  failed: 'lyricScans.statusFailed',
  locked: 'lyricScans.statusLocked',
  skipped_goal: 'lyricScans.statusSkippedGoal',
  skipped_scanned: 'lyricScans.statusSkippedScanned',
  stale: 'lyricScans.statusStale',
  applied: 'lyricScans.statusApplied',
  restored: 'lyricScans.statusRestored',
};
const getStatusLabel = (status: string, t: (k: string) => string) =>
  statusKeys[status] ? t(statusKeys[status]) : status;
const rateProfileKeyMap = {
  low: 'lyricScans.rateLabelLow',
  medium: 'lyricScans.rateLabelMedium',
  high: 'lyricScans.rateLabelHigh',
} as const;
type RateSettings = {
  default_profile: string;
  low_seconds: number;
  medium_seconds: number;
  high_seconds: number;
  version: number;
};
type Quality = {
  level: number;
  label: string;
  word_coverage: number;
  translation_coverage: number;
};
type LyricLock = { locked: boolean; version: number };
type ScanItem = {
  id: string;
  track_id: string;
  title: string;
  status: string;
  error: string | null;
  baseline: Quality | null;
  quality: Quality | null;
  lyric_lock: LyricLock;
  results: Record<string, { status: string; error?: string }>;
};
type Scan = {
  id: string;
  status: string;
  total: number;
  created_at: number;
  counts: Record<string, number>;
  items: ScanItem[];
  options: { scope: string; scope_id: string | null; goal: number; interval_seconds: number };
  cooldowns: { plugin_id: string; cooldown_until: number; reason: string }[];
};

export function LyricScans({
  player,
  libraryId,
  canConfigure,
  albumId,
  initialBatchId,
}: {
  player: Player;
  libraryId?: string;
  canConfigure?: boolean;
  albumId?: string;
  initialBatchId?: string;
}) {
  const { t } = useTranslation();
  const [goal, setGoal] = useState(5),
    [mode, setMode] = useState('upgrade');
  const [preference, setPreference] = useState('timing'),
    [interval, setIntervalValue] = useState(5);
  const [rateProfile, setRateProfile] = useState('low');
  const [defaults, setDefaults] = useState<RateSettings | null>(null);
  const [availableSources, setAvailableSources] = useState<{ id: string; name: string }[]>([]),
    [checkedPluginIds, setCheckedPluginIds] = useState<string[]>([]);
  const [force, setForce] = useState(false),
    [preview, setPreview] = useState<number | null>(null);
  const [scans, setScans] = useState<Scan[] | null>(null),
    [batch, setBatch] = useState<Scan | null>(null);
  const [offset, setOffset] = useState(0),
    [selected, setSelected] = useState<string[]>([]);
  const [expanded, setExpanded] = useState(''),
    [busy, setBusy] = useState(false),
    [message, setMessage] = useState('');
  const [confirmation, setConfirmation] = useState<'apply' | 'cancel' | null>(null);
  const readyItemIds =
    batch?.items
      .filter((item) => item.status === 'ready' && !item.lyric_lock.locked)
      .map((item) => item.id) ?? [];
  const selectedPluginIds = availableSources
    .filter((source) => checkedPluginIds.includes(source.id))
    .map((source) => source.id);
  const narrowedPluginIds =
    availableSources.length >= 2 &&
    selectedPluginIds.length > 0 &&
    selectedPluginIds.length < availableSources.length
      ? selectedPluginIds
      : undefined;
  const endpoint = '/manage/lyric-scans';
  const options = {
    scope: albumId ? 'album' : 'library',
    scope_id: albumId ?? null,
    mode,
    goal: mode === 'missing' ? 1 : goal,
    preference,
    rate_profile: rateProfile,
    interval_seconds: interval,
    force,
    ...(narrowedPluginIds ? { plugin_ids: narrowedPluginIds } : {}),
  };
  const optionsKey = JSON.stringify(options);
  useEffect(() => setPreview(null), [optionsKey]);
  async function load(id = batch?.id ?? initialBatchId, pageOffset = offset) {
    const list = initialBatchId ? null : await api<{ items: Scan[] }>(endpoint, { libraryId });
    const scoped = list?.items.filter((s) => !albumId || s.options.scope_id === albumId);
    if (albumId) id ??= scoped?.[0]?.id;
    if (id)
      setBatch(await api<Scan>(`${endpoint}/${id}?offset=${pageOffset}&limit=50`, { libraryId }));
    if (scoped) setScans(scoped);
  }
  useEffect(() => {
    void load(initialBatchId).catch((error) => setMessage(String(error)));
    if (initialBatchId) return;
    void api<RateSettings>('/manage/lyric-scan-settings', { libraryId })
      .then((value) => {
        setDefaults(value);
        setRateProfile(value.default_profile);
      })
      .catch((error) => setMessage(String(error)));
    void api<{ items: { id: string; name: string }[] }>('/manage/lyric-scans/sources', {
      libraryId,
    })
      .then((value) => {
        const items = value.items || [];
        setAvailableSources(items);
        setCheckedPluginIds(items.map((item) => item.id));
      })
      .catch(() => {});
  }, [albumId, initialBatchId, libraryId]);
  useEffect(() => {
    if (!batch || !['queued', 'running'].includes(batch.status)) return;
    let disposed = false;
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible')
        void api<Scan>(`${endpoint}/${batch.id}?offset=${offset}&limit=50`, { libraryId })
          .then((result) => {
            if (!disposed) setBatch(result);
          })
          .catch((error) => {
            if (!disposed) setMessage(String(error));
          });
    }, 2000);
    return () => {
      disposed = true;
      window.clearInterval(timer);
    };
  }, [batch?.id, batch?.status, offset, libraryId]);
  async function run(action: () => Promise<void>) {
    setBusy(true);
    setMessage('');
    try {
      await action();
    } catch (error) {
      setMessage(error instanceof Error ? error.message : t('lyricScans.actionFailed'));
    } finally {
      setBusy(false);
    }
  }
  async function control(action: string) {
    if (!batch) return;
    await run(async () => {
      setBatch(
        await api(`${endpoint}/${batch.id}/control`, {
          libraryId,
          method: 'POST',
          body: JSON.stringify({ action }),
        }),
      );
      setConfirmation(null);
      await load();
    });
  }
  async function checkScope() {
    const result = await api<{ total: number }>(`${endpoint}/preview`, {
      libraryId,
      method: 'POST',
      body: optionsKey,
    });
    setPreview(result.total);
    return result.total;
  }
  async function createScan() {
    const result = await api<Scan>(endpoint, { libraryId, method: 'POST', body: optionsKey });
    setBatch(result);
    setOffset(0);
    setSelected([]);
    setExpanded('');
    await load(result.id, 0);
  }
  const optionsDisabled =
    busy ||
    !defaults ||
    (availableSources.length >= 2 && selectedPluginIds.length === 0) ||
    (rateProfile === 'custom' && (interval < 1 || interval > 120 || !Number.isInteger(interval)));
  const scanOptions = (
    <>
      <fieldset disabled={busy || !defaults} className="lyric-scan-options">
        <label>
          <HelpLabel hint="scanMode">{t('lyricScans.scanMode')}</HelpLabel>
          <Select
            aria-label={t('lyricScans.scanMode')}
            value={mode}
            onValueChange={setMode}
            items={[
              { value: 'upgrade', label: t('lyricScans.modeUpgrade') },
              { value: 'missing', label: t('lyricScans.modeMissing') },
            ]}
          />
        </label>
        {mode === 'upgrade' && (
          <label>
            <HelpLabel hint="lyricGoal">{t('lyricScans.targetGoal')}</HelpLabel>
            <Select
              aria-label={t('lyricScans.targetGoal')}
              value={String(goal)}
              onValueChange={(selectedValue) => setGoal(Number(selectedValue))}
              items={levelKeys.slice(1).map((key, i) => ({ value: String(i + 1), label: t(key) }))}
            />
          </label>
        )}
        <label>
          <HelpLabel hint="lyricPreference">{t('lyricScans.preference')}</HelpLabel>
          <Select
            aria-label={t('lyricScans.preference')}
            value={preference}
            onValueChange={setPreference}
            items={[
              { value: 'timing', label: t('lyricScans.prefTiming') },
              { value: 'bilingual', label: t('lyricScans.prefBilingual') },
            ]}
          />
        </label>
        <label>
          <HelpLabel hint="scanRate">{t('lyricScans.requestRate')}</HelpLabel>
          <Select
            aria-label={t('lyricScans.requestRate')}
            value={rateProfile}
            onValueChange={setRateProfile}
            items={[
              {
                value: 'low',
                label: t('lyricScans.rateLow', { seconds: defaults?.low_seconds ?? 10 }),
              },
              {
                value: 'medium',
                label: t('lyricScans.rateMedium', { seconds: defaults?.medium_seconds ?? 5 }),
              },
              {
                value: 'high',
                label: t('lyricScans.rateHigh', { seconds: defaults?.high_seconds ?? 2 }),
              },
              { value: 'custom', label: t('lyricScans.rateCustom') },
            ]}
          />
        </label>
        {rateProfile === 'custom' && (
          <label>
            <HelpLabel hint="scanRate">{t('lyricScans.customIntervalLabel')}</HelpLabel>
            <input
              type="number"
              min={1}
              max={120}
              value={interval}
              onChange={(e) => setIntervalValue(Number(e.target.value))}
            />
          </label>
        )}
        <label className="check">
          <input type="checkbox" checked={force} onChange={(e) => setForce(e.target.checked)} />
          <HelpLabel hint="scanForce">{t('lyricScans.forceRescan')}</HelpLabel>
        </label>
        {availableSources.length >= 2 && (
          <div
            className="source-checkbox-group lyric-scan-sources"
            role="group"
            aria-label={t('lyricScans.sourcesLabel')}
          >
            <span className="source-checkbox-title">{t('lyricScans.sourcesLabel')}</span>
            <div className="source-checkbox-list">
              {availableSources.map((source) => (
                <label className="check-label" key={source.id}>
                  <input
                    type="checkbox"
                    checked={checkedPluginIds.includes(source.id)}
                    onChange={(e) =>
                      setCheckedPluginIds((prev) =>
                        e.target.checked
                          ? [...prev, source.id]
                          : prev.filter((item) => item !== source.id),
                      )
                    }
                  />
                  {source.name}
                </label>
              ))}
            </div>
          </div>
        )}
      </fieldset>
      <p className="muted">{t('lyricScans.rateExplanation')}</p>
    </>
  );
  return (
    <section className="management-card lyric-scans" aria-label={t('lyricScans.sectionAria')}>
      {!albumId && !initialBatchId && <h3>{t('lyricScans.libraryHeader')}</h3>}
      <p className="muted">
        {t(albumId ? 'lyricScans.albumReviewBeforeApply' : 'lyricScans.headingMuted')}
      </p>
      {!albumId && !initialBatchId && scanOptions}
      <ControlRow className="button-row">
        {!initialBatchId && (
          <button
            className={albumId ? 'primary' : undefined}
            disabled={
              optionsDisabled ||
              (!!albumId && !scans) ||
              (!!albumId && !!batch && ['queued', 'running', 'paused'].includes(batch.status))
            }
            onClick={() =>
              void run(async () => {
                const total = await checkScope();
                if (albumId && total > 0) await createScan();
              })
            }
          >
            {t(albumId ? 'lyricScans.startAlbumScan' : 'lyricScans.checkScope')}
          </button>
        )}
        {!albumId && preview !== null && (
          <>
            <span>{t('lyricScans.scopeCount', { count: preview })}</span>
            <button
              className="primary"
              disabled={optionsDisabled || preview === 0}
              onClick={() => void run(createScan)}
            >
              {t('lyricScans.startScan')}
            </button>
          </>
        )}
        {(!albumId || batch || message) && (
          <button disabled={busy} onClick={() => void run(() => load())}>
            {t('lyricScans.refreshTasks')}
          </button>
        )}
      </ControlRow>
      {(message || (albumId && preview === 0)) && (
        <p role="status">{message || t('lyricScans.emptyAlbumScope')}</p>
      )}
      {albumId && (
        <details>
          <summary>{t('lyricScans.scanOptions')}</summary>
          {scanOptions}
        </details>
      )}
      {canConfigure && defaults && (
        <details>
          <summary>{t('lyricScans.rateDefaultsSummary')}</summary>
          <fieldset disabled={busy} className="lyric-scan-options">
            {(['low', 'medium', 'high'] as const).map((key) => {
              const field = `${key}_seconds` as 'low_seconds' | 'medium_seconds' | 'high_seconds';
              return (
                <label key={key}>
                  {t('lyricScans.rateIntervalLabel', { rate: t(rateProfileKeyMap[key]) })}
                  <input
                    type="number"
                    min={1}
                    max={120}
                    value={defaults[field]}
                    onChange={(e) => setDefaults({ ...defaults, [field]: Number(e.target.value) })}
                  />
                </label>
              );
            })}
            <label>
              {t('lyricScans.defaultRateLabel')}
              <Select
                aria-label={t('lyricScans.defaultRateLabel')}
                value={defaults.default_profile}
                onValueChange={(selectedValue) =>
                  setDefaults({ ...defaults, default_profile: selectedValue })
                }
                items={[
                  { value: 'low', label: t('lyricScans.rateLabelLow') },
                  { value: 'medium', label: t('lyricScans.rateLabelMedium') },
                  { value: 'high', label: t('lyricScans.rateLabelHigh') },
                ]}
              />
            </label>
            <button
              disabled={
                busy ||
                defaults.low_seconds < defaults.medium_seconds ||
                defaults.medium_seconds < defaults.high_seconds ||
                [defaults.low_seconds, defaults.medium_seconds, defaults.high_seconds].some(
                  (v) => !Number.isInteger(v) || v < 1 || v > 120,
                )
              }
              onClick={() =>
                void run(async () => {
                  setDefaults(
                    await api<RateSettings>('/manage/lyric-scan-settings', {
                      method: 'PUT',
                      body: JSON.stringify(defaults),
                    }),
                  );
                  setMessage(t('lyricScans.defaultsSaved'));
                })
              }
            >
              {t('lyricScans.saveDefaults')}
            </button>
          </fieldset>
        </details>
      )}
      {scans && scans.length > 0 && (
        <details open={!batch}>
          <summary>{t('lyricScans.recentTasksSummary')}</summary>
          <div className="lyric-scan-history">
            {scans.map((scan) => (
              <button
                key={scan.id}
                onClick={() =>
                  void run(async () => {
                    setOffset(0);
                    setSelected([]);
                    setExpanded('');
                    await load(scan.id, 0);
                  })
                }
              >
                {t('lyricScans.recentTaskItem', {
                  time: new Date(scan.created_at * 1000).toLocaleString(),
                  total: scan.total,
                  status: getStatusLabel(scan.status, t),
                })}
              </button>
            ))}
          </div>
        </details>
      )}
      {batch && (
        <div aria-label={t('lyricScans.scanProgressAria')}>
          <p className="muted">
            {t('lyricScans.intervalNotice', { seconds: batch.options.interval_seconds })}
          </p>
          <h4>
            {t('lyricScans.batchTitle', {
              status: getStatusLabel(batch.status, t),
              total: batch.total,
            })}
          </h4>
          <div className="lyric-scan-counts">
            {Object.entries(batch.counts).map(([state, count]) => (
              <HelpText
                key={state}
                hint={
                  state === 'ready' || state === 'review'
                    ? 'lyricReady'
                    : state === 'no_match'
                      ? 'lyricNoMatch'
                      : ['skipped_goal', 'skipped_scanned'].includes(state)
                        ? 'lyricSkipped'
                        : undefined
                }
              >
                {getStatusLabel(state, t)} {count}
              </HelpText>
            ))}
          </div>
          {batch.cooldowns.map((c) => (
            <p key={c.plugin_id}>
              {t('lyricScans.cooldownNotice', {
                pluginId: c.plugin_id,
                time: new Date(c.cooldown_until * 1000).toLocaleTimeString(),
                reason: c.reason,
              })}
            </p>
          ))}
          <ControlRow className="button-row">
            {batch.status === 'running' && (
              <button disabled={busy} onClick={() => void control('pause')}>
                {t('lyricScans.pauseScan')}
              </button>
            )}
            {batch.status === 'paused' && (
              <button disabled={busy} onClick={() => void control('resume')}>
                {t('lyricScans.resumeScan')}
              </button>
            )}
            {['running', 'paused'].includes(batch.status) && (
              <button disabled={busy} onClick={() => setConfirmation('cancel')}>
                {t('lyricScans.cancelTask')}
              </button>
            )}
            {batch.status !== 'running' && (
              <button disabled={busy} onClick={() => void control('retry_failed')}>
                {t('lyricScans.retryFailedOnly')}
              </button>
            )}
            <button
              disabled={busy || !readyItemIds.length}
              onClick={() => setSelected(readyItemIds)}
            >
              {t('lyricScans.selectReadyOnPage')}
            </button>
            <button disabled={busy || !selected.length} onClick={() => setConfirmation('apply')}>
              {t('lyricScans.confirmSelectedLyrics', { count: selected.length })}
            </button>
          </ControlRow>
          {confirmation && (
            <div
              className="lyric-scan-confirm"
              role="group"
              aria-label={t('lyricScans.confirmGroupAria')}
            >
              <p>
                {confirmation === 'apply'
                  ? t('lyricScans.confirmApplyPrompt', { count: selected.length })
                  : t('lyricScans.confirmCancelPrompt')}
              </p>
              <ControlRow className="button-row">
                <button
                  className={confirmation === 'cancel' ? 'danger' : 'primary'}
                  disabled={busy}
                  onClick={() =>
                    confirmation === 'cancel'
                      ? void control('cancel')
                      : void run(async () => {
                          const result = await api<{ items: { status: string }[] }>(
                            `${endpoint}/${batch.id}/apply`,
                            {
                              libraryId,
                              method: 'POST',
                              body: JSON.stringify({ item_ids: selected }),
                            },
                          );
                          setMessage(
                            t('lyricScans.appliedResultNotice', {
                              appliedCount: result.items.filter((i) => i.status === 'applied')
                                .length,
                              conflictCount: result.items.filter((i) => i.status === 'conflict')
                                .length,
                            }),
                          );
                          setSelected([]);
                          setConfirmation(null);
                          batch.items.forEach((i) =>
                            window.dispatchEvent(
                              new CustomEvent('wildstring:lyrics-updated', { detail: i.track_id }),
                            ),
                          );
                          await load();
                        })
                  }
                >
                  {t('lyricScans.confirmButton')}
                </button>
                <button disabled={busy} onClick={() => setConfirmation(null)}>
                  {t('lyricScans.backButton')}
                </button>
              </ControlRow>
            </div>
          )}
          <ul className="lyric-scan-items">
            {batch.items.map((item) => (
              <li key={item.id}>
                <div className="lyric-scan-item-heading">
                  <label>
                    <input
                      type="checkbox"
                      aria-label={t('lyricScans.selectTrackAria', { title: item.title })}
                      disabled={item.status !== 'ready' || item.lyric_lock.locked || busy}
                      checked={selected.includes(item.id)}
                      onChange={(e) =>
                        setSelected((ids) =>
                          e.target.checked ? [...ids, item.id] : ids.filter((id) => id !== item.id),
                        )
                      }
                    />
                    <strong>{item.title}</strong>
                  </label>
                  <span>{getStatusLabel(item.status, t)}</span>
                </div>
                <p>
                  {item.baseline
                    ? levelKeys[item.baseline.level]
                      ? t(levelKeys[item.baseline.level])
                      : item.baseline.label
                    : t('lyricScans.notCheckedYet')}
                  {item.quality &&
                    ` → ${levelKeys[item.quality.level] ? t(levelKeys[item.quality.level]) : item.quality.label}`}
                </p>
                {item.error && (
                  <p role="status">
                    {t('lyricScans.sourceIssuePrefix')}
                    {item.error}
                  </p>
                )}
                <ControlRow className="button-row">
                  <button
                    disabled={busy}
                    aria-expanded={expanded === item.id}
                    onClick={() => setExpanded(expanded === item.id ? '' : item.id)}
                  >
                    {t(
                      expanded === item.id
                        ? 'lyricScans.collapseCandidates'
                        : 'lyricScans.previewCandidates',
                    )}
                  </button>
                  {item.status === 'applied' && (
                    <button
                      disabled={busy}
                      onClick={() =>
                        void run(async () => {
                          await api(`/manage/lyric-scan-items/${item.id}/restore`, {
                            libraryId,
                            method: 'POST',
                          });
                          window.dispatchEvent(
                            new CustomEvent('wildstring:lyrics-updated', { detail: item.track_id }),
                          );
                          await load();
                        })
                      }
                    >
                      {t('lyricScans.restorePreCleanup')}
                    </button>
                  )}
                </ControlRow>
                {expanded === item.id && (
                  <section
                    className="lyric-scan-candidates"
                    aria-label={t('lyricScans.trackCandidates', { title: item.title })}
                  >
                    <label className="lyric-scan-protection">
                      <input
                        type="checkbox"
                        checked={item.lyric_lock.locked}
                        disabled={busy}
                        onChange={(event) => {
                          const locked = event.currentTarget.checked;
                          void run(async () => {
                            const lock = await api<LyricLock>(
                              `/manage/tracks/${item.track_id}/lyric-lock`,
                              {
                                method: 'PUT',
                                body: JSON.stringify({ version: item.lyric_lock.version, locked }),
                              },
                            );
                            setBatch(
                              (current) =>
                                current && {
                                  ...current,
                                  items: current.items.map((row) =>
                                    row.id === item.id ? { ...row, lyric_lock: lock } : row,
                                  ),
                                },
                            );
                            if (lock.locked)
                              setSelected((ids) => ids.filter((id) => id !== item.id));
                          });
                        }}
                      />
                      <HelpLabel hint="lyricBatchProtection">
                        {t('lyricScans.skipTrackInBatch')}
                      </HelpLabel>
                    </label>
                    <OnlineLyrics
                      player={player}
                      trackId={item.track_id}
                      applied={() => void load()}
                      showHeading={false}
                    />
                  </section>
                )}
              </li>
            ))}
          </ul>
          <ControlRow className="button-row">
            <button
              disabled={busy || offset === 0}
              onClick={() =>
                void run(async () => {
                  const value = Math.max(0, offset - 50);
                  setOffset(value);
                  setSelected([]);
                  await load(batch.id, value);
                })
              }
            >
              {t('lyricScans.prevPage')}
            </button>
            <span>
              {Math.min(offset + 1, batch.total)}–{Math.min(offset + 50, batch.total)} /{' '}
              {batch.total}
            </span>
            <button
              disabled={busy || offset + 50 >= batch.total}
              onClick={() =>
                void run(async () => {
                  const value = offset + 50;
                  setOffset(value);
                  setSelected([]);
                  await load(batch.id, value);
                })
              }
            >
              {t('lyricScans.nextPage')}
            </button>
          </ControlRow>
        </div>
      )}
    </section>
  );
}

export function LyricScanDialog({
  player,
  libraryId,
  canConfigure,
  albumId,
  albumTitle,
  batchId,
  onClose,
}: {
  player: Player;
  libraryId?: string;
  canConfigure?: boolean;
  albumId?: string;
  albumTitle?: string;
  batchId?: string;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <ModalShell
      layout="custom"
      className="metadata-refresh-dialog lyric-scan-dialog scroll-dialog"
      aria-label={albumId ? t('lyricScans.albumHeader') : t('lyricScans.libraryHeader')}
      title={albumId ? t('lyricScans.albumHeader') : t('lyricScans.libraryHeader')}
      closeLabel={t('lyricScans.closeAria')}
      onClose={onClose}
    >
      <div className="scroll-dialog-body">
        {albumTitle && <p className="lyric-scan-album-title">{albumTitle}</p>}
        <LyricScans
          player={player}
          libraryId={libraryId}
          canConfigure={canConfigure}
          albumId={albumId}
          initialBatchId={batchId}
        />
      </div>
    </ModalShell>
  );
}

export function LyricScanEntry({ player }: { player: Player }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  return (
    <section className="management-card">
      <h2>{t('lyricScans.entryTitle')}</h2>
      <p className="muted">{t('lyricScans.entryMuted')}</p>
      <button onClick={() => setOpen(true)}>{t('lyricScans.openLyricScans')}</button>
      {open && <LyricScanDialog player={player} canConfigure onClose={() => setOpen(false)} />}
    </section>
  );
}
