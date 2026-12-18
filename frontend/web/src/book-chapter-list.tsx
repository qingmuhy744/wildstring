import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, time } from './api';
import { Icon } from './icons';
import { PlaybackIndicator } from './playback-indicator';
import { type PositionSource, usePlaybackPosition } from './playback-state';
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
  positionMs: snapshot,
  clock,
  inPlayer = false,
  chapters,
  currentIndex,
  playing,
  onChoose,
}: {
  bookId: string;
  positionMs?: number;
  clock?: PositionSource;
  inPlayer?: boolean;
  chapters: AudioChapter[];
  currentIndex?: number;
  playing?: boolean;
  onChoose: (index: number, position: number) => void;
}) {
  const { t } = useTranslation();
  const livePosition = usePlaybackPosition(clock);
  const positionMs = clock ? livePosition : snapshot;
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

  // Only the player's own scroll area follows the initial selection, never the bookshelf page.
  useLayoutEffect(() => {
    if (inPlayer) current.current?.scrollIntoView({ block: 'center' });
  }, [bookId, inPlayer]);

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
        <ol className="book-detail-chapter-list audio-chapters">
          {visible.map((chapter) => {
            const active = currentIndex === chapter.chapter_index;
            const visit = visits?.entries[chapter.chapter_index];
            const position = (active ? positionMs : undefined) ?? visit?.position_ms ?? 0;
            const duration = chapter.duration_ms;
            const partial = position > 0 && position < duration && (active || !visit?.completed);
            const done = !partial && (visit?.completed || (duration > 0 && position >= duration));
            const number = chapter.chapter_index + 1;
            const title = chapter.title.trim();
            const numeric = /^\d+$/.test(title) && Number(title) === number;
            const suffix = title.match(/^(.+?[^\s\d])([0-9]+)$/);
            const status = partial
              ? t('bookshelf.listenedTo', {
                  position: time(position / 1000),
                  duration: time(duration / 1000),
                })
              : done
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
                  data-completed={done || undefined}
                  ref={active ? current : undefined}
                  onClick={() => onChoose(chapter.chapter_index, partial ? position : 0)}
                >
                  <span className="book-chapter-symbol">
                    {active ? (
                      <PlaybackIndicator playing={!!playing} buffering={false} />
                    ) : done ? (
                      <svg
                        viewBox="0 0 24 24"
                        fill="none"
                        stroke="currentColor"
                        strokeWidth="2"
                        strokeLinecap="round"
                        strokeLinejoin="round"
                        aria-hidden="true"
                      >
                        <path d="m5 12 4 4 10-10" />
                      </svg>
                    ) : (
                      <Icon name="play" />
                    )}
                  </span>
                  <span className="book-chapter-main">
                    <span className="book-detail-chapter-title" title={chapter.title}>
                      {numeric ? (
                        t('bookshelf.chapterAt', { number })
                      ) : suffix && Number(suffix[2]) === number ? (
                        <>
                          {suffix[1]}
                          <span className="chapter-suffix tnum">{suffix[2]}</span>
                        </>
                      ) : (
                        title
                      )}
                    </span>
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
  compact = false,
  playing,
  bookId,
  positionMs,
  chapters,
  currentIndex,
  onChoose,
}: {
  compact?: boolean;
  playing?: boolean;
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
  const id = useId();
  const closePanel = () => {
    setOpen(false);
    trigger.current?.focus({ preventScroll: true });
  };
  const list = open && (
    <div className="book-chapter-drawer-content">
      <AudioChapterList
        key={bookId}
        inPlayer
        bookId={bookId}
        positionMs={positionMs}
        chapters={chapters}
        currentIndex={currentIndex}
        playing={playing}
        onChoose={(index, position) => {
          onChoose(index, position);
          if (!compact) drawer.current?.close();
        }}
      />
    </div>
  );
  if (compact) {
    return (
      <>
        <button
          ref={trigger}
          type="button"
          aria-controls={open ? id : undefined}
          aria-expanded={open}
          aria-label={t('bookshelf.chapters')}
          className={'icon-button' + (open ? ' active' : '')}
          onClick={() => setOpen(!open)}
        >
          ☷ <small>{chapters.length}</small>
        </button>
        {open && (
          <aside
            id={id}
            className="book-chapter-panel"
            aria-label={t('bookshelf.chapters')}
            onKeyDown={(event) => {
              if (event.key === 'Escape' && !event.nativeEvent.isComposing) {
                event.preventDefault();
                closePanel();
              }
            }}
          >
            <header>
              <h2>{t('bookshelf.chapters')}</h2>
              <button
                autoFocus
                type="button"
                className="icon-button"
                aria-label={t('bookshelf.close')}
                onClick={closePanel}
              >
                <Icon name="close" />
              </button>
            </header>
            {list}
          </aside>
        )}
      </>
    );
  }
  return (
    <>
      <button
        ref={trigger}
        type="button"
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => {
          openModalDialog(drawer.current, { restoreFocus: false });
          setOpen(true);
        }}
      >
        {t('bookshelf.chapters')}
      </button>
      <dialog
        ref={drawer}
        onClose={closePanel}
        className="book-chapter-dialog book-chapter-drawer"
        aria-label={t('bookshelf.chapters')}
      >
        <header className="book-chapter-dialog-header">
          <h2>{t('bookshelf.chapters')}</h2>
          <button type="button" onClick={() => drawer.current?.close()}>
            {t('bookshelf.close')}
          </button>
        </header>
        {list}
      </dialog>
    </>
  );
}
