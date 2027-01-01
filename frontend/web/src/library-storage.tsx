import { Progress } from './ui/feedback';
import { ControlRow, Select } from './ui/controls';
import { visibleInterval } from './visible-interval';
import { type ReactNode, useEffect, useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, errorCodeMessage } from './api';
import { FolderPicker, parentFolder } from './folder-picker';
import type { MusicLibrary } from './music-libraries';
import { approvedBinding, RebindReview, type RebindItem } from './music-rebind';

type IntakePolicy = {
  version: number;
  enabled: boolean;
  interval_seconds: number;
  stable_seconds: number;
  download_policy: { wait_for_album: boolean; partial_suffixes: string[] };
};
type Migration = {
  id: string;
  status: string;
  target_root: string;
  copied_files: number;
  total_files: number;
  copied_bytes: number;
  total_bytes: number;
  error: string | null;
  relinked_files?: number;
  reclaimed_bytes?: number;
  kept_standalone_files?: number;
  sidecars_written?: number;
  rebind?: boolean;
};
const statusKeys: Record<string, string> = {
  queued: 'libraryStorage.statusQueued',
  running: 'libraryStorage.statusRunning',
  completed: 'libraryStorage.statusCompleted',
  failed: 'libraryStorage.statusFailed',
};

type CopyProbe = {
  sources: { source_id: string; reflink: 'available' | 'fallback' | 'unknown' }[];
};

