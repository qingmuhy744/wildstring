import {
  BookSearchForm,
  type BookSearchResult,
  useBookSearch,
  useNarrowReader,
  ReaderSidePanel,
} from './book-search';
import { LoadingPlaceholder } from './ui/feedback';
import { indicatorTransition, useOverlayMotion } from './ui/motion';
import { Button, ControlRow, Select, Slider } from './ui/controls';
import { HoldButton } from './ui/confirmation';
import { useWorkspaceResource } from './workspace-ui';
import { useModelConnections } from './model-connection';
import {
  useCheckpoint,
  type CarrierProgress,
  type Book,
  type AudioChapter,
  BookAudio,
  type BookAudioSession,
} from './book-session';
import { AnimatePresence, motion, useIsPresent } from 'motion/react';
import {
  Fragment,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  Suspense,
  type CSSProperties,
  type ReactNode,
} from 'react';
import { useTranslation } from 'react-i18next';
import { bookBackLabel } from './workspace-history';
import { api, ApiError } from './api';
import type { ReaderChat, ReaderQuote, ReaderPosition } from './agent-api';
import { Icon } from './icons';
import { ReadingStatus, useChapterVisits } from './book-chapter-list';
import {
  ReaderFontsDialog,
  ensureWebFontLoaded,
  fetchReaderFonts,
  readerFontCssName,
  type ReaderFontList,
} from './reader-fonts';
import { readPreference, writePreference } from './user-preferences';
import { usePageZones } from './reader-page-zones';
import { ebookVoiceGroups, type EbookTargetLang, type EbookVoiceId } from './book-narration';
import { useBookNarration } from './use-book-narration';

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
      <ControlRow className="book-align-actions">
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
      </ControlRow>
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
type Anchor = ReaderPosition;
interface Reading extends Anchor {
  reading_mode: Mode;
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
interface ReadingView {
  mode: Mode;
  width: number;
  height: number;
  left: number;
  top: number;
}
interface RecallMention extends Anchor {
  chapter_title: string;
  excerpt: string;
}
interface RecallResult {
  total_before: number;
  first_mention: RecallMention | null;
  recent_mentions: RecallMention[];
}
interface Recall {
  query: string;
  url: string;
  origin: Anchor;
  view: ReadingView;
}
interface Annotation extends SelectionRange {
  id: string;
  color: Color;
  note?: string | null;
}
interface Match extends Anchor {
  excerpt: string;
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

// A visible page may end halfway through a paragraph. Measure at rest and on send.
function lastVisibleText(viewport: HTMLElement, spine: number): Anchor | undefined {
  const box = viewport.getBoundingClientRect();
  const range = document.createRange();
  for (const block of [...viewport.querySelectorAll<HTMLElement>('[data-block]')].reverse()) {
    if (!block.textContent) continue;
    const rect = block.getBoundingClientRect();
    if (
      rect.left >= box.right ||
      rect.right <= box.left ||
      rect.top >= box.bottom ||
      rect.bottom <= box.top
    )
      continue;
    let lo = 0,
      hi = codePointLength(block.textContent);
    while (lo < hi) {
      const mid = Math.ceil((lo + hi) / 2);
      const start = findDomPosition(block, mid - 1)!;
      const end = findDomPosition(block, mid)!;
      range.setStart(start.node, start.offset);
      range.setEnd(end.node, end.offset);
      const char = range.getBoundingClientRect();
      if (char.right <= box.right + 1 && char.bottom <= box.bottom + 1) lo = mid;
      else hi = mid - 1;
    }
    if (lo)
      return { spine_index: spine, block_index: Number(block.dataset.block), char_offset: lo };
  }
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
  const storedFont = readPreference('reader-font') || 'serif';
  return {
    font: storedFont === 'sans-serif' || storedFont.startsWith('custom:') ? storedFont : 'serif',
    size: read('size', 14, 24),
    lineHeight: read('lineHeight', 1.2, 2.2),
    gap: read('gap', 0, 1.5),
    indent: read('indent', 0, 2),
    width: read('width', 36, 48),
  };
}

export function BookReader({
  book,
  renderAssistant,
  initialPosition = null,
  onClose,
  onProgressSaved,
  listening = false,
  onToggleListen,
  audioSession,
  canEdit = false,
}: {
  book: Book;
  initialPosition?: Anchor | null;
  renderAssistant: (reader: ReaderChat) => ReactNode;
  onClose?: () => void;
  onProgressSaved?: (progress: NonNullable<Book['reading_progress']>) => void;
  listening?: boolean;
  onToggleListen?: () => void;
  audioSession?: BookAudioSession;
  canEdit?: boolean;
}) {
  const { t } = useTranslation();
  const prefix = `/books/${book.id}`;
  const [edition, setEdition] = useState<ReaderChat['edition']>();
  const [chapters, setChapters] = useState<EbookChapter[]>([]);
  const [lastReadable, setLastReadable] = useState<number | null>(null);
  const lastSpine = lastReadable ?? chapters.at(-1)?.spine_index;
  const [totalChars, setTotalChars] = useState(0);
  const [alignmentDismissed, dismissAlignment] = useState(false);
  const alignmentRequest = useRef<AbortController | null>(null);
  const narrow = useNarrowReader();
  const [recall, setRecall] = useState<Recall | null>(null);
  const mentions = useWorkspaceResource<RecallResult>(recall?.url ?? null);
  const [returnSpot, setReturnSpot] = useState<{
    anchor: Anchor;
    title: string;
    destination: string;
    alignment: boolean;
    view?: ReadingView;
  } | null>(null);
  const [manifestState, setManifestState] = useState<ReaderLoad>('loading');
  const [notesState, setNotesState] = useState<ReaderLoad>('loading');
  const [notesAttempt, retryNotes] = useState(0);
  const search = useBookSearch((term, signal) =>
    api<BookSearchResult<Match>>(prefix + '/ebook/search?q=' + encodeURIComponent(term), {
      signal,
    }),
  );
  const [manifestAttempt, setManifestAttempt] = useState(0);
  const [spine, setSpine] = useState(initialPosition?.spine_index ?? 0);
  const initialJump = useRef(initialPosition);
  const [blocks, setBlocks] = useState<Block[]>([]);
  const [loadedSpine, setLoadedSpine] = useState(-1);
  const [failedSpine, setFailedSpine] = useState<number | null>(null);
  const [chapterAttempt, setChapterAttempt] = useState(0);
  const [mode, setMode] = useState<Mode>('scroll');
  const [dark, setDark] = useState(() => {
    const saved = readPreference('reader-dark');
    return saved === null ? document.documentElement.dataset.theme === 'dark' : saved === '1';
  });
  const [typography, setTypography] = useState(loadReaderType);
  const { font, size, lineHeight, gap, indent, width } = typography;
  const [fontsData, setFontsData] = useState<ReaderFontList>({ items: [], can_manage: false });
  const [fontsDialogOpen, setFontsDialogOpen] = useState(false);
  const [loadedFontCss, setLoadedFontCss] = useState<string | null>(null);
  useEffect(() => {
    const controller = new AbortController();
    void fetchReaderFonts(controller.signal)
      .then((list) => {
        if (!controller.signal.aborted) setFontsData(list);
      })
      .catch(() => {});
    return () => controller.abort();
  }, []);
  useEffect(() => {
    if (!font.startsWith('custom:')) {
      setLoadedFontCss(null);
      return;
    }
    const id = font.slice('custom:'.length);
    const matched = fontsData.items.find((item) => item.id === id);
    if (!matched) {
      setLoadedFontCss(null);
      return;
    }
    let active = true;
    void ensureWebFontLoaded(matched)
      .then((family) => {
        if (active) setLoadedFontCss(family);
      })
      .catch(() => {
        if (active) setLoadedFontCss(null);
      });
    return () => {
      active = false;
    };
  }, [font, fontsData.items]);
  function changeType(changes: Partial<typeof defaultType>) {
    setTypography((current) => ({ ...current, ...changes }));
    for (const [name, value] of Object.entries(changes))
      writePreference('reader-' + name, String(value));
  }
  const [error, setError] = useState('');
  const [marks, setMarks] = useState<Bookmark[]>([]);
  const [annotations, setAnnotations] = useState<Annotation[]>([]);
  const [selection, setSelection] = useState<{
    range: SelectionRange;
    anchor: Range;
  } | null>(null);
  const [draftNoteMode, setDraftNoteMode] = useState(false);
  const [draftColor, setDraftColor] = useState<Color>('amber');
  const [customColor, setCustomColor] = useState<CustomColor>(() => {
    const stored = localStorage.getItem(CUSTOM_COLOR_KEY) || '';
    return isCustomColor(stored)
      ? stored
      : (getComputedStyle(document.documentElement)
          .getPropertyValue('--annotation-custom')
          .trim() as CustomColor);
  });
  const [draftNote, setDraftNote] = useState('');
  const [activeMark, setActiveMark] = useState<{
    annotation: Annotation;
    anchor: HTMLElement;
  } | null>(null);
  const [editingAnnId, setEditingAnnId] = useState<string | null>(null);
  const [editingAnnColor, setEditingAnnColor] = useState<Color>('amber');
  const [editingAnnNote, setEditingAnnNote] = useState('');
  const [visibleEnd, setVisibleEnd] = useState<Anchor>();
  const hasAI = useModelConnections().models.length > 0;
  const [chatPinned, setChatPinned] = useState(() => readPreference('reader-chat-pinned') === '1');
  const [chat, setChat] = useState<{ open: boolean; quote?: ReaderQuote } | null>(null);
  useEffect(() => {
    if (!hasAI) setChat(null);
  }, [hasAI]);
  const [panel, setPanel] = useState<ReaderPanel | null>(null);
  const readingVisits = useChapterVisits(panel === 'contents' ? book.id : undefined, 'reading');
  const panelTrigger = useRef<HTMLButtonElement>(null);
  const drawerRef = useRef<HTMLDivElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const pageTurn = useRef<{ transition: ViewTransition; left: number } | null>(null);
  const swipe = useRef<{ x: number; y: number; time: number } | null>(null);
  const wheel = useRef({ start: 0, last: 0, distance: 0, turned: false });
  const programmaticScroll = useRef(false);
  const scrollGuardTimer = useRef(0);
  const guardProgrammaticScroll = () => {
    programmaticScroll.current = true;
    window.clearTimeout(scrollGuardTimer.current);
    scrollGuardTimer.current = window.setTimeout(() => {
      programmaticScroll.current = false;
    }, 150);
  };
  useEffect(() => () => window.clearTimeout(scrollGuardTimer.current), []);
  const nextSpineRef = useRef<number | undefined>(undefined);
  const modeRef = useRef<Mode>(mode);
  modeRef.current = mode;
  const saveReadingBlockRef = useRef<(blockSpine: number, blockIndex: number) => void>(() => {});
  const narration = useBookNarration({
    bookId: book.id,
    bookTitle: book.title,
    spine,
    blocks,
    canEdit,
    casting: Boolean(audioSession?.cast.activeTargetId),
    pauseAudiobook: () => {
      if (audioSession?.playing) audioSession.togglePlay();
    },
    onAdvanceChapter: () => {
      const target = nextSpineRef.current;
      if (target === undefined) return null;
      setSpine(target);
      return target;
    },
    onActiveBlock: (blockSpine, blockIndex) => {
      saveReadingBlockRef.current(blockSpine, blockIndex);
    },
  });
  useEffect(() => {
    if (listening && narration.status === 'playing') narration.pause();
  }, [listening]);
  useEffect(() => {
    if (narration.followPaused || !narration.active || narration.active.spine !== spine) return;
    if (loadedSpine !== spine) return;
    const viewport = scroll.current;
    const target = viewport?.querySelector<HTMLElement>(
      `[data-block="${narration.active.blockIndex}"]`,
    );
    if (!viewport || !target) return;
    guardProgrammaticScroll();
    if (mode === 'paginated') {
      const box = viewport.getBoundingClientRect();
      const rect = target.getBoundingClientRect();
      const scale = viewport.offsetWidth ? box.width / viewport.offsetWidth : 1;
      const column = Math.floor(
        (viewport.scrollLeft + (rect.left - box.left) / scale + 1) / viewport.clientWidth,
      );
      viewport.scrollLeft = Math.max(0, column * viewport.clientWidth);
    } else {
      target.scrollIntoView({ block: 'center', behavior: 'auto' });
    }
  }, [narration.active, narration.followPaused, loadedSpine, spine, mode]);
  const followNarration = () => {
    narration.setFollowPaused(false);
    const active = narration.active;
    if (!active) return;
    if (active.spine !== spine) {
      setSpine(active.spine);
      return;
    }
    const target = scroll.current?.querySelector<HTMLElement>(
      `[data-block="${active.blockIndex}"]`,
    );
    if (target) {
      guardProgrammaticScroll();
      target.scrollIntoView({ block: 'center', behavior: 'auto' });
    }
  };
  const popover = useRef<HTMLDivElement>(null);
  const pending = useRef<(Anchor & { view?: ReadingView }) | null>(null);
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

  function jump(
    { spine_index, block_index, char_offset }: Anchor,
    persist = true,
    view?: ReadingView,
  ) {
    const anchor = { spine_index, block_index, char_offset };
    alignmentRequest.current?.abort();
    pending.current = { ...anchor, view };
    setSpine(anchor.spine_index);
    if (anchor.spine_index === loadedSpine) restore(pending.current);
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
        const anchor = initialJump.current;
        initialJump.current = null;
        pending.current = anchor;
        setSpine(anchor.spine_index);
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
  saveReadingBlockRef.current = (blockSpine, blockIndex) => {
    visible.current = { spine_index: blockSpine, block_index: blockIndex, char_offset: 0 };
    if (checkpoint.ready) checkpoint.save({ ...visible.current, reading_mode: modeRef.current });
  };
  saveInitialView.current = () => {
    if (loadedSpine === spine && blocks.length && checkpoint.ready && !checkpoint.started()) {
      checkpoint.save({ ...visible.current, reading_mode: mode });
    }
  };

  useEffect(() => () => alignmentRequest.current?.abort(), []);

  useEffect(() => {
    setManifestState('loading');
    setEdition(undefined);
    const request = new AbortController();
    void api<{
      chapters: EbookChapter[];
      sha256: string;
      content_revision: string;
      total_chars: number;
      last_readable_spine_index?: number | null;
    }>(prefix + '/ebook/manifest', {
      signal: request.signal,
    })
      .then((value) => {
        if (request.signal.aborted) return;
        setManifestState('ready');
        setEdition({ sha256: value.sha256, revision: value.content_revision });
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

  function jumpWithReturn(anchor: Anchor, alignment = false, fromRecall?: Recall) {
    const previous = fromRecall?.origin ?? pending.current ?? visible.current;
    const chapterTitle = (index: number) =>
      chapters.find((item) => item.spine_index === index)?.title ||
      t('bookshelf.chapterAt', { number: index + 1 });
    setReturnSpot({
      anchor: previous,
      title: chapterTitle(previous.spine_index),
      destination: chapterTitle(anchor.spine_index),
      alignment,
      view: fromRecall?.view,
    });
    setRecall(null);
    dismissAlignment(true);
    jump(anchor);
    if (fromRecall) scroll.current?.focus({ preventScroll: true });
    else if (!alignment) dismissPanel();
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

  function restore({ view, ...anchor }: Anchor & { view?: ReadingView }) {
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
    // Range rectangles include the window's entrance transform. Scroll offsets don't.
    const scale = viewport.offsetWidth ? box.width / viewport.offsetWidth : 1;
    // Preserve the partial line at the top when returning to the same layout.
    if (
      view &&
      view.mode === mode &&
      view.width === viewport.clientWidth &&
      view.height === viewport.clientHeight
    ) {
      viewport.scrollTo(view.left, view.top);
    } else if (mode === 'paginated') {
      const column = Math.floor(
        (viewport.scrollLeft + (rect.left - box.left) / scale + 1) / viewport.clientWidth,
      );
      viewport.scrollLeft = Math.max(0, column * viewport.clientWidth);
    } else {
      viewport.scrollTop += (rect.top - box.top) / scale;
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

  useLayoutEffect(() => {
    const viewport = scroll.current;
    if (!chat?.open || !viewport || loadedSpine !== spine) return;
    const update = () => setVisibleEnd(lastVisibleText(viewport, spine));
    update();
    viewport.addEventListener('scrollend', update);
    const observer = new ResizeObserver(update);
    observer.observe(viewport);
    return () => {
      viewport.removeEventListener('scrollend', update);
      observer.disconnect();
    };
  }, [chat?.open, loadedSpine, spine, mode, typography]);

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
    const elements = viewport.querySelectorAll<HTMLElement>('.book-reader-document [data-block]');
    let first = 0;
    // Scroll mode stacks blocks vertically. In paginated mode one block can span columns.
    if (mode === 'scroll') {
      let end = elements.length;
      while (first < end) {
        const mid = (first + end) >>> 1;
        if (elements[mid].getBoundingClientRect().bottom <= box.top) first = mid + 1;
        else end = mid;
      }
    }
    for (let i = first; i < elements.length; i++) {
      const block = elements[i] as HTMLElement;
      const image = block instanceof HTMLImageElement;
      range.selectNodeContents(block);
      const boxes = image ? block.getClientRects() : range.getClientRects();
      const fragment = [...boxes].find(
        (rect) =>
          rect.bottom > box.top &&
          rect.top < box.bottom &&
          rect.right > box.left &&
          rect.left < box.right,
      );
      if (!fragment) continue;
      let charOffset = 0;
      if (!image) {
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
      // Another key press can precede even the first snapshot's update callback.
      const left = pageTurn.current?.left ?? viewport.scrollLeft;
      const proposed = left + direction * viewport.clientWidth;
      pageTurn.current?.transition.skipTransition();
      if (proposed >= 0 && proposed < viewport.scrollWidth - 1) {
        const move = () => {
          viewport.scrollLeft = proposed;
          syncAnchor();
        };
        if (
          !document.startViewTransition ||
          matchMedia('(prefers-reduced-motion: reduce)').matches
        ) {
          pageTurn.current = null;
          delete viewport.dataset.pageTurn;
          move();
          return;
        }
        viewport.dataset.pageTurn = direction > 0 ? 'next' : 'previous';
        const transition = document.startViewTransition(() => {
          if (pageTurn.current?.transition === transition) move();
        });
        pageTurn.current = { transition, left: proposed };
        void transition.finished.then(() => {
          if (pageTurn.current?.transition !== transition) return;
          pageTurn.current = null;
          delete viewport.dataset.pageTurn;
        });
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

  const popoverAnchor = selection?.anchor ?? activeMark?.anchor;
  const canTurn =
    mode === 'paginated' &&
    loadedSpine === spine &&
    !panel &&
    !recall &&
    !chat?.open &&
    !popoverAnchor;
  const zones = usePageZones(stageRef, canTurn, page);

  function onPageSurface(event: React.SyntheticEvent) {
    return event.target === event.currentTarget || scroll.current?.contains(event.target as Node);
  }

  function isSwipe(dx: number, elapsed: number) {
    const distance = Math.abs(dx);
    return distance >= 48 || (distance >= 20 && elapsed > 0 && distance / elapsed >= 0.5);
  }

  function endSwipe(event: React.PointerEvent) {
    const start = swipe.current;
    swipe.current = null;
    if (!canTurn || !start || window.getSelection()?.isCollapsed === false) return;
    const dx = start.x - event.clientX;
    if (
      Math.abs(dx) > Math.abs(start.y - event.clientY) &&
      isSwipe(dx, event.timeStamp - start.time)
    )
      page(Math.sign(dx));
  }

  function wheelPage(event: React.WheelEvent) {
    if (
      !canTurn ||
      event.ctrlKey ||
      !onPageSurface(event) ||
      Math.abs(event.deltaX) <= Math.abs(event.deltaY) ||
      window.getSelection()?.isCollapsed === false
    )
      return;
    // A trackpad sends several events, including momentum after finger lift.
    const gesture = wheel.current;
    if (event.timeStamp - gesture.last > 180 || !gesture.last) {
      gesture.start = event.timeStamp;
      gesture.distance = 0;
      gesture.turned = false;
    }
    gesture.last = event.timeStamp;
    if (gesture.turned) return;
    gesture.distance += event.deltaX;
    if (isSwipe(gesture.distance, gesture.last - gesture.start)) {
      gesture.turned = true;
      page(Math.sign(gesture.distance));
    }
  }

  function clickStage(event: React.MouseEvent<HTMLDivElement>) {
    if (event.defaultPrevented || window.getSelection()?.isCollapsed === false) return;
    const target = event.target as Element;
    if (!onPageSurface(event)) return;
    const mark = target.closest<HTMLElement>('mark[data-annotation-id]');
    if (mark) {
      const found = annotations.find((item) => item.id === mark.dataset.annotationId);
      if (!found) return;
      setEditingAnnColor(found.color);
      setEditingAnnNote(found.note || '');
      setActiveMark({ annotation: found, anchor: mark });
      return;
    }
    if (
      target.closest(
        'a, button, input, textarea, select, summary, [role="button"], [role="link"], [contenteditable]',
      )
    )
      return;
    setActiveMark(null);
    if (selection) selectText();
    zones.click(event);
  }

  // A wrapped toolbar and its note editor can need opposite sides of the same selection.
  useLayoutEffect(() => {
    const stage = stageRef.current;
    const bar = popover.current;
    if (!stage || !bar || !popoverAnchor) return;
    const place = () => {
      const box = stage.getBoundingClientRect();
      const rect = popoverAnchor.getBoundingClientRect();
      const scale = box.width / stage.offsetWidth;
      const center = ((rect.left + rect.right) / 2 - box.left) / scale;
      const above = (rect.top - box.top) / scale - 10 - bar.offsetHeight;
      const below = (rect.bottom - box.top) / scale + 10;
      const maxTop = stage.clientHeight - bar.offsetHeight - 8;
      const top =
        above >= 8 || (below > maxTop && rect.top - box.top > box.bottom - rect.bottom)
          ? above
          : below;
      bar.style.left =
        Math.max(
          12,
          Math.min(stage.clientWidth - bar.offsetWidth - 12, center - bar.offsetWidth / 2),
        ) + 'px';
      bar.style.top = Math.max(8, Math.min(maxTop, top)) + 'px';
    };
    place();
    const observer = new ResizeObserver(place);
    observer.observe(bar);
    observer.observe(stage);
    return () => observer.disconnect();
  }, [popoverAnchor, draftNoteMode]);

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
        const prevWrapBlock = last
          .closest('.book-block-wrap')
          ?.previousElementSibling?.querySelector<HTMLElement>('[data-block]');
        last = prevWrapBlock ?? prevBlock;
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
    if (narration.status === 'playing') narration.setFollowPaused(true);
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
      anchor: range.cloneRange(),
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
  nextSpineRef.current = nextSpine;
  const contentsPosition = contents.filter((chapter) => chapter.spine_index <= spine).length - 1;
  const activeChapter =
    chapters.find((chapter) => chapter.spine_index === spine) || chapters[spine];

  function closeChat() {
    if (chat) setChat({ ...chat, open: false });
    scroll.current?.focus({ preventScroll: true });
  }

  function dismissPanel() {
    setPanel(null);
    setEditingAnnId(null);
    panelTrigger.current?.focus();
  }

  function togglePanel(next: ReaderPanel, trigger: HTMLButtonElement) {
    setRecall(null);
    if (panel === next) dismissPanel();
    else {
      panelTrigger.current = trigger;
      setPanel(next);
      setEditingAnnId(null);
    }
  }

  const recallQuery = selection?.range.selected_text.trim();

  function closeRecall() {
    setRecall(null);
    scroll.current?.focus({ preventScroll: true });
  }

  function openRecall(range: SelectionRange, query: string) {
    const viewport = scroll.current!;
    const params = new URLSearchParams({
      q: query,
      spine_index: String(range.spine_index),
      block_index: String(range.start_block_index),
      char_offset: String(range.start_char_offset),
    });
    setPanel(null);
    closeChat();
    setSelection(null);
    window.getSelection()?.removeAllRanges();
    setRecall({
      query,
      url: prefix + '/ebook/recall?' + params,
      origin: visible.current,
      view: {
        mode,
        left: viewport.scrollLeft,
        top: viewport.scrollTop,
        width: viewport.clientWidth,
        height: viewport.clientHeight,
      },
    });
  }

  function mentionButton(item: RecallMention) {
    return (
      <Button
        style={{ height: 'auto', justifyContent: 'start' }}
        key={[item.spine_index, item.block_index, item.char_offset].join('-')}
        onClick={() => jumpWithReturn(item, false, recall!)}
      >
        <span className="book-recall-hit">
          <strong>
            {item.chapter_title || t('bookshelf.chapterAt', { number: item.spine_index + 1 })}
          </strong>
          <span>{item.excerpt}</span>
        </span>
      </Button>
    );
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
      data-recall={(!!recall && !narrow) || undefined}
      data-chat={chat?.open && chatPinned ? 'pinned' : undefined}
      data-narration={narration.open ? 'open' : undefined}
      className={`book-reader ${dark ? 'book-reader-dark' : ''}`}
      onKeyDown={(event) => {
        if (event.key !== 'Escape' || event.defaultPrevented) return;
        if (event.currentTarget.querySelector('dialog:modal')) return;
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
        else if (recall) closeRecall();
        else if (chat?.open) closeChat();
        else return;
        event.preventDefault();
      }}
    >
      <header className="book-reader-topbar">
        <div className="book-reader-rail book-reader-topbar-inner">
          <div className="book-reader-top-start">
            {onClose && (
              <button type="button" className="book-reader-btn" onClick={onClose}>
                {bookBackLabel(t)}
              </button>
            )}
            <strong className="book-reader-title">{book.title}</strong>
          </div>
          <ControlRow
            size="md"
            className="book-reader-top-end"
            role="toolbar"
            aria-label={t('bookshelf.read')}
          >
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
                    layoutDependency={mode}
                    aria-hidden="true"
                    transition={indicatorTransition}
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
                    layoutDependency={mode}
                    aria-hidden="true"
                    transition={indicatorTransition}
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
            <button
              type="button"
              className="book-reader-btn reader-chat-toggle"
              data-testid="reader-narration-toggle"
              aria-label={t('bookshelf.narration.title')}
              title={t('bookshelf.narration.title')}
              aria-pressed={narration.open}
              onClick={() => narration.setOpen(!narration.open)}
            >
              <Icon name="headphones" />
            </button>
            {hasAI && (
              <button
                type="button"
                className="book-reader-btn reader-chat-toggle"
                aria-label={t('companion.readerChat')}
                title={t('companion.readerChat')}
                aria-expanded={!!chat?.open}
                onClick={() => {
                  if (chat?.open) closeChat();
                  else {
                    setPanel(null);
                    setRecall(null);
                    setChat({ ...chat, open: true });
                  }
                }}
              >
                <Icon name="assistant" />
              </button>
            )}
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
          </ControlRow>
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
      {returnSpot && !returnSpot.view && (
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
      <div
        ref={stageRef}
        className="book-reader-stage"
        tabIndex={-1}
        style={{ '--book-width': width + 'rem' } as CSSProperties}
        {...zones.pointerHandlers}
        onPointerDownCapture={(event) => {
          swipe.current =
            canTurn &&
            event.pointerType === 'touch' &&
            event.isPrimary &&
            onPageSurface(event) &&
            window.getSelection()?.isCollapsed !== false
              ? { x: event.clientX, y: event.clientY, time: event.timeStamp }
              : null;
        }}
        onPointerCancelCapture={() => {
          swipe.current = null;
        }}
        onPointerUpCapture={endSwipe}
        onWheel={wheelPage}
        onClick={clickStage}
      >
        {zones.editor}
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
                ) : manifestState === 'loading' ? (
                  <LoadingPlaceholder as="p" role="status" className="muted book-sheet-status">
                    {t('bookshelf.loading')}
                  </LoadingPlaceholder>
                ) : (
                  <p role="status" className="muted book-sheet-status">
                    {t(
                      manifestState === 'ready'
                        ? 'bookshelf.noContents'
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
                  {notesState === 'loading' && (
                    <LoadingPlaceholder as="p" role="status">
                      {t('bookshelf.loading')}
                    </LoadingPlaceholder>
                  )}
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
                            <HoldButton
                              type="button"
                              className="bookshelf-note-delete"
                              aria-label={`${t('bookshelf.delete')} ${mark.excerpt || t('bookshelf.bookmark')}`}
                              onConfirm={() => void removeMark(mark.id)}
                            >
                              {t('bookshelf.delete')}
                            </HoldButton>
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
                              <ControlRow className="book-annotation-card-actions">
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
                                <HoldButton
                                  type="button"
                                  className="bookshelf-note-delete"
                                  aria-label={`${t('bookshelf.delete')} ${annotation.selected_text}`}
                                  onConfirm={() => void removeAnnotation(annotation.id)}
                                >
                                  {t('bookshelf.delete')}
                                </HoldButton>
                              </ControlRow>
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
                                <ControlRow size="sm" className="book-annotation-editor-actions">
                                  <button type="button" onClick={() => setEditingAnnId(null)}>
                                    {t('bookshelf.cancel')}
                                  </button>
                                  <button type="submit" className="primary">
                                    {t('bookshelf.save')}
                                  </button>
                                </ControlRow>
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
                  <BookSearchForm search={search} label={t('bookshelf.searchText')} />
                  {search.result?.items.length ? (
                    <ul className="bookshelf-note-list">
                      {search.result.items.map((match, index) => (
                        <li key={index} className="book-bookmark-card">
                          <button
                            type="button"
                            className="book-bookmark-quote"
                            onClick={() => jumpWithReturn(match)}
                          >
                            {match.match_kind === 'semantic' && (
                              <span className="muted">{t('bookSemantic.match')} · </span>
                            )}
                            {match.excerpt}
                          </button>
                        </li>
                      ))}
                    </ul>
                  ) : search.result ? (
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
                    <Select
                      aria-label={t('bookshelf.font')}
                      value={
                        font.startsWith('custom:') &&
                        !fontsData.items.some((item) => `custom:${item.id}` === font)
                          ? 'serif'
                          : font
                      }
                      onValueChange={(selectedValue) => changeType({ font: selectedValue })}
                      items={[
                        { value: 'serif', label: t('bookshelf.serif') },
                        { value: 'sans-serif', label: t('bookshelf.sans') },
                        ...fontsData.items.map((item) => ({
                          value: `custom:${item.id}`,
                          label: item.name,
                        })),
                      ]}
                    />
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
                  {fontsData.can_manage && (
                    <button
                      type="button"
                      className="book-manage-fonts-btn"
                      onClick={() => setFontsDialogOpen(true)}
                    >
                      {t('bookshelf.manageFonts')}
                    </button>
                  )}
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
                      <Slider
                        size="sm"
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
                  <Button
                    onClick={() => {
                      dismissPanel();
                      zones.open();
                    }}
                  >
                    <Icon name="sliders" />
                    {t('pageZones.adjust')}
                  </Button>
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
          <ControlRow
            ref={popover}
            size="sm"
            className={`book-highlight-bar${draftNoteMode ? ' is-composing' : ''}`}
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
                <ControlRow size="sm" className="book-annotation-editor-actions">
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
                </ControlRow>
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
                  <span aria-hidden="true">
                    <Icon name="check" />
                  </span>
                </button>
                <span className="book-highlight-divider" aria-hidden="true" />
                <button
                  type="button"
                  className="book-highlight-note-btn"
                  onClick={() => setDraftNoteMode(true)}
                >
                  {t('bookshelf.addNote')}
                </button>
                {recallQuery && codePointLength(recallQuery) <= 120 && (
                  <Button
                    variant="ghost"
                    className="book-highlight-note-btn"
                    onClick={() => openRecall(selection.range, recallQuery)}
                  >
                    {t('bookshelf.recall')}
                  </Button>
                )}
                {hasAI && (
                  <button
                    type="button"
                    className="book-highlight-note-btn book-highlight-ask"
                    onClick={() => {
                      setRecall(null);
                      setChat({
                        open: true,
                        quote: {
                          start: {
                            spine_index: spine,
                            block_index: selection.range.start_block_index,
                            char_offset: selection.range.start_char_offset,
                          },
                          end: {
                            spine_index: spine,
                            block_index: selection.range.end_block_index,
                            char_offset: selection.range.end_char_offset,
                          },
                          chapter:
                            activeChapter?.title || t('bookshelf.chapterAt', { number: spine + 1 }),
                          text: selection.range.selected_text.trim(),
                        },
                      });
                      setPanel(null);
                      setSelection(null);
                      window.getSelection()?.removeAllRanges();
                    }}
                  >
                    <Icon name="assistant" />
                    {t('companion.askSelection')}
                  </button>
                )}
              </>
            )}
          </ControlRow>
        )}
        {!selection && activeMark && (
          <ControlRow
            size="sm"
            ref={popover}
            className="book-highlight-bar is-composing"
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
              <ControlRow size="sm" className="book-annotation-editor-actions">
                <HoldButton
                  type="button"
                  onConfirm={() => void removeAnnotation(activeMark.annotation.id)}
                >
                  {t('bookshelf.delete')}
                </HoldButton>
                <button type="button" onClick={() => setActiveMark(null)}>
                  {t('bookshelf.cancel')}
                </button>
                <button type="submit" className="primary">
                  {t('bookshelf.save')}
                </button>
              </ControlRow>
            </form>
          </ControlRow>
        )}
        <div
          ref={scroll}
          className={`book-reader-viewport book-reader-${mode}`}
          onScroll={() => {
            setActiveMark(null);
            if (!programmaticScroll.current && narration.status === 'playing') {
              narration.setFollowPaused(true);
            }
            syncAnchor();
          }}
          onPointerUp={selectText}
          onKeyDown={zones.keyDown}
          onKeyUp={selectText}
          tabIndex={0}
          aria-label={book.title}
        >
          {loadedSpine !== spine ? (
            failedSpine !== spine && (
              <LoadingPlaceholder as="p" role="status" className="muted book-reader-loading">
                {t('bookshelf.loading')}
              </LoadingPlaceholder>
            )
          ) : (
            <article
              className="book-reader-document"
              style={
                {
                  fontFamily:
                    font.startsWith('custom:') &&
                    loadedFontCss === readerFontCssName(font.slice('custom:'.length))
                      ? `"${loadedFontCss}", var(--font-reading-serif)`
                      : font === 'serif'
                        ? 'var(--font-reading-serif)'
                        : 'var(--font-sans)',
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
                const isNarrating =
                  narration.active?.spine === spine &&
                  narration.active?.blockIndex === block.block_index;
                const trKey = `${spine}:${block.block_index}:${narration.prefs.target_lang ?? 'zh-CN'}`;
                const translation = narration.translationOpen
                  ? narration.translations[trKey]
                  : undefined;
                const textNode = /^h[1-6]$/.test(block.tag) ? (
                  <h2 data-block={block.block_index}>{children}</h2>
                ) : block.tag === 'blockquote' ? (
                  <blockquote data-block={block.block_index}>{children}</blockquote>
                ) : block.tag === 'li' ? (
                  <p data-block={block.block_index} className="book-list-item">
                    {children}
                  </p>
                ) : (
                  <p
                    data-block={block.block_index}
                    className={
                      block.tag === 'p' && !/^\s/.test(block.text) ? 'book-paragraph' : undefined
                    }
                  >
                    {children}
                  </p>
                );
                if (!narration.open && !translation) {
                  return <Fragment key={block.block_index}>{textNode}</Fragment>;
                }
                return (
                  <div
                    key={block.block_index}
                    className="book-block-wrap"
                    data-narrating={isNarrating || undefined}
                  >
                    {narration.open && block.text.trim().length > 0 && (
                      <button
                        type="button"
                        className="book-block-narrate"
                        data-testid={`narrate-block-${block.block_index}`}
                        aria-label={t('bookshelf.narration.jumpFrom')}
                        aria-pressed={isNarrating && narration.status === 'playing'}
                        onClick={() => {
                          if (isNarrating && narration.status === 'playing') narration.pause();
                          else void narration.startAt(spine, block.block_index);
                        }}
                      >
                        <Icon
                          name={isNarrating && narration.status === 'playing' ? 'pause' : 'play'}
                        />
                      </button>
                    )}
                    {textNode}
                    {translation && (
                      <p
                        className="book-block-translation"
                        data-translation-source={translation.source}
                      >
                        {translation.text}
                        <span className="book-block-translation-source">
                          {t(
                            `bookshelf.narration.${translation.source === 'cache' ? 'cached' : translation.source}`,
                          )}
                        </span>
                      </p>
                    )}
                  </div>
                );
              })}
            </article>
          )}
        </div>
        <ReaderSidePanel
          narrow={narrow}
          open={!!recall}
          title={t('bookshelf.recall')}
          className="book-recall-panel"
          onClose={closeRecall}
        >
          {recall && (
            <div className="book-recall-results">
              <strong>{recall.query}</strong>
              {mentions.loading ? (
                <LoadingPlaceholder as="p" role="status">
                  {t('bookshelf.loading')}
                </LoadingPlaceholder>
              ) : mentions.unsupported ? (
                <p role="alert">{t('bookshelf.readDenied')}</p>
              ) : mentions.error ? (
                <div role="alert">
                  {mentions.error}
                  <Button onClick={() => void mentions.reload()}>{t('bookshelf.retry')}</Button>
                </div>
              ) : (
                mentions.value &&
                (mentions.value.first_mention ? (
                  <>
                    <p role="status" className="muted tnum">
                      {t('bookshelf.recallCount', { count: mentions.value.total_before })}
                    </p>
                    <h3>{t('bookshelf.recallFirst')}</h3>
                    {mentionButton(mentions.value.first_mention)}
                    {mentions.value.recent_mentions.length > 0 && (
                      <>
                        <h3>{t('bookshelf.recallRecent')}</h3>
                        {mentions.value.recent_mentions.map(mentionButton)}
                      </>
                    )}
                  </>
                ) : (
                  <p role="status">{t('bookshelf.recallEmpty')}</p>
                ))
              )}
            </div>
          )}
        </ReaderSidePanel>
        {returnSpot?.view && (
          <ControlRow className="book-recall-back">
            <Button
              variant="ghost"
              onClick={() => {
                setRecall(null);
                jump(returnSpot.anchor, true, returnSpot.view);
                setReturnSpot(null);
                scroll.current?.focus({ preventScroll: true });
              }}
            >
              {t('bookshelf.recallBack')}
            </Button>
            <Button
              iconOnly
              variant="ghost"
              aria-label={t('common.close')}
              onClick={() => setReturnSpot(null)}
            >
              <Icon name="close" />
            </Button>
          </ControlRow>
        )}
        {hasAI && chat && (
          <aside hidden={!chat.open} className="book-reader-chat" aria-label={t('companion.ask')}>
            <Suspense
              fallback={
                <LoadingPlaceholder as="p" role="status">
                  {t('common.loading')}
                </LoadingPlaceholder>
              }
            >
              {renderAssistant({
                book_id: book.id,
                open: chat.open,
                edition,
                spine,
                visibleEnd: visibleEnd?.spine_index === spine ? visibleEnd : undefined,
                currentEnd: () =>
                  scroll.current && loadedSpine === spine
                    ? lastVisibleText(scroll.current, spine)
                    : undefined,
                chapterNumber: (i) =>
                  readable.findIndex((item) => item.spine_index === i) + 1 || i + 1,
                jump: (point) => {
                  closeChat();
                  jumpWithReturn(point);
                },
                pinned: chatPinned,
                togglePin: () => {
                  writePreference('reader-chat-pinned', chatPinned ? '0' : '1');
                  setChatPinned(!chatPinned);
                },
                quote: chat.quote,
                clearQuote: () =>
                  setChat((current) =>
                    current && current.quote === chat.quote ? { open: current.open } : current,
                  ),
                close: closeChat,
              })}
            </Suspense>
          </aside>
        )}
        {narration.open && narration.followPaused && narration.active && (
          <div className="book-narration-follow">
            <Button data-testid="narration-follow-btn" onClick={followNarration}>
              {t('bookshelf.narration.follow')}
            </Button>
          </div>
        )}
      </div>
      {fontsDialogOpen && (
        <ReaderFontsDialog
          onClose={() => setFontsDialogOpen(false)}
          onChanged={(next) => {
            setFontsData(next);
            if (
              font.startsWith('custom:') &&
              !next.items.some((item) => `custom:${item.id}` === font)
            ) {
              changeType({ font: 'serif' });
            }
          }}
        />
      )}
      {narration.open && (
        <div
          className="book-narration-bar"
          role="region"
          aria-label={t('bookshelf.narration.title')}
          data-testid="book-narration-bar"
        >
          <div className="book-reader-rail book-narration-inner">
            <Button
              size="sm"
              variant="primary"
              data-testid="narration-play-toggle"
              aria-label={t(
                narration.status === 'playing'
                  ? 'bookshelf.narration.pause'
                  : 'bookshelf.narration.play',
              )}
              onClick={narration.togglePlay}
            >
              <Icon
                name={
                  narration.status === 'playing' ||
                  narration.status === 'loading' ||
                  narration.status === 'queued'
                    ? 'pause'
                    : 'play'
                }
              />
            </Button>
            <Button
              size="sm"
              variant="ghost"
              aria-label={t('bookshelf.narration.prev')}
              onClick={() => narration.step(-1)}
            >
              <Icon name="back" />
            </Button>
            <Button
              size="sm"
              variant="ghost"
              aria-label={t('bookshelf.narration.next')}
              onClick={() => narration.step(1)}
            >
              <Icon name="forward" />
            </Button>
            <Select
              aria-label={t('bookshelf.narration.voice')}
              value={narration.prefs.voice_id}
              onValueChange={(value) => narration.setVoice(value as EbookVoiceId)}
              items={ebookVoiceGroups(blocks, book.title).map(({ language, ids }) => ({
                label: t(`bookshelf.narration.voiceGroups.${language}`, { count: ids.length }),
                items: ids.map((voiceId) => ({
                  value: voiceId,
                  label: t(`bookshelf.narration.voices.${voiceId}`),
                  description: t(`bookshelf.narration.voiceDescriptions.${voiceId}`),
                })),
              }))}
            />
            <Select
              className="tnum"
              aria-label={t('bookshelf.narration.speed')}
              value={String(narration.prefs.speed)}
              onValueChange={(value) => narration.setSpeed(Number(value))}
              items={[0.75, 1, 1.25, 1.5, 2].map((speed) => ({
                value: String(speed),
                label: `${speed}×`,
              }))}
            />
            <Button
              size="sm"
              variant="ghost"
              aria-pressed={narration.stopAfterParagraph}
              onClick={() => narration.setStopAfterParagraph(!narration.stopAfterParagraph)}
            >
              {t('bookshelf.narration.stopAfter')}
            </Button>
            <Button
              size="sm"
              variant="ghost"
              data-testid="narration-translate-toggle"
              aria-pressed={narration.translationOpen}
              onClick={narration.toggleTranslation}
            >
              <Icon name="translate" />
              <span>
                {t(
                  narration.translationOpen
                    ? 'bookshelf.narration.hideTranslation'
                    : 'bookshelf.narration.translate',
                )}
              </span>
            </Button>
            {narration.translationOpen && (
              <Select
                aria-label={t('bookshelf.narration.targetLang')}
                value={narration.prefs.target_lang ?? 'zh-CN'}
                onValueChange={(value) => narration.setTargetLang(value as EbookTargetLang)}
                items={[
                  { value: 'zh-CN', label: t('bookshelf.narration.zhCN') },
                  { value: 'en', label: t('bookshelf.narration.en') },
                ]}
              />
            )}
            <span
              className="book-narration-status"
              role="status"
              data-testid="narration-status"
              data-tone={
                [
                  'unavailable',
                  'viewOnly',
                  'castBlocked',
                  'failed',
                  'tooLarge',
                  'quota',
                  'empty',
                ].includes(narration.status) || narration.translationError
                  ? 'error'
                  : undefined
              }
            >
              {narration.translationError
                ? t(`bookshelf.narration.${narration.translationError}`)
                : narration.status === 'queued'
                  ? t('bookshelf.narration.queued')
                  : narration.status === 'loading' || narration.translationBusy
                    ? t('bookshelf.narration.loading')
                    : narration.status === 'playing' || narration.status === 'paused'
                      ? narration.source
                        ? t(
                            `bookshelf.narration.${narration.source === 'cache' ? 'cached' : narration.source}`,
                          )
                        : ''
                      : narration.status !== 'idle'
                        ? t(`bookshelf.narration.${narration.status}`)
                        : narration.prefsUnsynced
                          ? t('bookshelf.narration.unsynced')
                          : ''}
            </span>
            <Button
              iconOnly
              size="sm"
              variant="ghost"
              aria-label={t('common.close')}
              onClick={() => narration.setOpen(false)}
            >
              <Icon name="close" />
            </Button>
          </div>
        </div>
      )}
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
      <audio ref={narration.audioRef} preload="auto" hidden onEnded={narration.handleEnded} />
    </section>
  );
}
