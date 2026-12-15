import { AnimatePresence, motion, useIsPresent } from 'motion/react';
import { useOverlayMotion } from './overlay-motion';
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type CSSProperties,
  type ReactNode,
  type RefObject,
} from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, time } from './api';
import { Icon } from './icons';
import { playbackSyncMode } from './sync-mode';
import type { CastController, CastDevice } from './cast';
import { CastFixedRate, CastOutputControl, castHint, restrictedRange } from './cast-output';
import { usePlaybackPosition } from './playback-state';
import { AudioChapterDrawer, ReadingStatus, useChapterVisits } from './book-chapter-list';
import { preferencesChanged, readPreference, writePreference } from './user-preferences';

export interface Book {
  id: string;
  library_id: string;
  metadata_version: number;
  locked_fields?: string[];
  overrides?: Record<string, unknown>;
  title: string;
  subtitle?: string;
  authors?: string[];
  narrators?: string[];
  series_name?: string | null;
  series_index?: number | null;
  description?: string | null;
  publisher?: string | null;
  published_year?: number | null;
  language?: string | null;
  isbn10?: string | null;
  isbn13?: string | null;
  tags?: string[];
  ebook_summary?: {
    format: string;
    chapter_count: number;
    spine_count: number;
    total_chars: number;
  } | null;
  audiobook_summary?: {
    total_duration_ms: number;
    chapter_count: number;
    codec_summary: string;
  } | null;
  has_cover?: boolean;
  has_ebook: boolean;
  has_audiobook: boolean;
  progress_status?: 'unread' | 'in_progress' | 'finished';
  resume_kind?: 'reading' | 'listening' | null;
  reading_progress?: (CarrierProgress & { spine_index: number }) | null;
  listening_progress?:
    | (CarrierProgress &
        Listening & {
          book_position_ms: number;
          total_duration_ms: number;
        })
    | null;
}

export const BOOK_SERIES_AUTOPLAY_KEY = 'wildstring:book-series-autoplay';

function readSeriesAutoplay(): boolean {
  return readPreference(BOOK_SERIES_AUTOPLAY_KEY) !== '0';
}

function normalizedNarratorKey(narrators?: string[]): string {
  if (!narrators?.length) return '';
  return [
    ...new Set(
      narrators.map((name) => name.normalize('NFKC').trim().toLocaleLowerCase()).filter(Boolean),
    ),
  ]
    .sort()
    .join('\0');
}

export function selectNextSeriesAudiobook(current: Book, candidates: Book[]): Book | null {
  const currentSeries = current.series_name?.normalize('NFKC').trim();
  const currentIndex = current.series_index;
  if (!currentSeries || typeof currentIndex !== 'number') {
    return null;
  }
  const seriesKey = currentSeries.toLocaleLowerCase();
  const currentNarrators = normalizedNarratorKey(current.narrators);
  let minIndex = Number.POSITIVE_INFINITY;
  let nextBook: Book | null = null;
  let tied = false;
  for (const candidate of candidates) {
    const index = candidate.series_index;
    const candidateSeries = candidate.series_name?.normalize('NFKC').trim().toLocaleLowerCase();
    if (
      candidate.id === current.id ||
      candidate.library_id !== current.library_id ||
      !candidate.has_audiobook ||
      candidateSeries !== seriesKey ||
      typeof index !== 'number' ||
      index <= currentIndex ||
      normalizedNarratorKey(candidate.narrators) !== currentNarrators
    ) {
      continue;
    }
    if (index < minIndex) {
      minIndex = index;
      nextBook = candidate;
      tied = false;
    } else if (index === minIndex) {
      tied = true;
    }
  }
  return tied ? null : nextBook;
}

interface CarrierProgress {
  chapter_title: string | null;
  overall_ratio: number;
  completed: boolean;
  updated_at: number;
}

function chapterKey(title: string | null) {
  return (
    title
      ?.normalize('NFKC')
      .toLocaleLowerCase()
      .replace(/[\s\p{P}]+/gu, '') || ''
  );
}

export function matchingChapter<T extends AudioChapter | EbookChapter>(
  chapters: T[],
  sourceTitle: string | null,
  sourceIndex: number,
) {
  const title = chapterKey(sourceTitle);
  const exact = title && chapters.find((chapter) => chapterKey(chapter.title) === title);
  if (exact) return { method: 'title', chapter: exact } as const;
  const chapter = chapters.find(
    (item) => ('chapter_index' in item ? item.chapter_index : item.spine_index) === sourceIndex,
  );
  return { method: chapter ? 'index' : 'ratio', chapter } as const;
}

export function alignmentAvailable(
  other: CarrierProgress | null | undefined,
  own: CarrierProgress | null | undefined,
) {
  if (!other) return false;
  return (
    !own ||
    (other.updated_at > own.updated_at &&
      (Math.abs(other.overall_ratio - own.overall_ratio) >= 0.03 ||
        chapterKey(other.chapter_title) !== chapterKey(own.chapter_title)))
  );
}

export function BookAlignmentNotice({
  source,
  progress,
  method,
  onAlign,
  onDismiss,
  disabled,
  dismissLabel,
}: {
  source: 'reading' | 'listening';
  progress: CarrierProgress;
  method: 'title' | 'index' | 'ratio';
  onAlign: () => void;
  onDismiss: () => void;
  disabled?: boolean;
  dismissLabel?: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="book-align-notice">
      <span>
        {t(source === 'reading' ? 'bookshelf.alignReading' : 'bookshelf.alignListening', {
          chapter: progress.chapter_title || t('bookshelf.title'),
          percent: Math.round(progress.overall_ratio * 100),
        })}
      </span>
      <div className="book-align-actions">
        <button type="button" onClick={onAlign} disabled={disabled}>
          {method === 'ratio'
            ? t('bookshelf.alignRatio', { percent: Math.round(progress.overall_ratio * 100) })
            : method === 'index'
              ? t('bookshelf.alignIndex')
              : t(source === 'reading' ? 'bookshelf.alignToAudio' : 'bookshelf.alignToText')}
        </button>
        <button type="button" onClick={onDismiss}>
          {dismissLabel ?? t('bookshelf.alignIgnore')}
        </button>
      </div>
    </div>
  );
}

export function BookJumpNotice({
  chapter,
  previousTitle,
  alignment,
  onReturn,
  onDismiss,
}: {
  chapter: string;
  previousTitle?: string;
  alignment: boolean;
  onReturn: () => void;
  onDismiss: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="book-jump-notice">
      <span role="status" title={chapter}>
        {t('bookshelf.jumpedTo', { chapter })}
      </span>
      <span aria-hidden="true">·</span>
      <button type="button" title={previousTitle} onClick={onReturn}>
        {t(alignment ? 'bookshelf.undoAlignment' : 'bookshelf.returnToReading')}
      </button>
      <button
        type="button"
        className="icon-button"
        aria-label={t('common.close')}
        onClick={onDismiss}
      >
        <Icon name="close" />
      </button>
    </div>
  );
}

type Mode = 'scroll' | 'paginated';
type ReaderPanel = 'contents' | 'notes' | 'search' | 'appearance';
type CustomColor = `#${string}`;
export type Color = 'amber' | 'terracotta' | 'sage' | 'stone' | CustomColor;
const colors = ['amber', 'terracotta', 'sage', 'stone'] as const;
const CUSTOM_COLOR_KEY = 'wildstring:reader:custom-highlight';

function isCustomColor(value: string): value is CustomColor {
  return /^#[0-9a-f]{6}$/.test(value);
}
interface Anchor {
  spine_index: number;
  block_index: number;
  char_offset: number;
}
interface Reading extends Anchor {
  reading_mode: Mode;
}
interface Listening {
  chapter_index: number;
  chapter_position_ms: number;
  playback_rate: number;
}
interface Checkpoint {
  version: number;
  completed?: boolean;
  updated_at?: number;
  chapter_title?: string | null;
  overall_ratio?: number;
  book_position_ms?: number;
}
interface TextRun {
  text: string;
  bold?: boolean;
  italic?: boolean;
  code?: boolean;
}
interface Block {
  block_index: number;
  tag: string;
  text: string;
  runs?: TextRun[];
  image_key?: string | null;
}
export interface EbookChapter {
  block_count?: number;
  is_group?: boolean;
  target_spine_index?: number | null;
  level?: number;
  spine_index: number;
  title: string;
  char_count: number;
  start_global_char: number;
}
export function ebookContents(chapters: EbookChapter[]) {
  const headings = chapters.filter((chapter) => chapter.level !== 0);
  return headings.length ? headings : chapters;
}
type ReaderLoad = 'loading' | 'ready' | 'failed' | 'denied';
function loadFailure(error: unknown): ReaderLoad {
  return error instanceof ApiError && [401, 403].includes(error.status) ? 'denied' : 'failed';
}
interface Bookmark extends Anchor {
  id: string;
  kind: 'ebook' | 'audio';
  excerpt?: string;
}
interface SelectionRange {
  spine_index: number;
  start_block_index: number;
  start_char_offset: number;
  end_block_index: number;
  end_char_offset: number;
  selected_text: string;
}
interface PopoverAnchor {
  x: number;
  y: number;
  placement: 'above' | 'below';
}
interface Annotation extends SelectionRange {
  id: string;
  color: Color;
  note?: string | null;
}
interface Match extends Anchor {
  excerpt: string;
}

function key(): string {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID();
  const bytes = new Uint32Array(4);
  globalThis.crypto.getRandomValues(bytes);
  return `ws-${Array.from(bytes, (part) => part.toString(16).padStart(8, '0')).join('')}`;
}

export function bookDeviceId() {
  const saved = localStorage.getItem('wildstring:book-device');
  if (saved) return saved;
  const id = key();
  localStorage.setItem('wildstring:book-device', id);
  return id;
}

function useCheckpoint<T>(
  path: string,
  onLoad: (value: T & Checkpoint) => void,
  initialIntent: 'resume' | 'restart' = 'resume',
  revision = 0,
  onCommit?: (value: T & Checkpoint) => void,
  initialCheckpoint?: T & Checkpoint,
) {
  const [error, setError] = useState<{
    kind: 'load' | 'save' | 'conflict';
    message: string;
  } | null>(null);
  const [attempt, setAttempt] = useState(0);
  const retryIntent = useRef(initialIntent);
  const requestKey = path ? `${path}|${initialIntent}|${attempt}|${revision}` : '';
  const [settledKey, setSettledKey] = useState('');
  const load = useRef(onLoad);
  load.current = onLoad;
  const commit = useRef(onCommit);
  commit.current = onCommit;
  const session = useRef({
    id: key(),
    version: 0,
    sequence: 0,
    ready: false,
    blocked: false,
    intent: initialIntent,
  });
  const requests = useRef(Promise.resolve());
  useEffect(() => {
    const active = {
      id: key(),
      version: 0,
      sequence: 0,
      ready: false,
      blocked: false,
      intent: attempt ? retryIntent.current : initialIntent,
    };
    session.current = active;
    setError(null);
    if (!path) {
      setSettledKey('');
      return;
    }
    const controller = new AbortController();
    const read =
      initialCheckpoint && !attempt
        ? Promise.resolve(initialCheckpoint)
        : api<T & Checkpoint>(path, { signal: controller.signal });
    void read
      .then((value) => {
        if (controller.signal.aborted) return;
        active.version = value.version;
        active.ready = true;
        load.current(value);
        setSettledKey(requestKey);
      })
      .catch((cause: Error) => {
        if (!controller.signal.aborted) {
          setError({ kind: 'load', message: cause.message });
          setSettledKey(requestKey);
        }
      });
    return () => controller.abort();
  }, [path, initialIntent, requestKey, attempt]);
  const savedChapter = useRef<string>('');
  const save = useCallback(
    (fields: T, completed = false, onSaved?: () => void, handoff?: string): Promise<boolean> => {
      const current = session.current;
      if (!path || !current.ready || current.blocked) return Promise.resolve(false);
      const onCommit = commit.current;
      const sequence = ++current.sequence;
      const intent = current.intent;
      current.intent = 'resume';
      const result = requests.current.then(async () => {
        if (current.blocked) return false;
        try {
          const value = await api<T & Checkpoint>(path, {
            headers: handoff ? { 'X-Wildstring-Handoff': handoff } : undefined,
            method: 'PUT',
            body: JSON.stringify({
              ...fields,
              completed,
              session_id: current.id,
              device_id: bookDeviceId(),
              base_version: current.version,
              sequence,
              intent,
            }),
          });
          current.version = value.version;
          onCommit?.(value);
          const point = value as { chapter_index?: number; spine_index?: number };
          const key = `${path}/${point.chapter_index ?? point.spine_index}`;
          if (key !== savedChapter.current || completed) {
            savedChapter.current = key;
            window.dispatchEvent(new CustomEvent('book-chapter-saved', { detail: path }));
          }
          if (session.current === current) {
            setError((previous) => (previous?.kind === 'save' ? null : previous));
            onSaved?.();
          }
          return true;
        } catch (cause) {
          const conflict = cause instanceof ApiError && cause.status === 409;
          if (conflict) current.blocked = true;
          if (session.current === current) {
            setError({ kind: conflict ? 'conflict' : 'save', message: (cause as Error).message });
          }
          return false;
        }
      });
      requests.current = result.then(
        () => undefined,
        () => undefined,
      );
      return result;
    },
    [path],
  );
  return {
    save,
    error,
    ready: !path || settledKey === requestKey,
    started: () => session.current.version > 0 || session.current.sequence > 0,
    retry: () => {
      retryIntent.current = session.current.blocked ? 'resume' : session.current.intent;
      setAttempt((value) => value + 1);
    },
  };
}

