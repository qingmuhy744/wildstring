import { Select } from './ui/controls';
import { type FormEvent, useId, useEffect, useState, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { bookBackLabel } from './workspace-history';
import { api } from './api';
import { type Book, useCheckpoint } from './book-session';
import { readPreference, writePreference } from './user-preferences';
import './pdf-reader.css';

const PDF_ZOOM_KEY = 'reader-pdf-zoom';
const PDF_ZOOM_MIN = 0.5;
const PDF_ZOOM_MAX = 3;
const PDF_ZOOM_MAX_ENTRIES = 100;

function normalizePdfZoom(value: unknown): number {
  if (typeof value !== 'number' || !Number.isFinite(value)) return 1;
  const clamped = Math.min(PDF_ZOOM_MAX, Math.max(PDF_ZOOM_MIN, value));
  const rounded = Math.round(clamped * 100) / 100;
  return Math.abs(rounded - 1) < 0.005 ? 1 : rounded;
}

function loadPdfZoomMap(): Record<string, number> {
  const raw = readPreference(PDF_ZOOM_KEY);
  if (!raw) return {};
  try {
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    const result: Record<string, number> = {};
    for (const [id, value] of Object.entries(parsed)) {
      const normalized = normalizePdfZoom(value);
      if (normalized !== 1) result[id] = normalized;
    }
    return result;
  } catch {
    return {};
  }
}

function readBookPdfZoom(bookId: string): number {
  return loadPdfZoomMap()[bookId] ?? 1;
}

function saveBookPdfZoom(bookId: string, zoom: number) {
  const entries = loadPdfZoomMap();
  delete entries[bookId];
  const normalized = normalizePdfZoom(zoom);
  if (normalized !== 1) entries[bookId] = normalized;
  const keys = Object.keys(entries);
  while (keys.length > PDF_ZOOM_MAX_ENTRIES) {
    const oldest = keys.shift();
    if (oldest !== undefined) delete entries[oldest];
  }
  writePreference(PDF_ZOOM_KEY, JSON.stringify(entries));
}

type Ink = {
  tool: 'pen' | 'marker';
  family: 'pressure_pen' | 'marker' | 'highlighter' | 'dashed_line';
  color: number;
  size: number;
  epsilon?: number;
  opacity: number;
  inputs?: string;
  points?: [number, number][];
  pressures?: number[];
};

type SearchHit = {
  page: number;
  excerpt: string;
  rects: [number, number, number, number][];
};

type InkNote = {
  page: number;
  language: string;
  ink_version: number;
  effective_text: string;
  edited: boolean;
  bboxes?: [number, number, number, number][] | null;
};

// Match variable pressure strokes in 800-unit page width coordinates. Fill once so translucent joins do not darken.
function inkOutline(points: [number, number][], pressures: number[], size: number) {
  const sample = points.map(([x, y], i) => {
    const p = pressures[i] ?? 0.5;
    const r = Math.max(0.25, size * (0.35 + p * 0.65) * 0.5);
    return { x, y, r };
  });
  return sample
    .map(({ x, y, r }, i) => {
      const dot = `M${x - r} ${y}a${r} ${r} 0 1 1 ${2 * r} 0a${r} ${r} 0 1 1 ${-2 * r} 0Z`;
      if (!i) return dot;
      const prev = sample[i - 1];
      const dx = x - prev.x,
        dy = y - prev.y;
      const len = Math.hypot(dx, dy);
      if (!len) return dot;
      const nx = dy / len,
        ny = -dx / len;
      return (
        dot +
        `M${prev.x + nx * prev.r} ${prev.y + ny * prev.r}L${x + nx * r} ${y + ny * r}L${x - nx * r} ${y - ny * r}L${prev.x - nx * prev.r} ${prev.y - ny * prev.r}Z`
      );
    })
    .join('');
}

type PageMark = {
  spine_index: number;
  block_index: number;
  char_offset: number;
  reading_mode: 'paginated';
};

type Bookmark = { title: string; level: number; spine_index: number };

export function PdfContents({
  bookId,
  edition,
  page,
  onSelect,
}: {
  bookId: string;
  edition?: string;
  page?: number;
  onSelect: (index: number) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const panel = useRef<HTMLElement>(null);
  const [open, setOpen] = useState(false);
  const [items, setItems] = useState<Bookmark[]>();
  const [error, setError] = useState(false);
  const [retry, setRetry] = useState(0);
  const [query, setQuery] = useState('');
  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    const signal = controller.signal;
    const root = '/books/' + bookId + '/ebook/';
    setError(false);
    setItems(undefined);
    setQuery('');
    async function load() {
      const sha = edition ?? (await api<{ sha256: string }>(root + 'manifest', { signal })).sha256;
      const data = await api<Bookmark[]>(root + 'pdf/' + sha + '/outline', { signal });
      if (!signal.aborted) setItems(data);
    }
    void load().catch(() => {
      if (!signal.aborted) setError(true);
    });
    return () => controller.abort();
  }, [open, bookId, edition, retry]);
  const current = items?.reduce(
    (best, b) =>
      page !== undefined && b.spine_index <= page ? Math.max(best, b.spine_index) : best,
    -1,
  );
  const shared = items && items.filter((b) => b.spine_index === current).length > 1;
  useEffect(() => {
    if (open && items && !query)
      panel.current?.querySelector('[data-current-page]')?.scrollIntoView({ block: 'center' });
  }, [open, items, query, current]);
  const visible = items?.filter((b) =>
    b.title.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()),
  );
  return (
    <>
      <button type="button" popoverTarget={id} aria-expanded={open}>
        {t('bookshelf.contents')}
      </button>
      <aside
        className="pdf-contents"
        id={id}
        ref={panel}
        popover="auto"
        aria-label={t('bookshelf.contents')}
        onToggle={(e) => setOpen(e.currentTarget.matches(':popover-open'))}
        onKeyDown={(e) => e.stopPropagation()}
      >
        <div>
          <strong>{t('bookshelf.contents')}</strong>
          <button
            type="button"
            popoverTarget={id}
            popoverTargetAction="hide"
            aria-label={t('bookshelf.close')}
          >
            ×
          </button>
        </div>
        {error ? (
          <div role="alert">
            {t('bookshelf.contentsLoadFailed')}{' '}
            <button type="button" onClick={() => setRetry((n) => n + 1)}>
              {t('bookshelf.retry')}
            </button>
          </div>
        ) : !items ? (
          <span role="status">{t('pdf.loadingOutline')}</span>
        ) : !items.length ? (
          <p>{t('pdf.emptyOutline')}</p>
        ) : (
          <>
            <input
              type="search"
              aria-label={t('bookshelf.searchChapters')}
              placeholder={t('bookshelf.searchChapters')}
              value={query}
              onChange={(e) => setQuery(e.target.value)}
            />
            <div className="pdf-entries">
              {visible?.map((entry, i) => (
                <button
                  type="button"
                  key={i}
                  aria-current={!shared && entry.spine_index === current ? 'location' : undefined}
                  data-current-page={entry.spine_index === current || undefined}
                  style={{ paddingInlineStart: 10 + Math.min(entry.level, 4) * 14 }}
                  onClick={() => {
                    panel.current?.hidePopover();
                    onSelect(entry.spine_index);
                  }}
                >
                  <span>{entry.title}</span>
                  <small>{t('pdf.page', { number: entry.spine_index + 1 })}</small>
                </button>
              ))}
              {!visible?.length && <p>{t('bookshelf.noChaptersMatch')}</p>}
            </div>
          </>
        )}
      </aside>
    </>
  );
}

