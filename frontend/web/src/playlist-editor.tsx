import { Icon } from './icons';
import { ControlRow, Select } from './ui/controls';
import { useState, type FormEvent } from 'react';
import { api, ApiError, type Playlist, type SmartDefinition } from './api';
import { ModalShell } from './ui/overlays';
import { useTranslation } from 'react-i18next';

type Row = { field: string; operator: string; value: string; end: string };
const yearBounds = { min: 1, max: 9999, step: 1 };
const fields: Record<
  string,
  {
    label: string;
    type: 'text' | 'number' | 'boolean' | 'date';
    bounds?: typeof yearBounds;
  }
> = {
  title: { label: 'playlistEditor.fieldTitle', type: 'text' },
  artist: { label: 'playlistEditor.fieldArtist', type: 'text' },
  albumartist: { label: 'playlistEditor.fieldAlbumArtist', type: 'text' },
  album: { label: 'playlistEditor.fieldAlbum', type: 'text' },
  tag: { label: 'playlistEditor.fieldTag', type: 'text' },
  genre: { label: 'playlistEditor.fieldGenre', type: 'text' },
  lyricist: { label: 'playlistEditor.fieldLyricist', type: 'text' },
  composer: { label: 'playlistEditor.fieldComposer', type: 'text' },
  arranger: { label: 'playlistEditor.fieldArranger', type: 'text' },
  vocalist: { label: 'playlistEditor.fieldVocalist', type: 'text' },
  label: { label: 'playlistEditor.fieldLabel', type: 'text' },
  releaseYear: { label: 'playlistEditor.fieldReleaseYear', type: 'number', bounds: yearBounds },
  originalYear: { label: 'playlistEditor.fieldOriginalYear', type: 'number', bounds: yearBounds },
  filetype: { label: 'playlistEditor.fieldFormat', type: 'text' },
  duration: { label: 'playlistEditor.fieldDuration', type: 'number' },
  loved: { label: 'playlistEditor.fieldLoved', type: 'boolean' },
  playCount: { label: 'playlistEditor.fieldPlayCount', type: 'number' },
  listened: { label: 'playlistEditor.fieldListened', type: 'number' },
  lastPlayed: { label: 'playlistEditor.fieldLastPlayed', type: 'date' },
  dateAdded: { label: 'playlistEditor.fieldDateAdded', type: 'date' },
  dateLoved: { label: 'playlistEditor.fieldDateLoved', type: 'date' },
};
const operators: Record<string, string> = {
  is: 'playlistEditor.opIs',
  isNot: 'playlistEditor.opIsNot',
  contains: 'playlistEditor.opContains',
  notContains: 'playlistEditor.opNotContains',
  startsWith: 'playlistEditor.opStartsWith',
  endsWith: 'playlistEditor.opEndsWith',
  gt: 'playlistEditor.opGt',
  lt: 'playlistEditor.opLt',
  inTheRange: 'playlistEditor.opInRange',
  inTheLast: 'playlistEditor.opInTheLast',
  notInTheLast: 'playlistEditor.opNotInTheLast',
};
function choices(field: string) {
  switch (fields[field]?.type) {
    case 'boolean':
      return ['is'];
    case 'number':
      return ['gt', 'lt', 'is', 'isNot', 'inTheRange'];
    case 'date':
      return ['inTheLast', 'notInTheLast'];
    default:
      return ['contains', 'is', 'isNot', 'notContains', 'startsWith', 'endsWith'];
  }
}
function rowsFrom(definition: SmartDefinition | null): Row[] | null {
  if (!definition) return [{ field: 'artist', operator: 'contains', value: '', end: '' }];
  const rules = definition.all || definition.any || [];
  const rows: Row[] = [];
  for (const rule of rules) {
    const [operator, payload] = Object.entries(rule)[0] || [];
    if (!payload || typeof payload !== 'object' || Array.isArray(payload)) return null;
    const [field, value] = Object.entries(payload)[0] || [];
    if (!fields[field] || !choices(field).includes(operator)) return null;
    rows.push({
      field,
      operator,
      value: String(Array.isArray(value) ? value[0] : value),
      end: Array.isArray(value) ? String(value[1]) : '',
    });
  }
  return rows;
}
export function PlaylistEditor({
  initial,
  onClose,
  onSaved,
}: {
  initial: Playlist | null;
  onClose: () => void;
  onSaved: (playlist: Playlist) => Promise<void>;
}) {
  const { t } = useTranslation();
  const [name, setName] = useState(initial?.name || '');
  const [kind, setKind] = useState<'manual' | 'smart'>(
    initial?.kind === 'smart' ? 'smart' : 'manual',
  );
  const [rows, setRows] = useState<Row[]>(rowsFrom(initial?.definition || null) || []);
  const [match, setMatch] = useState<'all' | 'any'>(initial?.definition?.any ? 'any' : 'all');
  const [sort, setSort] = useState(initial?.definition?.sort || 'title');
  const [order, setOrder] = useState<'asc' | 'desc'>(initial?.definition?.order || 'asc');
  const [limit, setLimit] = useState(initial?.definition?.limit || 200);
  const [advanced, setAdvanced] = useState(rowsFrom(initial?.definition || null) === null);
  const [json, setJson] = useState(
    JSON.stringify(
      initial?.definition || {
        all: [{ is: { loved: true } }],
        sort: 'playCount',
        order: 'desc',
        limit: 200,
      },
      null,
      2,
    ),
  );
  const [saving, setSaving] = useState(false),
    [error, setError] = useState('');
  function definition(): SmartDefinition {
    if (advanced) return JSON.parse(json);
    return {
      [match]: rows.map((row) => {
        const type = fields[row.field].type;
        const value =
          type === 'boolean'
            ? row.value === 'true'
            : type === 'number' || type === 'date'
              ? Number(row.value)
              : row.value;
        return {
          [row.operator]: {
            [row.field]: row.operator === 'inTheRange' ? [value, Number(row.end)] : value,
          },
        };
      }),
      sort,
      order,
      limit,
    };
  }
  async function save(event: FormEvent) {
    event.preventDefault();
    setError('');
    setSaving(true);
    try {
      const body = {
        name,
        kind,
        definition: kind === 'smart' ? definition() : null,
        ...(initial ? { version: initial.version } : {}),
      };
      const list = await api<Playlist>(initial ? `/playlists/${initial.id}` : '/playlists', {
        method: initial ? 'PUT' : 'POST',
        body: JSON.stringify(body),
      });
      await onSaved(list);
    } catch (reason) {
      setError(
        reason instanceof SyntaxError
          ? t('playlistEditor.jsonInvalid')
          : reason instanceof ApiError && reason.status === 422
            ? t('playlistEditor.rulesInvalid')
            : reason instanceof ApiError
              ? reason.message
              : t('playlistEditor.saveFailed'),
      );
    } finally {
      setSaving(false);
    }
  }
  function update(index: number, change: Partial<Row>) {
    setRows((current) => current.map((row, i) => (i === index ? { ...row, ...change } : row)));
  }
  return (
    <ModalShell
      layout="custom"
      className="playlist-editor scroll-dialog"
      aria-label={initial ? t('playlistEditor.editTitle') : t('playlistEditor.newTitle')}
      title={initial ? t('playlistEditor.editTitle') : t('playlistEditor.newTitle')}
      closeLabel={t('playlistEditor.closeAria')}
      onClose={onClose}
      closeDisabled={saving}
    >
      <form className="scroll-dialog-frame" onSubmit={(event) => void save(event)}>
        <div className="scroll-dialog-body">
          <label>
            {t('playlistEditor.nameLabel')}
            <input
              autoFocus
              data-initial-focus
              required
              maxLength={100}
              aria-label={t('playlistEditor.nameAria')}
              value={name}
              onChange={(event) => setName(event.target.value)}
            />
          </label>
          <label>
            {t('playlistEditor.kindLabel')}
            <Select
              aria-label={t('playlistEditor.kindAria')}
              value={kind}
              disabled={!!initial}
              onValueChange={(selectedValue) => setKind(selectedValue as 'manual' | 'smart')}
              items={[
                { value: 'manual', label: t('playlistEditor.kindManualOption') },
                { value: 'smart', label: t('playlistEditor.kindSmartOption') },
              ]}
            />
          </label>
          {kind === 'smart' && (
            <fieldset className="smart-builder">
              <legend>{t('playlistEditor.rulesLegend')}</legend>
              {!advanced ? (
                <>
                  <Select
                    aria-label={t('playlistEditor.matchAria')}
                    value={match}
                    onValueChange={(selectedValue) => setMatch(selectedValue as 'all' | 'any')}
                    items={[
                      { value: 'all', label: t('playlistEditor.matchAll') },
                      { value: 'any', label: t('playlistEditor.matchAny') },
                    ]}
                  />
                  {rows.map((row, index) => (
                    <div className="rule-row" key={index}>
                      <Select
                        aria-label={t('playlistEditor.ruleFieldAria', { index: index + 1 })}
                        value={row.field}
                        onValueChange={(selectedValue) =>
                          update(index, {
                            field: selectedValue,
                            operator: choices(selectedValue)[0],
                            value: fields[selectedValue].type === 'boolean' ? 'true' : '',
                            end: '',
                          })
                        }
                        items={Object.entries(fields).map(([key, field]) => ({
                          value: key,
                          label: t(field.label),
                        }))}
                      />
                      <Select
                        aria-label={t('playlistEditor.ruleOperatorAria', { index: index + 1 })}
                        value={row.operator}
                        onValueChange={(selectedValue) =>
                          update(index, { operator: selectedValue })
                        }
                        items={choices(row.field).map((operator) => ({
                          value: operator,
                          label: t(operators[operator]),
                        }))}
                      />
                      {fields[row.field].type === 'boolean' ? (
                        <Select
                          aria-label={t('playlistEditor.ruleValueAria', { index: index + 1 })}
                          value={row.value}
                          onValueChange={(selectedValue) => update(index, { value: selectedValue })}
                          items={[
                            { value: 'true', label: t('playlistEditor.lovedTrue') },
                            { value: 'false', label: t('playlistEditor.lovedFalse') },
                          ]}
                        />
                      ) : (
                        <input
                          aria-label={t('playlistEditor.ruleValueAria', { index: index + 1 })}
                          type={fields[row.field].type === 'text' ? 'text' : 'number'}
                          step={fields[row.field].type === 'date' ? '1' : 'any'}
                          min={fields[row.field].type === 'date' ? '1' : undefined}
                          {...fields[row.field].bounds}
                          maxLength={256}
                          required
                          value={row.value}
                          onChange={(event) => update(index, { value: event.target.value })}
                          placeholder={row.field === 'filetype' ? 'flac / mp3 / m4a' : undefined}
                        />
                      )}
                      {row.operator === 'inTheRange' && (
                        <input
                          aria-label={t('playlistEditor.ruleEndAria', { index: index + 1 })}
                          required
                          type="number"
                          step="any"
                          {...fields[row.field].bounds}
                          value={row.end}
                          onChange={(event) => update(index, { end: event.target.value })}
                        />
                      )}
                      <button
                        type="button"
                        className="icon-button"
                        disabled={rows.length <= 1}
                        aria-label={t('playlistEditor.ruleDeleteAria', { index: index + 1 })}
                        onClick={() => setRows((current) => current.filter((_, i) => i !== index))}
                      >
                        <Icon name="close" />
                      </button>
                    </div>
                  ))}
                  <button
                    type="button"
                    className="text-button"
                    disabled={rows.length >= 30}
                    onClick={() =>
                      setRows((current) => [
                        ...current,
                        { field: 'title', operator: 'contains', value: '', end: '' },
                      ])
                    }
                  >
                    {t('playlistEditor.addRule')}
                  </button>
                  <div className="rule-sort">
                    <label>
                      {t('playlistEditor.sortLabel')}
                      <Select
                        aria-label={t('playlistEditor.sortAria')}
                        value={sort}
                        onValueChange={setSort}
                        items={[
                          'title',
                          'artist',
                          'album',
                          'duration',
                          'playCount',
                          'listened',
                          'lastPlayed',
                          'dateAdded',
                          'dateLoved',
                        ].map((field) => ({ value: field, label: t(fields[field].label) }))}
                      />
                    </label>
                    <label>
                      {t('playlistEditor.orderLabel')}
                      <Select
                        aria-label={t('playlistEditor.orderAria')}
                        value={order}
                        onValueChange={(selectedValue) => setOrder(selectedValue as 'asc' | 'desc')}
                        items={[
                          { value: 'asc', label: t('playlistEditor.orderAsc') },
                          { value: 'desc', label: t('playlistEditor.orderDesc') },
                        ]}
                      />
                    </label>
                    <label>
                      {t('playlistEditor.limitLabel')}
                      <input
                        type="number"
                        aria-label={t('playlistEditor.limitAria')}
                        min={1}
                        max={5000}
                        value={limit}
                        required
                        onChange={(event) => setLimit(Number(event.target.value))}
                      />
                    </label>
                  </div>
                  <button
                    type="button"
                    className="text-button"
                    onClick={() => {
                      setJson(JSON.stringify(definition(), null, 2));
                      setAdvanced(true);
                    }}
                  >
                    {t('playlistEditor.advancedButton')}
                  </button>
                </>
              ) : (
                <>
                  <label>
                    {t('playlistEditor.advancedLabel')}
                    <textarea
                      aria-label={t('playlistEditor.advancedAria')}
                      value={json}
                      onChange={(event) => setJson(event.target.value)}
                      rows={12}
                      maxLength={30000}
                      spellCheck={false}
                    />
                  </label>
                  <p className="muted">{t('playlistEditor.advancedHint')}</p>
                </>
              )}
              <p className="muted">{t('playlistEditor.smartHint')}</p>
            </fieldset>
          )}
        </div>
        <ControlRow size="lg" className="editor-footer scroll-dialog-footer">
          {error && (
            <p className="form-error" role="alert">
              {error}
            </p>
          )}
          <button type="button" onClick={onClose} disabled={saving}>
            {t('playlistEditor.cancel')}
          </button>
          <button className="primary" disabled={saving || !name.trim()}>
            {saving ? t('playlistEditor.saving') : t('playlistEditor.save')}
          </button>
        </ControlRow>
      </form>
    </ModalShell>
  );
}