function codePointLength(value: string): number {
  return [...value].length;
}

function codePointOffsetInBlock(block: HTMLElement, node: Node, offset: number): number {
  if (!block.contains(node) && block !== node) {
    return 0;
  }
  const pre = document.createRange();
  pre.selectNodeContents(block);
  pre.setEnd(node, offset);
  return codePointLength(pre.toString());
}

function resolveBlockFromBoundary(
  container: Node,
  offset: number,
  viewport: HTMLElement,
  edge: 'start' | 'end',
): HTMLElement | null {
  if (container instanceof HTMLElement) {
    const direct = container.closest<HTMLElement>('[data-block]');
    if (direct && viewport.contains(direct)) return direct;
    const child =
      edge === 'end'
        ? container.childNodes.item(Math.max(0, offset - 1))
        : container.childNodes.item(Math.min(offset, Math.max(0, container.childNodes.length - 1)));
    if (child instanceof HTMLElement) {
      const candidate =
        child.closest<HTMLElement>('[data-block]') ??
        child.querySelector<HTMLElement>('[data-block]');
      if (candidate && viewport.contains(candidate)) return candidate;
    }
    return null;
  }
  const parent = container.parentElement?.closest<HTMLElement>('[data-block]') ?? null;
  return parent && viewport.contains(parent) ? parent : null;
}

function findDomPosition(
  block: HTMLElement,
  charOffset: number,
): { node: Node; offset: number } | null {
  const walker = document.createTreeWalker(block, NodeFilter.SHOW_TEXT);
  let remaining = Math.max(0, charOffset);
  let current = walker.nextNode();
  let lastText: Node | null = null;
  while (current) {
    lastText = current;
    const content = current.textContent || '';
    const points = [...content];
    if (remaining <= points.length) {
      return {
        node: current,
        offset: points.slice(0, remaining).join('').length,
      };
    }
    remaining -= points.length;
    current = walker.nextNode();
  }
  if (lastText) {
    return { node: lastText, offset: (lastText.textContent || '').length };
  }
  return null;
}

interface Segment {
  text: string;
  bold?: boolean;
  italic?: boolean;
  code?: boolean;
  annotation?: Annotation;
}

function splitAnnotatedRuns(block: Block, highlights: Annotation[]): Segment[] {
  const blockAnns = highlights.filter(
    (ann) => block.block_index >= ann.start_block_index && block.block_index <= ann.end_block_index,
  );
  const runs: TextRun[] = block.runs?.length ? block.runs : [{ text: block.text }];
  const blockPoints = codePointLength(block.text);
  const cuts = new Set<number>([0, blockPoints]);
  let cursor = 0;
  for (const run of runs) {
    cursor += codePointLength(run.text);
    cuts.add(cursor);
  }
  for (const ann of blockAnns) {
    const start =
      block.block_index === ann.start_block_index ? Math.max(0, ann.start_char_offset) : 0;
    const end =
      block.block_index === ann.end_block_index
        ? Math.min(blockPoints, ann.end_char_offset)
        : blockPoints;
    if (start < end) {
      cuts.add(start);
      cuts.add(end);
    }
  }
  const sorted = [...cuts].sort((a, b) => a - b);
  const blockChars = [...block.text];
  const segments: Segment[] = [];
  for (let i = 0; i < sorted.length - 1; i++) {
    const from = sorted[i];
    const to = sorted[i + 1];
    if (to <= from) continue;
    let offset = 0;
    let activeRun: TextRun | undefined;
    for (const run of runs) {
      const len = codePointLength(run.text);
      if (from >= offset && from < offset + len) {
        activeRun = run;
        break;
      }
      offset += len;
    }
    const activeAnn = [...blockAnns].reverse().find((ann) => {
      const start = block.block_index === ann.start_block_index ? ann.start_char_offset : 0;
      const end = block.block_index === ann.end_block_index ? ann.end_char_offset : blockPoints;
      return from >= start && to <= end;
    });
    segments.push({
      text: blockChars.slice(from, to).join(''),
      bold: activeRun?.bold,
      italic: activeRun?.italic,
      code: activeRun?.code,
      annotation: activeAnn,
    });
  }
  return segments;
}

function renderBlockContent(block: Block, highlights: Annotation[]): ReactNode {
  const blockAnns = highlights.filter(
    (ann) => block.block_index >= ann.start_block_index && block.block_index <= ann.end_block_index,
  );
  const runs = block.runs?.length ? block.runs : [{ text: block.text }];
  const hasStyledRuns = runs.some((run) => run.bold || run.italic || run.code);
  if (!blockAnns.length && !hasStyledRuns) {
    // Keep simple unhighlighted paragraphs as a single Text node.
    return block.text;
  }
  return splitAnnotatedRuns(block, blockAnns).map((seg, idx) => {
    let node: ReactNode = seg.text;
    if (seg.code) node = <code>{node}</code>;
    if (seg.italic) node = <em>{node}</em>;
    if (seg.bold) node = <strong>{node}</strong>;
    if (seg.annotation) {
      node = (
        <mark
          key={idx}
          data-color={seg.annotation.color}
          data-annotation-id={seg.annotation.id}
          style={
            isCustomColor(seg.annotation.color)
              ? ({ '--annotation-color': seg.annotation.color } as CSSProperties)
              : undefined
          }
        >
          {node}
        </mark>
      );
      return node;
    }
    return <span key={idx}>{node}</span>;
  });
}

function ReaderDrawer({
  ref,
  children,
  label,
}: {
  ref: React.Ref<HTMLDivElement>;
  children: React.ReactNode;
  label: string;
}) {
  const present = useIsPresent();
  const overlay = useOverlayMotion({ y: -10 });
  return (
    <motion.div
      {...overlay}
      ref={ref}
      className="book-reader-drawer"
      role="group"
      aria-label={label}
      inert={!present}
      aria-hidden={!present || undefined}
    >
      {children}
    </motion.div>
  );
}

const defaultType = {
  font: 'serif',
  size: 18,
  lineHeight: 1.7,
  gap: 0.5,
  indent: 2,
  width: 42,
};

function loadReaderType() {
  const read = (key: keyof Omit<typeof defaultType, 'font'>, min: number, max: number) => {
    const value = Number(readPreference('reader-' + key) ?? defaultType[key]);
    return value >= min && value <= max ? value : defaultType[key];
  };
  return {
    font: readPreference('reader-font') === 'sans-serif' ? 'sans-serif' : 'serif',
    size: read('size', 14, 24),
    lineHeight: read('lineHeight', 1.2, 2.2),
    gap: read('gap', 0, 1.5),
    indent: read('indent', 0, 2),
    width: read('width', 36, 48),
  };
}

