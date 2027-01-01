import { Icon } from './icons';
import { LoadingPlaceholder } from './ui/feedback';
import { ControlRow, Input, Button } from './ui/controls';
import type { OpenDrafts } from './agent-api';
import { useCallback, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, errorCodeMessage } from './api';
import type {
  AgentDraft,
  BookRules,
  BookRuleState,
  BookRulePreviewResponse,
  BookRuleSaveResponse,
  GenerateBookRuleResponse,
  SeriesValues,
} from './agent-api';
import { BookCurationConnectionField } from './book-curation-batch';
import { activeModelChoice, useModelConnections } from './model-connection';
import { notifyInboxChanged } from './notifications';
import { errorText } from './workspace-ui';
import './book-curation.css';

function series(value: SeriesValues) {
  return [value.series_name, value.series_index].filter((v) => v != null).join(' · ') || '—';
}
export function RulePreview({ preview }: { preview: BookRulePreviewResponse }) {
  const { t } = useTranslation();
  return (
    <div className="rule-preview">
      <p>{t('bookRules.scope')}</p>
      <p className="muted">
        {t('bookRules.protected', {
          locked: preview.skipped.locked_protected,
          sidecar: preview.skipped.sidecar_protected,
        })}
      </p>
      {preview.changes.length ? (
        <ul className="rule-changes">
          {preview.changes.map((c) => (
            <li key={c.book_id}>
              <strong>{c.title || c.book_id}</strong>
              <span>
                {series(c.before)} → {series(c.after)}
              </span>
            </li>
          ))}
        </ul>
      ) : (
        <p>{t('bookRules.empty')}</p>
      )}
    </div>
  );
}

export function BookRuleDraftPreview({ draft }: { draft: AgentDraft }) {
  const { t } = useTranslation();
  const {
    base_rules: base,
    proposed_rules: next,
    book_ids: ids,
    preview,
    apply_to_existing: apply,
  } = draft.payload as unknown as {
    base_rules: BookRules;
    proposed_rules: BookRules;
    book_ids: string[];
    preview: BookRulePreviewResponse;
    apply_to_existing: boolean;
  };
  const oldAliases = base.series_aliases ?? {},
    aliases = next.series_aliases ?? {};
  const oldWords = base.noise_words ?? [],
    words = next.noise_words ?? [];
  return (
    <section className="rule-review">
      <h3>{t('bookRules.diff')}</h3>
      <ul className="rule-diff">
        {Array.from(new Set([...Object.keys(oldAliases), ...Object.keys(aliases)]))
          .filter((key) => oldAliases[key] !== aliases[key])
          .map((key) => (
            <li key={key}>
              {t('bookRules.alias')} · {key} · {oldAliases[key] ?? '—'} → {aliases[key] ?? '—'}
            </li>
          ))}
        {words
          .filter((w) => !oldWords.includes(w))
          .map((w) => (
            <li key={'+' + w}>{t('bookRules.addedWord', { word: w })}</li>
          ))}
        {oldWords
          .filter((w) => !words.includes(w))
          .map((w) => (
            <li key={'-' + w}>{t('bookRules.removedWord', { word: w })}</li>
          ))}
      </ul>
      <p>
        {t(apply ? 'bookRules.apply' : 'bookRules.future')} ·{' '}
        {t('bookRules.evidence', { count: ids.length })}
      </p>
      <RulePreview preview={preview} />
    </section>
  );
}

