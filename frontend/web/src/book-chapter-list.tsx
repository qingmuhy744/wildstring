import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, time } from './api';
import { openModalDialog } from './modal-dialog';
import type { AudioChapter } from './book-session';
import './book-chapters-editor.css';

interface Visit {
  completed: boolean;
  fraction?: number;
  position_ms?: number;
}
interface History {
  incomplete: string[];
  reading: Record<number, Visit>;
  listening: Record<number, Visit>;
}

export function useChapterVisits(bookId: string | undefined, carrier: 'reading' | 'listening') {
  const [data, setData] = useState<{ id: string; history: History }>();
  useEffect(() => {
    if (!bookId) return;
    let request: AbortController;
    const load = () => {
      request?.abort();
      request = new AbortController();
      const { signal } = request;
      void api<History>(`/books/${encodeURIComponent(bookId)}/chapter-progress`, { signal })
        .then((history) => {
          if (signal.aborted) return;
          setData(
            Array.isArray(history?.incomplete) && history[carrier]
              ? { id: bookId, history }
              : undefined,
          );
        })
        .catch(() => {
          if (!signal.aborted) setData(undefined);
        });
    };
    load();
    window.addEventListener('focus', load);
    const saved = (event: Event) => {
      const path = (event as CustomEvent<string>).detail;
      if (path === `/books/${bookId}/${carrier}-progress` || path === `/books/${bookId}`) load();
    };
    window.addEventListener('book-chapter-saved', saved);
    return () => {
      request.abort();
      window.removeEventListener('focus', load);
      window.removeEventListener('book-chapter-saved', saved);
    };
  }, [bookId, carrier]);
  if (data && data.id === bookId) {
    return {
      entries: data.history[carrier],
      incomplete: data.history.incomplete.includes(carrier),
    };
  }
}

export function ReadingStatus({
  visits,
  index,
  active,
}: {
  visits: ReturnType<typeof useChapterVisits>;
  index: number;
  active: boolean;
}) {
  const { t } = useTranslation();
  if (!visits) return null;
  const visit = visits.entries[index];
  const label = visit?.completed
    ? t('bookshelf.chapterRead')
    : visit?.fraction
      ? t('bookshelf.readPercent', {
          percent: Math.max(1, Math.min(99, Math.floor(visit.fraction * 100))),
        })
      : visit || active
        ? t('bookshelf.chapterOpened')
        : visits.incomplete
          ? t('bookshelf.noRecord')
          : t('bookshelf.chapterUnread');
  return <span className="book-chapter-status tnum">{label}</span>;
}

