import { useTranslation } from 'react-i18next';
import { useEffect, useRef, useState } from 'react';
import { api, NetworkError, type Track } from './api';
import { OnlineMetadataMatcher } from './online-metadata-matcher';
import { TrackFileInfoDialog } from './track-file-info-dialog';
import { EditHistory } from './edit-history';
import { LyricsEditor } from './lyrics-editor';
import { splitMultiValue } from './metadata-parser';
import type { Player } from './player';
import { DialogCloseButton } from './dialog-close';
import { openModalDialog } from './modal-dialog';
import {
  changedFields,
  conflictGroups,
  FieldChoices,
  needsRecovery,
  RecoveryPanel,
  sameField,
  sameValue,
  type Choices,
  type Recovery,
  type Values,
} from './edit-recovery';

export type MetadataFields = Pick<
  Track,
  | 'title'
  | 'artists'
  | 'album'
  | 'album_artists'
  | 'track_number'
  | 'disc_number'
  | 'composers'
  | 'lyricists'
  | 'arrangers'
  | 'vocalists'
  | 'genres'
  | 'tags'
  | 'label'
  | 'catalog_number'
  | 'description'
  | 'track_total'
  | 'disc_total'
  | 'release_date'
  | 'original_date'
  | 'artist_credit'
  | 'album_artist_credit'