export function BookReader({
  book,
  initialSpine = null,
  onClose,
  onProgressSaved,
  listening = false,
  onToggleListen,
  audioSession,
}: {
  book: Book;
  initialSpine?: number | null;
  onClose?: () => void;
  onProgressSaved?: (progress: NonNullable<Book['reading_progress']>) => void;
  listening?: boolean;
  onToggleListen?: () => void;
  audioSession?: BookAudioSession;
  canEdit?: boolean;
}) {
  const { t } = useTranslation();
  const prefix = `/books/${book.id}`;
  const [chapters, setChapters] = useState<EbookChapter[]>([]);
  const [lastReadable, setLastReadable] = useState<number | null>(null);
  const lastSpine = lastReadable ?? chapters.at(-1)?.spine_index;
  const [totalChars, setTotalChars] = useState(0);
  const [alignmentDismissed, dismissAlignment] = useState(false);
  const alignmentRequest = useRef<AbortController | null>(null);
  const [returnSpot, setReturnSpot] = useState<{
    anchor: Anchor;
    title: string;
    destination: string;
    alignment: boolean;
  } | null>(null);
  const [manifestState, setManifestState] = useState<ReaderLoad>('loading');
  const [notesState, setNotesState] = useState<ReaderLoad>('loading');
  const [notesAttempt, retryNotes] = useState(0);
  const [searchState, setSearchState] = useState<ReaderLoad>('ready');
  const [manifestAttempt, setManifestAttempt] = useState(0);
  const [spine, setSpine] = useState(initialSpine ?? 0);
  const initialJump = useRef<number | null>(initialSpine);
  const [blocks, setBlocks] = useState<Block[]>([]);
  const [loadedSpine, setLoadedSpine] = useState(-1);
  const [failedSpine, setFailedSpine] = useState<number | null>(null);
  const [chapterAttempt, setChapterAttempt] = useState(0);
  const [mode, setMode] = useState<Mode>('scroll');
  const [dark, setDark] = useState(() => readPreference('reader-dark') === '1');
  const [typography, setTypography] = useState(loadReaderType);
  const { font, size, lineHeight, gap, indent, width } = typography;
  function changeType(changes: Partial<typeof defaultType>) {
    setTypography((current) => ({ ...current, ...changes }));
    for (const [name, value] of Object.entries(changes))
      writePreference('reader-' + name, String(value));
  }
  const [error, setError] = useState('');
  const [marks, setMarks] = useState<Bookmark[]>([]);
  const [annotations, setAnnotations] = useState<Annotation[]>([]);
  const [matches, setMatches] = useState<Match[]>([]);
  const [searchedQuery, setSearchedQuery] = useState<string | null>(null);
  const [selection, setSelection] = useState<{
    range: SelectionRange;
    anchor: PopoverAnchor;
  } | null>(null);
  const [draftNoteMode, setDraftNoteMode] = useState(false);
  const [draftColor, setDraftColor] = useState<Color>('amber');
  const [customColor, setCustomColor] = useState<CustomColor>(() => {
    const stored = localStorage.getItem(CUSTOM_COLOR_KEY) || '';
    return isCustomColor(stored) ? stored : '#b6845c';
  });
  const [draftNote, setDraftNote] = useState('');
  const [activeMark, setActiveMark] = useState<{
    annotation: Annotation;
    anchor: PopoverAnchor;
  } | null>(null);
  const [editingAnnId, setEditingAnnId] = useState<string | null>(null);
  const [editingAnnColor, setEditingAnnColor] = useState<Color>('amber');
  const [editingAnnNote, setEditingAnnNote] = useState('');
  const [query, setQuery] = useState('');
  const [panel, setPanel] = useState<ReaderPanel | null>(null);
  const readingVisits = useChapterVisits(panel === 'contents' ? book.id : undefined, 'reading');
  const panelTrigger = useRef<HTMLButtonElement>(null);
  const drawerRef = useRef<HTMLDivElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const pending = useRef<Anchor | null>(null);
  const visible = useRef<Anchor>({ spine_index: 0, block_index: 0, char_offset: 0 });
  const restoredViewport = useRef<{
    left: number;
    top: number;
    width: number;
    height: number;
  } | null>(null);
  const saveTimer = useRef<number>(0);
  const saveAnchor = useRef<() => void>(() => {});
  const saveInitialView = useRef<() => void>(() => {});
  const completedSent = useRef(false);

  function customColorPicker(selected: Color, onChange: (color: Color) => void) {
    return (
      <input
        className="book-color-custom"
        type="color"
        data-selected={isCustomColor(selected) ? 'true' : undefined}
        aria-label={t('bookshelf.customColor')}
        title={t('bookshelf.customColor')}
        value={isCustomColor(selected) ? selected : customColor}
        onChange={(event) => {
          const color = event.currentTarget.value;
          if (!isCustomColor(color)) return;
          setCustomColor(color);
          localStorage.setItem(CUSTOM_COLOR_KEY, color);
          onChange(color);
        }}
      />
    );
  }

  function annotationFields(
    selected: Color,
    onColor: (color: Color) => void,
    note: string,
    onNote: (note: string) => void,
    autoFocus = false,
  ) {
    return (
      <>
        <div className="book-color-dots" role="radiogroup" aria-label={t('bookshelf.annotations')}>
          {colors.map((color) => (
            <button
              type="button"
              key={color}
              className="book-color-dot"
              data-color={color}
              role="radio"
              aria-checked={selected === color}
              aria-label={t(`bookshelf.colors.${color}`)}
              title={t(`bookshelf.colors.${color}`)}
              onClick={() => onColor(color)}
            />
          ))}
          {customColorPicker(selected, onColor)}
        </div>
        <textarea
          aria-label={t('bookshelf.note')}
          placeholder={t('bookshelf.notePlaceholder')}
          rows={2}
          autoFocus={autoFocus}
          maxLength={4096}
          value={note}
          onChange={(event) => onNote(event.target.value)}
        />
      </>
    );
  }

  function jump({ spine_index, block_index, char_offset }: Anchor, persist = true) {
    const anchor = { spine_index, block_index, char_offset };
    alignmentRequest.current?.abort();
    pending.current = anchor;
    setSpine(anchor.spine_index);
    if (anchor.spine_index === loadedSpine) restore(anchor);
    if (persist) {
      window.clearTimeout(saveTimer.current);
      saveTimer.current = 0;
      completedSent.current = false;
      checkpoint.save({ ...anchor, reading_mode: mode });
    }
  }

  const initialReadingIntent = useRef<'restart' | 'resume'>(
    book.reading_progress?.completed ? 'restart' : 'resume',
  );
  const checkpoint = useCheckpoint<Reading>(
    prefix + '/reading-progress',
    (value) => {
      window.clearTimeout(saveTimer.current);
      saveTimer.current = 0;
      completedSent.current = false;
      if (value.version) setMode(value.reading_mode);
      if (initialJump.current !== null) {
        const target = initialJump.current;
        initialJump.current = null;
        const anchor = { spine_index: target, block_index: 0, char_offset: 0 };
        pending.current = anchor;
        setSpine(target);
        checkpoint.save({ ...anchor, reading_mode: value.version ? value.reading_mode : mode });
        return;
      }
      if (value.version) {
        jump(value, false);
      }
    },
    initialReadingIntent.current,
    0,
    (saved) => {
      if (saved.updated_at === undefined) return;
      onProgressSaved?.({
        spine_index: saved.spine_index,
        chapter_title: saved.chapter_title ?? null,
        overall_ratio: saved.overall_ratio ?? 0,
        updated_at: saved.updated_at,
        completed: Boolean(saved.completed),
      });
    },
  );
  saveInitialView.current = () => {
    if (loadedSpine === spine && blocks.length && checkpoint.ready && !checkpoint.started()) {
      checkpoint.save({ ...visible.current, reading_mode: mode });
    }
  };

  useEffect(() => () => alignmentRequest.current?.abort(), []);

  useEffect(() => {
    setManifestState('loading');
    const request = new AbortController();
    void api<{
      chapters: EbookChapter[];
      total_chars: number;
      last_readable_spine_index?: number | null;
    }>(prefix + '/ebook/manifest', {
      signal: request.signal,
    })
      .then((value) => {
        if (request.signal.aborted) return;
        setManifestState('ready');
        setChapters(value.chapters);
        setTotalChars(value.total_chars);
        setLastReadable(value.last_readable_spine_index ?? null);
      })
      .catch((cause) => {
        if (!request.signal.aborted) setManifestState(loadFailure(cause));
      });
    return () => request.abort();
  }, [prefix, manifestAttempt]);

  useEffect(() => {
    const request = new AbortController();
    setNotesState('loading');
    const load = <T,>(path: string) => api<T>(prefix + path, { signal: request.signal });
    void Promise.all([
      load<{ items: Bookmark[] }>('/bookmarks'),
      load<{ items: Annotation[] }>('/annotations'),
    ])
      .then(([savedMarks, savedAnnotations]) => {
        if (request.signal.aborted) return;
        setMarks(savedMarks.items.filter((mark) => mark.kind === 'ebook'));
        setAnnotations(savedAnnotations.items);
        setNotesState('ready');
      })
      .catch((cause: Error) => {
        if (!request.signal.aborted) setNotesState(loadFailure(cause));
      });
    return () => request.abort();
  }, [prefix, notesAttempt]);

  useEffect(() => {
    setSelection(null);
    setDraftNoteMode(false);
    setActiveMark(null);
    setFailedSpine(null);
    const request = new AbortController();
    void api<{ blocks: Block[] }>(prefix + `/ebook/chapters/${spine}`, { signal: request.signal })
      .then((data) => {
        if (request.signal.aborted) return;
        setBlocks(data.blocks);
        setLoadedSpine(spine);
      })
      .catch(() => {
        if (!request.signal.aborted) setFailedSpine(spine);
      });
    return () => request.abort();
  }, [prefix, spine, chapterAttempt]);

  function jumpWithReturn(anchor: Anchor, alignment = false) {
    const previous = pending.current ?? visible.current;
    const chapterTitle = (index: number) =>
      chapters.find((item) => item.spine_index === index)?.title ||
      t('bookshelf.chapterAt', { number: index + 1 });
    setReturnSpot({
      anchor: previous,
      title: chapterTitle(previous.spine_index),
      destination: chapterTitle(anchor.spine_index),
      alignment,
    });
    dismissAlignment(true);
    jump(anchor);
    if (!alignment) dismissPanel();
  }

  const readable = chapters.filter(
    (chapter) =>
      !chapter.is_group &&
      chapter.block_count !== 0 &&
      chapter.spine_index <= (lastSpine ?? Infinity),
  );
  const audioProgress = book.listening_progress;
  const readingMatch =
    !alignmentDismissed &&
    book.has_audiobook &&
    audioProgress &&
    alignmentAvailable(audioProgress, book.reading_progress) &&
    matchingChapter(readable, audioProgress.chapter_title, audioProgress.chapter_index);

  async function alignReading(progress: NonNullable<Book['listening_progress']>) {
    if (!readingMatch) return;
    const match = readingMatch.chapter;
    const target = Math.floor(progress.overall_ratio * totalChars);
    const chapter =
      match ??
      readable.find((_, index) => (readable[index + 1]?.start_global_char ?? Infinity) > target);
    if (!chapter) return;
    const anchor = { spine_index: chapter.spine_index, block_index: 0, char_offset: 0 };
    const offset = match ? 0 : target - chapter.start_global_char;
    alignmentRequest.current?.abort();
    if (offset > 0) {
      const request = new AbortController();
      alignmentRequest.current = request;
      try {
        const content = await api<{ blocks: Block[] }>(
          prefix + `/ebook/chapters/${chapter.spine_index}`,
          { signal: request.signal },
        );
        if (request.signal.aborted) return;
        let remaining = offset;
        for (const block of content.blocks) {
          const length = codePointLength(block.text);
          anchor.block_index = block.block_index;
          anchor.char_offset = Math.min(length, remaining);
          if (remaining <= length) break;
          remaining -= length;
        }
      } catch (cause) {
        if (!request.signal.aborted) setError((cause as Error).message);
        return;
      }
    }
    jumpWithReturn(anchor, true);
  }

  function restore(anchor: Anchor) {
    const viewport = scroll.current;
    const block = viewport?.querySelector<HTMLElement>(`[data-block="${anchor.block_index}"]`);
    if (!viewport || !block) return;
    const box = viewport.getBoundingClientRect();
    const range = document.createRange();
    const pos = findDomPosition(block, anchor.char_offset);
    if (pos) {
      const content = pos.node.textContent || '';
      const end = Math.min(content.length, pos.offset + 1);
      range.setStart(pos.node, pos.offset);
      range.setEnd(pos.node, end);
    } else range.selectNode(block);
    const rect = range.getBoundingClientRect();
    if (mode === 'paginated') {
      const column = Math.floor(
        (viewport.scrollLeft + rect.left - box.left + 1) / viewport.clientWidth,
      );
      viewport.scrollLeft = Math.max(0, column * viewport.clientWidth);
    } else {
      viewport.scrollTop += rect.top - box.top;
    }
    restoredViewport.current = {
      left: viewport.scrollLeft,
      top: viewport.scrollTop,
      width: viewport.clientWidth,
      height: viewport.clientHeight,
    };
    visible.current = anchor;
    pending.current = null;
  }

  useLayoutEffect(() => {
    if (loadedSpine !== spine || !scroll.current) return;
    restore(
      pending.current ||
        (visible.current.spine_index === spine
          ? visible.current
          : { spine_index: spine, block_index: 0, char_offset: 0 }),
    );
    // restore runs after the reader reflows around the current anchor.
  }, [loadedSpine, spine, mode, typography]);

  useEffect(() => {
    const viewport = scroll.current;
    if (!viewport) return;
    const observer = new ResizeObserver(() => {
      const layout = restoredViewport.current;
      if (
        loadedSpine === spine &&
        (viewport.clientWidth !== layout?.width || viewport.clientHeight !== layout?.height)
      ) {
        restore(pending.current || visible.current);
      }
    });
    observer.observe(viewport);
    return () => observer.disconnect();
    // The active reading mode determines the scroll axis on resize.
  }, [mode, spine, loadedSpine]);

  useEffect(() => {
    const selector = panel === 'search' ? 'input[type="search"]' : 'button';
    if (panel) drawerRef.current?.querySelector<HTMLElement>(selector)?.focus();
  }, [panel]);

  function syncAnchor() {
    const viewport = scroll.current;
    if (!viewport || loadedSpine !== spine) return;
    const restored = restoredViewport.current;
    if (
      restored &&
      (viewport.clientWidth !== restored.width ||
        viewport.clientHeight !== restored.height ||
        (viewport.scrollLeft === restored.left && viewport.scrollTop === restored.top))
    )
      return;
    if (restored) {
      restored.left = Number.NaN;
      restored.top = Number.NaN;
    }
    const atBottom =
      mode === 'scroll' &&
      blocks.length > 0 &&
      viewport.scrollHeight > viewport.clientHeight + 4 &&
      viewport.scrollTop + viewport.clientHeight >= viewport.scrollHeight - 4;
    if (atBottom && !completedSent.current) {
      completedSent.current = true;
      window.clearTimeout(saveTimer.current);
      saveTimer.current = 0;
      const lastBlock = blocks.at(-1)!;
      checkpoint.save(
        {
          spine_index: spine,
          block_index: lastBlock.block_index,
          char_offset: codePointLength(lastBlock.text),
          reading_mode: mode,
        },
        spine === lastSpine,
      );
      return;
    }
    const box = viewport.getBoundingClientRect();
    const range = document.createRange();
    for (const block of viewport.querySelectorAll<HTMLElement>('[data-block]')) {
      range.selectNodeContents(block);
      const boxes = block.querySelector('img') ? block.getClientRects() : range.getClientRects();
      const fragment = [...boxes].find(
        (rect) =>
          rect.bottom > box.top &&
          rect.top < box.bottom &&
          rect.right > box.left &&
          rect.left < box.right,
      );
      if (!fragment) continue;
      let charOffset = 0;
      if (!block.querySelector('img')) {
        const top = Math.max(fragment.top, box.top);
        const bottom = Math.min(fragment.bottom, box.bottom);
        const caret = document.caretRangeFromPoint(
          Math.max(fragment.left, box.left) + 1,
          (top + bottom) / 2,
        );
        if (caret && block.contains(caret.startContainer)) {
          charOffset = codePointOffsetInBlock(block, caret.startContainer, caret.startOffset);
        }
      }
      visible.current = {
        spine_index: spine,
        block_index: Number(block.dataset.block),
        char_offset: charOffset,
      };
      window.clearTimeout(saveTimer.current);
      saveAnchor.current = () => checkpoint.save({ ...visible.current, reading_mode: mode });
      saveTimer.current = window.setTimeout(() => {
        saveTimer.current = 0;
        saveAnchor.current();
      }, 550);
      break;
    }
  }

  useEffect(
    () => () => {
      if (saveTimer.current) {
        window.clearTimeout(saveTimer.current);
        saveAnchor.current();
      } else saveInitialView.current();
    },
    [],
  );

  function selectMode(next: Mode) {
    if (mode === next) return;
    setMode(next);
    if (spine !== loadedSpine || !blocks.length) return;
    window.clearTimeout(saveTimer.current);
    saveTimer.current = 0;
    checkpoint.save({ ...visible.current, reading_mode: next });
  }

  function page(direction: number) {
    const viewport = scroll.current;
    if (mode === 'paginated' && viewport) {
      const proposed = viewport.scrollLeft + direction * viewport.clientWidth;
      if (proposed >= 0 && proposed < viewport.scrollWidth - 1) {
        viewport.scrollLeft = proposed;
        syncAnchor();
        return;
      }
    }
    const next = direction > 0 ? nextSpine : previousSpine;
    if (
      direction > 0 &&
      loadedSpine === spine &&
      blocks.length &&
      (mode === 'paginated' ||
        (viewport && viewport.scrollTop + viewport.clientHeight >= viewport.scrollHeight - 4))
    ) {
      completedSent.current = true;
      checkpoint.save(
        {
          spine_index: spine,
          block_index: blocks.length - 1,
          char_offset: codePointLength(blocks.at(-1)!.text),
          reading_mode: mode,
        },
        spine === lastSpine,
      );
    }
    if (next !== undefined) jump({ spine_index: next, block_index: 0, char_offset: 0 });
  }

  function anchorFromRect(rect: DOMRect, minAboveSpace = 58, halfWidth = 148): PopoverAnchor {
    const stageBox = stageRef.current?.getBoundingClientRect();
    if (!stageBox || !stageBox.width) return { x: 180, y: 12, placement: 'below' };
    const fittedHalf = Math.min(halfWidth, Math.max(88, stageBox.width / 2 - 12));
    const center = (rect.left + rect.right) / 2 - stageBox.left;
    const x = Math.max(fittedHalf + 12, Math.min(stageBox.width - fittedHalf - 12, center));
    const placement = rect.top - stageBox.top >= minAboveSpace ? 'above' : 'below';
    const rawY =
      placement === 'above' ? rect.top - stageBox.top - 10 : rect.bottom - stageBox.top + 10;
    const y = Math.max(8, Math.min(stageBox.height - 16, rawY));
    return { x, y, placement };
  }

  function selectText() {
    const viewport = scroll.current;
    const value = window.getSelection();
    if (!viewport || !value?.rangeCount || value.isCollapsed) {
      setSelection(null);
      setDraftNoteMode(false);
      return;
    }
    const range = value.getRangeAt(0);
    if (!viewport.contains(range.commonAncestorContainer)) return;
    const first = resolveBlockFromBoundary(
      range.startContainer,
      range.startOffset,
      viewport,
      'start',
    );
    let last = resolveBlockFromBoundary(range.endContainer, range.endOffset, viewport, 'end');
    if (!first || !last) return;
    const startBlockIndex = Number(first.dataset.block);
    const startCharOffset =
      range.startContainer === viewport || !first.contains(range.startContainer)
        ? 0
        : codePointOffsetInBlock(first, range.startContainer, range.startOffset);
    let endBlockIndex = Number(last.dataset.block);
    let endCharOffset =
      range.endContainer === viewport || !last.contains(range.endContainer)
        ? codePointLength(last.textContent || '')
        : codePointOffsetInBlock(last, range.endContainer, range.endOffset);
    if (endBlockIndex > startBlockIndex && endCharOffset === 0) {
      // Triple-click often lands at offset 0 of the next block; snap to end of the previous block.
      const prevBlock = first;
      if (
        last.previousElementSibling instanceof HTMLElement &&
        last.previousElementSibling.dataset.block
      ) {
        last = last.previousElementSibling;
      } else {
        last = prevBlock;
      }
      endBlockIndex = Number(last.dataset.block);
      endCharOffset = codePointLength(last.textContent || '');
    }
    const selectedText = value.toString().trim();
    if (!selectedText || (startBlockIndex === endBlockIndex && endCharOffset <= startCharOffset)) {
      setSelection(null);
      setDraftNoteMode(false);
      return;
    }
    setActiveMark(null);
    setDraftNoteMode(false);
    setDraftColor('amber');
    setDraftNote('');
    setSelection({
      range: {
        spine_index: spine,
        start_block_index: startBlockIndex,
        start_char_offset: startCharOffset,
        end_block_index: endBlockIndex,
        end_char_offset: endCharOffset,
        selected_text: value.toString(),
      },
      anchor: anchorFromRect(range.getBoundingClientRect()),
    });
  }

  async function addMark() {
    try {
      const saved = await api<Bookmark>(prefix + '/bookmarks', {
        method: 'POST',
        body: JSON.stringify({
          kind: 'ebook',
          ...visible.current,
          excerpt: blocks
            .find((block) => block.block_index === visible.current.block_index)
            ?.text.slice(0, 100),
        }),
      });
      setMarks((items) => [...items, saved]);
      checkpoint.save({ ...visible.current, reading_mode: mode });
    } catch (cause) {
      setError((cause as Error).message);
    }
  }

  async function removeMark(id: string) {
    try {
      await api(prefix + `/bookmarks/${id}`, { method: 'DELETE' });
      setMarks((items) => items.filter((item) => item.id !== id));
    } catch (cause) {
      setError((cause as Error).message);
    }
  }

  async function annotate(color: Color, noteText?: string) {
    if (!selection) return;
    try {
      const cleanNote = noteText?.trim() || null;
      const saved = await api<Annotation>(prefix + '/annotations', {
        method: 'POST',
        body: JSON.stringify({
          ...selection.range,
          color,
          ...(cleanNote ? { note: cleanNote } : {}),
        }),
      });
      setAnnotations((items) => [...items, saved]);
      checkpoint.save({
        spine_index: saved.spine_index,
        block_index: saved.end_block_index,
        char_offset: saved.end_char_offset,
        reading_mode: mode,
      });
      setSelection(null);
      setDraftNoteMode(false);
      setDraftNote('');
      window.getSelection()?.removeAllRanges();
    } catch (cause) {
      setError((cause as Error).message);
    }
  }

  async function updateAnnotation(annotation: Annotation, color: Color, noteText: string) {
    try {
      const cleanNote = noteText.trim() || null;
      const saved = await api<Annotation>(prefix + `/annotations/${annotation.id}`, {
        method: 'PUT',
        body: JSON.stringify({
          spine_index: annotation.spine_index,
          start_block_index: annotation.start_block_index,
          start_char_offset: annotation.start_char_offset,
          end_block_index: annotation.end_block_index,
          end_char_offset: annotation.end_char_offset,
          selected_text: annotation.selected_text,
          note: cleanNote,
          color,
        }),
      });
      setAnnotations((items) => items.map((item) => (item.id === annotation.id ? saved : item)));
      setActiveMark((current) =>
        current?.annotation.id === annotation.id ? { ...current, annotation: saved } : current,
      );
      return saved;
    } catch (cause) {
      setError((cause as Error).message);
      return null;
    }
  }

  async function removeAnnotation(id: string) {
    try {
      await api(prefix + `/annotations/${id}`, { method: 'DELETE' });
      setAnnotations((items) => items.filter((item) => item.id !== id));
      setEditingAnnId((current) => (current === id ? null : current));
      setActiveMark((current) => (current?.annotation.id === id ? null : current));
    } catch (cause) {
      setError((cause as Error).message);
    }
  }

  const spineAnnotations = annotations.filter((ann) => ann.spine_index === spine);
  const noteCount = marks.length + annotations.length;
  const contents = ebookContents(chapters);
  const position = readable.findIndex((chapter) => chapter.spine_index === spine);
  const previousSpine = readable
    .filter((chapter) => chapter.spine_index < spine)
    .at(-1)?.spine_index;
  const nextSpine = readable.find((chapter) => chapter.spine_index > spine)?.spine_index;
  const contentsPosition = contents.filter((chapter) => chapter.spine_index <= spine).length - 1;
  const activeChapter =
    chapters.find((chapter) => chapter.spine_index === spine) || chapters[spine];

  function dismissPanel() {
    setPanel(null);
    setEditingAnnId(null);
    panelTrigger.current?.focus();
  }

  function togglePanel(next: ReaderPanel, trigger: HTMLButtonElement) {
    if (panel === next) dismissPanel();
    else {
      panelTrigger.current = trigger;
      setPanel(next);
      setEditingAnnId(null);
    }
  }

  function recoveryNotice(message: string, retry: () => void, label = t('bookshelf.retry')) {
    return (
      <div className="book-reader-alert book-reader-rail">
        <span role="alert">{message}</span>
        <button
          type="button"
          onClick={() => {
            scroll.current?.focus({ preventScroll: true });
            retry();
          }}
        >
          {label}
        </button>
      </div>
    );
  }

  return (
    <section
      className={`book-reader ${dark ? 'book-reader-dark' : ''}`}
      onKeyDown={(event) => {
        if (event.key !== 'Escape' || event.defaultPrevented) return;
        if (selection || activeMark) {
          setSelection(null);
          setDraftNoteMode(false);
          setActiveMark(null);
          window.getSelection()?.removeAllRanges();
          scroll.current?.focus({ preventScroll: true });
        } else if (editingAnnId) {
          setEditingAnnId(null);
          drawerRef.current?.querySelector('button')?.focus();
        } else if (panel) dismissPanel();
        else return;
        event.preventDefault();
      }}
    >
      <header className="book-reader-topbar">
        <div className="book-reader-rail book-reader-topbar-inner">
          <div className="book-reader-top-start">
            {onClose && (
              <button type="button" className="book-reader-btn" onClick={onClose}>
                {t('bookshelf.backToBook')}
              </button>
            )}
            <strong className="book-reader-title">{book.title}</strong>
          </div>
          <div className="book-reader-top-end" role="toolbar" aria-label={t('bookshelf.read')}>
            <div
              className="book-segmented reader-mode"
              role="group"
              aria-label={t('bookshelf.read')}
            >
              <button
                type="button"
                aria-pressed={mode === 'scroll'}
                onClick={() => selectMode('scroll')}
              >
                {mode === 'scroll' && (
                  <motion.span
                    className="mode-slider"
                    layoutId="reader-mode"
                    aria-hidden="true"
                    transition={{ duration: 0.2, ease: 'easeInOut' }}
                  />
                )}
                {t('bookshelf.scroll')}
              </button>
              <button
                type="button"
                aria-pressed={mode === 'paginated'}
                onClick={() => selectMode('paginated')}
              >
                {mode === 'paginated' && (
                  <motion.span
                    className="mode-slider"
                    layoutId="reader-mode"
                    aria-hidden="true"
                    transition={{ duration: 0.2, ease: 'easeInOut' }}
                  />
                )}
                {t('bookshelf.pages')}
              </button>
            </div>
            <button
              type="button"
              className="book-reader-btn"
              aria-expanded={panel === 'contents'}
              onClick={(event) => togglePanel('contents', event.currentTarget)}
            >
              {t('bookshelf.contents')}
            </button>
            <button
              type="button"
              className="book-reader-btn tnum"
              aria-expanded={panel === 'notes'}
              onClick={(event) => togglePanel('notes', event.currentTarget)}
            >
              {noteCount > 0
                ? t('bookshelf.notesCount', { count: noteCount })
                : t('bookshelf.notes')}
            </button>
            <button
              type="button"
              className="book-reader-btn"
              aria-expanded={panel === 'search'}
              onClick={(event) => togglePanel('search', event.currentTarget)}
            >
              {t('bookshelf.search')}
            </button>
            <button
              type="button"
              className="book-reader-btn"
              aria-expanded={panel === 'appearance'}
              onClick={(event) => togglePanel('appearance', event.currentTarget)}
            >
              {t('bookshelf.appearance')}
            </button>
            {book.has_audiobook && onToggleListen && (
              <button
                type="button"
                className="book-reader-btn"
                aria-pressed={Boolean(listening)}
                onClick={onToggleListen}
              >
                {t('bookshelf.listen')}
              </button>
            )}
          </div>
        </div>
      </header>
      {readingMatch && (
        <div className="book-reader-rail book-reader-alignment">
          <BookAlignmentNotice
            source="listening"
            progress={audioProgress}
            method={readingMatch.method}
            disabled={!readable.length || !checkpoint.ready || Boolean(checkpoint.error)}
            onAlign={() => void alignReading(audioProgress)}
            onDismiss={() => {
              alignmentRequest.current?.abort();
              dismissAlignment(true);
            }}
          />
        </div>
      )}
      {returnSpot && (
        <div className="book-reader-rail">
          <BookJumpNotice
            chapter={returnSpot.destination}
            previousTitle={returnSpot.title}
            alignment={returnSpot.alignment}
            onReturn={() => {
              jump(returnSpot.anchor);
              setReturnSpot(null);
              scroll.current?.focus({ preventScroll: true });
            }}
            onDismiss={() => setReturnSpot(null)}
          />
        </div>
      )}
      {listening && audioSession && (
        <div className="book-reader-panel-wrap book-reader-audio-wrap">
          <div className="book-reader-rail">
            <BookAudio key={book.id} book={book} session={audioSession} />
          </div>
        </div>
      )}
      {(error || checkpoint.error?.kind === 'save') && (
        <p className="book-reader-alert book-reader-rail" role="alert">
          {error || checkpoint.error?.message}
        </p>
      )}
      {manifestState === 'denied' && <p role="alert">{t('bookshelf.readDenied')}</p>}
      {manifestState === 'failed' &&
        recoveryNotice(t('bookshelf.contentsLoadFailed'), () => setManifestAttempt((i) => i + 1))}
      {failedSpine === spine &&
        recoveryNotice(t('bookshelf.chapterLoadFailed'), () => setChapterAttempt((i) => i + 1))}
      {checkpoint.error?.kind === 'load' &&
        recoveryNotice(t('bookshelf.readingProgressLoadFailed'), checkpoint.retry)}
      {checkpoint.error?.kind === 'conflict' &&
        recoveryNotice(
          t('bookshelf.readingProgressConflict'),
          checkpoint.retry,
          t('bookshelf.reloadReadingProgress'),
        )}
      <div ref={stageRef} className="book-reader-stage">
        <AnimatePresence>
          {panel !== null && (
            <ReaderDrawer ref={drawerRef} label={t(`bookshelf.${panel}`)}>
              <button
                type="button"
                className="book-reader-drawer-close icon-button"
                aria-label={t('common.close')}
                onClick={dismissPanel}
              >
                <Icon name="close" />
              </button>
              {panel === 'contents' &&
                (chapters.length ? (
                  <ul className="book-chapter-list">
                    {contents.map((chapter) => (
                      <li key={chapter.spine_index}>
                        <button
                          type="button"
                          data-level={chapter.level}
                          aria-current={
                            chapter.spine_index === contents[contentsPosition]?.spine_index
                              ? 'true'
                              : undefined
                          }
                          onClick={() =>
                            jumpWithReturn({
                              spine_index: chapter.target_spine_index ?? chapter.spine_index,
                              block_index: 0,
                              char_offset: 0,
                            })
                          }
                        >
                          <span className="book-chapter-name">{chapter.title}</span>
                          {!chapter.is_group && chapter.block_count !== 0 && (
                            <ReadingStatus
                              visits={readingVisits}
                              index={chapter.spine_index}
                              active={chapter.spine_index === spine}
                            />
                          )}
                          {chapter.is_group && (
                            <span aria-hidden="true" className="muted">
                              ↳
                            </span>
                          )}
                        </button>
                      </li>
                    ))}
                  </ul>
                ) : (
                  <p role="status" className="muted book-sheet-status">
                    {t(
                      manifestState === 'ready'
                        ? 'bookshelf.noContents'
                        : manifestState === 'loading'
                          ? 'bookshelf.loading'
                          : manifestState === 'denied'
                            ? 'bookshelf.readDenied'
                            : 'bookshelf.contentsLoadFailed',
                    )}
                  </p>
                ))}
              {panel === 'notes' && (
                <div className="book-notes-panel">
                  <div className="book-notes-header">
                    <strong>{t('bookshelf.notes')}</strong>
                    <button
                      type="button"
                      disabled={notesState === 'denied'}
                      onClick={() => void addMark()}
                    >
                      {t('bookshelf.bookmark')}
                    </button>
                  </div>
                  {notesState === 'loading' && <p role="status">{t('bookshelf.loading')}</p>}
                  {notesState === 'denied' && (
                    <p role="alert" className="error">
                      {t('bookshelf.readDenied')}
                    </p>
                  )}
                  {notesState === 'failed' && (
                    <p role="alert" className="error">
                      {t('bookshelf.notesFailed')}{' '}
                      <button type="button" onClick={() => retryNotes((i) => i + 1)}>
                        {t('bookshelf.retry')}
                      </button>
                    </p>
                  )}
                  {notesState === 'ready' && !marks.length && !annotations.length && (
                    <p role="status" className="muted book-sheet-status">
                      {t('bookshelf.noNotes')}
                    </p>
                  )}
                  {!!marks.length && (
                    <div className="book-notes-group">
                      <div className="book-notes-heading">
                        <span>{t('bookshelf.bookmarks')}</span>{' '}
                        <span className="muted tnum">({marks.length})</span>
                      </div>
                      <ul className="bookshelf-note-list">
                        {marks.map((mark) => (
                          <li key={mark.id} className="book-bookmark-card">
                            <button
                              type="button"
                              className="book-bookmark-quote"
                              onClick={() => jumpWithReturn(mark)}
                            >
                              {mark.excerpt || t('bookshelf.bookmark')}
                            </button>
                            <button
                              type="button"
                              className="bookshelf-note-delete"
                              aria-label={`${t('bookshelf.delete')} ${mark.excerpt || t('bookshelf.bookmark')}`}
                              onClick={() => void removeMark(mark.id)}
                            >
                              {t('bookshelf.delete')}
                            </button>
                          </li>
                        ))}
                      </ul>
                    </div>
                  )}
                  {!!annotations.length && (
                    <div className="book-notes-group">
                      <div className="book-notes-heading">
                        <span>{t('bookshelf.annotations')}</span>{' '}
                        <span className="muted tnum">({annotations.length})</span>
                      </div>
                      <ul className="bookshelf-note-list">
                        {annotations.map((annotation) => (
                          <li
                            key={annotation.id}
                            className="book-annotation-card"
                            data-color={annotation.color}
                          >
                            <div className="book-annotation-card-head">
                              <button
                                type="button"
                                className="book-annotation-quote"
                                onClick={() =>
                                  jumpWithReturn({
                                    spine_index: annotation.spine_index,
                                    block_index: annotation.start_block_index,
                                    char_offset: annotation.start_char_offset,
                                  })
                                }
                              >
                                {annotation.selected_text}
                              </button>
                              <div className="book-annotation-card-actions">
                                <button
                                  type="button"
                                  className="bookshelf-note-edit"
                                  aria-label={`${annotation.note ? t('bookshelf.editNote') : t('bookshelf.addNote')} ${annotation.selected_text}`}
                                  onClick={() => {
                                    setEditingAnnId(annotation.id);
                                    setEditingAnnColor(annotation.color);
                                    setEditingAnnNote(annotation.note || '');
                                  }}
                                >
                                  {annotation.note
                                    ? t('bookshelf.editNote')
                                    : t('bookshelf.addNote')}
                                </button>
                                <button
                                  type="button"
                                  className="bookshelf-note-delete"
                                  aria-label={`${t('bookshelf.delete')} ${annotation.selected_text}`}
                                  onClick={() => void removeAnnotation(annotation.id)}
                                >
                                  {t('bookshelf.delete')}
                                </button>
                              </div>
                            </div>
                            {editingAnnId === annotation.id ? (
                              <form
                                className="book-annotation-editor"
                                onSubmit={(event) => {
                                  event.preventDefault();
                                  void updateAnnotation(
                                    annotation,
                                    editingAnnColor,
                                    editingAnnNote,
                                  ).then((saved) => {
                                    if (saved) setEditingAnnId(null);
                                  });
                                }}
                              >
                                {annotationFields(
                                  editingAnnColor,
                                  setEditingAnnColor,
                                  editingAnnNote,
                                  setEditingAnnNote,
                                )}
                                <div className="book-annotation-editor-actions">
                                  <button type="button" onClick={() => setEditingAnnId(null)}>
                                    {t('bookshelf.cancel')}
                                  </button>
                                  <button type="submit" className="primary">
                                    {t('bookshelf.save')}
                                  </button>
                                </div>
                              </form>
                            ) : annotation.note ? (
                              <p className="book-annotation-note">{annotation.note}</p>
                            ) : null}
                          </li>
                        ))}
                      </ul>
                    </div>
                  )}
                </div>
              )}
              {panel === 'search' && (
                <div className="book-search-panel">
                  <form
                    className="book-search-form"
                    onSubmit={(event) => {
                      event.preventDefault();
                      const submitted = query;
                      setSearchState('loading');
                      setSearchedQuery(null);
                      setMatches([]);
                      void api<{ items: Match[] }>(
                        prefix + `/ebook/search?q=${encodeURIComponent(submitted)}`,
                      )
                        .then((value) => {
                          setMatches(value.items);
                          setSearchedQuery(submitted);
                          setSearchState('ready');
                        })
                        .catch((cause: Error) => setSearchState(loadFailure(cause)));
                    }}
                  >
                    <input
                      type="search"
                      aria-label={t('bookshelf.searchText')}
                      placeholder={t('bookshelf.searchText')}
                      value={query}
                      required
                      onChange={(event) => setQuery(event.target.value)}
                    />
                    <button type="submit" disabled={searchState === 'loading'}>
                      {t(searchState === 'loading' ? 'bookshelf.loading' : 'bookshelf.search')}
                    </button>
                  </form>
                  {(searchState === 'failed' || searchState === 'denied') && (
                    <p role="alert">
                      {t(
                        searchState === 'denied'
                          ? 'bookshelf.readDenied'
                          : 'bookshelf.searchFailed',
                      )}
                    </p>
                  )}
                  {!!matches.length ? (
                    <ul className="bookshelf-note-list">
                      {matches.map((match, index) => (
                        <li key={index} className="book-bookmark-card">
                          <button
                            type="button"
                            className="book-bookmark-quote"
                            onClick={() => jumpWithReturn(match)}
                          >
                            {match.excerpt}
                          </button>
                        </li>
                      ))}
                    </ul>
                  ) : searchedQuery !== null ? (
                    <p role="status" className="muted book-sheet-status">
                      {t('bookshelf.noMatches')}
                    </p>
                  ) : null}
                </div>
              )}
              {panel === 'appearance' && (
                <div className="book-appearance-panel">
                  <strong>{t('bookshelf.appearance')}</strong>
                  <div className="book-type-font">
                    <select
                      aria-label={t('bookshelf.font')}
                      value={font}
                      onChange={(event) => changeType({ font: event.target.value })}
                    >
                      <option value="serif">{t('bookshelf.serif')}</option>
                      <option value="sans-serif">{t('bookshelf.sans')}</option>
                    </select>
                    <button
                      type="button"
                      aria-pressed={dark}
                      onClick={() => {
                        writePreference('reader-dark', dark ? '0' : '1');
                        setDark(!dark);
                      }}
                    >
                      {t('bookshelf.dark')}
                    </button>
                  </div>
                  {(
                    [
                      ['size', t('bookshelf.fontSize'), 14, 24, 1, size + ' px'],
                      [
                        'lineHeight',
                        t('bookshelf.lineHeight'),
                        1.2,
                        2.2,
                        0.1,
                        lineHeight.toFixed(1) + '×',
                      ],
                      [
                        'gap',
                        t('bookshelf.paragraphGap'),
                        0,
                        1.5,
                        0.1,
                        t('bookshelf.gapValue', { value: gap.toFixed(1) }),
                      ],
                    ] as const
                  ).map(([key, label, min, max, step, value]) => (
                    <label className="bookshelf-range" key={key}>
                      <span>{label}</span>
                      <input
                        type="range"
                        aria-label={label}
                        aria-valuetext={value}
                        min={min}
                        max={max}
                        step={step}
                        value={typography[key]}
                        onChange={(event) => changeType({ [key]: Number(event.target.value) })}
                      />
                      <output className="tnum">{value}</output>
                    </label>
                  ))}
                  {(
                    [
                      [
                        'indent',
                        t('bookshelf.firstIndent'),
                        [0, 1, 2],
                        [
                          t('bookshelf.noIndent'),
                          t('bookshelf.oneIndent'),
                          t('bookshelf.twoIndent'),
                        ],
                      ],
                      [
                        'width',
                        t('bookshelf.lineWidth'),
                        [36, 42, 48],
                        [t('bookshelf.narrow'), t('bookshelf.regular'), t('bookshelf.wide')],
                      ],
                    ] as const
                  ).map(([key, label, values, names]) => (
                    <div className="book-type-options" key={key}>
                      <span>{label}</span>
                      <div role="group" aria-label={label} className="book-segmented">
                        {values.map((value, i) => (
                          <button
                            type="button"
                            key={value}
                            aria-pressed={typography[key] === value}
                            onClick={() => changeType({ [key]: value })}
                          >
                            {names[i]}
                          </button>
                        ))}
                      </div>
                    </div>
                  ))}
                  <button
                    type="button"
                    className="book-type-reset"
                    onClick={() => changeType(defaultType)}
                  >
                    {t('bookshelf.resetTypography')}
                  </button>
                </div>
              )}
            </ReaderDrawer>
          )}
        </AnimatePresence>
        {selection && (
          <div
            className={`book-highlight-bar is-${selection.anchor.placement}${draftNoteMode ? ' is-composing' : ''}`}
            style={{ left: `${selection.anchor.x}px`, top: `${selection.anchor.y}px` }}
            role="toolbar"
            aria-label={t('bookshelf.annotations')}
          >
            {draftNoteMode ? (
              <form
                className="book-annotation-editor"
                onSubmit={(event) => {
                  event.preventDefault();
                  void annotate(draftColor, draftNote);
                }}
              >
                {annotationFields(draftColor, setDraftColor, draftNote, setDraftNote, true)}
                <div className="book-annotation-editor-actions">
                  <button
                    type="button"
                    onClick={() => {
                      setDraftNoteMode(false);
                      setDraftNote('');
                    }}
                  >
                    {t('bookshelf.cancel')}
                  </button>
                  <button type="submit" className="primary">
                    {t('bookshelf.save')}
                  </button>
                </div>
              </form>
            ) : (
              <>
                {colors.map((color) => (
                  <button
                    type="button"
                    key={color}
                    className="book-color-dot"
                    data-color={color}
                    aria-label={t(`bookshelf.colors.${color}`)}
                    title={t(`bookshelf.colors.${color}`)}
                    onClick={() => void annotate(color)}
                  />
                ))}
                {customColorPicker(draftColor, setDraftColor)}
                <button
                  type="button"
                  className="book-highlight-note-btn"
                  aria-label={t('bookshelf.applyCustomColor')}
                  title={t('bookshelf.applyCustomColor')}
                  onClick={() => void annotate(customColor)}
                >
                  <span aria-hidden="true">✓</span>
                </button>
                <span className="book-highlight-divider" aria-hidden="true" />
                <button
                  type="button"
                  className="book-highlight-note-btn"
                  onClick={() => setDraftNoteMode(true)}
                >
                  {t('bookshelf.addNote')}
                </button>
              </>
            )}
          </div>
        )}
        {!selection && activeMark && (
          <div
            className={`book-highlight-bar is-${activeMark.anchor.placement} is-composing`}
            style={{ left: `${activeMark.anchor.x}px`, top: `${activeMark.anchor.y}px` }}
            role="dialog"
            aria-label={t('bookshelf.annotations')}
          >
            <form
              className="book-annotation-editor"
              onSubmit={(event) => {
                event.preventDefault();
                void updateAnnotation(activeMark.annotation, editingAnnColor, editingAnnNote).then(
                  (saved) => {
                    if (saved) setActiveMark(null);
                  },
                );
              }}
            >
              {annotationFields(
                editingAnnColor,
                setEditingAnnColor,
                editingAnnNote,
                setEditingAnnNote,
              )}
              <div className="book-annotation-editor-actions">
                <button
                  type="button"
                  onClick={() => void removeAnnotation(activeMark.annotation.id)}
                >
                  {t('bookshelf.delete')}
                </button>
                <button type="button" onClick={() => setActiveMark(null)}>
                  {t('bookshelf.cancel')}
                </button>
                <button type="submit" className="primary">
                  {t('bookshelf.save')}
                </button>
              </div>
            </form>
          </div>
        )}
        <div
          ref={scroll}
          style={{ '--book-width': width + 'rem' } as CSSProperties}
          className={`book-reader-viewport book-reader-${mode}`}
          onScroll={() => {
            setActiveMark(null);
            syncAnchor();
          }}
          onPointerUp={selectText}
          onKeyUp={selectText}
          onClick={(event) => {
            const currentSel = window.getSelection();
            if (currentSel && !currentSel.isCollapsed) return;
            const mark = (event.target as HTMLElement | null)?.closest<HTMLElement>(
              'mark[data-annotation-id]',
            );
            if (!mark) {
              setActiveMark(null);
              return;
            }
            const found = annotations.find((item) => item.id === mark.dataset.annotationId);
            if (!found) return;
            setEditingAnnColor(found.color);
            setEditingAnnNote(found.note || '');
            setActiveMark({
              annotation: found,
              anchor: anchorFromRect(mark.getBoundingClientRect(), 158, 168),
            });
          }}
          tabIndex={0}
          aria-label={book.title}
        >
          {loadedSpine !== spine ? (
            failedSpine !== spine && (
              <p role="status" className="muted book-reader-loading">
                {t('bookshelf.loading')}
              </p>
            )
          ) : (
            <article
              className="book-reader-document"
              style={
                {
                  fontFamily: font === 'serif' ? 'var(--font-display)' : 'var(--font-sans)',
                  fontSize: size,
                  lineHeight,
                  '--book-gap': gap + 'em',
                  '--book-indent': indent + 'em',
                } as CSSProperties
              }
            >
              {blocks.map((block) => {
                if (block.image_key) {
                  return (
                    <img
                      key={block.block_index}
                      data-block={block.block_index}
                      alt=""
                      onLoad={() => {
                        if (loadedSpine === spine) restore(visible.current);
                      }}
                      src={`/api/v1${prefix}/ebook/assets/${block.image_key}`}
                    />
                  );
                }
                const children = renderBlockContent(block, spineAnnotations);
                if (/^h[1-6]$/.test(block.tag)) {
                  return (
                    <h2 key={block.block_index} data-block={block.block_index}>
                      {children}
                    </h2>
                  );
                }
                if (block.tag === 'blockquote') {
                  return (
                    <blockquote key={block.block_index} data-block={block.block_index}>
                      {children}
                    </blockquote>
                  );
                }
                if (block.tag === 'li') {
                  return (
                    <p
                      key={block.block_index}
                      data-block={block.block_index}
                      className="book-list-item"
                    >
                      {children}
                    </p>
                  );
                }
                return (
                  <p
                    key={block.block_index}
                    data-block={block.block_index}
                    className={
                      block.tag === 'p' && !/^\s/.test(block.text) ? 'book-paragraph' : undefined
                    }
                  >
                    {children}
                  </p>
                );
              })}
            </article>
          )}
        </div>
      </div>
      <footer className="book-reader-footer">
        <div className="book-reader-rail book-reader-footer-inner">
          {chapters.length ? (
            <span className="book-reader-progress muted tnum">
              {position >= 0 &&
                t('bookshelf.chapterProgress', {
                  current: position + 1,
                  total: readable.length,
                })}
              {activeChapter?.title && `${position >= 0 ? ' · ' : ''}${activeChapter.title}`}
            </span>
          ) : (
            <span />
          )}
          <div className="book-reader-pager">
            <button
              type="button"
              onClick={() => page(-1)}
              disabled={mode === 'scroll' && previousSpine === undefined}
            >
              {t(mode === 'scroll' ? 'bookshelf.prevChapter' : 'bookshelf.previous')}
            </button>
            <button
              type="button"
              onClick={() => page(1)}
              disabled={
                !chapters.length ||
                (mode === 'scroll' &&
                  spine === lastSpine &&
                  (loadedSpine !== spine ||
                    !blocks.length ||
                    !checkpoint.ready ||
                    checkpoint.error?.kind === 'load' ||
                    checkpoint.error?.kind === 'conflict'))
              }
            >
              {t(
                mode === 'paginated'
                  ? 'bookshelf.next'
                  : spine === lastSpine
                    ? 'bookshelf.finishReading'
                    : 'bookshelf.nextChapter',
              )}
            </button>
          </div>
        </div>
      </footer>
    </section>
  );
}