export function StorageActions({
  children,
  kind,
  library,
}: {
  children: ReactNode;
  kind: 'music' | 'book';
  library: Pick<MusicLibrary, 'id' | 'sources'>;
}) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<CopyProbe>();
  const [error, setError] = useState('');

  async function probe() {
    setBusy(true);
    setError('');
    setResult(undefined);
    try {
      setResult(
        await api<CopyProbe>(`/sharing/${kind}/${encodeURIComponent(library.id)}/storage/check`, {
          method: 'POST',
        }),
      );
    } catch (reason) {
      setError((reason as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <ControlRow className="library-storage-actions">
      <ControlRow className="button-row">
        {children}
        {!!library.sources?.length && (
          <button type="button" disabled={busy} onClick={() => void probe()}>
            {t(busy ? 'common.loading' : 'libraryStorage.probe')}
          </button>
        )}
      </ControlRow>
      {error && <p role="alert">{error}</p>}
      {result && (
        <div role="status">
          {library.sources?.map(({ id, root }) => {
            const state =
              result.sources.find((source) => source.source_id === id)?.reflink ?? 'unknown';
            return (
              <p key={id}>
                <bdi>{root}</bdi> · {t(`libraryStorage.${state}`)}
              </p>
            );
          })}
        </div>
      )}
    </ControlRow>
  );
}

export function LibraryStorage({
  library,
  onChanged,
}: {
  library: MusicLibrary;
  onChanged: () => Promise<void>;
}) {
  const { t } = useTranslation();
  const id = useId();
  const [policy, setPolicy] = useState<IntakePolicy | null>(null);
  const [job, setJob] = useState<Migration | null>(null);
  const [target, setTarget] = useState('');
  const [mode, setMode] = useState<'copy' | 'hardlink'>(library.storage_mode || 'copy');
  const [picking, setPicking] = useState(false);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [review, setReview] = useState<{ version: number; items: RebindItem[] } | null>(null);
  const [skipped, setSkipped] = useState<Set<string>>(new Set());
  const endpoint = `/libraries/${encodeURIComponent(library.id)}/migrations`;
  const rebind = `/libraries/${encodeURIComponent(library.id)}/rebind`;
  const intake = `/manage/intake/settings?library_id=${encodeURIComponent(library.id)}`;
  useEffect(() => {
    let active = true;
    setPolicy(null);
    setJob(null);
    setTarget('');
    setMode(library.storage_mode || 'copy');
    setMessage('');
    setReview(null);
    void Promise.all([api<IntakePolicy>(intake), api<{ items: Migration[] }>(endpoint)])
      .then(([value, jobs]) => {
        if (active) {
          setPolicy(value);
          setJob(jobs.items[0] || null);
        }
      })
      .catch((error: Error) => {
        if (active) setMessage(error.message);
      });
    return () => {
      active = false;
    };
  }, [intake, endpoint, library.storage_mode]);
  const moving = job?.status === 'queued' || job?.status === 'running';
  const jobId = job?.id;
  useEffect(() => {
    if (!moving || !jobId) return;
    let active = true;
    const timer = visibleInterval(() => {
      void api<{ items: Migration[] }>(endpoint)
        .then(async (value) => {
          if (!active) return;
          const latest = value.items.find((item) => item.id === jobId);
          if (!latest) return;
          setJob(latest);
          if (!['queued', 'running'].includes(latest.status)) await onChanged();
        })
        .catch((error: Error) => {
          if (active) setMessage(error.message);
        });
    }, 1500);
    return () => {
      active = false;
      timer?.();
    };
  }, [moving, jobId, endpoint, onChanged]);
  async function configure() {
    setBusy(true);
    setMessage('');
    try {
      setPolicy(
        await api<IntakePolicy>(intake, {
          method: 'PUT',
          body: JSON.stringify(
            policy && {
              ...policy,
              download_policy: {
                ...policy.download_policy,
                partial_suffixes: policy.download_policy.partial_suffixes.filter(Boolean),
              },
            },
          ),
        }),
      );
      setMessage(t('libraryStorage.settingsSaved'));
    } catch (error) {
      setMessage(error instanceof Error ? error.message : t('libraryStorage.settingsSaveFailed'));
    } finally {
      setBusy(false);
    }
  }
  async function exportSidecars() {
    setBusy(true);
    setMessage('');
    try {
      const result = await api<{ sidecars_written: number }>(
        `/manage/export-sidecars?library_id=${encodeURIComponent(library.id)}`,
        { method: 'POST', timeoutMs: 0 },
      );
      setMessage(t('bookshelf.exported', { count: result.sidecars_written }));
    } catch (cause) {
      setMessage((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function migrate(retry = false) {
    setBusy(true);
    setMessage('');
    if (!retry) setJob(null);
    try {
      setJob(
        await api<Migration>(retry ? `${endpoint}/${job?.id}/retry` : review ? rebind : endpoint, {
          method: 'POST',
          ...(retry
            ? {}
            : {
                body: JSON.stringify({
                  version: review?.version ?? library.version,
                  ...(target.trim() ? { managed_root: target.trim() } : {}),
                  target_storage_mode: mode,
                  ...(review
                    ? {
                        selections: review.items
                          .filter(
                            (item) =>
                              item.token && item.action !== 'linked' && !skipped.has(item.track_id),
                          )
                          .map((item) => approvedBinding(item)),
                      }
                    : {}),
                }),
                timeoutMs: review ? 0 : undefined,
              }),
        }),
      );
      if (!retry) {
        setTarget('');
        setReview(null);
      }
      await onChanged();
    } catch (error) {
      setMessage(
        error instanceof Error ? error.message : t('libraryStorage.migrationSubmitFailed'),
      );
    } finally {
      setBusy(false);
    }
  }
  async function previewRebind() {
    setBusy(true);
    setMessage('');
    try {
      const result = await api<{ items: RebindItem[] }>(`${rebind}/preview`, {
        method: 'POST',
        timeoutMs: 0,
        body: JSON.stringify({
          version: library.version,
          ...(target.trim() ? { managed_root: target.trim() } : {}),
          target_storage_mode: 'hardlink',
        }),
      });
      setSkipped(new Set());
      setReview({ version: library.version, items: result.items });
    } catch (cause) {
      setMessage((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <div
      className="library-storage"
      aria-label={t('libraryStorage.storageSettingsAria', { name: library.name })}
    >
      <h3>{t('libraryStorage.watchTitle')}</h3>
      {policy && (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            void configure();
          }}
        >
          <fieldset disabled={busy || moving}>
            <legend>{t('libraryStorage.policyLegend')}</legend>
            <label className="music-library-grant-option">
              <input
                type="checkbox"
                checked={policy.enabled}
                onChange={(e) => setPolicy({ ...policy, enabled: e.target.checked })}
              />
              {t('libraryStorage.periodicCheck')}
            </label>
            <label htmlFor={`${id}-interval`}>{t('libraryStorage.checkInterval')}</label>
            <input
              id={`${id}-interval`}
              type="number"
              min={15}
              max={86400}
              value={policy.interval_seconds}
              onChange={(e) => setPolicy({ ...policy, interval_seconds: Number(e.target.value) })}
            />
            <label htmlFor={`${id}-stable`}>{t('libraryStorage.stableWait')}</label>
            <input
              id={`${id}-stable`}
              type="number"
              min={5}
              max={86400}
              value={policy.stable_seconds}
              onChange={(e) => setPolicy({ ...policy, stable_seconds: Number(e.target.value) })}
            />
            <label className="music-library-grant-option">
              <input
                type="checkbox"
                checked={policy.download_policy.wait_for_album}
                onChange={(e) =>
                  setPolicy({
                    ...policy,
                    download_policy: {
                      ...policy.download_policy,
                      wait_for_album: e.target.checked,
                    },
                  })
                }
              />
              {t('libraryStorage.waitForAlbum')}
            </label>
            <label htmlFor={`${id}-partial`}>{t('libraryStorage.partialExtensions')}</label>
            <input
              id={`${id}-partial`}
              value={policy.download_policy.partial_suffixes.join(', ')}
              onChange={(e) =>
                setPolicy({
                  ...policy,
                  download_policy: {
                    ...policy.download_policy,
                    partial_suffixes: e.target.value.split(',').map((value) => value.trim()),
                  },
                })
              }
            />
            <p className="muted">{t('libraryStorage.policyHint')}</p>
            <button type="submit">{t('libraryStorage.savePolicy')}</button>
          </fieldset>
        </form>
      )}
      <h3>{t('libraryStorage.managedDirTitle')}</h3>
      <div className="library-storage-current">
        <bdi className="storage-path">{library.managed_root}</bdi>
        <span>
          {t(library.storage_mode === 'hardlink' ? 'bookshelf.hardlink' : 'bookshelf.copy')}
        </span>
      </div>
      <StorageActions key={library.version} kind="music" library={library}>
        <button type="button" disabled={busy || moving} onClick={() => void exportSidecars()}>
          {t('bookshelf.export')}
        </button>
      </StorageActions>
      <p className="muted">{t('libraryStorage.managedDirHint')}</p>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          if (mode === 'hardlink' && !review) void previewRebind();
          else void migrate();
        }}
      >
        <label htmlFor={`${id}-mode`}>{t('bookshelf.storage')}</label>
        <Select
          aria-label={t('bookshelf.storage')}
          id={`${id}-mode`}
          value={mode}
          disabled={busy || moving}
          onValueChange={(selectedValue) => {
            setMode(selectedValue as 'copy' | 'hardlink');
            setReview(null);
          }}
          items={[
            { value: 'copy', label: t('bookshelf.copy') },
            { value: 'hardlink', label: t('bookshelf.hardlink') },
          ]}
        />
        <label htmlFor={`${id}-target`}>{t('libraryStorage.newManagedDirLabel')}</label>
        <div className="library-storage-target">
          <input
            id={`${id}-target`}
            value={target}
            onChange={(e) => {
              setTarget(e.target.value);
              setReview(null);
            }}
            required={mode === 'copy' && mode === (library.storage_mode || 'copy')}
            disabled={busy || moving}
            placeholder={t('libraryStorage.newManagedDirPlaceholder')}
          />
          <button type="button" disabled={busy || moving} onClick={() => setPicking(true)}>
            {t('libraryStorage.browseMigrationTarget')}
          </button>
        </div>
        {review && (
          <RebindReview
            items={review.items}
            skipped={skipped}
            onSkip={(track, skip) =>
              setSkipped((current) => {
                const next = new Set(current);
                if (skip) next.add(track);
                else next.delete(track);
                return next;
              })
            }
            busy={busy || moving}
          />
        )}
        <ControlRow className="rebind-actions">
          <button
            type="submit"
            className={review ? 'primary' : undefined}
            disabled={
              busy ||
              moving ||
              (mode === 'copy' && !target.trim() && mode === (library.storage_mode || 'copy'))
            }
          >
            {t(
              mode === 'hardlink'
                ? review
                  ? 'musicRebind.applyReview'
                  : busy
                    ? 'musicRebind.checking'
                    : 'musicRebind.preview'
                : 'libraryStorage.migrateBtn',
            )}
          </button>
          {review && (
            <button type="button" disabled={busy || moving} onClick={() => setReview(null)}>
              {t('musicRebind.cancelReview')}
            </button>
          )}
        </ControlRow>
      </form>
      {picking && (
        <FolderPicker
          purpose="music_managed"
          title={t('libraryStorage.selectTargetTitle')}
          initialPath={target.trim() || parentFolder(library.managed_root)}
          onClose={() => setPicking(false)}
          onSelect={(path) => {
            setTarget(path);
            setReview(null);
            setPicking(false);
          }}
        />
      )}
      {job && !review && (
        <div role="status" className="library-migration-status">
          <strong>
            {job.rebind && job.status === 'completed'
              ? t('musicRebind.completed')
              : statusKeys[job.status]
                ? t(statusKeys[job.status])
                : job.status}
          </strong>
          <p className="storage-path">{job.target_root}</p>
          {moving && (
            <>
              <Progress
                label={t('libraryStorage.migrationProgressAria')}
                max={job.total_bytes}
                value={job.copied_bytes}
              />
              <p>
                {t('libraryStorage.copiedFilesCount', {
                  copied: job.copied_files,
                  total: job.total_files,
                })}
              </p>
            </>
          )}
          {!!job.relinked_files && (
            <p>
              {t('bookshelf.relinked', { count: job.relinked_files })} ·{' '}
              {t('bookshelf.estimate', { bytes: (job.reclaimed_bytes || 0).toLocaleString() })}
            </p>
          )}
          {!!job.kept_standalone_files && (
            <p>{t('bookshelf.retained', { count: job.kept_standalone_files })}</p>
          )}
          {!!job.sidecars_written && (
            <p>{t('bookshelf.exported', { count: job.sidecars_written })}</p>
          )}
          {job.status === 'failed' && (
            <>
              {job.error && <p className="error">{errorCodeMessage(job.error)}</p>}
              <p>{t('libraryStorage.retryHint')}</p>
              <button type="button" disabled={busy} onClick={() => void migrate(true)}>
                {t('libraryStorage.retryMigration')}
              </button>
            </>
          )}
        </div>
      )}
      {message && <p role="status">{message}</p>}
    </div>
  );
}
