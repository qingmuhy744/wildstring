import { confirmAction } from './ui/confirmation';
import { ControlRow, Input } from './ui/controls';
import { useTranslation } from 'react-i18next';
import { useEffect, useId, useLayoutEffect, useRef, useState, type ChangeEvent } from 'react';
import { flushSync } from 'react-dom';
import { Menu, MenuSurface, ModalShell } from './ui/overlays';
import { Cover } from './cover';
import { Icon } from './icons';
import { api, artist, NetworkError, type Track } from './api';
import { OnlineMetadataMatcher } from './online-metadata-matcher';
import { TrackFileInfoDialog } from './track-file-info-dialog';
import { EditHistory } from './edit-history';
import { LyricsEditor } from './lyrics-editor';
import { splitMultiValue } from './metadata-parser';
import type { Player } from './player';
import './metadata-editor.css';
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
  | 'version'
  | 'artists'
  | 'album'
  | 'album_artists'
  | 'track_number'
  | 'part_number'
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
  version: 'metadataEditor.fieldVersion',
  artists: 'metadataEditor.fieldArtists',
  album: 'metadataEditor.fieldAlbum',
  album_artists: 'metadataEditor.fieldAlbumArtists',
  track_number: 'metadataEditor.fieldTrackNumber',
  part_number: 'metadataEditor.fieldPartNumber',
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
type Field = keyof MetadataFields;
const compactFields: Field[] = ['track_number', 'part_number', 'disc_number', 'release_date'];
const primaryFields: Field[] = [
  'title',
  'artists',
  'album',
  'album_artists',
  'version',
  'genres',
  ...compactFields,
];
const sections = [
  {
    name: 'metadataEditor.credits',
    hint: 'metadataEditor.creditsHint',
    icon: 'microphone',
    fields: [
      'lyricists',
      'composers',
      'arrangers',
      'vocalists',
      'artist_credit',
      'album_artist_credit',
    ],
  },
  {
    name: 'metadataEditor.release',
    hint: 'metadataEditor.releaseHint',
    icon: 'tag',
    fields: [
      'track_total',
      'disc_total',
      'original_date',
      'label',
      'catalog_number',
      'tags',
      'description',
    ],
  },
] as const;
const fields: Field[] = [...primaryFields, ...sections.flatMap((section) => section.fields)];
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
const numberFields = new Map<Field, number>([
  ['track_number', 99999],
  ['part_number', 999],
  ['disc_number', 99999],
  ['track_total', 99999],
  ['disc_total', 99999],
]);
const nullableFields = new Set<Field>([
  'version',
  'album',
  'release_date',
  'original_date',
  'label',
  'catalog_number',
]);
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
  const [panel, setPanel] = useState<'edit' | 'preview' | 'match'>('edit');
  const preview = panel === 'preview';
  const editing = tab === 'metadata' && panel === 'edit';
  const [compare, setCompare] = useState(false);
  const [confirmation, setConfirmation] = useState<'exit' | 'reset'>();
  const confirmTitle = useId();
  const fieldPrefix = useId();
  const lastField = useRef<HTMLElement | null>(null);
  const editScroll = useRef(0);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(''),
    [showFileInfo, setShowFileInfo] = useState(false);
  const [recovery, setRecovery] = useState<Recovery<MetadataRecord>>();
  const [reloading, setReloading] = useState(false);
  const formBusy = busy || reloading;
  const [choices, setChoices] = useState<Choices>({});
  const [checkAgain, setCheckAgain] = useState<() => void>();
  const [lyricsState, setLyricsState] = useState({ dirty: false, busy: false });
  useLayoutEffect(() => {
    scrollBody.current!.scrollTop = editing ? editScroll.current : 0;
  }, [tab, panel]);

  function leaveForm(destination: 'lyrics' | 'history' | 'match' | 'preview') {
    if (editing) editScroll.current = scrollBody.current!.scrollTop;
    if (destination === 'lyrics' || destination === 'history') setTab(destination);
    else setPanel(destination);
  }

  function switchView(next: boolean) {
    if (compare === next) return;
    const body = scrollBody.current!;
    const { top, bottom } = body.getBoundingClientRect();
    const field = lastField.current?.getBoundingClientRect();
    const focused = field && field.bottom > top && field.top < bottom ? lastField.current : null;
    const anchor =
      focused ??
      Array.from(body.querySelectorAll('.song-field, summary')).find(
        (item) => item.getBoundingClientRect().bottom > top + 20,
      );
    const before = anchor?.getBoundingClientRect().top;
    const offset = body.scrollTop;
    flushSync(() => setCompare(next));
    if (offset && anchor && before !== undefined)
      body.scrollTop = offset + anchor.getBoundingClientRect().top - before;
    focused?.scrollIntoView({ block: 'nearest', behavior: 'instant' });
  }

  function setField(key: Field, value: string, restore = false) {
    setFillNotice('');
    setError('');
    setValues({ ...values, [key]: value });
    setOverridden((keys) =>
      restore ? keys.filter((k) => k !== key) : [...new Set([...keys, key])],
    );
  }

  const handleApplyOnlineSuggestion = (fieldsData: Record<string, unknown>) => {
    const nextValues = { ...values };
    const changedKeys: string[] = [];

    for (const key of fields) {
      const value = fieldsData[key];
      if (Array.isArray(value) || typeof value === 'string' || typeof value === 'number') {
        nextValues[key] = display(value);
        changedKeys.push(key);
      }
    }

    setValues(nextValues);
    setOverridden((prev) => Array.from(new Set([...prev, ...changedKeys])));
    setFillNotice(t('metadataEditor.fillNotice'));
    setPanel('edit');
    for (const key of changedKeys) {
      const details = document.getElementById(fieldPrefix + key)?.closest('details');
      if (details) details.open = true;
    }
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
        setPanel('edit');
        setFillNotice('');
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setError(reason.message);
      })
      .finally(() => {
        if (!controller.signal.aborted) setReloading(false);
      });
  }
  useEffect(() => {
    load();
    return () => {
      request.current?.abort();
    };
  }, [track.id]);
  const overrides: Values = { ...record?.overrides };
  for (const key of fields) {
    if (!overridden.includes(key)) {
      delete overrides[key];
      continue;
    }
    const value = values[key];
    if (Object.hasOwn(overrides, key) && value === display(overrides[key])) continue;
    overrides[key] = listFields.has(key)
      ? value === display(record?.effective[key])
        ? record?.effective[key]
        : key === 'genres' || key === 'tags'
          ? splitMultiValue(value)
          : value
              .split('\n')
              .map((name) => name.trim())
              .filter(Boolean)
      : numberFields.has(key)
        ? value.trim()
          ? Number(value)
          : null
        : value.trim() || (nullableFields.has(key) ? null : '');
  }
  function validate() {
    if (overridden.includes('title') && !values.title.trim()) {
      setError(t('metadataEditor.errorTitleRequired'));
      return;
    }
    // The server counts Unicode code points, unlike HTML maxlength.
    if (overridden.includes('version') && [...values.version.trim()].length > 80) {
      setError(t('metadataEditor.errorVersionLength'));
      return;
    }
    for (const key of numberFields.keys()) {
      // An incomplete number (e.g. "1e") exposes the same empty value as a deliberate clear.
      const input = document.getElementById(fieldPrefix + key) as HTMLInputElement;
      if (overridden.includes(key) && !input.validity.valid) {
        setError(
          t(
            key === 'part_number'
              ? 'metadataEditor.errorPartNumberRange'
              : 'metadataEditor.errorNumberRange',
          ),
        );
        return;
      }
    }
    setError('');
    leaveForm('preview');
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
      setPanel('edit');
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
  async function discardDraft() {
    if (
      (!localFields.length && !recovery) ||
      (await confirmAction(t('common.discardUnsavedChanges')))
    )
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
    if (metadataChanged || lyricsState.dirty) setConfirmation('exit');
    else onClose();
  }
  const subtitle = [artist(track), track.album].filter(Boolean).join(' · ');
  const originalCode =
    !values.track_number && /^[a-zA-Z](\d{1,3})$/.exec(record?.observed.title || '');
  const locked = formBusy || recovery?.kind === 'unchecked';

  function fieldGroup(keys: readonly Field[]) {
    return (
      <div className="song-fields">
        {compare && (
          <div className="song-columns">
            <span>{t('metadataEditor.field')}</span>
            <span>{t('metadataEditor.fileOriginal')}</span>
            <span>{t('metadataEditor.libraryValue')}</span>
          </div>
        )}
        {keys.map((key) => {
          const label = getLabel(key);
          const original = display(record!.observed[key]);
          const originalText = original.replaceAll('\n', ' / ') || t('metadataEditor.notFilled');
          const edited = overridden.includes(key);
          const origin = record!.origins?.[key];
          const source = !edited
            ? t('metadataEditor.sourceFileTag')
            : !localFields.includes(key) && origin?.startsWith('musicbrainz:')
              ? 'MusicBrainz'
              : !localFields.includes(key) && origin?.startsWith('lastfm:')
                ? 'Last.fm'
                : t('metadataEditor.sourceManual');
          const compact = compactFields.includes(key);
          const props = {
            id: fieldPrefix + key,
            'aria-description': source,
            'aria-describedby': compare || edited ? fieldPrefix + key + '-original' : undefined,
            value: values[key] || '',
            onFocus: (e: React.FocusEvent<HTMLInputElement | HTMLTextAreaElement>) => {
              lastField.current = e.currentTarget.closest('.song-field');
            },
            onChange: (e: ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) =>
              setField(key, e.target.value),
            placeholder: key.endsWith('_date')
              ? t('metadataEditor.dateHint')
              : t('metadataEditor.notFilled'),
          };
          return (
            <div
              className="song-field"
              key={key}
              data-compact={compact}
              data-full={key === 'description'}
              data-edited={edited}
            >
              <label htmlFor={props.id} data-help={source + ' · ' + t('metadataEditor.sourceHelp')}>
                {label}
              </label>
              {(compare || edited) && (
                <div className="song-original">
                  <span id={props.id + '-original'} title={originalText}>
                    {compare
                      ? original || '—'
                      : t(compact ? 'metadataEditor.shortFileValue' : 'metadataEditor.fileValue', {
                          value: originalText,
                        })}
                  </span>
                  {edited && (
                    <button
                      type="button"
                      title={t('metadataEditor.restoreHint', { value: originalText })}
                      aria-label={t('metadataEditor.useFileValueForField', { field: label })}
                      onClick={() => {
                        setField(key, original, true);
                        document.getElementById(props.id)?.focus();
                      }}
                    >
                      <Icon name="undo" />
                      <span>{t('metadataEditor.restore')}</span>
                    </button>
                  )}
                </div>
              )}
              {listFields.has(key) || key === 'description' ? (
                <textarea
                  {...props}
                  maxLength={key === 'description' ? 4096 : 10000}
                  rows={1}
                  data-help={
                    key === 'description'
                      ? undefined
                      : t(
                          key === 'genres' || key === 'tags'
                            ? 'metadataEditor.listInputPlaceholder'
                            : 'metadataEditor.namesHint',
                        )
                  }
                />
              ) : (
                <Input
                  {...props}
                  size={compare ? 'md' : 'lg'}
                  type={numberFields.has(key) ? 'number' : 'text'}
                  min={numberFields.has(key) ? 1 : undefined}
                  max={numberFields.get(key)}
                  maxLength={key === 'label' || key === 'catalog_number' ? 500 : 1000}
                />
              )}
            </div>
          );
        })}
      </div>
    );
  }

  return (
    <ModalShell
      layout="custom"
      className="metadata-editor playlist-editor scroll-dialog"
      data-editing={editing && (!!record || !error)}
      data-compare={compare}
      ref={dialog}
      aria-label={t('metadataEditor.dialogAria')}
      title={t('metadataEditor.heading')}
      closeLabel={t('metadataEditor.closeAria')}
      closeDisabled={busy || lyricsState.busy}
      onClose={closeEditor}
    >
      <div className="scroll-dialog-header song-header">
        <div className="song-identity">
          <Cover trackId={track.id} coverId={track.cover_id} source={track.cover_url} />
          <div>
            <h2 className="ellipsis" title={track.title}>
              {track.title}
            </h2>
            <p className="muted ellipsis" title={subtitle}>
              {subtitle}
            </p>
          </div>
          {editing && record && (
            <div
              role="group"
              className="song-views"
              aria-label={t('metadataEditor.views')}
              onKeyDown={(event) => {
                if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
                event.preventDefault();
                const second = event.key === 'ArrowRight' || event.key === 'End';
                event.currentTarget.querySelectorAll('button')[second ? 1 : 0].focus();
                switchView(second);
              }}
            >
              <button type="button" aria-pressed={!compare} onClick={() => switchView(false)}>
                <Icon name="compact" />
                {t('metadataEditor.simple')}
              </button>
              <button type="button" aria-pressed={compare} onClick={() => switchView(true)}>
                <Icon name="compare" />
                {t('metadataEditor.compare')}
              </button>
            </div>
          )}
        </div>
        <ControlRow className="song-toolbar">
          <nav aria-label={t('metadataEditor.tabsAria')}>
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
              onClick={() => leaveForm('lyrics')}
            >
              {t('metadataEditor.tabLyrics')}
            </button>
            <button
              disabled={formBusy || lyricsState.busy || !record}
              aria-pressed={tab === 'history'}
              onClick={() => leaveForm('history')}
            >
              {t('editHistory.title')}
            </button>
          </nav>
          {editing && record && (
            <ControlRow size="md" className="song-tools">
              <button
                type="button"
                disabled={locked}
                aria-label={t('onlineMetadataMatcher.findOnlineMetadata')}
                onClick={() => leaveForm('match')}
              >
                <Icon name="assistant" />
                <span>{t('onlineMetadataMatcher.findOnlineMetadata')}</span>
              </button>
              <Menu.Root modal={false}>
                <Menu.Trigger disabled={locked} aria-label={t('metadataEditor.more')}>
                  <Icon name="more" />
                </Menu.Trigger>
                <Menu.Portal container={dialog}>
                  <MenuSurface className="song-menu">
                    {record.source_stem && record.source_stem !== values.title && (
                      <Menu.Item
                        nativeButton
                        render={<button type="button" />}
                        title={record.source_stem}
                        onClick={() => {
                          setField('title', record.source_stem!);
                          document.getElementById(fieldPrefix + 'title')?.focus();
                        }}
                      >
                        {t('metadataEditor.fillFromFilename')}
                      </Menu.Item>
                    )}
                    {originalCode && (
                      <Menu.Item
                        nativeButton
                        render={<button type="button" />}
                        onClick={() => {
                          setField('track_number', String(Number(originalCode[1])));
                          document.getElementById(fieldPrefix + 'track_number')?.focus();
                        }}
                      >
                        {t('metadataEditor.fillFromOriginalCode', {
                          number: Number(originalCode[1]),
                        })}
                      </Menu.Item>
                    )}
                    <Menu.Item
                      nativeButton
                      render={<button type="button" />}
                      onClick={() => setShowFileInfo(true)}
                    >
                      {t('metadataEditor.viewFileAttributes')}
                    </Menu.Item>
                    <Menu.Item
                      nativeButton
                      render={<button type="button" />}
                      disabled={!overridden.length}
                      onClick={() => setConfirmation('reset')}
                    >
                      {t('metadataEditor.useAllFileValues')}
                    </Menu.Item>
                  </MenuSurface>
                </Menu.Portal>
              </Menu.Root>
            </ControlRow>
          )}
        </ControlRow>
      </div>
      <div className="scroll-dialog-body" ref={scrollBody}>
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
              <div hidden={panel !== 'edit'}>
                {fillNotice && (
                  <div className="metadata-fill-notice" role="status">
                    {fillNotice}
                  </div>
                )}
                {fieldGroup(primaryFields)}
                {sections.map(({ name, icon, hint, fields }) => {
                  const count = fields.filter((key) => localFields.includes(key)).length;
                  return (
                    <details className="song-section" key={name}>
                      <summary>
                        <Icon name={icon} />
                        {t(name)}
                        <span>{count ? t('metadataEditor.count', { count }) : t(hint)}</span>
                        <Icon name="down" />
                      </summary>
                      {fieldGroup(fields)}
                    </details>
                  );
                })}
              </div>
              {panel === 'match' && (
                <OnlineMetadataMatcher
                  libraryId={track.library_id}
                  trackId={track.id}
                  currentTitle={values.title || track.title}
                  currentArtist={values.artists?.split('\n')[0] || track.artists[0] || ''}
                  onApply={handleApplyOnlineSuggestion}
                />
              )}
              {preview && (
                <section className="metadata-diff" aria-label={t('metadataEditor.diffPreviewAria')}>
                  <h3>{t('metadataEditor.confirmChanges')}</h3>
                  <div className="song-before-after">
                    <span>{t('metadataEditor.field')}</span>
                    <span>{t('metadataEditor.before')}</span>
                    <span />
                    <span>{t('metadataEditor.after')}</span>
                  </div>
                  {fields
                    .filter((key) => localFields.includes(key))
                    .map((key) => (
                      <div key={key}>
                        <strong>{getLabel(key)}</strong>
                        <span>
                          {display(record.effective[key]) || t('metadataEditor.notFilled')}
                        </span>
                        <span aria-hidden="true">
                          <Icon name="forward" />
                        </span>
                        <span>
                          {display(next![key]) || t('metadataEditor.notFilled')}
                          {!overridden.includes(key) ? (
                            <small>{t('metadataEditor.sourceFileTag')}</small>
                          ) : (
                            sameValue(next![key], record.effective[key]) && (
                              <small>{t('metadataEditor.sourceManual')}</small>
                            )
                          )}
                        </span>
                      </div>
                    ))}
                  <p>{t('metadataEditor.noticeEffective')}</p>
                </section>
              )}
            </>
          ) : error ? (
            <p className="error song-load-error" role="alert">
              {error}
              <button onClick={load}>{t('metadataEditor.reload')}</button>
            </p>
          ) : (
            <div role="status" className="song-loading">
              {t('metadataEditor.loadingTrackInfo')}
              <div aria-hidden="true" className="song-fields">
                {primaryFields.map((key) => (
                  <span
                    key={key}
                    className="song-field"
                    data-compact={compactFields.includes(key)}
                  />
                ))}
              </div>
            </div>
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
                  <ControlRow size="lg" className="edit-recovery-actions">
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
                  </ControlRow>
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
        <ControlRow size="lg" className="editor-footer scroll-dialog-footer">
          {error && (
            <p className="error" role="alert">
              {error}{' '}
              <button className="text-button" disabled={formBusy} onClick={discardDraft}>
                {t('metadataEditor.reload')}
              </button>
            </p>
          )}
          {editing && (
            <span className="song-hint">
              <Icon name="info" />
              {localFields.length
                ? t('metadataEditor.count', { count: localFields.length })
                : t('metadataEditor.libraryOnly')}
            </span>
          )}
          <button
            disabled={locked}
            onClick={() => {
              if (editing) closeEditor();
              else setPanel('edit');
            }}
          >
            {editing ? t('metadataEditor.cancel') : t('metadataEditor.backToEdit')}
          </button>
          {panel !== 'match' && (!preview || !recovery) && (
            <button
              className="primary"
              disabled={locked || !localFields.length}
              onClick={() => (preview ? void save(record, overrides) : validate())}
            >
              {busy
                ? t('metadataEditor.saving')
                : preview
                  ? t('metadataEditor.saveChanges')
                  : t('metadataEditor.previewChanges')}
            </button>
          )}
        </ControlRow>
      )}
      {confirmation && (
        <ModalShell
          layout="custom"
          className="playlist-editor scroll-dialog song-confirm"
          aria-labelledby={confirmTitle}
          titleId={confirmTitle}
          title={t(
            confirmation === 'exit'
              ? 'common.discardUnsavedChanges'
              : 'metadataEditor.useAllFileValues',
          )}
          closeLabel={t('common.close')}
          onClose={() => setConfirmation(undefined)}
        >
          <div className="scroll-dialog-body">
            {t(confirmation === 'exit' ? 'metadataEditor.discardHint' : 'metadataEditor.resetHint')}
          </div>
          <ControlRow size="lg" className="editor-footer scroll-dialog-footer">
            <button data-initial-focus onClick={() => setConfirmation(undefined)}>
              {t('metadataEditor.keepEditing')}
            </button>
            <button
              className="danger"
              onClick={() => {
                if (confirmation === 'exit') return onClose();
                setConfirmation(undefined);
                setOverridden([]);
                setValues(
                  Object.fromEntries(fields.map((key) => [key, display(record!.observed[key])])),
                );
                setFillNotice('');
              }}
            >
              {t(confirmation === 'exit' ? 'metadataEditor.discard' : 'metadataEditor.resetAll')}
            </button>
          </ControlRow>
        </ModalShell>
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
    </ModalShell>
  );
}