>;
interface MetadataRecord {
  track_id: string;
  path: string;
  source_path?: string | null;
  source_filename?: string;
  source_stem?: string;
  version: number;
  observed: MetadataFields;
  effective: MetadataFields;
  overrides: Partial<MetadataFields>;
  origins?: Record<string, string>;
}
const labelKeys: Record<keyof MetadataFields, string> = {
  title: 'metadataEditor.fieldTitle',
  artists: 'metadataEditor.fieldArtists',
  album: 'metadataEditor.fieldAlbum',
  album_artists: 'metadataEditor.fieldAlbumArtists',
  track_number: 'metadataEditor.fieldTrackNumber',
  disc_number: 'metadataEditor.fieldDiscNumber',
  composers: 'metadataEditor.fieldComposers',
  lyricists: 'metadataEditor.fieldLyricists',
  arrangers: 'metadataEditor.fieldArrangers',
  vocalists: 'metadataEditor.fieldVocalists',
  genres: 'metadataEditor.fieldGenres',
  tags: 'metadataEditor.fieldTags',
  label: 'metadataEditor.fieldLabel',
  catalog_number: 'metadataEditor.fieldCatalogNumber',
  description: 'metadataEditor.fieldDescription',
  track_total: 'metadataEditor.fieldTrackTotal',
  disc_total: 'metadataEditor.fieldDiscTotal',
  release_date: 'metadataEditor.fieldReleaseDate',
  original_date: 'metadataEditor.fieldOriginalDate',
  artist_credit: 'metadataEditor.fieldArtistCredit',
  album_artist_credit: 'metadataEditor.fieldAlbumArtistCredit',
};
const fields = Object.keys(labelKeys) as (keyof MetadataFields)[];
const listFields = new Set<string>([
  'artists',
  'album_artists',
  'composers',
  'lyricists',
  'arrangers',
  'vocalists',
  'genres',
  'tags',
]);
const numberFields = new Set<string>(['track_number', 'disc_number', 'track_total', 'disc_total']);
function display(value: unknown): string {
  return Array.isArray(value) ? value.join('\n') : value == null ? '' : String(value);
}
export function MetadataEditor({
  canManage,
  track,
  player,
  onClose,
  onSaved,
}: {
  canManage: boolean;
  track: Track;
  player: Player;
  onClose: () => void;
  onSaved: (id: string) => Promise<void>;
}) {
  const { t } = useTranslation();
  const getLabel = (key: keyof MetadataFields) => t(labelKeys[key]);
  const dialog = useRef<HTMLDialogElement>(null);
  const scrollBody = useRef<HTMLDivElement>(null);
  const [tab, setTab] = useState<'metadata' | 'lyrics' | 'history'>('metadata');
  const [lyricsRevision, setLyricsRevision] = useState(0);
  const request = useRef<AbortController | null>(null);
  const [record, setRecord] = useState<MetadataRecord | null>(null);
  const [values, setValues] = useState<Record<string, string>>({});
  const [overridden, setOverridden] = useState<string[]>([]);
  const [fillNotice, setFillNotice] = useState('');
  const [preview, setPreview] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(''),
    [showFileInfo, setShowFileInfo] = useState(false);
  const [recovery, setRecovery] = useState<Recovery<MetadataRecord>>();
  const [reloading, setReloading] = useState(false);
  const formBusy = busy || reloading;
  const [choices, setChoices] = useState<Choices>({});
  const [checkAgain, setCheckAgain] = useState<() => void>();
  const [lyricsState, setLyricsState] = useState({ dirty: false, busy: false });
  useEffect(() => {
    scrollBody.current?.scrollTo(0, 0);
  }, [tab, preview]);

  const handleApplyOnlineSuggestion = (fieldsData: Record<string, unknown>) => {
    const nextValues = { ...values };
    const changedKeys: string[] = [];

    const fieldMap: Record<string, string> = {
      title: 'title',
      artists: 'artists',
      album: 'album',
      album_artists: 'album_artists',
      track_number: 'track_number',
      disc_number: 'disc_number',
      release_date: 'release_date',
      original_date: 'original_date',
      genres: 'genres',
      tags: 'tags',
      label: 'label',
      catalog_number: 'catalog_number',
      description: 'description',
      composers: 'composers',
      lyricists: 'lyricists',
      arrangers: 'arrangers',
      vocalists: 'vocalists',
      track_total: 'track_total',
      disc_total: 'disc_total',
    };

    for (const [key, targetKey] of Object.entries(fieldMap)) {
      if (fieldsData[key] !== undefined && fieldsData[key] !== null) {
        const val = fieldsData[key];
        if (Array.isArray(val)) {
          nextValues[targetKey] = val.join('\n');
          changedKeys.push(targetKey);
        } else if (typeof val === 'string' || typeof val === 'number') {
          nextValues[targetKey] = String(val);
          changedKeys.push(targetKey);
        }
      }
    }

    setValues(nextValues);
    setOverridden((prev) => Array.from(new Set([...prev, ...changedKeys])));
    setFillNotice(t('metadataEditor.fillNotice'));
  };
  function load() {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setError('');
    setReloading(true);
    api<MetadataRecord>(`/manage/tracks/${track.id}/metadata`, { signal: controller.signal })
      .then((data) => {
        if (controller.signal.aborted) return;
        setRecovery(undefined);
        setCheckAgain(undefined);
        setChoices({});
        setRecord(data);
        setValues(Object.fromEntries(fields.map((key) => [key, display(data.effective[key])])));
        setOverridden(Object.keys(data.overrides));
        setPreview(false);
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setError(reason.message);
      })
      .finally(() => {
        if (!controller.signal.aborted) setReloading(false);
      });
  }
  useEffect(() => {
    const closeDialog = openModalDialog(dialog.current);
    load();
    return () => {
      request.current?.abort();
      closeDialog();
    };
  }, [track.id]);
  const overrides: Record<string, unknown> = Object.fromEntries(
    Object.entries(record?.overrides || {}).filter(
      ([key]) => !fields.includes(key as keyof MetadataFields),
    ),
  );
  for (const key of overridden.filter((k) => fields.includes(k as keyof MetadataFields))) {
    const value = values[key];
    overrides[key] = listFields.has(key)
      ? value === display(record?.effective[key as keyof MetadataFields])
        ? record?.effective[key as keyof MetadataFields]
        : splitMultiValue(value)
      : numberFields.has(key)
        ? value.trim()
          ? Number(value)
          : null
        : value.trim() ||
          (['album', 'release_date', 'original_date', 'label', 'catalog_number'].includes(key)
            ? null
            : '');
  }
  function validate() {
    if (overridden.includes('title') && !values.title.trim()) {
      setError(t('metadataEditor.errorTitleRequired'));
      return;
    }
    for (const key of ['track_number', 'disc_number', 'track_total', 'disc_total'])
      if (
        overridden.includes(key) &&
        values[key] &&
        (!Number.isInteger(Number(values[key])) ||
          Number(values[key]) < 1 ||
          Number(values[key]) > 99999)
      ) {
        setError(t('metadataEditor.errorNumberRange'));
        return;
      }
    setError('');
    setPreview(true);
  }
  const localFields = changedFields(record?.overrides ?? {}, overrides);
  const latest = recovery?.kind === 'conflict' ? recovery.latest : undefined;
  const editedFields = (base: MetadataRecord, current: MetadataRecord) => [
    ...changedFields(base.overrides, current.overrides),
    ...changedFields(base.observed, current.observed),
  ];
  const linked = [
    ['album', 'album_artists'],
    ['disc_number', 'disc_total'],
    ['track_number', 'track_total'],
  ];
  function satisfied(base: MetadataRecord, current: MetadataRecord, draft: Values, key: string) {
    return (
      sameField(draft, current.overrides, key) &&
      (Object.hasOwn(draft, key) ||
        sameValue((base.observed as Values)[key], (current.observed as Values)[key]))
    );
  }
  const groups =
    record && latest
      ? conflictGroups(localFields, editedFields(record, latest), linked, (key) =>
          satisfied(record, latest, overrides, key),
        )
      : [];

  async function save(base: MetadataRecord, desired: Values, automatic = true) {
    setBusy(true);
    setError('');
    const endpoint = `/manage/tracks/${track.id}/metadata`;
    async function finish(result: MetadataRecord) {
      await onSaved(track.id);
      if (!lyricsState.dirty) {
        onClose();
        return;
      }
      setRecord(result);
      setValues(Object.fromEntries(fields.map((key) => [key, display(result.effective[key])])));
      setOverridden(Object.keys(result.overrides));
      setPreview(false);
      setRecovery(undefined);
      setTab('lyrics');
    }
    function write(version: number, values: Values) {
      return api<MetadataRecord>(endpoint, {
        method: 'PUT',
        body: JSON.stringify({ version, overrides: values }),
      });
    }
    const apply = (current: MetadataRecord, changes: string[], draft: Values) => {
      const result: Values = { ...current.overrides };
      for (const key of changes) {
        if (Object.hasOwn(draft, key)) result[key] = draft[key];
        else delete result[key];
      }
      return result;
    };
    async function inspect(
      attempt: MetadataRecord,
      draft: Values,
      uncertain: boolean,
      mayMerge: boolean,
    ) {
      let current: MetadataRecord;
      try {
        current = await api<MetadataRecord>(endpoint);
      } catch {
        setRecovery({ kind: 'unchecked' });
        setCheckAgain(() => () => {
          setBusy(true);
          setError('');
          void inspect(attempt, draft, uncertain, mayMerge)
            .catch((reason) => setError((reason as Error).message))
            .finally(() => setBusy(false));
        });
        return;
      }
      setCheckAgain(undefined);
      const changes = changedFields(attempt.overrides, draft);
      const remote = editedFields(attempt, current);
      const conflicts = conflictGroups(changes, remote, linked);
      const matches = (key: string) => satisfied(attempt, current, draft, key);
      const result = apply(current, changes, draft);
      if (changes.every(matches) && !conflictGroups(changes, remote, linked, matches).length) {
        await finish(current);
        return;
      }
      if (uncertain && current.version === attempt.version) {
        setRecovery(attempt === record ? undefined : { kind: 'conflict', latest: current });
        setError(t('editRecovery.retry'));
        return;
      }
      if (mayMerge && !conflicts.length) {
        let saved;
        try {
          saved = await write(current.version, result);
        } catch (reason) {
          if (!needsRecovery(reason, 'metadata_version_conflict')) {
            setError((reason as Error).message);
            return;
          }
          await inspect(current, result, reason instanceof NetworkError, false);
          return;
        }
        await finish(saved);
        return;
      }
      setChoices({});
      setRecovery({ kind: 'conflict', latest: current });
    }
    try {
      const merged =
        latest && !automatic
          ? apply(
              latest,
              [
                ...new Set([
                  ...localFields.filter((key) => !groups.some((group) => group.includes(key))),
                  ...groups.filter((group) => choices[group[0]] === 'mine').flat(),
                ]),
              ],
              desired,
            )
          : desired;
      if (!changedFields(base.overrides, merged).length) {
        await finish(base);
        return;
      }
      let saved;
      try {
        saved = await write(base.version, merged);
      } catch (reason) {
        if (!needsRecovery(reason, 'metadata_version_conflict')) throw reason;
        await inspect(base, merged, reason instanceof NetworkError, automatic);
        return;
      }
      await finish(saved);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('metadataEditor.saveFailed'));
    } finally {
      setBusy(false);
    }
  }
  function discardDraft() {
    if ((!localFields.length && !recovery) || window.confirm(t('common.discardUnsavedChanges')))
      load();
  }
  const next = record ? { ...record.observed, ...overrides } : null;
  const metadataChanged =
    record &&
    (fields.some((key) => values[key] !== display(record.effective[key])) ||
      overridden.length !== Object.keys(record.overrides).length ||
      overridden.some((key) => !Object.hasOwn(record.overrides, key)));
  function closeEditor() {
    if (busy || lyricsState.busy) return;
    if (
      (!metadataChanged && !lyricsState.dirty) ||
      window.confirm(t('common.discardUnsavedChanges'))
    )
      onClose();
  }
  return (
    <dialog
      className="metadata-editor playlist-editor scroll-dialog"
      ref={dialog}
      aria-label={t('metadataEditor.dialogAria')}
      onCancel={(event) => {
        event.preventDefault();
        closeEditor();
      }}
    >
      <div className="editor-heading scroll-dialog-header">
        <div>
          <h2>{t('metadataEditor.heading')}</h2>
          <p className="muted ellipsis" title={track.title}>
            {track.title}
          </p>
        </div>
        <DialogCloseButton
          disabled={busy || lyricsState.busy}
          aria-label={t('metadataEditor.closeAria')}
          onClick={closeEditor}
        />
      </div>
      <div className="scroll-dialog-body" ref={scrollBody}>
        <nav className="management-tabs" aria-label={t('metadataEditor.tabsAria')}>
          <button
            disabled={formBusy || lyricsState.busy}
            aria-pressed={tab === 'metadata'}
            onClick={() => setTab('metadata')}
          >
            {t('metadataEditor.tabMetadata')}
          </button>
          <button
            disabled={formBusy}
            aria-pressed={tab === 'lyrics'}
            onClick={() => setTab('lyrics')}
          >
            {t('metadataEditor.tabLyrics')}
          </button>
          <button
            disabled={formBusy || lyricsState.busy || !record}
            aria-pressed={tab === 'history'}
            onClick={() => setTab('history')}
          >
            {t('editHistory.title')}
          </button>
        </nav>
        {tab === 'history' && record && (
          <EditHistory
            track={record}
            label={(key) => getLabel(key as keyof MetadataFields)}
            dirty={!!metadataChanged || !!recovery || lyricsState.dirty}
            busy={busy}
            setBusy={setBusy}
            onReload={() => {
              setTab('metadata');
              setLyricsRevision((revision) => revision + 1);
              load();
            }}
            onRestored={async (kind) => {
              if (kind === 'track_lyrics') {
                window.dispatchEvent(
                  new CustomEvent('wildstring:lyrics-updated', { detail: track.id }),
                );
                setLyricsRevision((revision) => revision + 1);
                setTab('lyrics');
              } else {
                await onSaved(track.id);
                onClose();
              }
            }}
          />
        )}
        <div
          hidden={tab !== 'metadata' || (!!latest && preview)}
          inert={formBusy || recovery?.kind === 'unchecked'}
        >
          {record ? (
            <>
              <p className="muted">{t('metadataEditor.noticeEffective')}</p>
              {fillNotice && (
                <div className="metadata-fill-notice" role="status">
                  ✓ {fillNotice}
                </div>
              )}
              <OnlineMetadataMatcher
                libraryId={track.library_id}
                trackId={track.id}
                currentTitle={values.title || track.title}
                currentArtist={
                  values.artists?.split('\n')[0] || (track.artists && track.artists[0]) || ''
                }
                onApply={handleApplyOnlineSuggestion}
              />
              <div
                className="metadata-file-row"
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: '8px',
                  margin: '8px 0 12px',
                }}
              >
                <span
                  className="metadata-file-path"
                  title={t('metadataEditor.filePathTooltip')}
                  style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}
                >
                  {t('metadataEditor.filePathPrefix')}
                  <code>{record.path}</code>
                </span>
                <button
                  type="button"
                  className="text-button"
                  style={{ flexShrink: 0, padding: '2px 8px' }}
                  onClick={() => setShowFileInfo(true)}
                >
                  {t('metadataEditor.viewFileAttributes')}
                </button>
              </div>
              {!preview ? (
                <div className="metadata-fields">
                  {fields.map((key) => (
                    <label className="metadata-field" key={key}>
                      <span className="metadata-field-label">
                        {getLabel(key)}
                        <span
                          className="metadata-source"
                          data-help={t('metadataEditor.sourceHelp')}
                        >
                          {overridden.includes(key)
                            ? record.origins?.[key]?.startsWith('musicbrainz:')
                              ? 'MusicBrainz'
                              : record.origins?.[key]?.startsWith('lastfm:')
                                ? 'Last.fm'
                                : t('metadataEditor.sourceManual')
                            : t('metadataEditor.sourceFileTag')}
                        </span>
                      </span>
                      {listFields.has(key) || key === 'description' ? (
                        <textarea
                          aria-label={getLabel(key)}
                          value={values[key] || ''}
                          maxLength={key === 'description' ? 4096 : 10000}
                          rows={2}
                          onChange={(e) => {
                            setValues({ ...values, [key]: e.target.value });
                            setOverridden((keys) => [...new Set([...keys, key])]);
                          }}
                          placeholder={
                            listFields.has(key)
                              ? t('metadataEditor.listInputPlaceholder')
                              : undefined
                          }
                        />
                      ) : (
                        <input
                          aria-label={getLabel(key)}
                          type={numberFields.has(key) ? 'number' : 'text'}
                          min={1}
                          max={99999}
                          maxLength={key === 'label' || key === 'catalog_number' ? 500 : 1000}
                          value={values[key] || ''}
                          onChange={(e) => {
                            setValues({ ...values, [key]: e.target.value });
                            setOverridden((keys) => [...new Set([...keys, key])]);
                          }}
                        />
                      )}
                      <span className="metadata-origin">
                        {t('metadataEditor.fileValue', {
                          value:
                            display(record.observed[key]).replaceAll('\n', ' / ') ||
                            t('metadataEditor.notFilled'),
                        })}
                      </span>
                      {key === 'title' &&
                        record.source_stem &&
                        record.source_stem !== values.title && (
                          <button
                            className="text-button"
                            type="button"
                            style={{
                              color: 'var(--accent-text)',
                              fontSize: '12px',
                              padding: '2px 6px',
                              textAlign: 'left',
                            }}
                            onClick={() => {
                              setValues({ ...values, title: record.source_stem! });
                              setOverridden((keys) => [...new Set([...keys, 'title'])]);
                            }}
                          >
                            {t('metadataEditor.fillFromFilename', { name: record.source_stem })}
                          </button>
                        )}
                      {key === 'track_number' &&
                        !values.track_number &&
                        /^[a-zA-Z](\d{1,3})$/.test(String(record.observed.title || '')) && (
                          <button
                            className="text-button"
                            type="button"
                            style={{
                              color: 'var(--accent-text)',
                              fontSize: '12px',
                              padding: '2px 6px',
                              textAlign: 'left',
                            }}
                            onClick={() => {
                              const match = /^[a-zA-Z](\d{1,3})$/.exec(
                                String(record.observed.title || ''),
                              );
                              if (match) {
                                const num = String(parseInt(match[1], 10));
                                setValues({ ...values, track_number: num });
                                setOverridden((keys) => [...new Set([...keys, 'track_number'])]);
                              }
                            }}
                          >
                            {t('metadataEditor.fillFromOriginalCode', {
                              number: parseInt(
                                /^[a-zA-Z](\d{1,3})$/.exec(String(record.observed.title || ''))![1],
                                10,
                              ),
                            })}
                          </button>
                        )}
                      {overridden.includes(key) && (
                        <button
                          className="text-button"
                          type="button"
                          onClick={() => {
                            setValues({ ...values, [key]: display(record.observed[key]) });
                            setOverridden((keys) => keys.filter((v) => v !== key));
                          }}
                        >
                          {t('metadataEditor.useFileValueForField', { field: getLabel(key) })}
                        </button>
                      )}
                    </label>
                  ))}
                </div>
              ) : (
                <div className="metadata-diff" aria-label={t('metadataEditor.diffPreviewAria')}>
                  <h3>{t('metadataEditor.confirmChanges')}</h3>
                  {fields
                    .filter((key) => !recovery || localFields.includes(key))
                    .map((key) => (
                      <div key={key}>
                        <strong>{getLabel(key)}</strong>
                        <span>
                          {display(record.effective[key]).replaceAll('\n', ' / ') ||
                            t('metadataEditor.notFilled')}
                        </span>
                        <span aria-hidden="true">→</span>
                        <span>
                          {display(next![key]).replaceAll('\n', ' / ') ||
                            t('metadataEditor.notFilled')}
                        </span>
                      </div>
                    ))}
                </div>
              )}
            </>
          ) : error ? (
            <p className="error" role="alert">
              {error}
              <button onClick={load}>{t('metadataEditor.reload')}</button>
            </p>
          ) : (
            <p role="status">{t('metadataEditor.loadingTrackInfo')}</p>
          )}
        </div>
        <div hidden={tab !== 'metadata' || (!!latest && !preview)}>
          {recovery && (
            <RecoveryPanel busy={formBusy} onCheck={checkAgain}>
              {latest && (
                <>
                  <FieldChoices
                    busy={formBusy}
                    groups={groups}
                    label={(key) => getLabel(key as keyof MetadataFields)}
                    mine={(key) =>
                      Object.hasOwn(overrides, key) ? overrides[key] : t('editRecovery.restoreFile')
                    }
                    server={(key) =>
                      Object.hasOwn(latest.overrides, key)
                        ? (latest.effective as Values)[key]
                        : t('editRecovery.fileValue', {
                            value:
                              display((latest.observed as Values)[key]) || t('editRecovery.empty'),
                          })
                    }
                    detail={(key) =>
                      !Object.hasOwn(overrides, key) &&
                      Object.hasOwn(latest.overrides, key) && (
                        <small>
                          {t('editRecovery.fileValue', {
                            value:
                              display((latest.observed as Values)[key]) || t('editRecovery.empty'),
                          })}
                        </small>
                      )
                    }
                    choices={choices}
                    onChoice={(key, choice) => setChoices({ ...choices, [key]: choice })}
                  />
                  <div className="edit-recovery-actions">
                    <button
                      type="button"
                      className="primary"
                      disabled={formBusy || !preview || groups.some((group) => !choices[group[0]])}
                      onClick={() => void save(latest, overrides, false)}
                    >
                      {t('editRecovery.save')}
                    </button>
                    <button type="button" disabled={formBusy} onClick={discardDraft}>
                      {t('editRecovery.discard')}
                    </button>
                  </div>
                </>
              )}
            </RecoveryPanel>
          )}
        </div>
        <LyricsEditor
          key={`${track.id}:${lyricsRevision}`}
          track={track}
          player={player}
          active={tab === 'lyrics'}
          onEditState={setLyricsState}
        />
      </div>
      {tab === 'metadata' && record && (
        <div className="editor-footer scroll-dialog-footer">
          {error && (
            <p className="error" role="alert">
              {error}{' '}
              <button className="text-button" disabled={formBusy} onClick={discardDraft}>
                {t('metadataEditor.reload')}
              </button>
            </p>
          )}
          <button
            disabled={formBusy || recovery?.kind === 'unchecked'}
            onClick={() => {
              if (preview) setPreview(false);
              else closeEditor();
            }}
          >
            {preview ? t('metadataEditor.backToEdit') : t('metadataEditor.cancel')}
          </button>
          {(!preview || !latest) && (
            <button
              disabled={formBusy || recovery?.kind === 'unchecked'}
              onClick={() => {
                setOverridden([]);
                setValues(
                  Object.fromEntries(fields.map((key) => [key, display(record.observed[key])])),
                );
                setPreview(false);
              }}
            >
              {t('metadataEditor.useAllFileValues')}
            </button>
          )}
          {(!preview || !recovery) && (
            <button
              className="primary"
              disabled={formBusy || recovery?.kind === 'unchecked'}
              onClick={() => (preview ? void save(record, overrides) : validate())}
            >
              {busy
                ? t('metadataEditor.saving')
                : preview
                  ? t('metadataEditor.saveChanges')
                  : t('metadataEditor.previewChanges')}
            </button>
          )}
        </div>
      )}
      {showFileInfo && (
        <TrackFileInfoDialog
          track={track}
          canManage={canManage}
          onClose={() => setShowFileInfo(false)}
          onReorganized={discardDraft}
          onRebound={discardDraft}
        />
      )}
    </dialog>
  );
}
