import { Icon } from './icons';
import { ControlRow } from './ui/controls';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError } from './api';

type MovePreview = {
  counts: {
    movable: number;
    organized: number;
    missing_metadata: number;
    conflicts: number;
    errors: number;
  };
  samples: { old_path: string; new_path: string }[];
  preview_token: string;
};

export function FileReorganization({
  folder,
  canDiscard,
  onCancel,
  onViewJob,
}: {
  folder: string;
  canDiscard: () => Promise<boolean>;
  onCancel: () => void;
  onViewJob: (id: string) => void;
}) {
  const { t } = useTranslation();
  const [complete, setComplete] = useState(true);
  const [preview, setPreview] = useState<MovePreview>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<Error>();
  const [retry, setRetry] = useState(0);
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    heading.current?.scrollIntoView({ block: 'nearest' });
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    setPreview(undefined);
    setError(undefined);
    void api<MovePreview>('/manage/reorganize-files/preview', {
      method: 'POST',
      body: JSON.stringify({ folder, complete_only: complete }),
      signal: controller.signal,
      timeoutMs: 120000,
    })
      .then(setPreview)
      .catch((reason) => {
        if (!controller.signal.aborted) setError(reason);
      });
    return () => controller.abort();
  }, [folder, complete, retry]);

  async function start() {
    if (!preview || !(await canDiscard())) return;
    setBusy(true);
    setError(undefined);
    try {
      const job = await api<{ id: string }>('/manage/jobs', {
        method: 'POST',
        body: JSON.stringify({
          kind: 'reorganize',
          reorganize: { folder, complete_only: complete, preview_token: preview.preview_token },
        }),
      });
      onViewJob(job.id);
    } catch (reason) {
      setError(reason as Error);
      setBusy(false);
    }
  }

  const destination = preview?.samples[0]?.new_path.split('/').slice(0, 2).join('/');
  const denied = error instanceof ApiError && error.status === 403;
  return (
    <section className="management-card music-reorganization" aria-label={t('reorganize.preview')}>
      <div className="management-section-heading">
        <h2 ref={heading}>{t('reorganize.preview')}</h2>
        <button disabled={busy} onClick={onCancel}>
          {t('common.cancel')}
        </button>
      </div>
      <p className="music-move-scope">{folder || t('reorganize.wholeLibrary')}</p>
      <label className="management-checkbox">
        <input
          type="checkbox"
          checked={complete}
          disabled={busy}
          onChange={(event) => setComplete(event.target.checked)}
        />
        {t('reorganize.completeOnly')}
      </label>
      {!complete && <p className="muted">{t('reorganize.fallback')}</p>}
      {!preview && !error && (
        <p role="status" className="muted">
          {t('reorganize.checking')}
        </p>
      )}
      {preview && (
        <>
          <dl className="music-move-counts">
            {(['movable', 'organized', 'missing_metadata', 'conflicts', 'errors'] as const).map(
              (key) =>
                (key !== 'errors' || preview.counts.errors > 0) && (
                  <div key={key}>
                    <dt>{t(`reorganize.${key}`)}</dt>
                    <dd>{preview.counts[key]}</dd>
                  </div>
                ),
            )}
          </dl>
          {preview.samples.length ? (
            <>
              <h3>{t('reorganize.samples')}</h3>
              <p className="music-move-root">
                {t('reorganize.destination', { path: destination })}
              </p>
              <ul className="music-move-samples">
                {preview.samples.map(({ old_path, new_path }) => (
                  <li key={old_path}>
                    <span>{old_path}</span>
                    <span aria-hidden="true">
                      <Icon name="forward" />
                    </span>
                    <strong title={new_path}>{new_path.split('/').slice(2).join('/')}</strong>
                  </li>
                ))}
              </ul>
              <p className="muted">{t('reorganize.explain')}</p>
            </>
          ) : (
            <p className="muted" role="status">
              {t('reorganize.noMoves')}
            </p>
          )}
        </>
      )}
      {error && (
        <p role="alert" className="error">
          {denied ? t('reorganize.denied') : error.message}
        </p>
      )}
      <ControlRow className="folder-metadata-actions">
        {error && !denied ? (
          <button onClick={() => setRetry((value) => value + 1)}>{t('reorganize.retry')}</button>
        ) : (
          preview &&
          !denied &&
          preview.counts.movable > 0 && (
            <button className="primary" disabled={busy} onClick={() => void start()}>
              {busy
                ? t('common.loading')
                : t('reorganize.start', { count: preview.counts.movable })}
            </button>
          )
        )}
      </ControlRow>
    </section>
  );
}
