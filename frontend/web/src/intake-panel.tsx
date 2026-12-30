import { ControlRow } from './ui/controls';
import { visibleInterval } from './visible-interval';
import { HelpLabel } from './desktop-help';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';

type Preferences = {
  enabled: boolean;
  interval_seconds: number;
  stable_seconds: number;
  version: number;
  download_policy?: { wait_for_album: boolean; partial_suffixes: string[] };
};
type Metadata = {
  title?: string;
  artists?: string[];
  album?: string | null;
  album_artists?: string[];
  track_number?: number | null;
  disc_number?: number | null;
};
type Item = {
  id: string;
  source_path: string;
  state: string;
  metadata: Metadata;
  overrides: Metadata;
  issues: string[];
  version: number;
  can_approve: boolean;
};
type Items = { items: Item[]; total: number; limit: number; offset: number };

export function IntakePanel({
  showSettings = true,
  polling = true,
  revision,
  libraryId,
  onTotalChange,
  onOpenSettings,
}: {
  showSettings?: boolean;
  polling?: boolean;
  revision?: number;
  libraryId?: string;
  onTotalChange?: (total: number) => void;
  onOpenSettings?: () => void;
}) {
  const { t } = useTranslation();
  const [preferences, setPreferences] = useState<Preferences | null>(null);
  const [suffixText, setSuffixText] = useState('');
  const [savingPreferences, setSavingPreferences] = useState(false);
  const [preferencesFeedback, setPreferencesFeedback] = useState<{
    text: string;
    error?: boolean;
  }>();
  const [items, setItems] = useState<Items | null>(null);
  const [offset, setOffset] = useState(0),
    [tick, setTick] = useState(0);
  const [readError, setReadError] = useState('');
  const [error, setError] = useState(''),
    [notice, setNotice] = useState(''),
    [busy, setBusy] = useState(false);
  const [editing, setEditing] = useState<Item | null>(null),
    [fields, setFields] = useState<string[]>([]);

  function getLabel(code: string) {
    return t(`intakePanel.label_${code}`, { defaultValue: code });
  }

  useEffect(() => {
    const controller = new AbortController();
    if (!showSettings) return;
    api<Preferences>('/manage/intake/settings', { signal: controller.signal })
      .then((value) => {
        setPreferences(value);
        setSuffixText(value.download_policy?.partial_suffixes.join(', ') || '');
      })
      .catch((reason) => {
        if (!controller.signal.aborted)
          setPreferencesFeedback({ text: reason.message, error: true });
      });
    return () => controller.abort();
  }, [showSettings]);
  useEffect(() => {
    const controller = new AbortController();
    let reading = false;
    async function refresh() {
      if (reading) return;
      reading = true;
      try {
        const value = await api<Items>(`/manage/intake/items?limit=20&offset=${offset}`, {
          signal: controller.signal,
          headers: libraryId ? { 'X-Wildstring-Library': libraryId } : undefined,
        });
        if (!controller.signal.aborted) {
          setItems(value);
          setReadError('');
          onTotalChange?.(value.total);
        }
      } catch (reason) {
        if (!controller.signal.aborted) setReadError((reason as Error).message);
      } finally {
        reading = false;
      }
    }
    if (!document.hidden) void refresh();
    const timer = visibleInterval(() => void refresh(), polling ? 2000 : null);
    return () => {
      controller.abort();
      timer?.();
    };
  }, [offset, tick, onTotalChange, libraryId, polling, revision]);
  function edit(item: Item) {
    const data = { ...item.metadata, ...item.overrides };
    setEditing(item);
    setFields([
      data.title || '',
      (data.artists || []).join('\n'),
      data.album || '',
      (data.album_artists || []).join('\n'),
      String(data.track_number || ''),
      String(data.disc_number || ''),
    ]);
    setError('');
  }
  async function act(item: Item, action: 'approve' | 'ignore' | 'retry') {
    setBusy(true);
    setError('');
    setNotice('');
    const lines = (s: string) =>
      s
        .split('\n')
        .map((v) => v.trim())
        .filter(Boolean);
    const body =
      action === 'approve'
        ? {
            version: item.version,
            overrides: {
              title: fields[0].trim(),
              artists: lines(fields[1]),
              album: fields[2].trim() || null,
              album_artists: lines(fields[3]),
              track_number: fields[4] ? Number(fields[4]) : null,
              disc_number: fields[5] ? Number(fields[5]) : null,
            },
          }
        : { version: item.version };
    try {
      await api(`/manage/intake/items/${item.id}/${action}`, {
        method: 'POST',
        headers: libraryId ? { 'X-Wildstring-Library': libraryId } : undefined,
        body: JSON.stringify(body),
      });
      setEditing(null);
      setTick((value) => value + 1);
      setNotice(
        action === 'approve'
          ? t('intakePanel.noticeApprove')
          : action === 'ignore'
            ? t('intakePanel.noticeIgnore')
            : t('intakePanel.noticeRetry'),
      );
    } catch (reason) {
      setError(t('intakePanel.errorActionWithHint', { message: (reason as Error).message }));
    } finally {
      setBusy(false);
    }
  }

  const fieldLabels = [
    t('intakePanel.fieldTitle'),
    t('intakePanel.fieldArtists'),
    t('intakePanel.fieldAlbum'),
    t('intakePanel.fieldAlbumArtists'),
    t('intakePanel.fieldTrackNumber'),
    t('intakePanel.fieldDiscNumber'),
  ];

  return (
    <>
      {showSettings && (
        <section className="management-card" aria-label={t('intakePanel.title')}>
          <h2>{t('intakePanel.title')}</h2>
          <p className="muted">{t('intakePanel.description')}</p>
          <form
            onInvalidCapture={(event) =>
              (event.target as HTMLElement).closest('details')?.setAttribute('open', '')
            }
            onSubmit={async (event) => {
              event.preventDefault();
              if (!preferences) return;
              setSavingPreferences(true);
              setPreferencesFeedback(undefined);
              try {
                setPreferences(
                  await api<Preferences>('/manage/intake/settings', {
                    method: 'PUT',
                    body: JSON.stringify({
                      ...preferences,
                      ...(preferences.download_policy
                        ? {
                            download_policy: {
                              ...preferences.download_policy,
                              partial_suffixes: suffixText.split(/[,\s]+/).filter(Boolean),
                            },
                          }
                        : {}),
                    }),
                  }),
                );
                setPreferencesFeedback({ text: t('intakePanel.savedNotice') });
              } catch (reason) {
                setPreferencesFeedback({ text: (reason as Error).message, error: true });
              } finally {
                setSavingPreferences(false);
              }
            }}
          >
            <fieldset disabled={!preferences || savingPreferences} className="intake-settings">
              <label className="management-checkbox">
                <input
                  type="checkbox"
                  checked={preferences?.enabled || false}
                  onChange={(event) =>
                    setPreferences((value) => value && { ...value, enabled: event.target.checked })
                  }
                />
                {t('intakePanel.enableAutoImport')}
              </label>
              <details className="intake-advanced">
                <summary>{t('intakePanel.advancedSettings')}</summary>
                <div className="intake-advanced-fields">
                  <label>
                    <HelpLabel hint="importInterval">{t('intakePanel.intervalSeconds')}</HelpLabel>
                    <input
                      type="number"
                      min="15"
                      max="86400"
                      required
                      value={preferences?.interval_seconds ?? 60}
                      onChange={(event) =>
                        setPreferences(
                          (value) =>
                            value && { ...value, interval_seconds: Number(event.target.value) },
                        )
                      }
                    />
                  </label>
                  <label>
                    <HelpLabel hint="importStable">{t('intakePanel.stableSeconds')}</HelpLabel>
                    <input
                      type="number"
                      min="5"
                      max="86400"
                      required
                      value={preferences?.stable_seconds ?? 120}
                      onChange={(event) =>
                        setPreferences(
                          (value) =>
                            value && { ...value, stable_seconds: Number(event.target.value) },
                        )
                      }
                    />
                  </label>
                  {preferences?.download_policy && (
                    <div className="intake-download-options">
                      <label className="management-checkbox">
                        <input
                          type="checkbox"
                          checked={preferences.download_policy.wait_for_album}
                          onChange={(event) =>
                            setPreferences((value) =>
                              value?.download_policy
                                ? {
                                    ...value,
                                    download_policy: {
                                      ...value.download_policy,
                                      wait_for_album: event.target.checked,
                                    },
                                  }
                                : value,
                            )
                          }
                        />
                        {t('intakePanel.waitForAlbum')}
                      </label>
                      <label>
                        <HelpLabel hint="downloadSuffix">
                          {t('intakePanel.downloadSuffixes')}
                        </HelpLabel>
                        <input
                          required
                          value={suffixText}
                          maxLength={300}
                          onChange={(event) => setSuffixText(event.target.value)}
                        />
                      </label>
                      <p className="muted">{t('intakePanel.downloadNotice')}</p>
                    </div>
                  )}
                </div>
              </details>
              <ControlRow className="intake-buttons">
                <button className="primary" aria-busy={savingPreferences}>
                  {t(savingPreferences ? 'musicLibraries.saving' : 'intakePanel.saveSettings')}
                </button>
                {preferencesFeedback && (
                  <span
                    className={preferencesFeedback.error ? 'error' : 'muted'}
                    role={preferencesFeedback.error ? 'alert' : 'status'}
                  >
                    {preferencesFeedback.text}
                  </span>
                )}
              </ControlRow>
            </fieldset>
          </form>
        </section>
      )}
      <section className="management-card" aria-label={t('intakePanel.reviewSectionAria')}>
        <div className="management-section-heading">
          <div>
            <h2>
              {t('intakePanel.reviewTitle')} <small>{items?.total ?? '…'}</small>
            </h2>
            <p className="muted">{t('intakePanel.reviewDescription')}</p>
          </div>
          <ControlRow size="lg" className="toolbar-actions">
            {onOpenSettings && (
              <button onClick={onOpenSettings}>{t('organizeIntake.settings')} ↗</button>
            )}
            <button disabled={busy} onClick={() => setTick((value) => value + 1)}>
              {t('intakePanel.refreshReview')}
            </button>
          </ControlRow>
        </div>
        {notice && <p role="status">{notice}</p>}
        {(error || readError) && (
          <p className="error" role="alert">
            {error || readError}
          </p>
        )}
        {items?.items.length === 0 && <p className="muted">{t('intakePanel.emptyList')}</p>}
        <ul className="intake-list">
          {items?.items.map((item) => (
            <li key={item.id}>
              <div>
                <strong>{getLabel(item.state)}</strong>
                <code>{item.source_path}</code>
                <p className="muted">{item.issues.map((code) => getLabel(code)).join(' · ')}</p>
              </div>
              {editing?.id === item.id ? (
                <form
                  onSubmit={(event) => {
                    event.preventDefault();
                    void act(editing, 'approve');
                  }}
                  className="intake-edit"
                  aria-label={t('intakePanel.editFormAria')}
                >
                  <p className="muted">{t('intakePanel.editFormHint')}</p>
                  {fieldLabels.map((label, i) => (
                    <label key={label}>
                      {label}
                      {i === 1 || i === 3 ? (
                        <textarea
                          rows={2}
                          value={fields[i]}
                          onChange={(event) =>
                            setFields((value) =>
                              value.map((field, n) => (n === i ? event.target.value : field)),
                            )
                          }
                        />
                      ) : (
                        <input
                          type={i >= 4 ? 'number' : 'text'}
                          min={i >= 4 ? 1 : undefined}
                          max={i >= 4 ? 99999 : undefined}
                          required={i === 0 || i === 2}
                          maxLength={i < 4 ? 1000 : undefined}
                          value={fields[i]}
                          onChange={(event) =>
                            setFields((value) =>
                              value.map((field, n) => (n === i ? event.target.value : field)),
                            )
                          }
                        />
                      )}
                    </label>
                  ))}
                  <ControlRow className="intake-buttons">
                    <button className="primary" disabled={busy}>
                      {t('intakePanel.confirmAndImport')}
                    </button>
                    <button type="button" disabled={busy} onClick={() => setEditing(null)}>
                      {t('intakePanel.cancelEdit')}
                    </button>
                  </ControlRow>
                </form>
              ) : (
                <ControlRow className="intake-buttons">
                  {item.can_approve && (
                    <button disabled={busy} onClick={() => edit(item)}>
                      {t('intakePanel.supplementInfo')}
                    </button>
                  )}
                  {item.state === 'failed' && (
                    <button disabled={busy} onClick={() => void act(item, 'retry')}>
                      {t('intakePanel.recheck')}
                    </button>
                  )}
                  {['review', 'waiting', 'failed', 'conflict'].includes(item.state) && (
                    <button disabled={busy} onClick={() => void act(item, 'ignore')}>
                      {t('intakePanel.ignoreItem')}
                    </button>
                  )}
                </ControlRow>
              )}
            </li>
          ))}
        </ul>
        {items && items.total > items.limit && (
          <ControlRow className="intake-buttons">
            <button
              disabled={offset === 0}
              onClick={() => setOffset(Math.max(0, offset - items.limit))}
            >
              {t('intakePanel.prevPage')}
            </button>
            <span>
              {Math.floor(offset / items.limit) + 1} / {Math.ceil(items.total / items.limit)}
            </span>
            <button
              disabled={offset + items.limit >= items.total}
              onClick={() => setOffset(offset + items.limit)}
            >
              {t('intakePanel.nextPage')}
            </button>
          </ControlRow>
        )}
      </section>
    </>
  );
}
