import { useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError } from './api';
import { Button, ControlRow, Input } from './ui/controls';
import { Drawer } from './ui/overlays';
import { Icon } from './icons';

export function useNarrowReader() {
  const [media] = useState(() => matchMedia('(width < 900px)'));
  const [narrow, setNarrow] = useState(media.matches);
  useEffect(() => {
    const resize = () => setNarrow(media.matches);
    media.addEventListener('change', resize);
    return () => media.removeEventListener('change', resize);
  }, [media]);
  return narrow;
}

export function ReaderSidePanel({
  narrow,
  open,
  title,
  className,
  onClose,
  children,
}: {
  narrow: boolean;
  open: boolean;
  title: string;
  className: string;
  onClose: () => void;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  if (narrow) {
    return (
      <Drawer open={open} title={title} className={className} onClose={onClose}>
        {children}
      </Drawer>
    );
  }
  if (!open) return null;
  return (
    <aside className={className} aria-label={title}>
      <ControlRow className="reader-side-heading">
        <strong>{title}</strong>
        <Button iconOnly variant="ghost" aria-label={t('common.close')} onClick={onClose}>
          <Icon name="close" />
        </Button>
      </ControlRow>
      {children}
    </aside>
  );
}

export type BookSearchResult<T> = {
  items: (T & { match_kind: 'exact' | 'semantic' })[];
  semantic_available: boolean;
};

export function BookSearchStatus({ available, pdf }: { available: boolean; pdf?: boolean }) {
  const { t } = useTranslation();
  return (
    <p role="status" className="muted book-sheet-status">
      {t(!available ? 'bookSemantic.keyword' : pdf ? 'bookSemantic.pdf' : 'bookSemantic.hybrid')}
    </p>
  );
}

export function useBookSearch<T extends { semantic_available: boolean }>(
  load: (term: string, signal: AbortSignal) => Promise<T>,
) {
  const [query, setQuery] = useState('');
  const [result, setResult] = useState<T>();
  const [state, setState] = useState<'ready' | 'loading' | 'failed' | 'denied'>('ready');
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);
  function edit(value: string) {
    request.current?.abort();
    setQuery(value);
    setResult(undefined);
    if (state !== 'denied') setState('ready');
  }
  const disabled = !query.trim() || state === 'loading' || state === 'denied';
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (disabled) return;
    event.currentTarget.querySelector('input')?.focus({ preventScroll: true });
    const controller = new AbortController();
    request.current = controller;
    setResult(undefined);
    setState('loading');
    try {
      const next = await load(query.trim(), controller.signal);
      if (controller.signal.aborted) return;
      setResult(next);
      setState('ready');
    } catch (error) {
      if (!controller.signal.aborted)
        setState(
          error instanceof ApiError && [401, 403].includes(error.status) ? 'denied' : 'failed',
        );
    }
  }
  return { query, edit, submit, disabled, state, result };
}

export function BookSearchForm({
  search,
  label,
  pdf,
}: {
  search: ReturnType<typeof useBookSearch>;
  label: string;
  pdf?: boolean;
}) {
  const { t } = useTranslation();
  const { state, result } = search;
  return (
    <>
      <ControlRow
        as="form"
        size="sm"
        className={pdf ? 'pdf-search-form' : 'book-search-form'}
        onSubmit={search.submit}
      >
        <Input
          data-initial-focus=""
          style={{ fontSize: 'var(--text-lg)' }}
          type="search"
          aria-label={label}
          placeholder={label}
          value={search.query}
          onChange={(event) => search.edit(event.target.value)}
          maxLength={200}
          required
        />
        <Button type="submit" disabled={search.disabled}>
          {t(
            state === 'loading'
              ? 'bookshelf.loading'
              : state === 'failed'
                ? 'bookshelf.retry'
                : 'bookshelf.search',
          )}
        </Button>
      </ControlRow>
      {(state === 'failed' || state === 'denied') && (
        <p role="alert">
          {t(
            state === 'denied'
              ? 'bookshelf.readDenied'
              : pdf
                ? 'pdf.searchError'
                : 'bookshelf.searchFailed',
          )}
        </p>
      )}
      {result && <BookSearchStatus available={result.semantic_available} pdf={pdf} />}
    </>
  );
}