export interface AudioChapter {
  chapter_index: number;
  file_index: number;
  title: string;
  duration_ms: number;
  start_file_ms: number;
  start_book_ms: number;
  end_file_ms: number;
  section_title: string | null;
  hidden: boolean;
}

export interface AudioManifest {
  total_duration_ms: number;
  chapters: AudioChapter[];
  files: {
    file_index: number;
    relative_name: string;
    duration_ms: number;
    codec: string | null;
    file_size: number;
    start_book_ms: number;
  }[];
}

export function audioRemainingMs(chapters: AudioChapter[], index: number, positionMs: number) {
  const current = chapters[index];
  return (
    (current ? Math.max(0, current.duration_ms - positionMs) : 0) +
    chapters.reduce(
      (sum, chapter) =>
        chapter.chapter_index > index && !chapter.hidden ? sum + chapter.duration_ms : sum,
      0,
    )
  );
}

interface AudioAlignment {
  position: number;
  onAligned?: (previous: Listening) => void;
}

export type BookHandoff = { book: Book; manifest: AudioManifest; progress: Listening & Checkpoint };
export interface BookAudioSession {
  restorePaused: (saved: BookHandoff) => void;
  pendingPlay: () => boolean;
  cast: CastController;
  canSeek: boolean;
  book: Book | null;
  savedProgress: { bookId: string; progress: NonNullable<Book['listening_progress']> } | null;
  chapters: AudioChapter[] | null;
  current: AudioChapter | undefined;
  audioReady: boolean;
  buffering: boolean;
  streamFailed: boolean;
  index: number;
  rate: number;
  timer: number;
  seriesAutoplay: boolean;
  playing: boolean;
  positionMs: number;
  error: string;
  audio: RefObject<HTMLAudioElement | null>;
  open: (
    nextBook: Book,
    autoplayNow?: boolean,
    targetChapterIndex?: number,
    align?: AudioAlignment,
  ) => void;
  close: () => void;
  discard: () => void;
  choose: (next: number, play?: boolean, position?: number) => void;
  seekBy: (seconds: number) => void;
  seekToChapterMs: (chapterMs: number) => void;
  togglePlay: () => void;
  setRate: (rate: number) => void;
  setTimer: (minutes: number) => void;
  setSeriesAutoplay: (enabled: boolean) => void;
  refreshChapters: (bookId: string, manifest: AudioManifest, structural?: boolean) => void;
  next: () => void;
  remainingMs: number;
  streamRevision: number;
  bindHandlers: {
    onLoadStart: () => void;
    onWaiting: () => void;
    onCanPlay: () => void;
    onError: () => void;
    onLoadedMetadata: () => void;
    onPlay: () => void;
    onPause: () => void;
    onSeeked: () => void;
    onEnded: () => void;
    onTimeUpdate: () => void;
  };
}

