import { Button, ControlRow, Input, Select } from './ui/controls';
import { LoadingPlaceholder } from './ui/feedback';
import { useEffect, useId, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { batchCounts, type BatchResult } from './book-batch-dialog';
import './book-intake.css';

const statuses = ['pending', 'ignored', 'absorbed_description', 'imported_ebook', 'all'] as const;
type Filter = (typeof statuses)[number];
type Action = 'absorb_description' | 'import_ebook' | 'ignore';
type Resolution = { action: Action; book_id?: string; description?: string; add_pattern?: string };

interface SkippedFile {
  id: string;
  book_id: string | null;
  relative_path: string;
  status: Exclude<Filter, 'all'>;
  preview_text: string;
  cleaned_preview: string;
}

interface SkippedPage {
  items: SkippedFile[];
  total: number;
  pending_count: number;
}

interface BookTarget {
  id: string;
  title: string;
  has_ebook: boolean;
}

const pageSize = 25;

function SkippedFileRow({
  item,
  libraryId,
  detail,
  resolve,
  busy,
}: {
  item: SkippedFile;
  libraryId: string;
  detail?: { id: string; hasEbook: boolean };
  resolve: (resolution: Resolution) => Promise<void>;
  busy: boolean;
}) {
  const { t } = useTranslation();
  const id = useId();
  const [raw, setRaw] = useState(false);
  const [action, setAction] = useState<Exclude<Action, 'ignore'> | null>(null);
  const [description, setDescription] = useState('');
  const [target, setTarget] = useState('');
  const [chooseTarget, setChooseTarget] = useState(false);
  const [query, setQuery] = useState('');
  const [matches, setMatches] = useState<BookTarget[] | null>(null);
  const [searchError, setSearchError] = useState('');
  const preview = raw ? item.preview_text : item.cleaned_preview;
  const fileName = item.relative_path.slice(item.relative_path.lastIndexOf('/') + 1);
  const filenamePattern = fileName.replace(/[\[*?]/g, (char) => `[${char}]`);
  const needsPicker = !!action && !detail && chooseTarget;
  const search = needsPicker ? query.trim() : '';

  useEffect(() => {
    setMatches(null);
    setSearchError('');
    if (!search) return;
    const request = new AbortController();
    const params = new URLSearchParams({ library_id: libraryId, q: search, limit: '50' });
    void api<{ items: BookTarget[] }>(`/books?${params}`, { signal: request.signal })
      .then(({ items }) => {
        if (!request.signal.aborted) setMatches(items);
      })
      .catch((cause: Error) => {
        if (!request.signal.aborted) setSearchError(cause.message);
      });
    return () => request.abort();
  }, [libraryId, search]);

  function start(next: Exclude<Action, 'ignore'>) {
    setTarget(
      next === 'absorb_description'
        ? (item.book_id ?? '')
        : detail && !detail.hasEbook
          ? detail.id
          : '',
    );
    setChooseTarget(next === 'absorb_description' && !item.book_id && !detail);
    setQuery('');
    setDescription(item.cleaned_preview || item.preview_text);
    setAction(next);
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (action) {
      void resolve({
        action,
        ...(target ? { book_id: target } : {}),
        ...(action === 'absorb_description' ? { description } : {}),
      });
    }
  }

  return (
    <details className="book-intake-file">
      <summary>
        <span>{item.relative_path}</span>
        {item.status !== 'pending' && (
          <small className="muted">{t(`bookshelf.intake.status.${item.status}`)}</small>
        )}
      </summary>
      <div className="book-intake-file-body">
        <ControlRow
          className="book-intake-actions"
          role="group"
          aria-label={t('bookshelf.intake.preview')}
        >
          <Button type="button" aria-pressed={!raw} onClick={() => setRaw(false)}>
            {t('bookshelf.intake.cleaned')}
          </Button>
          <Button type="button" aria-pressed={raw} onClick={() => setRaw(true)}>
            {t('bookshelf.intake.original')}
          </Button>
        </ControlRow>
        <p className="book-intake-preview">{preview || t('bookshelf.intake.emptyPreview')}</p>
        {item.status === 'pending' && (
          <ControlRow className="book-intake-actions">
            <Button
              type="button"
              disabled={busy}
              aria-expanded={action === 'absorb_description'}
              onClick={() => start('absorb_description')}
            >
              {t('bookshelf.intake.absorb')}
            </Button>
            <Button
              type="button"
              disabled={busy}
              aria-expanded={action === 'import_ebook'}
              onClick={() => start('import_ebook')}
            >
              {t('bookshelf.intake.import')}
            </Button>
            <Button
              type="button"
              disabled={busy}
              onClick={() => void resolve({ action: 'ignore' })}
            >
              {t('bookshelf.intake.ignore')}
            </Button>
            {!detail && (
              <Button
                type="button"
                disabled={busy || filenamePattern.length > 200}
                onClick={() => void resolve({ action: 'ignore', add_pattern: filenamePattern })}
              >
                {t('bookshelf.intake.ignoreMatching')}
              </Button>
            )}
          </ControlRow>
        )}
        {item.status === 'pending' && action && (
          <form className="book-intake-confirm" onSubmit={submit}>
            {needsPicker && (
              <>
                <label htmlFor={`${id}-search`}>{t('bookshelf.intake.searchBook')}</label>
                <Input
                  id={`${id}-search`}
                  type="search"
                  maxLength={200}
                  value={query}
                  disabled={busy}
                  onChange={(event) => {
                    setQuery(event.target.value);
                    setTarget(action === 'absorb_description' ? (item.book_id ?? '') : '');
                  }}
                />
                {searchError ? (
                  <p role="alert" className="error">
                    {searchError}
                  </p>
                ) : search && matches === null ? (
                  <LoadingPlaceholder as="p" role="status">
                    {t('bookshelf.loading')}
                  </LoadingPlaceholder>
                ) : search &&
                  !matches?.some((book) => action !== 'import_ebook' || !book.has_ebook) ? (
                  <p className="muted">{t('bookshelf.intake.noBooksFound')}</p>
                ) : null}
              </>
            )}
            {(needsPicker || (detail && action === 'import_ebook')) && (
              <>
                <label htmlFor={`${id}-target`}>{t('bookshelf.intake.targetBook')}</label>
                <Select
                  aria-label={t('bookshelf.intake.targetBook')}
                  id={`${id}-target`}
                  required={action === 'absorb_description'}
                  value={target}
                  disabled={busy}
                  onValueChange={setTarget}
                  items={[
                    {
                      value: '',
                      label: t(
                        action === 'import_ebook'
                          ? 'bookshelf.intake.newBook'
                          : 'bookshelf.intake.chooseBook',
                      ),
                    },
                    ...(detail && !detail.hasEbook
                      ? [{ value: detail.id, label: t('bookshelf.intake.thisBook') }]
                      : []),
                    ...(!detail && item.book_id && action === 'absorb_description'
                      ? [{ value: item.book_id, label: t('bookshelf.intake.directoryBook') }]
                      : []),
                    ...(search
                      ? (matches
                          ?.filter((book) =>
                            action === 'import_ebook' ? !book.has_ebook : book.id !== item.book_id,
                          )
                          .map((book) => ({ value: book.id, label: book.title })) ?? [])
                      : []),
                  ]}
                />
              </>
            )}
            {!detail && !needsPicker && (
              <div className="book-intake-target">
                <span>
                  {t(
                    action === 'import_ebook'
                      ? 'bookshelf.intake.newBook'
                      : 'bookshelf.intake.directoryBook',
                  )}
                </span>
                <Button type="button" disabled={busy} onClick={() => setChooseTarget(true)}>
                  {t('bookshelf.intake.changeTarget')}
                </Button>
              </div>
            )}
            {action === 'absorb_description' && (
              <>
                <label htmlFor={`${id}-description`}>{t('bookshelf.field.description')}</label>
                <textarea
                  id={`${id}-description`}
                  value={description}
                  onChange={(event) => setDescription(event.target.value)}
                  rows={3}
                  maxLength={16000}
                  required
                  disabled={busy}
                />
              </>
            )}
            <ControlRow className="book-intake-actions">
              <Button
                type="submit"
                variant="primary"
                disabled={
                  busy || (action === 'absorb_description' && (!target || !description.trim()))
                }
              >
                {t(
                  action === 'absorb_description'
                    ? 'bookshelf.intake.saveDescription'
                    : 'bookshelf.intake.confirmImport',
                )}
              </Button>
              <Button type="button" disabled={busy} onClick={() => setAction(null)}>
                {t('common.cancel')}
              </Button>
            </ControlRow>
          </form>
        )}
      </div>
    </details>
  );
}

export function BookIntakeQueue({
  libraryId,
  detail,
  updateKey,
  onResolved,
}: {
  libraryId: string;
  detail?: { id: string; hasEbook: boolean };
  updateKey?: string;
  onResolved?: (resolution: Resolution) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const [filter, setFilter] = useState<Filter>('pending');
  const [offset, setOffset] = useState(0);
  const [page, setPage] = useState<SkippedPage | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [selected, setSelected] = useState<string[]>([]);
  const [batchResult, setBatchResult] = useState<BatchResult | null>(null);
  const [revision, setRevision] = useState(0);
  const bookId = detail?.id;
  const path = `/book-libraries/${libraryId}/skipped-files`;

  useEffect(() => {
    const request = new AbortController();
    setLoading(true);
    setError('');
    const params = new URLSearchParams({
      status: filter,
      limit: String(pageSize),
      offset: String(offset),
    });
    if (bookId) params.set('book_id', bookId);
    void api<SkippedPage>(`${path}?${params}`, { signal: request.signal })
      .then((result) => {
        if (request.signal.aborted) return;
        if (offset && offset >= result.total) {
          setOffset(Math.max(0, Math.floor((result.total - 1) / pageSize) * pageSize));
        } else {
          setPage(result);
          setSelected((current) =>
            current.filter((selectedId) =>
              result.items.some((item) => item.id === selectedId && item.status === 'pending'),
            ),
          );
          setLoading(false);
        }
      })
      .catch((cause: Error) => {
        if (!request.signal.aborted) {
          setError(cause.message);
          setLoading(false);
        }
      });
    return () => request.abort();
  }, [bookId, filter, offset, path, revision, updateKey]);

  async function resolve(item: SkippedFile, resolution: Resolution) {
    setError('');
    setBatchResult(null);
    setBusy(true);
    try {
      await api(`${path}/${item.id}/resolve`, {
        method: 'POST',
        body: JSON.stringify(resolution),
      });
      onResolved?.(resolution);
      setRevision((value) => value + 1);
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function resolveBatch(action: Action) {
    setError('');
    setBatchResult(null);
    setBusy(true);
    try {
      const result = await api<BatchResult>(`${path}/batch-resolve`, {
        method: 'POST',
        timeoutMs: 0,
        body: JSON.stringify({ item_ids: selected, action }),
      });
      setBatchResult(result);
      if (result.succeeded.length) onResolved?.({ action });
      setRevision((value) => value + 1);
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }

  if (detail && !page?.pending_count) return null;
  const pendingItems = !detail
    ? (page?.items.filter((item) => item.status === 'pending') ?? [])
    : [];

  const heading = t('bookshelf.intake.heading');
  const body = (
    <>
      {error && (
        <ControlRow className="book-intake-actions">
          <p role="alert" className="error">
            {error}
          </p>
          <Button type="button" onClick={() => setRevision((value) => value + 1)}>
            {t('bookshelf.intake.retry')}
          </Button>
        </ControlRow>
      )}
      {batchResult && (
        <p className="book-intake-batch-result tnum" role="status">
          {t('bookshelf.intake.batch.result', batchCounts(batchResult))}
        </p>
      )}
      {!!pendingItems.length && (
        <div className="book-intake-batch" role="group" aria-label={t('bookshelf.batch.manage')}>
          <ControlRow className="book-intake-actions tnum">
            <span role="status">
              {t('bookshelf.intake.batch.selected', { count: selected.length })}
            </span>
            <Button
              type="button"
              disabled={busy || selected.length === pendingItems.length}
              onClick={() => setSelected(pendingItems.map((item) => item.id))}
            >
              {t('bookshelf.intake.batch.selectPage')}
            </Button>
            <Button
              type="button"
              disabled={busy || !selected.length}
              onClick={() => setSelected([])}
            >
              {t('bookshelf.intake.batch.clear')}
            </Button>
          </ControlRow>
          <ControlRow className="book-intake-actions">
            {(['ignore', 'absorb_description', 'import_ebook'] as const).map((action) => (
              <Button
                key={action}
                type="button"
                disabled={busy || !selected.length}
                onClick={() => void resolveBatch(action)}
              >
                {t(`bookshelf.intake.batch.${action}`)}
              </Button>
            ))}
          </ControlRow>
        </div>
      )}
      {loading && !page ? (
        <LoadingPlaceholder as="p" role="status">
          {t('bookshelf.loading')}
        </LoadingPlaceholder>
      ) : page && !page.items.length && !error ? (
        <p className="muted">{t('bookshelf.intake.empty')}</p>
      ) : null}
      {page?.items.map((item) => {
        const row = (
          <SkippedFileRow
            key={item.id}
            item={item}
            libraryId={libraryId}
            detail={detail}
            busy={busy}
            resolve={(resolution) => resolve(item, resolution)}
          />
        );
        if (detail || item.status !== 'pending') return row;
        return (
          <div className="book-intake-selectable" key={item.id}>
            <label>
              <input
                type="checkbox"
                aria-label={t('bookshelf.intake.batch.selectItem', { path: item.relative_path })}
                checked={selected.includes(item.id)}
                disabled={busy}
                onChange={(event) =>
                  setSelected(
                    event.target.checked
                      ? [...selected, item.id]
                      : selected.filter((id) => id !== item.id),
                  )
                }
              />
            </label>
            {row}
          </div>
        );
      })}
      {page && page.total > pageSize && (
        <ControlRow className="book-intake-actions tnum">
          <Button
            type="button"
            disabled={!offset || busy || loading}
            onClick={() => {
              setPage(null);
              setSelected([]);
              setOffset(offset - pageSize);
            }}
          >
            {t('bookshelf.intake.previous')}
          </Button>
          <span>
            {offset + 1}–{Math.min(offset + pageSize, page.total)} / {page.total}
          </span>
          <Button
            type="button"
            disabled={offset + pageSize >= page.total || busy || loading}
            onClick={() => {
              setPage(null);
              setSelected([]);
              setOffset(offset + pageSize);
            }}
          >
            {t('bookshelf.intake.next')}
          </Button>
        </ControlRow>
      )}
    </>
  );

  return detail ? (
    <details className="book-intake book-intake-detail">
      <summary className="tnum">
        {t('bookshelf.intake.headingCount', { count: page?.pending_count })}
      </summary>
      <div className="book-intake-body">{body}</div>
    </details>
  ) : (
    <section className="book-intake" aria-labelledby={id}>
      <ControlRow className="book-intake-header">
        <h3 className="tnum" id={id}>
          {page ? t('bookshelf.intake.headingCount', { count: page.pending_count }) : heading}
        </h3>
        <label>
          {t('bookshelf.intake.filter')}
          <Select
            aria-label={t('bookshelf.intake.filter')}
            value={filter}
            disabled={busy}
            onValueChange={(selectedValue) => {
              setFilter(selectedValue as Filter);
              setPage(null);
              setSelected([]);
              setOffset(0);
            }}
            items={statuses.map((status) => ({
              value: status,
              label: t(`bookshelf.intake.status.${status}`),
            }))}
          />
        </label>
      </ControlRow>
      <div className="book-intake-body">{body}</div>
    </section>
  );
}