export function GenerateRule({
  libraryId,
  sourceId,
  onDraft,
  onOpenDrafts,
}: {
  libraryId: string;
  sourceId?: string;
  onDraft?: (d: AgentDraft) => void;
  onOpenDrafts?: OpenDrafts;
}) {
  const { t, i18n } = useTranslation();
  const connections = useModelConnections();
  const enabled = connections.models;
  const [choice, setChoice] = useState(''),
    [instructions, setInstructions] = useState(''),
    [apply, setApply] = useState(false),
    [busy, setBusy] = useState(false),
    [status, setStatus] = useState(''),
    [error, setError] = useState('');
  const connectionId = activeModelChoice(enabled, choice);
  async function generate() {
    setBusy(true);
    setError('');
    setStatus('');
    try {
      const result = await api<GenerateBookRuleResponse>(
        `/agent/book-libraries/${encodeURIComponent(libraryId)}/rule-draft`,
        {
          method: 'POST',
          timeoutMs: 160000,
          body: JSON.stringify({
            connection_id: connectionId === 'auto' ? undefined : connectionId,
            instructions: instructions.trim() || null,
            apply_to_existing: apply,
            source_draft_id: sourceId,
            locale: i18n.language.startsWith('en') ? 'en' : 'zh',
          }),
        },
      );
      setStatus(result.status);
      if (result.status === 'pending') {
        notifyInboxChanged();
        onDraft?.(result.draft);
      }
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  }
  if (!enabled.length && !connections.loading && !connections.error) return null;
  return (
    <div className="rule-generator">
      {(!sourceId || enabled.length > 1) && (
        <BookCurationConnectionField
          connections={enabled}
          connectionId={connectionId}
          disabled={busy || !enabled.length}
          onConnection={setChoice}
        />
      )}
      {!sourceId && (
        <label>
          {t('bookCurationBatch.instructions')}
          <textarea
            rows={2}
            maxLength={1000}
            value={instructions}
            onChange={(e) => setInstructions(e.target.value)}
            disabled={busy}
          />
        </label>
      )}
      {!sourceId && (
        <label className="workspace-check">
          <input
            type="checkbox"
            checked={apply}
            disabled={busy}
            onChange={(e) => setApply(e.target.checked)}
          />
          {t('bookRules.apply')}
        </label>
      )}
      {busy || (connections.loading && !sourceId) ? (
        <LoadingPlaceholder as="p" role="status">
          {t('common.loading')}
        </LoadingPlaceholder>
      ) : connections.error ? (
        <p role="alert" className="error rule-inline-status">
          <span>{connections.error}</span>
          <button onClick={connections.reload}>{t('bookRules.retry')}</button>
        </p>
      ) : (
        !connections.loading && !connectionId && <p>{t('bookRules.noConnection')}</p>
      )}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      <ControlRow className="workspace-actions">
        <button disabled={busy || !connectionId} onClick={() => void generate()}>
          {t(sourceId ? 'bookRules.fromDraft' : 'bookRules.generate')}
        </button>
      </ControlRow>
      {status && (
        <p role="status" className="rule-inline-status">
          <span>{t(status === 'pending' ? 'bookRules.pending' : 'bookRules.clean')}</span>
          {status === 'pending' && onOpenDrafts && (
            <button onClick={() => onOpenDrafts()}>{t('bookRules.inbox')}</button>
          )}
        </p>
      )}
    </div>
  );
}

export function BookLibraryRules({
  id,
  libraryVersion,
  busy: occupied,
  onSaved,
  onOpenDrafts,
}: {
  id: string;
  libraryVersion: number;
  busy: boolean;
  onSaved: (version: number, appliedCount: number) => void;
  onOpenDrafts?: OpenDrafts;
}) {
  const { t } = useTranslation(),
    url = `/book-libraries/${encodeURIComponent(id)}/rules`;
  const [version, setVersion] = useState(0),
    [rows, setRows] = useState<[string, string][]>([]),
    [words, setWords] = useState<string[]>([]),
    [apply, setApply] = useState(false);
  const { models } = useModelConnections();
  const [preview, setPreview] = useState<BookRulePreviewResponse>(),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(''),
    [stale, setStale] = useState(false),
    [retry, setRetry] = useState(0),
    [ai, setAi] = useState(false),
    [reloaded, setReloaded] = useState(false);
  const loadedRules = useRef<string | null>(null);
  const syncRules = useCallback((state: BookRuleState, saved = false) => {
    const aliases = state.rules.series_aliases ?? {};
    const noise = state.rules.noise_words ?? [];
    const snapshot = JSON.stringify([
      Object.keys(aliases)
        .sort()
        .map((key) => [key, aliases[key]]),
      [...noise].sort(),
    ]);
    const rulesChanged = snapshot !== loadedRules.current;
    setVersion(state.version);
    if (rulesChanged || saved) {
      setRows(Object.entries(aliases));
      setWords(noise);
      setReloaded(!saved && loadedRules.current !== null);
      loadedRules.current = snapshot;
    }
    return rulesChanged;
  }, []);
  useEffect(() => {
    const controller = new AbortController();
    setError('');
    setPreview(undefined);
    void api<BookRuleState>(url, { signal: controller.signal })
      .then((state) => {
        if (controller.signal.aborted) return;
        syncRules(state);
      })
      .catch((e) => {
        if (!controller.signal.aborted) setError(errorText(e));
      });
    return () => controller.abort();
  }, [url, libraryVersion, retry, syncRules]);
  const aliasKeys = rows
    .map(([key]) => key.normalize('NFKC').trim().replace(/\s+/g, ' ').toLowerCase())
    .filter(Boolean);
  const duplicateAlias = new Set(aliasKeys).size !== aliasKeys.length;
  const valid =
    rows.every(([k, v]) => k.trim() && v.trim()) && !duplicateAlias && words.every((w) => w.trim());
  function changed() {
    setPreview(undefined);
    setReloaded(false);
    setError('');
  }
  async function submit(save: boolean) {
    setBusy(true);
    setError('');
    try {
      const body = {
        rules: {
          series_aliases: Object.fromEntries(
            rows.map(([key, value]) => [key.trim(), value.trim()]),
          ),
          noise_words: words.map((word) => word.trim()),
        },
        apply_to_existing: apply,
      };
      if (save) {
        const result = await api<BookRuleSaveResponse>(url, {
          method: 'PUT',
          body: JSON.stringify({ ...body, version, preview_digest: preview?.preview_digest }),
        });
        syncRules(result, true);
        setPreview(undefined);
        setApply(false);
        onSaved(result.version, result.applied_count);
      } else {
        if (stale) {
          const latest = await api<BookRuleState>(url);
          if (syncRules(latest)) {
            body.rules = {
              series_aliases: latest.rules.series_aliases ?? {},
              noise_words: latest.rules.noise_words ?? [],
            };
          }
        }
        setPreview(
          await api<BookRulePreviewResponse>(url + '/preview', {
            method: 'POST',
            body: JSON.stringify(body),
          }),
        );
        setStale(false);
      }
    } catch (e) {
      if (
        e instanceof ApiError &&
        (e.code === 'book_rule_preview_stale' || e.code === 'library_version_conflict')
      ) {
        setPreview(undefined);
        setStale(true);
        setError(
          errorCodeMessage(
            e.code === 'library_version_conflict' ? 'book_library_version_conflict' : e.code,
          ),
        );
      } else setError(errorText(e));
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className="book-library-rules" aria-label={t('bookRules.heading')}>
      <h3>{t('bookRules.heading')}</h3>
      {!version ? (
        error ? (
          <>
            <p role="alert" className="error">
              {error}
            </p>
            <button onClick={() => setRetry((r) => r + 1)}>{t('bookRules.retry')}</button>
          </>
        ) : (
          <LoadingPlaceholder as="p" role="status">
            {t('common.loading')}
          </LoadingPlaceholder>
        )
      ) : (
        <>
          <fieldset className="library-form-group" disabled={busy}>
            <legend>{t('bookRules.aliases')}</legend>
            {rows.map(([key, value], i) => (
              <div className="book-rule-alias-row" key={i}>
                <Input
                  aria-label={t('bookRules.alias')}
                  placeholder={t('bookRules.alias')}
                  maxLength={200}
                  value={key}
                  onChange={(e) => {
                    changed();
                    setRows(rows.map((r, n) => (n === i ? [e.target.value, value] : r)));
                  }}
                />
                <span aria-hidden="true">
                  <Icon name="forward" />
                </span>
                <Input
                  aria-label={t('bookRules.canonical')}
                  placeholder={t('bookRules.canonical')}
                  maxLength={200}
                  value={value}
                  onChange={(e) => {
                    changed();
                    setRows(rows.map((r, n) => (n === i ? [key, e.target.value] : r)));
                  }}
                />
                <Button
                  onClick={() => {
                    changed();
                    setRows(rows.filter((_, n) => n !== i));
                  }}
                >
                  {t('bookRules.remove')}
                </Button>
              </div>
            ))}
            {duplicateAlias && (
              <p role="alert" className="error">
                {t('errors.book_rule_alias_invalid')}
              </p>
            )}
            <Button
              disabled={rows.length >= 256}
              onClick={() => {
                changed();
                setRows([...rows, ['', '']]);
              }}
            >
              {t('bookRules.addAlias')}
            </Button>
          </fieldset>
          <fieldset className="library-form-group" disabled={busy}>
            <legend>{t('bookRules.words')}</legend>
            <div className="rule-words">
              {words.map((word, i) => (
                <div key={i}>
                  <Input
                    aria-label={t('bookRules.word')}
                    value={word}
                    maxLength={60}
                    onChange={(e) => {
                      changed();
                      setWords(words.map((w, n) => (n === i ? e.target.value : w)));
                    }}
                  />
                  <Button
                    onClick={() => {
                      changed();
                      setWords(words.filter((_, n) => n !== i));
                    }}
                  >
                    {t('bookRules.remove')}
                  </Button>
                </div>
              ))}
            </div>
            <Button
              disabled={words.length >= 64}
              onClick={() => {
                changed();
                setWords([...words, '']);
              }}
            >
              {t('bookRules.addWord')}
            </Button>
          </fieldset>
          <label className="workspace-check">
            <input
              type="checkbox"
              checked={apply}
              disabled={busy}
              onChange={(e) => {
                changed();
                setApply(e.target.checked);
              }}
            />
            {t('bookRules.apply')}
          </label>
          {busy && (
            <LoadingPlaceholder as="p" role="status">
              {t('common.loading')}
            </LoadingPlaceholder>
          )}
          {reloaded && <p role="status">{t('bookRules.reloaded')}</p>}
          {preview && <RulePreview preview={preview} />}
          {error && (
            <p role="alert" className="error">
              {error}
            </p>
          )}
          <ControlRow className="workspace-actions">
            <Button disabled={busy || !valid} onClick={() => void submit(false)}>
              {t(stale ? 'bookRules.repreview' : 'bookRules.preview')}
            </Button>
            <Button
              variant="primary"
              disabled={busy || occupied || !valid || stale || (apply && !preview)}
              onClick={() => void submit(true)}
            >
              {t('bookRules.save')}
            </Button>
          </ControlRow>
          {apply && !preview && !stale && !occupied && (
            <p className="muted">{t('bookRules.previewFirst')}</p>
          )}
          {occupied && <p role="status">{t('errors.library_task_busy')}</p>}
          {models.length > 0 && (
            <details open={ai} onToggle={(e) => setAi(e.currentTarget.open)}>
              <summary>{t('bookRules.ai')}</summary>
              {ai && <GenerateRule libraryId={id} onOpenDrafts={onOpenDrafts} />}
            </details>
          )}
        </>
      )}
    </section>
  );
}
