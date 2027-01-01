import { ControlRow, Select } from './ui/controls';
import { LoadingPlaceholder, Progress } from './ui/feedback';
import { useModelConnections } from './model-connection';
import {
  type CSSProperties,
  type ReactNode,
  memo,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import { ListeningRecap } from './book-listening-recap';
import { BookSearchForm, type BookSearchResult, useBookSearch } from './book-search';
import { useArtworkBackdrop } from './cover';
import { Artwork } from './ui/artwork';
import { Icon } from './icons';
import { api, time } from './api';
import { BookAudio, type AudioChapter, type Book, type BookAudioSession } from './book-session';
import { AudioChapterList } from './book-chapter-list';
import { matchingChapter, type EbookChapter } from './book-reader';
import { ModalShell } from './ui/overlays';
import { visibleInterval } from './visible-interval';
import type { ContentMode } from './podcast-transcription';
import { TranscriptionMode } from './transcription-mode';
import type { Segment } from './podcast-transcript';
import './book-stage.css';

type ChapterData = {
  can_transcribe: boolean;
  content_mode?: ContentMode;
  configured: boolean;
  remote: boolean;
  segments: Segment[] | null;
  job: {
    id: string;
    status: string;
    stage: string;
    progress_chunk: number;
    total_chunks: number;
  } | null;
};
type Paragraph = { text: string; block_index?: number; start?: number; end?: number };
type ParagraphAnchor = {
  block_index: number;
  segment_index: number;
  start_ms: number;
  end_ms: number;
};
type ReferenceMatch = {
  status: string;
  range?: [number, number] | null;
  aligned_spine?: number | null;
  paragraph_anchors?: ParagraphAnchor[];
};

function FollowText({
  rows,
  session,
  children,
}: {
  rows: Paragraph[];
  session: BookAudioSession;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const body = useRef<HTMLDivElement>(null);
  const [following, setFollowing] = useState(true);
  const clock = session.positionMs;
  const timed = useMemo(
    () =>
      rows.flatMap((row, i) =>
        row.start === undefined ? [] : [{ i, start: row.start, end: row.end! }],
      ),
    [rows],
  );
  useEffect(() => {
    const root = body.current!;
    let current: Element | undefined;
    function update() {
      const now = clock.read() / 1000;
      let lo = 0,
        hi = timed.length;
      while (lo < hi) {
        const mid = (lo + hi) >>> 1;
        if (timed[mid].start <= now) lo = mid + 1;
        else hi = mid;
      }
      const line = timed[lo - 1];
      const next = line && line.end > now ? root.children[line.i] : undefined;
      if (next === current) return;
      current?.removeAttribute('aria-current');
      current = next;
      current?.setAttribute('aria-current', 'time');
      if (current && following) {
        const delta =
          current.getBoundingClientRect().top -
          root.getBoundingClientRect().top -
          Math.max(0, (root.clientHeight - current.clientHeight) / 2);
        root.scrollBy({
          top: delta,
          behavior:
            Math.abs(delta) > root.clientHeight ||
            matchMedia('(prefers-reduced-motion: reduce)').matches
              ? 'instant'
              : 'smooth',
        });
      }
    }
    update();
    const stop = clock.subscribe(update);
    return () => {
      stop();
      current?.removeAttribute('aria-current');
    };
  }, [clock, timed, following]);
  return (
    <>
      {(timed.length > 0 || children) && (
        <ControlRow size="sm" className="book-stage-actions">
          {children}
          {timed.length > 0 && (
            <button
              className="text-button book-follow"
              type="button"
              aria-pressed={following}
              onClick={() => setFollowing(!following)}
            >
              {t(following ? 'podcastStage.follow' : 'podcastStage.return')}
            </button>
          )}
        </ControlRow>
      )}
      <div
        className="book-follow-body"
        ref={body}
        tabIndex={0}
        onWheel={() => setFollowing(false)}
        onTouchMove={() => setFollowing(false)}
        onKeyDown={(e) => {
          if (['PageDown', 'PageUp', 'ArrowDown', 'ArrowUp', 'Home', 'End'].includes(e.key))
            setFollowing(false);
        }}
      >
        {rows.map(({ start, text }, i) =>
          start === undefined ? (
            <p key={i}>{text}</p>
          ) : (
            <button
              type="button"
              key={i}
              disabled={!session.canSeek}
              onClick={() => session.seekToChapterMs(Math.round(start * 1000))}
            >
              <time>{time(start)}</time>
              <span>{text}</span>
            </button>
          ),
        )}
      </div>
    </>
  );
}

const ChapterReading = memo(function ChapterReading({
  book,
  chapter,
  session,
  original,
  onJump,
}: {
  book: Book;
  chapter: AudioChapter;
  session: BookAudioSession;
  original: boolean;
  onJump: (index: number, ms: number) => void;
}) {
  const { t } = useTranslation();
  const [data, setData] = useState<ChapterData>();
  const [text, setText] = useState<{
    title: string;
    blocks: Paragraph[];
    spine_index: number;
  } | null>();
  const [error, setError] = useState('');
  const [originalError, setOriginalError] = useState(false);
  const [summary, setSummary] = useState('');
  useEffect(() => {
    if (!summary) return;
    const timer = window.setTimeout(() => setSummary(''), 5000);
    return () => window.clearTimeout(timer);
  }, [summary]);
  const [busy, setBusy] = useState(false);
  const [reload, refresh] = useState(0);
  const [mode, setMode] = useState<ContentMode>();
  const [force, setForce] = useState(false);
  const [spines, setSpines] = useState<EbookChapter[]>([]);
  const [spine, chooseSpine] = useState<number>();
  const [refMatch, setRefMatch] = useState<ReferenceMatch | null>(null);
  const [batch, setBatch] = useState(false);
  const [selected, select] = useState<number[]>([]);
  const base = '/books/' + encodeURIComponent(book.id);
  const search = useBookSearch((term, signal) =>
    api<BookSearchResult<{ chapter_index: number; start: number; text: string }>>(
      base + '/audiobook/transcripts/search?q=' + encodeURIComponent(term),
      { signal },
    ),
  );
  const index = chapter.chapter_index;
  const chosenMode = mode ?? data?.content_mode ?? 'audiobook';
  const status = data?.job?.status;
  const pending = status === 'queued' || status === 'running';
  useEffect(() => {
    const request = new AbortController();
    const signal = request.signal;
    const load = async () => {
      try {
        const next = await api<ChapterData>(base + '/audiobook/transcripts/' + index, { signal });
        if (!signal.aborted) {
          setData(next);
          setError('');
        }
      } catch {
        if (!signal.aborted) setError(t('podcastStage.loadTranscriptFailed'));
      }
    };
    void load();
    const stop = pending ? visibleInterval(load, 5000) : undefined;
    return () => {
      request.abort();
      stop?.();
    };
  }, [base, index, pending, reload, t]);
  useEffect(() => {
    if (!original) return;
    const request = new AbortController();
    const signal = request.signal;
    setText(undefined);
    setRefMatch(null);
    void (async () => {
      const manifestPromise = api<{ chapters: EbookChapter[] }>(base + '/ebook/manifest', {
        signal,
      });
      const refUrl =
        base +
        '/audiobook/transcripts/' +
        index +
        '/reference' +
        (spine !== undefined ? '?reference_spine=' + encodeURIComponent(String(spine)) : '');
      const refPromise = api<ReferenceMatch>(refUrl, { signal }).catch(() => null);
      const [{ chapters }, initialRef] = await Promise.all([manifestPromise, refPromise]);
      if (signal.aborted) return;
      const readable = chapters.filter((c) => !c.is_group);
      setSpines(readable);
      const candidate = matchingChapter(readable, chapter.title, index);
      const match =
        readable.find((c) => c.spine_index === spine) ??
        readable.find((c) => c.spine_index === initialRef?.aligned_spine) ??
        (candidate.method === 'title' ? candidate.chapter : readable[index]) ??
        readable[0];
      if (!match) {
        setText(null);
        return;
      }
      const needsRefetch =
        initialRef !== null &&
        initialRef.status !== 'no_transcript' &&
        initialRef.aligned_spine !== match.spine_index &&
        (data?.segments?.length ?? 0) > 0;
      const [content, resolvedRef] = await Promise.all([
        api<{ title: string; blocks: Paragraph[]; spine_index: number }>(
          base + '/ebook/chapters/' + match.spine_index,
          { signal },
        ),
        needsRefetch
          ? api<ReferenceMatch>(
              base +
                '/audiobook/transcripts/' +
                index +
                '/reference?reference_spine=' +
                encodeURIComponent(String(match.spine_index)),
              { signal },
            ).catch(() => initialRef)
          : Promise.resolve(initialRef),
      ]);
      if (!signal.aborted) {
        setRefMatch(resolvedRef);
        setText(content);
      }
    })().catch(() => {
      if (!signal.aborted) setOriginalError(true);
    });
    return () => request.abort();
  }, [base, chapter.title, data?.segments?.length, index, original, reload, spine, t]);
  const rows = useMemo(() => {
    if (!original) return data?.segments;
    if (!text) return text;
    const anchorMap = new Map<number, ParagraphAnchor>();
    for (const anchor of refMatch?.paragraph_anchors ?? []) {
      anchorMap.set(anchor.block_index, anchor);
    }
    return text.blocks
      .filter((b) => b.text)
      .map((block): Paragraph => {
        const anchor =
          block.block_index !== undefined ? anchorMap.get(block.block_index) : undefined;
        return anchor
          ? { text: block.text, start: anchor.start_ms / 1000, end: anchor.end_ms / 1000 }
          : { text: block.text };
      });
  }, [text, data?.segments, original, refMatch]);
  async function submit(ids?: number[]) {
    setBusy(true);
    try {
      if (ids) {
        const r = await api<{ queued: number; skipped: number }>(base + '/audiobook/transcribe', {
          method: 'POST',
          body: JSON.stringify({ chapters: ids, content_mode: chosenMode, force }),
        });
        if (batch) setSummary(t('bookStage.queued', r));
        setBatch(false);
        setForce(false);
      } else await api('/compute/jobs/' + data!.job!.id + '/cancel', { method: 'POST' });
      refresh((n) => n + 1);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : t('common.actionError'));
    } finally {
      setBusy(false);
    }
  }
  const job = data?.job;
  if (error || originalError)
    return (
      <p role="alert">
        {error || t('bookStage.failed')}{' '}
        <button
          type="button"
          onClick={() => {
            setError('');
            setOriginalError(false);
            refresh((n) => n + 1);
          }}
        >
          {t('bookshelf.retry')}
        </button>
      </p>
    );
  if (!data || (original && text === undefined))
    return (
      <LoadingPlaceholder as="p" role="status">
        {t('common.loading')}
      </LoadingPlaceholder>
    );
  if (original && !text) return <p role="status">{t('bookStage.noMatch')}</p>;
  const available = session.chapters?.filter((c) => !c.hidden) ?? [];
  if (batch)
    return (
      <>
        <ControlRow size="sm" className="book-stage-actions">
          <TranscriptionMode value={chosenMode} change={setMode} disabled={busy} />
          <button
            type="button"
            disabled={busy}
            onClick={() => {
              setBatch(false);
              setForce(false);
            }}
          >
            {t('common.cancel')}
          </button>
          {available.length <= 500 && (
            <button
              type="button"
              onClick={() =>
                select(
                  selected.length === available.length ? [] : available.map((c) => c.chapter_index),
                )
              }
            >
              {t(selected.length === available.length ? 'bookStage.none' : 'bookStage.all')}
            </button>
          )}
          <button
            type="button"
            className="primary"
            disabled={!selected.length || busy}
            onClick={() => void submit(selected)}
          >
            {t('bookStage.start', { total: selected.length })}
          </button>
        </ControlRow>
        <label className="book-stage-actions">
          <input
            type="checkbox"
            disabled={busy}
            checked={force}
            onChange={(e) => setForce(e.target.checked)}
          />
          {t('bookStage.overwrite')}
          {force && <small>{t('bookStage.confirm')}</small>}
        </label>
        <div className="book-stage-list">
          {available.map((c) => (
            <label key={c.chapter_index}>
              <input
                type="checkbox"
                checked={selected.includes(c.chapter_index)}
                disabled={busy || (!selected.includes(c.chapter_index) && selected.length >= 500)}
                onChange={(e) =>
                  select(
                    e.target.checked
                      ? [...selected, c.chapter_index]
                      : selected.filter((x) => x !== c.chapter_index),
                  )
                }
              />
              {c.title}
            </label>
          ))}
        </div>
      </>
    );
  const searchForm = !original && (
    <BookSearchForm search={search} label={t('bookSemantic.transcripts')} />
  );
  if (search.state === 'denied') return searchForm;
  if (search.result) {
    return (
      <>
        {searchForm}
        <div className="book-recap">
          {search.result.items.length === 0 && <p role="status">{t('bookshelf.noMatches')}</p>}
          {search.result.items.map((hit, index) => (
            <button
              key={index}
              type="button"
              className="book-recap-source"
              disabled={!session.canSeek}
              onClick={() => {
                search.edit('');
                onJump(hit.chapter_index, Math.round(hit.start * 1000));
              }}
            >
              <time>
                {t('bookStage.reviewSource', {
                  number: hit.chapter_index + 1,
                  time: time(hit.start),
                })}
                {hit.match_kind === 'semantic' && ' · ' + t('bookSemantic.match')}
              </time>
              <span>{hit.text}</span>
            </button>
          ))}
        </div>
      </>
    );
  }
  const actions = original ? (
    <>
      {text && (
        <Select
          aria-label={t('bookStage.originalChapter')}
          value={String(text.spine_index)}
          onValueChange={(selectedValue) => chooseSpine(Number(selectedValue))}
          items={spines.map((c) => ({ value: String(c.spine_index), label: c.title }))}
        />
      )}
      {refMatch?.range && refMatch.range[1] > refMatch.range[0] && (
        <span className="muted tnum">
          {t('bookStage.chapterSpan', {
            start: refMatch.range[0] + 1,
            end: refMatch.range[1] + 1,
          })}
        </span>
      )}
      <button
        type="button"
        onClick={() => {
          chooseSpine(undefined);
          refresh((n) => n + 1);
          setSummary(t('bookStage.available'));
        }}
      >
        {t('bookStage.rematch')}
      </button>
      {summary && <span role="status">{summary}</span>}
    </>
  ) : (
    data.can_transcribe &&
    (pending || data.configured || summary) && (
      <>
        {!pending && data.configured && (
          <TranscriptionMode value={chosenMode} change={setMode} disabled={busy} />
        )}
        {rows && pending && (
          <span role="status">
            {status === 'queued' ? t('podcastStage.transcriptQueued') : t('workerLoad.processing')}
          </span>
        )}
        {rows && status === 'failed' && <span role="alert">{t('bookStage.kept')}</span>}
        {rows &&
          !pending &&
          data.configured &&
          (force ? (
            <>
              <span>{t('bookStage.confirm')}</span>
              <button type="button" disabled={busy} onClick={() => setForce(false)}>
                {t('common.cancel')}
              </button>
              <button
                type="button"
                disabled={busy}
                className="primary"
                onClick={() => void submit([index])}
              >
                {t('bookStage.rerun')}
              </button>
            </>
          ) : (
            <button type="button" onClick={() => setForce(true)}>
              {t('bookStage.rerun')}
            </button>
          ))}
        {pending ? (
          <button type="button" disabled={busy} onClick={() => void submit()}>
            {t('podcastStage.cancelTranscript')}
          </button>
        ) : (
          !rows &&
          data.configured && (
            <button
              type="button"
              className="primary"
              disabled={busy}
              onClick={() => void submit([index])}
            >
              {t(status === 'failed' ? 'podcastStage.retry' : 'podcastStage.generateTranscript')}
            </button>
          )
        )}
        {data.configured && !force && (
          <button
            type="button"
            onClick={() => {
              setSummary('');
              setBatch(true);
            }}
          >
            {t('bookStage.batch')}
          </button>
        )}
        {summary && <span role="status">{summary}</span>}
      </>
    )
  );
  return (
    <>
      {searchForm}
      {rows?.length ? (
        <FollowText session={session} rows={rows}>
          {actions}
        </FollowText>
      ) : (
        <>
          {actions && (
            <ControlRow size="sm" className="book-stage-actions">
              {actions}
            </ControlRow>
          )}
          {pending && job ? (
            <div role="status">
              {status === 'queued'
                ? t('podcastStage.transcriptQueued')
                : t('workerLoad.stages.' + job.stage, { defaultValue: t('workerLoad.processing') })}
              {job.total_chunks > 0 && (
                <Progress
                  label={t('podcastStage.transcript')}
                  max={job.total_chunks}
                  value={job.progress_chunk}
                />
              )}
            </div>
          ) : (
            <p role="status">
              {t(
                original
                  ? 'bookStage.noMatch'
                  : status === 'failed'
                    ? 'bookStage.failed'
                    : !data.can_transcribe
                      ? 'bookStage.readOnly'
                      : !data.configured
                        ? 'bookStage.noWorker'
                        : 'bookStage.empty',
              )}
            </p>
          )}
        </>
      )}
    </>
  );
});

export default function BookStage({
  book,
  session,
  close,
}: {
  book: Book;
  session: BookAudioSession;
  close: () => void;
}) {
  const { t } = useTranslation();
  const { backdrop, paint } = useArtworkBackdrop(book.id);
  const [coverRatio, setCoverRatio] = useState(1);
  const [back, setBack] = useState<{ index: number; ms: number }>();
  const [tab, setTab] = useState<'chapters' | 'original' | 'transcript' | 'recap'>('chapters');
  const { models } = useModelConnections();
  const hasAI = models.length > 0;
  useEffect(() => {
    if (tab === 'recap' && !hasAI) setTab('transcript');
  }, [hasAI, tab]);
  const [pdf, setPdf] = useState(book.ebook_summary?.format === 'pdf');
  const [paired, setPaired] = useState(book.has_ebook);
  const [check, setCheck] = useState('');
  async function openOriginal() {
    setCheck(t('common.loading'));
    try {
      const detail = await api<Book>('/books/' + encodeURIComponent(book.id));
      if (detail.ebook_summary?.format === 'pdf') {
        setPdf(true);
        setCheck('');
        return;
      }
      setPaired(detail.has_ebook);
      setCheck(detail.has_ebook ? '' : t('bookStage.waiting'));
      if (detail.has_ebook) setTab('original');
    } catch {
      setCheck(t('bookStage.failed'));
    }
  }
  const chapter = session.current;
  function jumpToTranscript(index: number, ms: number) {
    setBack(back ?? { index: session.index, ms: session.positionMs.read() });
    session.choose(index, session.playing, ms);
    setTab('transcript');
  }
  return createPortal(
    <ModalShell
      layout="custom"
      className="book-stage"
      aria-label={t('bookStage.open')}
      onClose={close}
    >
      {backdrop}
      <header>
        <button
          className="collapse-player"
          onClick={close}
          type="button"
          aria-label={t('nowPlaying.collapsePlayer')}
        >
          <Icon name="down" />
          <span>{t('nowPlaying.collapse')}</span>
        </button>
        <span>{t('bookshelf.audiobook')}</span>
      </header>
      <div className="book-stage-layout">
        <section className="book-stage-left">
          <div className="book-stage-art" style={{ '--cover-ratio': coverRatio } as CSSProperties}>
            <Artwork
              crossfade
              entityId={book.id}
              kind="audiobook"
              src={
                book.has_cover
                  ? '/api/v1/books/' + encodeURIComponent(book.id) + '/cover'
                  : undefined
              }
              loading="eager"
              onImage={(image) => {
                setCoverRatio(image.naturalWidth / image.naturalHeight);
                paint(image);
              }}
            />
          </div>
          <div>
            <h2>{chapter?.title ?? book.title}</h2>
            {book.title !== chapter?.title || book.narrators?.length || book.authors?.length ? (
              <p>
                {[
                  book.title !== chapter?.title && book.title,
                  book.authors?.join('、'),
                  book.narrators?.join('、'),
                ]
                  .filter(Boolean)
                  .join(' · ')}
              </p>
            ) : null}
          </div>
          <BookAudio book={book} session={session} expanded />
        </section>
        <section className="book-stage-sheet">
          <nav>
            {(['chapters', 'original', 'transcript', 'recap'] as const).map((name) =>
              (name === 'recap' && !hasAI) || (name === 'original' && pdf) ? null : name ===
                  'original' && !paired ? (
                <button key={name} type="button" onClick={() => void openOriginal()}>
                  {t('bookStage.refreshText')}
                </button>
              ) : (
                <button
                  key={name}
                  type="button"
                  aria-pressed={tab === name}
                  onClick={() => {
                    setCheck('');
                    setTab(name);
                  }}
                >
                  {t('bookStage.' + name)}
                </button>
              ),
            )}
          </nav>
          {check && <span role="status">{check}</span>}
          {back && (
            <ControlRow size="sm" className="book-stage-actions">
              <button
                type="button"
                className="tnum"
                onClick={() => {
                  session.choose(back.index, session.playing, back.ms);
                  setBack(undefined);
                }}
              >
                {t('bookStage.backToListening', {
                  number: back.index + 1,
                  time: time(back.ms / 1000),
                })}
              </button>
            </ControlRow>
          )}
          {!chapter || !session.chapters ? (
            session.error ? (
              <div className="error" role="alert">
                <span>{session.error}</span>
                <button
                  type="button"
                  onClick={() => (session.streamFailed ? session.togglePlay() : session.open(book))}
                >
                  {t('bookshelf.retry')}
                </button>
              </div>
            ) : (
              <LoadingPlaceholder as="p" role="status">
                {t('common.loading')}
              </LoadingPlaceholder>
            )
          ) : tab === 'chapters' ? (
            <div className="book-stage-chapters">
              <AudioChapterList
                inPlayer
                bookId={book.id}
                currentIndex={session.index}
                clock={session.positionMs}
                chapters={session.chapters}
                playing={session.playing}
                onChoose={(i, ms) => session.choose(i, true, ms)}
              />
            </div>
          ) : chapter.hidden ? (
            <p>{t('bookStage.hidden')}</p>
          ) : tab === 'recap' && hasAI ? (
            <ListeningRecap
              key={chapter.chapter_index}
              bookId={book.id}
              session={session}
              onTranscript={() => setTab('transcript')}
              onJump={jumpToTranscript}
            />
          ) : (
            <ChapterReading
              key={chapter.chapter_index + tab}
              book={book}
              chapter={chapter}
              session={session}
              original={tab === 'original'}
              onJump={jumpToTranscript}
            />
          )}
        </section>
      </div>
    </ModalShell>,
    document.body,
  );
}