export function AudioChapterList({
  bookId,
  positionMs,
  chapters,
  currentIndex,
  playing,
  onChoose,
}: {
  bookId: string;
  positionMs?: number;
  chapters: AudioChapter[];
  currentIndex?: number;
  playing?: boolean;
  onChoose: (index: number, position: number) => void;
}) {
  const { t } = useTranslation();
  const visits = useChapterVisits(bookId, 'listening');
  // Empty string is reserved for ungrouped chapters. Null means all sections.
  const [section, setSection] = useState<string | null>(null);
  const [query, setQuery] = useState('');
  const [showHidden, setShowHidden] = useState(false);
  const [locate, setLocate] = useState(0);
  const current = useRef<HTMLButtonElement>(null);
  const sections = [...new Set(chapters.flatMap((chapter) => chapter.section_title || []))];
  const groups = chapters.some((chapter) => !chapter.section_title) ? [...sections, ''] : sections;
  const hidden = chapters.filter((chapter) => chapter.hidden).length;
  const search = query.trim().toLocaleLowerCase();
  const visible = chapters.filter(
    (chapter) =>
      (showHidden || !chapter.hidden) &&
      (section === null ||
        !groups.includes(section) ||
        (chapter.section_title ?? '') === section) &&
      (!search || chapter.title.toLocaleLowerCase().includes(search)),
  );

  useEffect(() => {
    if (locate) {
      current.current?.focus({ preventScroll: true });
      current.current?.scrollIntoView({ block: 'nearest' });
    }
  }, [locate]);

  return (
    <>
      {sections.length > 0 && (
        <div className="book-chapter-groups" role="group" aria-label={t('bookshelf.sectionTitle')}>
          {[null, ...groups].map((group) => (
            <button
              type="button"
              key={group === null ? 'all' : `section:${group}`}
              aria-pressed={section === group}
              onClick={() => setSection(group)}
            >
              {group === null ? t('bookshelf.allSections') : group || t('bookshelf.ungrouped')}
            </button>
          ))}
        </div>
      )}
      {(chapters.length >= 20 || hidden > 0) && (
        <div className="book-chapter-tools">
          {chapters.length >= 20 && (
            <>
              <input
                type="search"
                value={query}
                onChange={(event) => setQuery(event.target.value)}
                aria-label={t('bookshelf.searchChapters')}
                placeholder={t('bookshelf.searchChapters')}
              />
              <button
                type="button"
                disabled={currentIndex === undefined}
                onClick={() => {
                  setSection(null);
                  setQuery('');
                  if (chapters.find((chapter) => chapter.chapter_index === currentIndex)?.hidden)
                    setShowHidden(true);
                  setLocate((value) => value + 1);
                }}
              >
                {t('bookshelf.locateChapter')}
              </button>
            </>
          )}
          {hidden > 0 && (
            <button
              type="button"
              className="tnum"
              aria-pressed={showHidden}
              onClick={() => setShowHidden(!showHidden)}
            >
              {t(showHidden ? 'bookshelf.hideHiddenChapters' : 'bookshelf.showHiddenChapters', {
                count: hidden,
              })}
            </button>
          )}
        </div>
      )}
      {visible.length ? (
        <ol className="book-detail-chapter-list">
          {visible.map((chapter) => {
            const active = currentIndex === chapter.chapter_index;
            const visit = visits?.entries[chapter.chapter_index];
            const position = (active ? positionMs : undefined) ?? visit?.position_ms ?? 0;
            const duration = chapter.duration_ms;
            const partial = position > 0 && position < duration && (active || !visit?.completed);
            const status = partial
              ? t('bookshelf.listenedTo', {
                  position: time(position / 1000),
                  duration: time(duration / 1000),
                })
              : visit?.completed || (duration > 0 && position >= duration)
                ? t('bookshelf.chapterPlayed')
                : active || visit
                  ? t('bookshelf.chapterOpened')
                  : !visits
                    ? null
                    : visits.incomplete
                      ? t('bookshelf.noRecord')
                      : t('bookshelf.chapterUnplayed');
            return (
              <li
                key={chapter.chapter_index}
                className={`book-detail-chapter-row ${active ? 'is-active' : ''}`}
              >
                <button
                  type="button"
                  className="book-detail-chapter-play"
                  aria-current={active || undefined}
                  ref={active ? current : undefined}
                  onClick={() => onChoose(chapter.chapter_index, partial ? position : 0)}
                >
                  <span className="book-detail-chapter-num tnum">
                    {active && playing ? '▶' : String(chapter.chapter_index + 1).padStart(2, '0')}
                  </span>
                  <span className="book-chapter-main">
                    <span className="book-detail-chapter-title">{chapter.title}</span>
                    {partial && (
                      <span aria-hidden="true" className="book-chapter-track">
                        <span style={{ width: `${(position / duration) * 100}%` }} />
                      </span>
                    )}
                  </span>
                  {status && <span className="book-chapter-status tnum">{status}</span>}
                  {chapter.hidden && (
                    <span className="book-hidden-chapter-label">
                      {t('bookshelf.hiddenChapter')}
                    </span>
                  )}
                  {!partial && (
                    <time className="book-detail-chapter-duration tnum">
                      {time(chapter.duration_ms / 1000)}
                    </time>
                  )}
                </button>
              </li>
            );
          })}
        </ol>
      ) : (
        <p role="status" className="muted">
          {t('bookshelf.noChaptersMatch')}
        </p>
      )}
    </>
  );
}

export function AudioChapterDrawer({
  bookId,
  positionMs,
  chapters,
  currentIndex,
  onChoose,
}: {
  bookId: string;
  positionMs?: number;
  chapters: AudioChapter[];
  currentIndex: number;
  onChoose: (index: number, position: number) => void;
}) {
  const { t } = useTranslation();
  const drawer = useRef<HTMLDialogElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  return (
    <>
      <button
        ref={trigger}
        type="button"
        aria-haspopup="dialog"
        onClick={() => {
          openModalDialog(drawer.current, { restoreFocus: false });
          setOpen(true);
        }}
      >
        {t('bookshelf.chapters')}
      </button>
      <dialog
        ref={drawer}
        onClose={() => {
          setOpen(false);
          if (trigger.current?.isConnected) trigger.current.focus({ preventScroll: true });
        }}
        className="book-chapter-dialog book-chapter-drawer"
        aria-label={t('bookshelf.chapters')}
      >
        <header className="book-chapter-dialog-header">
          <h2>{t('bookshelf.chapters')}</h2>
          <button type="button" onClick={() => drawer.current?.close()}>
            {t('bookshelf.close')}
          </button>
        </header>
        <div className="book-chapter-drawer-content">
          {open && (
            <AudioChapterList
              bookId={bookId}
              positionMs={positionMs}
              chapters={chapters}
              currentIndex={currentIndex}
              onChoose={(index, position) => {
                onChoose(index, position);
                drawer.current?.close();
              }}
            />
          )}
        </div>
      </dialog>
    </>
  );
}