export function PdfReader({
  book,
  initialSpine,
  onClose,
  onProgressSaved,
}: {
  book: Book;
  initialSpine?: number | null;
  onClose?: () => void;
  onProgressSaved?: (value: NonNullable<Book['reading_progress']>) => void;
}) {
  const { t } = useTranslation();
  const root = '/books/' + book.id;
  const [page, setPage] = useState(0);
  const [edition, setEdition] = useState<string>();
  const [zoom, setZoomState] = useState(() => readBookPdfZoom(book.id));
  const setZoom = (next: number) => {
    const normalized = normalizePdfZoom(next);
    setZoomState(normalized);
    saveBookPdfZoom(book.id, normalized);
  };
  const [reload, setReload] = useState(0);
  const [failure, setFailure] = useState(false);
  const [size, setSize] = useState<{ width: number; height: number }>();
  const [ink, setInk] = useState<Ink[]>([]);
  const [searchOpen, setSearchOpen] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [searchHits, setSearchHits] = useState<SearchHit[]>([]);
  const [noteHits, setNoteHits] = useState<InkNote[]>([]);
  const [outlineHits, setOutlineHits] = useState<Bookmark[]>([]);
  const [searching, setSearching] = useState(false);
  const [searchError, setSearchError] = useState(false);
  const [searchedQuery, setSearchedQuery] = useState('');
  const [highlights, setHighlights] = useState<[number, number, number, number][]>([]);
  const [returnPage, setReturnPage] = useState<number | null>(null);
  const viewport = useRef<HTMLDivElement>(null);
  const count = book.ebook_summary!.spine_count;
  const start = useRef(initialSpine);
  const checkpoint = useCheckpoint<PageMark>(
    root + '/reading-progress',
    (saved) => {
      setPage(Math.min(count - 1, start.current ?? saved.spine_index));
      start.current = null;
    },
    book.reading_progress?.completed ? 'restart' : 'resume',
    0,
    (saved) => {
      if (saved.updated_at !== undefined)
        onProgressSaved?.({
          spine_index: saved.spine_index,
          chapter_title: saved.chapter_title ?? null,
          overall_ratio: saved.overall_ratio ?? 0,
          updated_at: saved.updated_at,
          completed: !!saved.completed,
        });
    },
  );
  const path =
    edition && checkpoint.ready ? root + '/ebook/pdf/' + edition + '/' + page : undefined;
  useEffect(() => {
    const controller = new AbortController();
    if (!edition)
      void api<{ sha256: string }>(root + '/ebook/manifest', { signal: controller.signal })
        .then((data) => setEdition(data.sha256))
        .catch(() => {
          if (!controller.signal.aborted) setFailure(true);
        });
    return () => controller.abort();
  }, [root, edition, reload]);
  useEffect(() => {
    if (!path) return;
    const request = new AbortController();
    const load = () =>
      void api<{ strokes: Ink[] }>(path + '/ink?include_geometry=1', { signal: request.signal })
        .then((data) => {
          if (!request.signal.aborted) setInk(data.strokes);
        })
        .catch(() => {
          if (!request.signal.aborted) setFailure(true);
        });
    load();
    window.addEventListener('focus', load);
    return () => {
      request.abort();
      window.removeEventListener('focus', load);
    };
  }, [path, reload]);
  // Keep the preview and ink in place while PDFium redraws only the visible rectangle.
  const detail = useRef<HTMLImageElement>(null);
  useEffect(() => {
    const frame = viewport.current;
    const layer = detail.current;
    const paper = layer?.parentElement;
    if (!frame || !layer || !paper || !path || !size) return;
    let timer: number;
    const refresh = () => {
      window.clearTimeout(timer);
      timer = window.setTimeout(() => {
        const box = paper.getBoundingClientRect();
        const view = frame.getBoundingClientRect();
        const left = Math.max(0, (view.left - box.left) / box.width);
        const top = Math.max(0, (view.top - box.top) / box.height);
        const right = Math.min(1, (view.left + frame.clientWidth - box.left) / box.width);
        const bottom = Math.min(1, (view.top + frame.clientHeight - box.top) / box.height);
        const ratio = Math.min(
          window.devicePixelRatio * 1.2,
          3200 / Math.max(view.width, view.height),
        );
        const edge = Math.min(24576, Math.ceil(Math.max(box.width, box.height) * ratio));
        if (edge <= Math.max(size.width, size.height) || right <= left || bottom <= top) {
          layer.removeAttribute('src');
          return;
        }
        const params = new URLSearchParams();
        for (const [key, value] of Object.entries({ edge, left, top, right, bottom }))
          params.set(key, String(value));
        layer.hidden = true;
        layer.style.left = left * 100 + '%';
        layer.style.top = top * 100 + '%';
        layer.style.width = (right - left) * 100 + '%';
        layer.style.height = (bottom - top) * 100 + '%';
        layer.src = '/api/v1' + path + '/detail.png?' + params;
      }, 160);
    };
    const observer = new ResizeObserver(refresh);
    observer.observe(paper);
    observer.observe(frame);
    frame.addEventListener('scroll', refresh);
    return () => {
      frame.removeEventListener('scroll', refresh);
      observer.disconnect();
      window.clearTimeout(timer);
    };
  }, [path, size]);
  function go(next: number, nextHighlights: [number, number, number, number][] = []) {
    if (next === page) {
      setHighlights(nextHighlights);
      return;
    }
    if (next < 0 || next >= count) return;
    setSize(undefined);
    setInk([]);
    setHighlights(nextHighlights);
    setFailure(false);
    setPage(next);
    viewport.current?.scrollTo(0, 0);
  }
  async function runSearch(event: FormEvent) {
    event.preventDefault();
    const term = searchQuery.trim();
    if (!edition || !term) return;
    setSearching(true);
    setSearchError(false);
    setSearchedQuery(term);
    try {
      const pdfRoot = root + '/ebook/pdf/' + edition;
      const [body, notes, outline] = await Promise.all([
        api<{ items: SearchHit[] }>(pdfRoot + '/search?q=' + encodeURIComponent(term)),
        api<{ items: InkNote[] }>(pdfRoot + '/ink-notes').catch(() => ({ items: [] as InkNote[] })),
        api<Bookmark[]>(pdfRoot + '/outline').catch(() => [] as Bookmark[]),
      ]);
      const needle = term.toLocaleLowerCase();
      setSearchHits(body.items);
      setNoteHits(
        notes.items.filter((item) => item.effective_text.toLocaleLowerCase().includes(needle)),
      );
      setOutlineHits(outline.filter((entry) => entry.title.toLocaleLowerCase().includes(needle)));
    } catch {
      setSearchError(true);
    } finally {
      setSearching(false);
    }
  }
  const viewHeight = size ? (800 * size.height) / size.width : 800;
  return (
    <div
      className="pdf-reader"
      onKeyDown={(event) => {
        if (
          event.target instanceof HTMLInputElement ||
          (event.target instanceof Element &&
            event.target.closest('[role="combobox"],[role="listbox"]'))
        )
          return;
        if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
          event.preventDefault();
          go(page + (event.key === 'ArrowRight' ? 1 : -1));
        }
      }}
    >
      <header>
        <button type="button" onClick={onClose}>
          {bookBackLabel(t)}
        </button>
        <strong>{book.title}</strong>
        {path && (
          <button
            type="button"
            aria-expanded={searchOpen}
            onClick={() => setSearchOpen((open) => !open)}
          >
            {t('pdf.search')}
          </button>
        )}
        {path && <PdfContents bookId={book.id} page={page} edition={edition} onSelect={go} />}
        <div>
          <button
            type="button"
            disabled={zoom <= 0.5}
            aria-label={t('pdf.less')}
            onClick={() => setZoom(zoom - 0.25)}
          >
            −
          </button>
          <button type="button" aria-label={t('pdf.fit')} onClick={() => setZoom(1)}>
            {Math.round(zoom * 100)}%
          </button>
          <button
            type="button"
            disabled={zoom >= 3}
            aria-label={t('pdf.more')}
            onClick={() => setZoom(zoom + 0.25)}
          >
            +
          </button>
        </div>
      </header>
      {checkpoint.error && (
        <div role="alert">
          {checkpoint.error.message}
          <button onClick={checkpoint.retry}>{t('bookshelf.retry')}</button>
        </div>
      )}
      {failure && (
        <div role="alert">
          {t('pdf.failed')}{' '}
          <button
            onClick={() => {
              setFailure(false);
              setReload((n) => n + 1);
            }}
          >
            {t('bookshelf.retry')}
          </button>
        </div>
      )}
      <div className="pdf-workspace">
        <div className="pdf-viewport" ref={viewport}>
          {!size && !failure && <p role="status">{t('pdf.loading')}</p>}
          {path && (
            <div
              className="pdf-page"
              style={{
                width: zoom * 100 + '%',
                maxWidth: size ? zoom * Math.min(1120, size.width) + 'px' : undefined,
              }}
            >
              <img
                key={path + ':' + reload}
                src={'/api/v1' + path + '/page.jpg'}
                alt={t('pdf.page', { number: page + 1 })}
                onError={() => setFailure(true)}
                onLoad={(e) => {
                  setSize({
                    width: e.currentTarget.naturalWidth,
                    height: e.currentTarget.naturalHeight,
                  });
                  if (!size && !checkpoint.error)
                    void checkpoint.save(
                      {
                        spine_index: page,
                        block_index: 0,
                        char_offset: 0,
                        reading_mode: 'paginated',
                      },
                      page === count - 1,
                    );
                }}
              />
              {size && (
                <img
                  className="pdf-detail"
                  ref={detail}
                  alt=""
                  hidden
                  onLoad={(e) => {
                    e.currentTarget.hidden = false;
                  }}
                />
              )}
              {size && (
                <svg viewBox={'0 0 800 ' + viewHeight} aria-hidden="true">
                  {highlights.map(([left, top, right, bottom], i) => (
                    <rect
                      key={'hl-' + i}
                      x={left * 800}
                      y={top * viewHeight}
                      width={(right - left) * 800}
                      height={(bottom - top) * viewHeight}
                      rx={2}
                      fill="var(--accent)"
                      fillOpacity={0.22}
                      stroke="var(--accent)"
                      strokeOpacity={0.6}
                      strokeWidth={1.2}
                    />
                  ))}
                  {ink.map(
                    ({ tool, family, points, pressures, color, size: strokeSize, opacity }, i) => {
                      if (!points?.length) return null;
                      const rgb =
                        '#' +
                        (color ?? (tool === 'pen' ? 0x2455ab : 0xffb400))
                          .toString(16)
                          .padStart(6, '0');
                      const alpha = opacity ?? (tool === 'pen' ? 1 : 0.42);
                      const widthVal = strokeSize ?? (tool === 'pen' ? 2.5 : 16);
                      if (family === 'pressure_pen' && pressures?.length === points.length)
                        return (
                          <path
                            key={i}
                            d={inkOutline(points, pressures, widthVal)}
                            fill={rgb}
                            fillOpacity={alpha}
                          />
                        );
                      const line = points.map(([x, y]) => [x, y].join(','));
                      return (
                        <polyline
                          key={i}
                          points={line.length === 1 ? line[0] + ' ' + line[0] : line.join(' ')}
                          fill="none"
                          stroke={rgb}
                          strokeOpacity={alpha}
                          strokeWidth={widthVal}
                          strokeLinecap={family === 'highlighter' ? 'butt' : 'round'}
                          strokeLinejoin="round"
                          strokeDasharray={
                            family === 'dashed_line'
                              ? `${Math.max(4, widthVal * 2)} ${Math.max(4, widthVal * 2)}`
                              : undefined
                          }
                        />
                      );
                    },
                  )}
                </svg>
              )}
            </div>
          )}
        </div>
        {searchOpen && (
          <aside className="pdf-search-pane" aria-label={t('pdf.search')}>
            <form onSubmit={runSearch} className="pdf-search-form">
              <input
                type="search"
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
                placeholder={t('pdf.searchPlaceholder')}
                aria-label={t('pdf.searchPlaceholder')}
              />
              <button type="submit" disabled={searching || !searchQuery.trim()}>
                {t('pdf.search')}
              </button>
              <button
                type="button"
                aria-label={t('bookshelf.close')}
                onClick={() => setSearchOpen(false)}
              >
                ×
              </button>
            </form>
            {returnPage !== null && returnPage !== page && (
              <button
                type="button"
                className="pdf-search-return"
                onClick={() => {
                  const target = returnPage;
                  setReturnPage(null);
                  go(target);
                }}
              >
                {t('pdf.returnToPage', { number: returnPage + 1 })}
              </button>
            )}
            {searchError && <div role="alert">{t('pdf.searchError')}</div>}
            <div className="pdf-search-results">
              {searchedQuery &&
                !searching &&
                !searchError &&
                !searchHits.length &&
                !noteHits.length &&
                !outlineHits.length && <p>{t('pdf.searchNoMatches')}</p>}
              {noteHits.length > 0 && (
                <section>
                  <h4>{t('pdf.searchNotes')}</h4>
                  {noteHits.map((note) => (
                    <button
                      type="button"
                      key={'note-' + note.page}
                      onClick={() => {
                        if (returnPage === null) setReturnPage(page);
                        go(note.page, note.bboxes ?? []);
                      }}
                    >
                      <small className="tnum">
                        {t('pdf.page', { number: note.page + 1 })}
                        {note.edited ? ' · ' + t('pdf.noteEdited') : ''}
                      </small>
                      <span>{note.effective_text}</span>
                    </button>
                  ))}
                </section>
              )}
              {outlineHits.length > 0 && (
                <section>
                  <h4>{t('pdf.searchOutline')}</h4>
                  {outlineHits.map((entry, idx) => (
                    <button
                      type="button"
                      key={'out-' + idx}
                      onClick={() => {
                        if (returnPage === null) setReturnPage(page);
                        go(entry.spine_index);
                      }}
                    >
                      <small className="tnum">
                        {t('pdf.page', { number: entry.spine_index + 1 })}
                      </small>
                      <span>{entry.title}</span>
                    </button>
                  ))}
                </section>
              )}
              {searchHits.length > 0 && (
                <section>
                  <h4>{t('pdf.searchBody')}</h4>
                  {searchHits.map((hit, idx) => (
                    <button
                      type="button"
                      key={'body-' + idx}
                      onClick={() => {
                        if (returnPage === null) setReturnPage(page);
                        go(hit.page, hit.rects);
                      }}
                    >
                      <small className="tnum">{t('pdf.page', { number: hit.page + 1 })}</small>
                      <span>{hit.excerpt}</span>
                    </button>
                  ))}
                </section>
              )}
            </div>
          </aside>
        )}
      </div>
      <footer>
        <button type="button" disabled={!page} onClick={() => go(page - 1)}>
          {t('pdf.prev')}
        </button>
        <div>
          <Select
            aria-label={t('pdf.choose')}
            value={String(page)}
            onValueChange={(selectedValue) => go(Number(selectedValue))}
            items={Array.from({ length: count }, (_, i) => ({
              value: String(i),
              label: String(i + 1),
            }))}
          />
          <span>/ {count}</span>
        </div>
        <button type="button" disabled={page + 1 >= count} onClick={() => go(page + 1)}>
          {t('pdf.next')}
        </button>
      </footer>
    </div>
  );
}