export function useBookAudioSession({
  cast,
  activeElsewhere,
  onPlay,
  userId,
  volume,
}: {
  cast: CastController;
  activeElsewhere: boolean;
  onPlay: () => void;
  userId: string;
  volume: number;
}): BookAudioSession {
  const audio = useRef<HTMLAudioElement>(null);
  const [book, setBook] = useState<Book | null>(null);
  const [handoff, setHandoff] = useState<(BookHandoff & { revision: number }) | null>(null);
  const [savedProgress, setSavedProgress] = useState<BookAudioSession['savedProgress']>(null);
  const [chapters, setChapters] = useState<AudioChapter[] | null>(null);
  const [index, setIndex] = useState(0);
  const [rate, setRate] = useState(1);
  const [timer, setTimer] = useState(0);
  const [seriesAutoplay, setSeriesAutoplayState] = useState(() => readSeriesAutoplay());
  const seriesAutoplayRef = useRef(seriesAutoplay);
  seriesAutoplayRef.current = seriesAutoplay;
  const { t } = useTranslation();
  const [streamState, setStreamState] = useState<'loading' | 'ready' | 'failed'>('loading');
  const [localPlaying, setPlaying] = useState(false);
  const [localMs, setPositionMs] = useState(0);
  const [error, setError] = useState('');
  const [manualStart, setManualStart] = useState(false);
  const [restartRevision, restartAudio] = useState(0);
  const [streamRevision, setStreamRevision] = useState(0);
  const restore = useRef(0);
  const touched = useRef(false);
  const autoplay = useRef(false);
  const sessionGen = useRef(0);
  const sessionBookId = useRef<string | null>(null);
  const continuing = useRef(false);
  const pendingChapter = useRef<number | null>(null);
  const alignment = useRef<
    (AudioAlignment & { bookId: string; index: number; previous?: Listening }) | null
  >(null);
  const volumeRef = useRef(volume);
  volumeRef.current = volume;
  const prevElsewhere = useRef(activeElsewhere);
  const lastSavedAt = useRef(0);
  const current = chapters?.[index];
  const nextIndex = chapters?.find(
    (chapter) => chapter.chapter_index > index && !chapter.hidden,
  )?.chapter_index;
  const prefix = book ? `/books/${book.id}` : '';
  const casting = cast.activeTargetId !== null;
  const trackId = book && current ? `book_ch_${book.id}_${current.chapter_index}` : '';
  const sentChapter = useRef('');
  const [boundChapter, setBoundChapter] = useState('');
  const pauseOnCast = useRef(false);
  const remote =
    casting && boundChapter === trackId && cast.activeState?.track_id === trackId
      ? cast.activeState
      : null;
  const playing = casting
    ? remote?.state === 'playing' || remote?.state === 'buffering'
    : localPlaying;
  const remoteSeconds = usePlaybackPosition(cast.position, Boolean(remote));
  const positionMs =
    remote && current ? Math.min(current.duration_ms, Math.round(remoteSeconds * 1000)) : localMs;
  const streamFailed = !casting && !!current && streamState === 'failed';
  const canSeek = !casting || !!cast.activeDevice?.capabilities.can_seek;
  const playbackRate = casting ? 1 : rate;

  const checkpoint = useCheckpoint<Listening>(
    prefix ? `${prefix}/listening-progress` : '',
    (value) => {
      const target = alignment.current;
      if (target?.onAligned && target.bookId === book?.id) {
        target.previous = value;
        setRate(value.playback_rate);
      } else if (!touched.current && pendingChapter.current === null) {
        restore.current = value.version ? value.chapter_position_ms : 0;
        setPositionMs(restore.current);
        setIndex((previous) => (value.version ? value.chapter_index : previous));
        if (value.version) setRate(value.playback_rate);
      }
    },
    book?.listening_progress?.completed ? 'restart' : 'resume',
    restartRevision,
    (saved) => {
      if (!book || saved.updated_at === undefined) return;
      const chapter = chapters?.[saved.chapter_index];
      const total =
        book.audiobook_summary?.total_duration_ms ??
        chapters?.reduce((sum, item) => sum + item.duration_ms, 0) ??
        0;
      const position =
        saved.book_position_ms ?? (chapter?.start_book_ms ?? 0) + saved.chapter_position_ms;
      setSavedProgress({
        bookId: book.id,
        progress: {
          chapter_index: saved.chapter_index,
          chapter_title: chapter?.title ?? null,
          chapter_position_ms: saved.chapter_position_ms,
          book_position_ms: position,
          total_duration_ms: total,
          overall_ratio: total > 0 ? Math.min(1, position / total) : 0,
          completed: Boolean(saved.completed),
          playback_rate: saved.playback_rate,
          updated_at: saved.updated_at,
        },
      });
    },
    handoff?.revision === restartRevision ? handoff.progress : undefined,
  );

  useEffect(() => {
    const target = alignment.current;
    if (
      !target ||
      target.bookId !== book?.id ||
      target.index !== current?.chapter_index ||
      !checkpoint.ready ||
      checkpoint.error
    )
      return;
    alignment.current = null;
    checkpoint.save(
      {
        chapter_index: target.index,
        chapter_position_ms: target.position,
        playback_rate: playbackRate,
      },
      false,
      () => {
        if (target.previous) target.onAligned?.(target.previous);
      },
    );
  }, [book?.id, current?.chapter_index, checkpoint, playbackRate]);

  const setSeriesAutoplay = useCallback((enabled: boolean) => {
    seriesAutoplayRef.current = enabled;
    setSeriesAutoplayState(enabled);
    writePreference(BOOK_SERIES_AUTOPLAY_KEY, enabled ? '1' : '0');
  }, []);

  useEffect(() => {
    const sync = () => setSeriesAutoplayState(readSeriesAutoplay());
    sync();
    window.addEventListener(preferencesChanged, sync);
    window.addEventListener('storage', sync);
    return () => {
      window.removeEventListener(preferencesChanged, sync);
      window.removeEventListener('storage', sync);
    };
  }, [userId]);

  useEffect(() => {
    sessionGen.current += 1;
    sessionBookId.current = null;
    sentChapter.current = '';
    setBoundChapter('');
    continuing.current = false;
    touched.current = false;
    audio.current?.pause();
    setPlaying(false);
    setTimer(0);
    setManualStart(false);
    setHandoff(null);
    setBook(null);
    setSavedProgress(null);
    setChapters(null);
  }, [userId]);

  useEffect(() => {
    setChapters(null);
    setStreamState('loading');
    setIndex(0);
    setRate(1);
    setPositionMs(0);
    setError('');
    setPlaying(false);
    setManualStart(false);
    restore.current = 0;
    touched.current = false;
    if (!prefix) {
      pendingChapter.current = null;
      return;
    }
    const request = new AbortController();
    const manifest = handoff
      ? Promise.resolve(handoff.manifest)
      : api<AudioManifest>(prefix + '/audiobook', { signal: request.signal });
    void manifest
      .then((value) => {
        if (request.signal.aborted) return;
        setChapters(value.chapters);
        if (pendingChapter.current !== null && value.chapters?.[pendingChapter.current]) {
          restore.current =
            alignment.current?.bookId === book?.id ? (alignment.current?.position ?? 0) : 0;
          touched.current = true;
          setManualStart(true);
          setPositionMs(restore.current);
          setIndex(pendingChapter.current);
          pendingChapter.current = null;
        } else if (value.chapters.length > 0) {
          setIndex((prev) => Math.min(prev, value.chapters.length - 1));
        }
      })
      .catch((cause: Error) => {
        if (!request.signal.aborted) setError(cause.message);
      });
    return () => request.abort();
  }, [prefix, handoff]);

  useEffect(() => {
    if (audio.current) audio.current.playbackRate = rate;
  }, [rate]);

  useEffect(() => {
    if (audio.current) audio.current.volume = volume;
  }, [volume]);

  const readPosition = () =>
    current && audio.current?.readyState
      ? Math.max(0, Math.round(audio.current.currentTime * 1000 - current.start_file_ms))
      : positionMs;

  const save = (completed = false, ms = readPosition(), event = 'seek'): Promise<boolean> => {
    if (!current || !touched.current || sessionBookId.current !== book?.id)
      return Promise.resolve(false);
    return checkpoint.save(
      {
        chapter_index: index,
        chapter_position_ms: completed ? current.duration_ms : ms,
        playback_rate: playbackRate,
      },
      completed,
      undefined,
      casting || playbackSyncMode(userId) === 'off' ? 'off' : completed ? 'ended' : event,
    );
  };

  const pause = useRef<() => void>(() => {});
  pause.current = () => {
    autoplay.current = false;
    if (remote && current && playing) {
      void cast.bookCommand('pause', trackId, positionMs, current.duration_ms);
    } else {
      audio.current?.pause();
    }
  };
  useEffect(() => {
    if (!timer) return;
    const timeout = window.setTimeout(() => {
      pause.current();
      setTimer(0);
    }, timer * 60_000);
    return () => window.clearTimeout(timeout);
  }, [timer]);

  const close = (saveProgress = true, stop = true) => {
    if (saveProgress) void save();
    if (
      stop &&
      casting &&
      (sentChapter.current || cast.activeState?.track_id?.startsWith('book_ch_'))
    )
      void cast.selectBookOutput(null);
    sentChapter.current = '';
    setBoundChapter('');
    sessionGen.current += 1;
    sessionBookId.current = null;
    continuing.current = false;
    touched.current = false;
    audio.current?.pause();
    pendingChapter.current = null;
    alignment.current = null;
    autoplay.current = false;
    restore.current = 0;
    lastSavedAt.current = 0;
    setManualStart(false);
    setPlaying(false);
    setPositionMs(0);
    setIndex(0);
    setError('');
    setTimer(0);
    setHandoff(null);
    setBook(null);
    setChapters(null);
  };

  useEffect(() => {
    const rising = activeElsewhere && !prevElsewhere.current;
    prevElsewhere.current = activeElsewhere;
    const replaced = boundChapter && cast.remoteQueue && !remote;
    if (book && (rising || replaced)) close(true, false);
  }, [activeElsewhere, book, close, cast.remoteQueue, remote, boundChapter]);

  const playAudio = useCallback(() => {
    setError('');
    void audio.current?.play().catch((cause: Error) => {
      if (cause.name !== 'AbortError' && !audio.current?.error) setError(cause.message);
    });
  }, []);

  const playChapter = async (chapter: AudioChapter, ms: number, paused = false) => {
    if (!book) return;
    const id = `book_ch_${book.id}_${chapter.chapter_index}`;
    setBoundChapter('');
    sentChapter.current = id;
    touched.current = true;
    setPositionMs(ms);
    onPlay();
    const started = await cast.bookCommand('play_queue', id, ms, chapter.duration_ms);
    if (!started || sentChapter.current !== id) return;
    setBoundChapter(id);
    if (paused) await cast.bookCommand('pause', id, ms, chapter.duration_ms);
  };

  const togglePlay = () => {
    if (playing) {
      pause.current();
    } else if (casting && current) {
      if (remote?.state === 'paused') {
        onPlay();
        void cast.bookCommand('resume', trackId, positionMs, current.duration_ms);
      } else {
        playChapter(current, positionMs >= current.duration_ms ? 0 : positionMs);
      }
    } else {
      touched.current = true;
      setManualStart(true);
      onPlay();
      if (streamFailed) {
        restore.current = positionMs;
        autoplay.current = true;
        audio.current?.load();
      } else {
        playAudio();
      }
    }
  };

  const choose = (next: number, play = false, position = 0, recordPrevious = true) => {
    if (!chapters?.[next]) return;
    continuing.current = false;
    if (play && !casting) onPlay();
    if (recordPrevious) save();
    restore.current = position;
    touched.current = true;
    setManualStart(true);
    autoplay.current = play;
    setPositionMs(position);
    setError('');
    if (casting) {
      autoplay.current = false;
      if (play || remote) void playChapter(chapters[next], position, !play);
    } else if (chapters[next].file_index !== current?.file_index || streamFailed) {
      setPlaying(false);
      setStreamState('loading');
      if (chapters[next].file_index === current?.file_index) audio.current?.load();
    } else if (audio.current) {
      audio.current.currentTime = (chapters[next].start_file_ms + position) / 1000;
      if (play) {
        autoplay.current = false;
        playAudio();
      }
    }
    setIndex(next);
  };

  const open = (
    nextBook: Book,
    autoplayNow = false,
    targetChapterIndex?: number,
    align?: AudioAlignment,
    recordPrevious = true,
    paused?: BookHandoff,
  ) => {
    if (autoplayNow) onPlay();
    if (!paused && book?.id === nextBook.id) {
      sessionBookId.current = nextBook.id;
      const restarting =
        autoplayNow && targetChapterIndex === 0 && nextBook.listening_progress?.completed;
      if (restarting) {
        setBook(nextBook);
        restartAudio((revision) => revision + 1);
      }
      if (targetChapterIndex !== undefined && chapters?.[targetChapterIndex]) {
        const previous = {
          chapter_index: index,
          chapter_position_ms: positionMs,
          playback_rate: rate,
        };
        if (align)
          alignment.current = {
            bookId: nextBook.id,
            index: targetChapterIndex,
            previous,
            ...align,
          };
        choose(
          targetChapterIndex,
          autoplayNow || Boolean(align && playing),
          align?.position,
          !restarting,
        );
        if (targetChapterIndex === index && align && checkpoint.ready && !checkpoint.error) {
          alignment.current = null;
          checkpoint.save(
            {
              chapter_index: index,
              chapter_position_ms: align.position,
              playback_rate: playbackRate,
            },
            false,
            () => align.onAligned?.(previous),
          );
        }
      } else if (autoplayNow) {
        togglePlay();
      }
      return;
    }
    if (recordPrevious) void save();
    if (remote && current && !autoplayNow) {
      void cast.bookCommand('stop', trackId, positionMs, current.duration_ms);
    }
    sentChapter.current = '';
    setBoundChapter('');
    sessionGen.current += 1;
    sessionBookId.current = nextBook.id;
    continuing.current = false;
    touched.current = false;
    autoplay.current = autoplayNow;
    pendingChapter.current = targetChapterIndex ?? null;
    alignment.current =
      targetChapterIndex !== undefined && align
        ? { bookId: nextBook.id, index: targetChapterIndex, ...align }
        : null;
    restore.current = 0;
    lastSavedAt.current = 0;
    audio.current?.pause();
    setPlaying(false);
    setManualStart(false);
    setChapters(null);
    setIndex(0);
    setPositionMs(0);
    setError('');
    setHandoff(paused ? { ...paused, revision: restartRevision + 1 } : null);
    setBook(nextBook);
    if (paused) {
      setTimer(0);
      restartAudio((revision) => revision + 1);
      setStreamRevision((revision) => revision + 1);
    }
  };

  const seekToChapterMs = (chapterMs: number) => {
    if (!current || !canSeek) return;
    const clamped = Math.max(0, Math.min(current.duration_ms, chapterMs));
    if (remote) {
      void cast.bookCommand('seek', trackId, clamped, current.duration_ms).then((ok) => {
        if (ok && remote.state !== 'paused' && sentChapter.current === trackId)
          void save(false, clamped);
      });
    } else {
      if (audio.current?.readyState)
        audio.current.currentTime = (current.start_file_ms + clamped) / 1000;
      else restore.current = clamped;
      setPositionMs(clamped);
    }
  };

  const refreshChapters = (bookId: string, manifest: AudioManifest, structural = false) => {
    if (book?.id !== bookId) return;
    if (structural) {
      autoplay.current = playing;
      if (remote && current)
        void cast.bookCommand('stop', trackId, positionMs, current.duration_ms);
      sentChapter.current = '';
      setBoundChapter('');
      touched.current = false;
      audio.current?.pause();
      setManualStart(false);
      setPlaying(false);
      setPositionMs(0);
      setIndex(0);
      restartAudio((revision) => revision + 1);
      setStreamRevision((revision) => revision + 1);
    }
    setChapters(manifest.chapters);
  };

  const findNextSeriesBook = async (currentBook: Book): Promise<Book | null> => {
    const seriesName = currentBook.series_name?.trim();
    if (!seriesName || typeof currentBook.series_index !== 'number') return null;
    const candidates: Book[] = [];
    for (let offset = 0; ; offset += 100) {
      const query = new URLSearchParams({
        series_name: seriesName,
        library_id: currentBook.library_id,
        format: 'audiobook',
        limit: '100',
        offset: String(offset),
      });
      const page = await api<{ items: Book[]; has_more: boolean }>(`/books?${query.toString()}`);
      candidates.push(...page.items);
      if (!page.has_more || page.items.length === 0) break;
    }
    return selectNextSeriesAudiobook(currentBook, candidates);
  };

  const advance = async (ended: boolean) => {
    if (nextIndex !== undefined) {
      if (ended && current) void save(false, current.duration_ms);
      choose(nextIndex, ended || playing, 0, !ended);
      return;
    }
    if (!current) return;
    const activeGen = sessionGen.current;
    const finishedBook = book;
    const canContinue =
      ended &&
      seriesAutoplayRef.current &&
      Boolean(finishedBook?.series_name?.trim()) &&
      typeof finishedBook?.series_index === 'number';
    const completionSave = save(true);
    if (remote && !ended) {
      sentChapter.current = '';
      setBoundChapter('');
      void cast.bookCommand('stop', trackId, positionMs, current.duration_ms);
    }
    // Clear touched before pausing/clamping so late pause/seeked events do not overwrite completed=true.
    touched.current = false;
    if (audio.current) {
      audio.current.currentTime = current.end_file_ms / 1000;
      audio.current.pause();
    }
    setPositionMs(current.duration_ms);
    setPlaying(false);
    if (!canContinue || !finishedBook || continuing.current) return;
    continuing.current = true;
    try {
      const saved = await completionSave;
      if (sessionGen.current !== activeGen || !saved) return;
      const nextBook = await findNextSeriesBook(finishedBook);
      if (sessionGen.current !== activeGen || !seriesAutoplayRef.current || !nextBook) return;
      open(
        nextBook,
        true,
        nextBook.listening_progress?.completed ? 0 : undefined,
        undefined,
        false,
      );
    } catch {
      // Stop quietly when series lookup fails at book completion.
    } finally {
      if (sessionGen.current === activeGen) {
        continuing.current = false;
      }
    }
  };

  const audioReady = Boolean(chapters && current && (checkpoint.ready || manualStart));

  const selectOutput = async (device: CastDevice | null) => {
    if (cast.activeTargetId === (device?.target_id ?? null)) return;
    const ms = readPosition();
    if (current) {
      void save(false, ms);
      restore.current = ms;
      setPositionMs(ms);
      pauseOnCast.current = !!device && !playing;
      autoplay.current = !!device || playing;
      audio.current?.pause();
    }
    await cast.selectBookOutput(device);
  };

  useEffect(() => {
    if (!casting) {
      sentChapter.current = '';
      setBoundChapter('');
      return;
    }
    if (!audioReady || !current || !autoplay.current || !cast.activeDevice) return;
    autoplay.current = false;
    void playChapter(current, restore.current, pauseOnCast.current);
    pauseOnCast.current = false;
  }, [cast.activeTargetId, audioReady, trackId]);

  useEffect(() => {
    if (!remote || !current || sentChapter.current !== trackId) return;
    const ms = Math.min(remote.position_ms, current.duration_ms);
    setPositionMs(ms);
    if (remote.state === 'stopped' && remote.stop_reason === 'ended') {
      sentChapter.current = '';
      setBoundChapter('');
      void advance(true);
    } else if (
      remote.state === 'paused' ||
      (remote.state === 'playing' && Date.now() - lastSavedAt.current > 10_000)
    ) {
      lastSavedAt.current = Date.now();
      void save(false, ms);
    }
  }, [remote, checkpoint.ready]);

  return {
    cast: { ...cast, selectLocal: () => selectOutput(null), selectDevice: selectOutput },
    canSeek,
    book,
    savedProgress,
    chapters,
    current,
    audioReady,
    index,
    rate: playbackRate,
    timer,
    seriesAutoplay,
    playing,
    positionMs,
    buffering: casting
      ? remote?.state === 'buffering'
      : !error && !checkpoint.error && (!audioReady || streamState === 'loading'),
    streamFailed,
    error: streamFailed
      ? t('bookshelf.audioLoadFailed')
      : error || checkpoint.error?.message || cast.error,
    audio,
    open,
    pendingPlay: () => autoplay.current || audio.current?.paused === false,
    restorePaused: (saved) => open(saved.book, false, undefined, undefined, false, saved),
    close: () => close(),
    discard: () => close(false),
    choose,
    seekBy: (seconds) => seekToChapterMs(readPosition() + seconds * 1000),
    seekToChapterMs,
    togglePlay,
    setRate,
    setTimer,
    setSeriesAutoplay,
    refreshChapters,
    next: () => void advance(false),
    remainingMs: chapters ? audioRemainingMs(chapters, index, positionMs) : 0,
    streamRevision,
    bindHandlers: {
      onLoadStart: () => setStreamState('loading'),
      onWaiting: () => setStreamState('loading'),
      onCanPlay: () => setStreamState('ready'),
      onError: () => {
        autoplay.current = false;
        setPlaying(false);
        setStreamState('failed');
      },
      onLoadedMetadata: () => {
        if (sessionBookId.current !== book?.id || !audio.current || !current) return;
        const targetMs = current.start_file_ms + restore.current;
        audio.current.currentTime = targetMs / 1000;
        audio.current.playbackRate = rate;
        audio.current.volume = volumeRef.current;
        setPositionMs(restore.current);
        restore.current = 0;
        if (autoplay.current) {
          autoplay.current = false;
          onPlay();
          playAudio();
        } else setStreamState('ready');
      },
      onPlay: () => {
        if (sessionBookId.current !== book?.id) return;
        touched.current = true;
        setPlaying(true);
        lastSavedAt.current = Date.now();
        void save(false, readPosition(), 'playing');
        onPlay();
      },
      onPause: () => {
        if (sessionBookId.current !== book?.id) return;
        setPlaying(false);
        void save(false, readPosition(), audio.current?.ended ? 'ended' : 'paused');
      },
      onSeeked: () => {
        if (sessionBookId.current !== book?.id) return;
        void save();
      },
      onEnded: () => {
        if (sessionBookId.current !== book?.id) return;
        void advance(true);
      },
      onTimeUpdate: () => {
        if (sessionBookId.current !== book?.id || !audio.current?.readyState || !current) return;
        const ms = Math.max(
          0,
          Math.round(audio.current.currentTime * 1000 - current.start_file_ms),
        );
        setPositionMs(ms);
        if (
          !audio.current.paused &&
          chapters?.[index + 1]?.file_index === current.file_index &&
          ms >= current.duration_ms
        ) {
          void advance(true);
        } else if (Date.now() - lastSavedAt.current > 10_000) {
          lastSavedAt.current = Date.now();
          void save();
        }
      },
    },
  };
}

