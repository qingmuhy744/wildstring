import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { time } from './api';
import type { AudioChapter } from './book-reader';
import './book-chapters-editor.css';

export function AudioChapterList({
  chapters,
  currentIndex,
  playing,
  onChoose,
}: {
  chapters: AudioChapter[];
  currentIndex?: number;
  playing?: boolean;
  onChoose: (index: number) => void;
}) {
  const { t } = useTranslation();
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
                  onClick={() => onChoose(chapter.chapter_index)}
                >
                  <span className="book-detail-chapter-num tnum">
                    {active && playing ? '▶' : String(chapter.chapter_index + 1).padStart(2, '0')}
                  </span>
                  <span className="book-detail-chapter-title">{chapter.title}</span>
                  {chapter.hidden && (
                    <span className="book-hidden-chapter-label">
                      {t('bookshelf.hiddenChapter')}
                    </span>
                  )}
                  <time className="book-detail-chapter-duration tnum">
                    {time(chapter.duration_ms / 1000)}
                  </time>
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
  chapters,
  currentIndex,
  onChoose,
}: {
  chapters: AudioChapter[];
  currentIndex: number;
  onChoose: (index: number) => void;
}) {
  const { t } = useTranslation();
  const drawer = useRef<HTMLDialogElement>(null);
  const [open, setOpen] = useState(false);
  return (
    <>
      <button
        type="button"
        aria-haspopup="dialog"
        onClick={() => {
          drawer.current?.showModal();
          setOpen(true);
        }}
      >
        {t('bookshelf.chapters')}
      </button>
      <dialog
        ref={drawer}
        onClose={() => setOpen(false)}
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
              chapters={chapters}
              currentIndex={currentIndex}
              onChoose={(index) => {
                onChoose(index);
                drawer.current?.close();
              }}
            />
          )}
        </div>
      </dialog>
    </>
  );
}
