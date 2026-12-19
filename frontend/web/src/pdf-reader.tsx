import { useEffect, useState, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { type Book, useCheckpoint } from './book-session';
import './pdf-reader.css';

type Ink = { color?: number; width?: number; tool: 'pen' | 'marker'; points: [number, number][] };
type PageMark = {
  spine_index: number;
  block_index: number;
  char_offset: number;
  reading_mode: 'paginated';
};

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
  const [zoom, setZoom] = useState(1);
  const [reload, setReload] = useState(0);
  const [failure, setFailure] = useState(false);
  const [size, setSize] = useState<{ width: number; height: number }>();
  const [ink, setInk] = useState<Ink[]>([]);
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
      void api<{ strokes: Ink[] }>(path + '/ink', { signal: request.signal })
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
  function go(next: number) {
    if (next === page || next < 0 || next >= count) return;
    setSize(undefined);
    setInk([]);
    setFailure(false);
    setPage(next);
    viewport.current?.scrollTo(0, 0);
  }
  const scale = size ? size.width / 800 : 1;
  return (
    <div
      className="pdf-reader"
      onKeyDown={(event) => {
        if (event.target instanceof HTMLInputElement || event.target instanceof HTMLSelectElement)
          return;
        if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
          event.preventDefault();
          go(page + (event.key === 'ArrowRight' ? 1 : -1));
        }
      }}
    >
      <header>
        <button type="button" onClick={onClose}>
          {t('bookshelf.backToBook')}
        </button>
        <strong>{book.title}</strong>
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
              <svg viewBox={'0 0 ' + size.width + ' ' + size.height} aria-hidden="true">
                {ink.map(({ tool, points, color, width }, i) => {
                  const line = points.map(([x, y]) => [x * size.width, y * size.height].join(','));
                  return (
                    <polyline
                      key={i}
                      points={line.length === 1 ? line[0] + ' ' + line[0] : line.join(' ')}
                      fill="none"
                      stroke={
                        '#' +
                        (color ?? (tool === 'pen' ? 0x2455ab : 0xffb400))
                          .toString(16)
                          .padStart(6, '0')
                      }
                      strokeOpacity={tool === 'pen' ? 1 : 0.42}
                      strokeWidth={(width ?? (tool === 'pen' ? 2.5 : 16)) * scale}
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    />
                  );
                })}
              </svg>
            )}
          </div>
        )}
      </div>
      <footer>
        <button type="button" disabled={!page} onClick={() => go(page - 1)}>
          {t('pdf.prev')}
        </button>
        <div>
          <select
            aria-label={t('pdf.choose')}
            value={page}
            onChange={(e) => go(Number(e.target.value))}
          >
            {Array.from({ length: count }, (_, i) => (
              <option key={i} value={i}>
                {i + 1}
              </option>
            ))}
          </select>
          <span>/ {count}</span>
        </div>
        <button type="button" disabled={page + 1 >= count} onClick={() => go(page + 1)}>
          {t('pdf.next')}
        </button>
      </footer>
    </div>
  );
}