export function BookAudioElement({ session }: { session: BookAudioSession }) {
  if (!session.book || session.cast.activeTargetId) return null;
  const src =
    session.audioReady && session.current
      ? `/api/v1/books/${session.book.id}/audiobook/files/${session.current.file_index}/stream${session.streamRevision ? `?revision=${session.streamRevision}` : ''}`
      : undefined;
  return <audio ref={session.audio} preload="metadata" src={src} {...session.bindHandlers} />;
}

export function BookAudio({ book, session }: { book: Book; session: BookAudioSession }) {
  const { t } = useTranslation();
  const openedBookId = useRef<string | null>(null);

  useEffect(() => {
    if (openedBookId.current === book.id) return;
    openedBookId.current = book.id;
    if (session.book?.id !== book.id) {
      session.open(book);
    }
  }, [book, session]);

  const current = session.book?.id === book.id ? session.current : undefined;
  const chapters = session.book?.id === book.id ? session.chapters : null;
  if (session.book && session.book.id !== book.id && openedBookId.current === book.id) {
    return null;
  }
  if (!current || !session.audioReady) {
    return (
      <p role={session.error ? 'alert' : 'status'}>{session.error || t('bookshelf.loading')}</p>
    );
  }
  const skip = (control: Element, seconds: number) => {
    if (session.canSeek) session.seekBy(seconds);
    else castHint(control, t('cast.noSeek'));
  };
  return (
    <section className="book-audio">
      <div className="book-audio-transport-buttons">
        <button
          type="button"
          className="book-skip-pill tnum"
          aria-disabled={!session.canSeek}
          onClick={(event) => skip(event.currentTarget, -15)}
        >
          -15s
        </button>
        <button
          type="button"
          className="primary book-play-pill"
          aria-busy={session.buffering}
          aria-pressed={session.playing}
          onClick={session.togglePlay}
        >
          {t(
            session.buffering
              ? 'bookshelf.loading'
              : session.playing
                ? 'bookshelf.pause'
                : 'bookshelf.play',
          )}
        </button>
        <button
          type="button"
          className="book-skip-pill tnum"
          aria-disabled={!session.canSeek}
          onClick={(event) => skip(event.currentTarget, 30)}
        >
          +30s
        </button>
      </div>
      <div className="book-audio-timeline">
        <span className="book-time tnum">{time(session.positionMs / 1000)}</span>
        <input
          type="range"
          className="book-audio-scrubber"
          {...restrictedRange(!session.canSeek && t('cast.noSeek'))}
          aria-label={current.title}
          aria-valuetext={t('playerPage.progressTimeAria', {
            elapsed: time(session.positionMs / 1000),
            total: time(current.duration_ms / 1000),
          })}
          min={0}
          max={Math.max(1, current.duration_ms)}
          value={Math.min(current.duration_ms, session.positionMs)}
          onInput={(event) => session.seekToChapterMs(Number(event.currentTarget.value))}
        />
        <span className="book-time tnum">{time(current.duration_ms / 1000)}</span>
      </div>
      <div className="book-audio-bar-options">
        {chapters && (
          <AudioChapterDrawer
            bookId={book.id}
            positionMs={session.positionMs}
            chapters={chapters}
            currentIndex={session.index}
            onChoose={(index, position) => session.choose(index, true, position)}
          />
        )}
        <span className="muted tnum">
          {t('bookshelf.timeRemaining', { time: time(session.remainingMs / 1000) })}
        </span>
        <button
          type="button"
          disabled={session.index >= (chapters?.length ?? 0) - 1}
          onClick={session.next}
        >
          {t('bookshelf.nextChapter')}
        </button>
        <CastOutputControl cast={session.cast} />
        {session.cast.activeTargetId ? (
          <CastFixedRate label={t('bookshelf.speed')} />
        ) : (
          <select
            aria-label={t('bookshelf.speed')}
            value={session.rate}
            onChange={(event) => session.setRate(Number(event.target.value))}
          >
            {[0.75, 1, 1.25, 1.5, 1.75, 2, 2.5].map((value) => (
              <option key={value} value={value}>
                {value}×
              </option>
            ))}
          </select>
        )}
        <select
          aria-label={t('bookshelf.sleep')}
          value={session.timer}
          onChange={(event) => session.setTimer(Number(event.target.value))}
        >
          <option value={0}>{t('bookshelf.sleep')}</option>
          {[15, 30, 45, 60].map((minutes) => (
            <option key={minutes} value={minutes}>
              {t('bookshelf.minutes', { minutes })}
            </option>
          ))}
        </select>
        <label className="book-series-autoplay-toggle">
          <input
            type="checkbox"
            checked={session.seriesAutoplay}
            onChange={(event) => session.setSeriesAutoplay(event.target.checked)}
          />
          <span>{t('bookshelf.seriesAutoplay')}</span>
        </label>
      </div>
      {session.error && (
        <div className="book-audio-error" role="alert">
          {session.error}
          {session.streamFailed && (
            <button type="button" onClick={session.togglePlay}>
              {t('bookshelf.retry')}
            </button>
          )}
        </div>
      )}
    </section>
  );
}
