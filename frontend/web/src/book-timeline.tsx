import { useMemo, type CSSProperties } from 'react';
import { useTranslation } from 'react-i18next';
import { time } from './api';
import type { AudioChapter, BookAudioSession } from './book-session';
import { restrictedRange } from './cast-output';
import { useSeekPreview } from './seek-preview';

// File offsets and the saved checkpoint stay chapter-relative. Hidden chapters take no space.
export function bookTimeline(chapters: AudioChapter[]) {
  let duration = 0;
  const spans = chapters.flatMap((chapter) => {
    if (chapter.hidden || !chapter.duration_ms) return [];
    const start = duration;
    duration += chapter.duration_ms;
    return [{ chapter, start, end: duration }];
  });
  return { duration, spans };
}

export function BookTimeline({
  session,
  positionMs,
  mini = false,
  reader = false,
}: {
  session: BookAudioSession;
  positionMs: number;
  mini?: boolean;
  reader?: boolean;
}) {
  const { t } = useTranslation();
  const { current, chapters, index } = session;
  const { duration, spans } = useMemo(() => bookTimeline(chapters ?? []), [chapters]);
  const span = spans.find((s) => s.chapter.chapter_index === index);
  const canSwitch = !reader && span && spans.length > 1;
  const whole = canSwitch && session.wholeBook;
  const max = whole ? duration : (current?.duration_ms ?? 0);
  const unit = mini ? 1000 : 1;
  const locate = (ms: number) => spans.find((s) => ms < s.end) ?? spans.at(-1)!;
  const { position, input, previewing } = useSeekPreview(
    (positionMs + (whole ? span.start : 0)) / unit,
    [session.book?.id, index, session.cast.activeTargetId, whole].join(':'),
    (value) => {
      const ms = Math.min(max, Math.round(value * unit));
      if (!whole) return session.seekToChapterMs(ms);
      const target = locate(ms);
      if (target === span) return session.seekToChapterMs(ms - target.start);
      session.choose(target.chapter.chapter_index, session.playing, ms - target.start);
    },
    1000 / unit,
  );
  const elapsed = Math.min(max, Math.round(position * unit));
  const preview = whole && previewing ? locate(elapsed) : null;
  const remaining = duration - (whole ? elapsed : (span?.start ?? 0) + elapsed);
  return (
    <div className={mini ? 'timeline book-timeline' : 'book-audio-timeline book-timeline'}>
      {canSwitch && (
        <div role="group" className="book-range-mode" aria-label={t('bookshelf.seekRange')}>
          <button type="button" aria-pressed={!whole} onClick={() => session.setWholeBook(false)}>
            {t('bookshelf.thisChapter')}
          </button>
          <button type="button" aria-pressed={!!whole} onClick={() => session.setWholeBook(true)}>
            {t('bookshelf.entireBook')}
          </button>
        </div>
      )}
      <time className="book-time">{time(elapsed / 1000)}</time>
      <div className="book-seek-track">
        <input
          type="range"
          className="book-audio-scrubber"
          {...input}
          {...restrictedRange(!session.canSeek && t('cast.noSeek'))}
          aria-label={
            mini
              ? t('playerPage.progressAria')
              : whole
                ? t('bookshelf.bookProgress')
                : current?.title
          }
          aria-valuetext={t('playerPage.progressTimeAria', {
            elapsed: time(elapsed / 1000),
            total: time(max / 1000),
          })}
          min={0}
          max={max / unit || 1}
          step={mini ? 0.1 : 1}
          value={elapsed / unit}
          style={{ '--played': (max ? (elapsed / max) * 100 : 0) + '%' } as CSSProperties}
          disabled={!current}
        />
        {whole && spans.length <= 60 && (
          <span aria-hidden="true" className="book-ticks">
            {spans.slice(1).map((s) => (
              <i key={s.start} style={{ left: (s.start / duration) * 100 + '%' }} />
            ))}
          </span>
        )}
        {preview && (
          <output className="book-seek-target">
            {preview.chapter.title} · {time((elapsed - preview.start) / 1000)}
          </output>
        )}
      </div>
      <time className="book-time">{time(max / 1000)}</time>
      {mini && (
        <span className="book-bar-remaining">
          {t('bookshelf.timeRemaining', { time: time(Math.max(0, remaining) / 1000) })}
        </span>
      )}
    </div>
  );
}
