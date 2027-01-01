import { confirmAction } from './ui/confirmation';
import { Feedback, LoadingPlaceholder, Progress, Tabs } from './ui/feedback';
import {
  BookCoverCard,
  BrowseShell,
  ControlStrip,
  DetailHeroShell,
  FilterPill,
  PageHeader,
  SegmentedControl,
} from './ui/presentation';
import { ControlRow, Select, Input, Switch } from './ui/controls';
import { useWorkspaceResource } from './workspace-ui';
import { hasRole, type Role, type UploadResult } from './sharing';
import { ActionLabel } from './action-label';
import { BookSearchStatus, type BookSearchResult } from './book-search';
import { PdfContents, PdfReader } from './pdf-reader';
import type { AssistantContext, OpenDrafts, ReaderChat, ReaderPosition } from './agent-api';
import {
  useRestoreScroll,
  bookBackLabel,
  pushWorkspaceDetail,
  workspaceLocationChanged,
} from './workspace-history';
import { useEffect, useRef, useState, type RefObject, type ReactNode } from 'react';
import { usePlaybackPosition } from './playback-state';
import { useTranslation } from 'react-i18next';
import { ApiError, api, NetworkError, time } from './api';
import {
  batchCounts,
  BookBatchDialog,
  type BatchMetadata,
  type BatchResult,
} from './book-batch-dialog';
import { AudioChapterList, ReadingStatus, useChapterVisits } from './book-chapter-list';
import { BookChaptersEditor } from './book-chapters-editor';
import {
  BookCurationBatchDialog,
  BookCurationBatchStatus,
  useBookCurationBatch,
} from './book-curation-batch';
import { useModelConnections } from './model-connection';
import { BookCurationAction } from './book-curation-dialog';
import { AlphabetRail, type BrowseIndex } from './continuous-browse';
import { BookIntakeQueue } from './book-intake';
import {
  alignmentAvailable,
  BookAlignmentNotice,
  BookJumpNotice,
  BookReader,
  type EbookChapter,
  ebookContents,
  matchingChapter,
} from './book-reader';
import {
  readingBookId,
  audioRemainingMs,
  type AudioManifest,
  type Book,
  type BookAudioSession,
} from './book-session';
import { Icon } from './icons';
import { ModalShell } from './ui/overlays';
import './bookshelf.css';
import {
  conflictGroups,
  FieldChoices,
  needsRecovery,
  RecoveryPanel,
  sameValue,
  type Choices,
  type Values,
} from './edit-recovery';

export interface BookLibrary {
  id: string;
  name: string;
  role: Role;
  displayed: boolean;
  require_confirmation: boolean;
  storage_mode: 'copy' | 'hardlink';
  storage_backend?: 'local' | 'gdrive';
  ebook_upload_enabled?: boolean;
  pending_skipped_count?: number;
  version: number;
}
function isLibraryUploadWritable(library: BookLibrary) {
  return library.storage_backend === 'gdrive'
    ? library.ebook_upload_enabled === true
    : library.storage_mode === 'copy';
}

interface Candidate {
  provider: string;
  provider_name?: string;
  external_id: string;
  fields: { title: string; authors?: string[]; published_year?: number };
}
interface MetadataSource {
  id: string;
  name: string;
  kind: string;
  enabled: boolean;
}
interface SeriesSummary {
  entry_kind: 'series';
  series_name: string;
  book_count: number;
  has_cover: boolean;
  cover_book_id: string | null;
  has_ebook: boolean;
  has_audiobook: boolean;
  authors: string[];
  narrators: string[];
  progress_status: Book['progress_status'];
  latest_progress_at: number | null;
  sample_titles: string[];
}
type ShelfEntry = SeriesSummary | Book;

interface BooksResponse<T = Book> {
  resume_book?: Book;
  items: T[];
  total?: number;
  has_more?: boolean;
}

function latestResume(current: Book | undefined, book: Book) {
  if (!book.resume_kind) return current;
  const time = (item: Book) =>
    (item.resume_kind === 'reading' ? item.reading_progress : item.listening_progress)
      ?.updated_at ?? 0;
  return !current?.resume_kind || time(book) > time(current) ? book : current;
}

const BOOKS_PAGE_SIZE = 100;
const BOOK_BATCH_SIZE = 100;
type BatchAction =
  | 'metadata'
  | 'rescan'
  | 'removeEbook'
  | 'removeAudiobook'
  | 'delete'
  | 'mark_complete'
  | 'clear_progress';

function progressLabel(
  t: (key: string) => string,
  progressStatus?: Book['progress_status'],
): string | null {
  if (!progressStatus) return null;
  if (progressStatus === 'finished') return t('bookshelf.finished');
  if (progressStatus === 'in_progress') return t('bookshelf.inProgress');
  return t('bookshelf.unread');
}

function CardProgress({ book }: { book: Book }) {
  const { t } = useTranslation();
  const { reading_progress: reading, listening_progress: listening } = book;
  return (
    <>
      {reading && (
        <small className="book-card-progress" title={reading.chapter_title ?? undefined}>
          <span>
            {t('bookshelf.readTo', {
              chapter:
                book.ebook_summary?.format === 'pdf'
                  ? t('pdf.page', { number: reading.spine_index + 1 })
                  : reading.chapter_title || `${Math.round(reading.overall_ratio * 100)}%`,
            })}
          </span>
        </small>
      )}
      {listening && (
        <small className="book-card-progress" title={listening.chapter_title ?? undefined}>
          <span>
            {t('bookshelf.listenTo', {
              chapter: listening.chapter_title || `${Math.round(listening.overall_ratio * 100)}%`,
            })}
          </span>
          {listening.chapter_title && <span> · {time(listening.chapter_position_ms / 1000)}</span>}
        </small>
      )}
    </>
  );
}

const coreMetadata = [
  'title',
  'authors',
  'narrators',
  'series_name',
  'series_index',
  'description',
] as const;
const otherMetadata = [
  'subtitle',
  'publisher',
  'published_year',
  'language',
  'isbn10',
  'isbn13',
  'tags',
] as const;
const arrayMetadata = new Set(['authors', 'narrators', 'tags']);
const numberMetadata = new Set(['series_index', 'published_year']);
type MetadataField = (typeof coreMetadata)[number] | (typeof otherMetadata)[number];
type BookDraft = Partial<Record<MetadataField, string>>;
type BookRecovery =
  | { kind: 'unchecked' }
  | { kind: 'conflict'; latest: Book; base: Book; groups: string[][]; candidate: boolean };

function metadataText(book: Book, field: MetadataField) {
  const value = book[field];
  return Array.isArray(value) ? value.join(', ') : String(value ?? '');
}

function bookDraftChanges(base: Book, draft: BookDraft): Values {
  const changes: Values = {};
  for (const field of [...coreMetadata, ...otherMetadata]) {
    const next = draft[field]?.trim();
    if (next === undefined || next === metadataText(base, field).trim()) continue;
    changes[field] = arrayMetadata.has(field)
      ? next
          .split(/[,，、]/)
          .map((part) => part.trim())
          .filter(Boolean)
      : numberMetadata.has(field) && next
        ? Number(next)
        : next || null;
  }
  return changes;
}

function changedBookFields(base: Book, latest: Book) {
  return [...coreMetadata, ...otherMetadata].filter(
    (key) =>
      !sameValue(base[key], latest[key]) ||
      !sameValue(base.overrides?.[key], latest.overrides?.[key]) ||
      base.locked_fields?.includes(key) !== latest.locked_fields?.includes(key),
  );
}

function bookFieldSatisfied(book: Book, key: string, value: unknown) {
  return (
    Object.hasOwn(book.overrides ?? {}, key) &&
    sameValue(book.overrides?.[key], value) &&
    !!book.locked_fields?.includes(key)
  );
}
const bookLinkedFields = [['series_name', 'series_index']];

function BookEditDialog({
  pending,
  saveDisabled,
  error,
  onClose,
  children,
}: {
  pending: boolean;
  saveDisabled?: boolean;
  error: string;
  onClose: () => void;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <ModalShell
      layout="custom"
      className="book-edit-panel playlist-editor scroll-dialog"
      aria-labelledby="book-edit-title"
      title={t('bookshelf.editBook')}
      titleId="book-edit-title"
      onClose={onClose}
      closeDisabled={pending}
    >
      <div className="scroll-dialog-body">{children}</div>
      <ControlRow as="footer" className="scroll-dialog-footer editor-footer">
        {error && (
          <p className="error" role="alert">
            {error}
          </p>
        )}
        <button type="button" disabled={pending} onClick={onClose}>
          {t('common.cancel')}
        </button>
        {saveDisabled !== undefined && (
          <button
            type="submit"
            className="primary"
            form="book-metadata-form"
            disabled={saveDisabled}
          >
            {t('bookshelf.save')}
          </button>
        )}
      </ControlRow>
    </ModalShell>
  );
}

function BookMetadataForm({
  book,
  pending,
  recovery,
  draft,
  setDraft,
  onSave,
}: {
  book: Book;
  pending: boolean;
  recovery: ReactNode;
  draft: BookDraft;
  setDraft: (draft: BookDraft) => void;
  onSave: (changes: Values) => void;
}) {
  const { t } = useTranslation();
  function fieldInput(field: MetadataField) {
    return (
      <label className="book-edit-field" key={field}>
        <span className="book-edit-label">{t(`bookshelf.field.${field}`)}</span>
        {field === 'description' ? (
          <textarea
            name={field}
            rows={3}
            value={draft[field] ?? metadataText(book, field)}
            onChange={(event) => setDraft({ ...draft, [field]: event.target.value })}
          />
        ) : (
          <Input
            name={field}
            value={draft[field] ?? metadataText(book, field)}
            required={field === 'title'}
            data-initial-focus={field === 'title' ? '' : undefined}
            type={numberMetadata.has(field) ? 'number' : 'text'}
            min={numberMetadata.has(field) ? 0 : undefined}
            max={numberMetadata.has(field) ? 9999 : undefined}
            step={field === 'series_index' ? 'any' : undefined}
            onChange={(event) => {
              const value = event.target.value;
              setDraft({ ...draft, [field]: value });
            }}
          />
        )}
      </label>
    );
  }
  return (
    <form
      id="book-metadata-form"
      className="book-edit-row book-edit-row-stack"
      onSubmit={(event) => {
        event.preventDefault();
        if (pending || recovery) return;
        const changes = bookDraftChanges(book, draft);
        if (Object.keys(changes).length) onSave(changes);
      }}
    >
      <h3>{t('bookshelf.editBasics')}</h3>
      <div className="book-metadata-grid" inert={pending || !!recovery}>
        {coreMetadata.map(fieldInput)}
      </div>
      <details className="book-metadata-more">
        <summary>{t('bookshelf.moreMetadata')}</summary>
        <div className="book-metadata-grid" inert={pending || !!recovery}>
          {otherMetadata.map(fieldInput)}
        </div>
      </details>
      {recovery}
    </form>
  );
}

export function Bookshelf({
  onAsk,
  renderQuick,
  renderAssistant,
  owner,
  audioSession,
  restoreScroll,
  initialLibraryId = '',
  spaceBack,
  libraryFilter,
  focusedBook,
  onFocusBookHandled,
  onConnections,
  onNotice,
  onOpenBookIntake,
  onOpenDrafts,
}: {
  owner: boolean;
  audioSession: BookAudioSession;
  restoreScroll: RefObject<number | null>;
  initialLibraryId?: string;
  spaceBack?: ReactNode;
  libraryFilter?: ReactNode;
  focusedBook?: Book | null;
  onFocusBookHandled?: () => void;
  onConnections?: () => void;
  onNotice: (message: string) => void;
  onAsk?: (context: AssistantContext) => void;
  renderQuick?: (book: Book) => ReactNode;
  renderAssistant: (reader: ReaderChat) => ReactNode;
  onOpenDrafts?: OpenDrafts;
  onOpenBookIntake?: (libraryId?: string) => void;
}) {
  const { t, i18n } = useTranslation();
  const libraryId = initialLibraryId;
  const [uploadId, setUploadId] = useState('');
  const [loadedLibraries, setLibraries] = useState<BookLibrary[]>();
  const libraries = loadedLibraries ?? [];
  const [books, setBooks] = useState<ShelfEntry[] | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  const [pairCandidates, setPairCandidates] = useState<Book[] | null>(null);
  const [selected, setSelected] = useState<Book | null>(null);
  const [seriesBooks, setSeriesBooks] = useState<Book[] | null>(null);
  const [seriesError, setSeriesError] = useState('');
  const [reading, setReading] = useState(false);
  const [initialPosition, setInitialPosition] = useState<ReaderPosition | null>(null);
  const [alignmentPrompt, setAlignmentPrompt] = useState('');
  const [audioReturn, setAudioReturn] = useState<{
    bookId: string;
    index: number;
    position: number;
    destination: string;
  } | null>(null);
  const [listening, setListening] = useState(false);
  const [audioManifest, setAudioManifest] = useState<AudioManifest | null>(null);
  const [audioError, setAudioError] = useState(false);
  const [audioAttempt, setAudioAttempt] = useState(0);
  const audioChapters = audioManifest?.chapters ?? null;
  const [ebookChapters, setEbookChapters] = useState<EbookChapter[] | null>(null);
  const [chapterTab, setChapterTab] = useState<'audio' | 'ebook'>('audio');
  const [editingChapters, setEditingChapters] = useState(false);
  const [filter, setFilter] = useState('');
  const [debouncedFilter, setDebouncedFilter] = useState('');
  const [searchMode, setSearchMode] = useState<'books' | 'notes'>('books');
  const noteSettings = useWorkspaceResource<{
    sync_recognized_notes: boolean;
    allow_worker_note_processing: boolean;
  }>(searchMode === 'notes' ? '/books/note-settings' : null);
  const noteConsent = noteSettings.value?.allow_worker_note_processing;
  const [noteResults, setNoteResults] = useState<
    BookSearchResult<{
      id: string;
      kind: 'pdf_ink' | 'annotation_note' | 'highlight' | 'bookmark';
      book_id: string;
      book_title: string;
      chapter_title: string | null;
      page: number | null;
      spine_index: number | null;
      edited: boolean;
      excerpt: string;
    }>
  >();
  const [noteSearchError, setNoteSearchError] = useState(false);
  const [noteSearching, setNoteSearching] = useState(false);
  const [format, setFormat] = useState('all');
  const [status, setStatus] = useState('all');
  const [sort, setSort] = useState<'default' | 'title'>('default');
  const [titleIndex, setTitleIndex] = useState<BrowseIndex | null>(null);
  const [pageOffset, setPageOffset] = useState(0);
  const [error, setError] = useState('');
  const [staleNotice, setStaleNotice] = useState('');
  const [loading, setLoading] = useState(true);
  useRestoreScroll(
    restoreScroll,
    !!loadedLibraries &&
      !loading &&
      (!new URLSearchParams(location.search).has('book') || !!selected),
  );
  const [openActions, setOpenActions] = useState<string | null>(null);
  const [selecting, setSelecting] = useState(false);
  const [shelfView, setShelfView] = useState<'series' | 'flat'>('series');
  const [seriesNameFilter, setSeriesNameFilter] = useState('');
  const [seriesOptions, setSeriesOptions] = useState<SeriesSummary[] | null>(null);
  const [seriesOptionsError, setSeriesOptionsError] = useState('');
  const [seriesTotal, setSeriesTotal] = useState(0);
  const [groupedResume, setGroupedResume] = useState<Book>();
  const groupBySeries = !seriesNameFilter && !selecting && shelfView === 'series';
  const { backgroundModels: enabledConnections } = useModelConnections();
  const curationBatch = useBookCurationBatch();
  const [batchCurationOpen, setBatchCurationOpen] = useState(false);
  const [checkedBooks, setCheckedBooks] = useState<Set<string>>(new Set());
  const [batchEditing, setBatchEditing] = useState(false);
  const [batchError, setBatchError] = useState('');
  const selectionAnchor = useRef<string | null>(null);
  const [pending, setPending] = useState(false);
  const [uploading, setUploading] = useState<'ebook' | 'audio'>();
  const [revision, refresh] = useState(0);
  const [curationRevision, setCurationRevision] = useState(0);
  const [rescanRevision, setRescanRevision] = useState(0);
  const [routeAttempt, retryRoute] = useState(0);
  const [showBookEdit, setShowBookEdit] = useState(false);
  const [bookEditBase, setBookEditBase] = useState<Book | null>(null);
  const [bookDraft, updateBookDraft] = useState<BookDraft>({});
  const bookDraftRef = useRef<BookDraft>({});
  function setBookDraft(draft: BookDraft) {
    bookDraftRef.current = draft;
    updateBookDraft(draft);
  }
  const [bookPending, setBookPending] = useState(false);
  const bookEditSession = useRef<{ id: string; controller: AbortController } | undefined>(
    undefined,
  );
  const dirtyBookFields = bookEditBase
    ? Object.keys(bookDraftChanges(bookEditBase, bookDraft))
    : [];
  const [bookRecovery, setBookRecovery] = useState<BookRecovery>();
  const [bookChoices, setBookChoices] = useState<Choices>({});
  const [bookIntent, setBookIntent] = useState<Values>({});
  const [checkBookAgain, setCheckBookAgain] = useState<() => void>();
  const [bookEditError, setBookEditError] = useState('');
  const bookConflict = bookRecovery?.kind === 'conflict' ? bookRecovery : undefined;
  const [candidates, setCandidates] = useState<Candidate[] | null>(null);
  const [enabledSources, setEnabledSources] = useState<MetadataSource[]>([]);
  const [checkedSources, setCheckedSources] = useState<string[]>(['itunes', 'openlibrary']);
  const readerRequest = useRef<AbortController | null>(null);
  const detailRequest = useRef<AbortController | null>(null);
  const curationRequest = useRef<AbortController | null>(null);
  const openReaderBook = useRef<string | null>(null);
  const returnFocusBook = useRef<string | null>(null);
  const returnFocusDetail = useRef(false);
  const loadedRevision = useRef(-1);
  const shelfRef = useRef<HTMLElement>(null);
  const readActionRef = useRef<HTMLButtonElement>(null);
  const searchRef = useRef<HTMLInputElement>(null);
  const uploadInputRef = useRef<HTMLInputElement>(null);
  const audioUploadInputRef = useRef<HTMLInputElement>(null);
  const coverInputRef = useRef<HTMLInputElement>(null);
  const attachEbookInputRef = useRef<HTMLInputElement>(null);
  const loadMoreController = useRef<AbortController | null>(null);
  const currentAudioSession = useRef(audioSession);
  currentAudioSession.current = audioSession;

  function refreshDetail(bookId: string) {
    detailRequest.current?.abort();
    const request = new AbortController();
    detailRequest.current = request;
    void api<Book>(`/books/${bookId}`, { signal: request.signal })
      .then((value) => {
        if (!request.signal.aborted) {
          setSelected((current) => (current?.id === value.id ? value : current));
          setGroupedResume((current) => (current?.id === value.id ? value : current));
          setBooks(
            (current) =>
              current?.map((item) =>
                !('entry_kind' in item) && item.id === value.id ? value : item,
              ) ?? null,
          );
        }
      })
      .catch(() => {
        // The list already includes the book and its progress summaries.
      });
  }

  function updateProgress(
    bookId: string,
    progress: Pick<Book, 'reading_progress' | 'listening_progress'>,
  ) {
    const update = (book: Book) => {
      if (book.id !== bookId) return book;
      const { reading_progress: reading, listening_progress: listening } = { ...book, ...progress };
      const readingActive = reading && !reading.completed;
      const listeningActive = listening && !listening.completed;
      const resume =
        readingActive && (!listeningActive || reading.updated_at >= listening.updated_at)
          ? 'reading'
          : listeningActive
            ? 'listening'
            : null;
      return {
        ...book,
        ...progress,
        resume_kind: resume,
        progress_status: resume
          ? 'in_progress'
          : reading?.completed || listening?.completed
            ? 'finished'
            : 'unread',
      } satisfies Book;
    };
    setSelected((current) => current && update(current));
    setBooks(
      (current) => current?.map((item) => ('entry_kind' in item ? item : update(item))) ?? null,
    );
    setGroupedResume((current) =>
      selected?.id === bookId ? update(selected) : current && update(current),
    );
  }

  useEffect(() => {
    const saved = audioSession.savedProgress;
    if (saved) updateProgress(saved.bookId, { listening_progress: saved.progress });
  }, [audioSession.savedProgress]);

  useEffect(() => {
    if (!filter) {
      setDebouncedFilter('');
      return;
    }
    const timer = window.setTimeout(() => setDebouncedFilter(filter), 200);
    return () => window.clearTimeout(timer);
  }, [filter]);

  useEffect(() => {
    setNoteResults(undefined);
    if (searchMode !== 'notes') return;
    const term = debouncedFilter.trim();
    if (!term) {
      setNoteSearchError(false);
      setNoteSearching(false);
      return;
    }
    const controller = new AbortController();
    setNoteSearching(true);
    setNoteSearchError(false);
    const params = new URLSearchParams({ q: term });
    if (libraryId) params.set('library_id', libraryId);
    void api<NonNullable<typeof noteResults>>(`/books/notes/search?${params.toString()}`, {
      signal: controller.signal,
    })
      .then((res) => {
        if (!controller.signal.aborted) setNoteResults(res);
      })
      .catch(() => {
        if (!controller.signal.aborted) setNoteSearchError(true);
      })
      .finally(() => {
        if (!controller.signal.aborted) setNoteSearching(false);
      });
    return () => controller.abort();
  }, [searchMode, debouncedFilter, libraryId, noteConsent]);

  useEffect(
    () => () => {
      loadMoreController.current?.abort();
      detailRequest.current?.abort();
      curationRequest.current?.abort();
      const session = bookEditSession.current;
      bookEditSession.current = undefined;
      session?.controller.abort();
    },
    [],
  );

  const seriesName = selected?.series_name;
  useEffect(() => {
    setSeriesBooks(null);
    setSeriesError('');
    if (!seriesName) return;
    const request = new AbortController();
    void (async () => {
      const items: Book[] = [];
      let more = true;
      while (more) {
        const query = new URLSearchParams({
          series_name: seriesName,
          limit: String(BOOKS_PAGE_SIZE),
          offset: String(items.length),
        });
        const page = await api<BooksResponse>(`/books?${query}`, { signal: request.signal });
        items.push(...page.items);
        more = Boolean(page.items.length && page.has_more);
      }
      setSeriesBooks(items);
    })().catch((cause: Error) => {
      if (!request.signal.aborted) setSeriesError(cause.message);
    });
    return () => request.abort();
  }, [seriesName, revision]);

  useEffect(() => {
    if (!focusedBook) return;
    readerRequest.current?.abort();
    openReaderBook.current = null;
    returnFocusBook.current = null;
    pushWorkspaceDetail({ view: 'books', book: focusedBook.id });
    setSelected(focusedBook);
    setReading(false);
    setInitialPosition(null);
    endBookEdit();
    onFocusBookHandled?.();
  }, [focusedBook, onFocusBookHandled]);

  useEffect(() => {
    setAudioManifest(null);
    setAudioReturn(null);
    setAudioError(false);
    setEbookChapters(null);
    setEditingChapters(false);
    if (!selected) return;
    setChapterTab(selected.has_audiobook ? 'audio' : 'ebook');
    const request = new AbortController();
    if (selected.has_audiobook) {
      void api<AudioManifest>(`/books/${selected.id}/audiobook`, {
        signal: request.signal,
      })
        .then(setAudioManifest)
        .catch(() => {
          if (!request.signal.aborted) setAudioError(true);
        });
    }
    if (selected.has_ebook && selected.ebook_summary?.format !== 'pdf') {
      void api<{ chapters: EbookChapter[] }>(`/books/${selected.id}/ebook/manifest`, {
        signal: request.signal,
      })
        .then((result) => setEbookChapters(result.chapters))
        .catch((cause: Error) => {
          if (!request.signal.aborted) setError(cause.message);
        });
    }
    return () => request.abort();
  }, [selected?.id, selected?.has_audiobook, selected?.has_ebook, rescanRevision, audioAttempt]);

  const selection = libraries.find((library) => library.id === libraryId);
  const selectedLibrary = libraries.find((library) => library.id === selected?.library_id);
  const canEdit = hasRole(selectedLibrary?.role, 'editor');
  const canManage = selectedLibrary?.role === 'manager';
  const uploadTargets = libraries.filter(
    (item) =>
      hasRole(item.role, 'contributor') &&
      isLibraryUploadWritable(item) &&
      (owner || item.storage_backend !== 'gdrive'),
  );
  const uploadTarget = uploadTargets.find((item) => item.id === uploadId);
  const canUploadAudio =
    uploadTarget?.role === 'manager' && uploadTarget.storage_backend === 'gdrive';
  const requiresConfirmation =
    uploadTarget?.require_confirmation && uploadTarget.role !== 'manager';
  useEffect(() => {
    const update = () => refresh((value) => value + 1);
    window.addEventListener('wildstring:libraries-updated', update);
    window.addEventListener('wildstring:library-access-changed', update);
    return () => {
      window.removeEventListener('wildstring:libraries-updated', update);
      window.removeEventListener('wildstring:library-access-changed', update);
    };
  }, []);
  const attachBlocked =
    selectedLibrary?.storage_backend === 'gdrive' && !isLibraryUploadWritable(selectedLibrary);
  const pendingCount = libraries.reduce(
    (sum, library) =>
      library.role === 'manager' &&
      library.storage_backend !== 'gdrive' &&
      (!libraryId || libraryId === library.id)
        ? sum + (library.pending_skipped_count ?? 0)
        : sum,
    0,
  );

  function buildFilterParams() {
    const params = new URLSearchParams();
    if (seriesNameFilter) params.set('series_name', seriesNameFilter);
    if (groupBySeries) params.set('group_by_series', 'true');
    if (libraryId) params.set('library_id', libraryId);
    const trimmed = debouncedFilter.trim();
    if (trimmed) params.set('q', trimmed);
    if (format !== 'all') params.set('format', format === 'audio' ? 'audiobook' : format);
    if (status !== 'all') params.set('progress_status', status);
    return params;
  }

  function buildBooksQuery(offset: number) {
    const params = buildFilterParams();
    params.set('limit', String(BOOKS_PAGE_SIZE));
    if (sort === 'title') params.set('sort', 'title');
    if (offset > 0) params.set('offset', String(offset));
    return `/books?${params.toString()}`;
  }

  const indexQuery =
    sort === 'title' && searchMode === 'books' && !selected
      ? `/books/index?${buildFilterParams().toString()}`
      : '';
  useEffect(() => {
    if (!indexQuery) {
      setTitleIndex(null);
      return;
    }
    const request = new AbortController();
    void api<BrowseIndex>(indexQuery, { signal: request.signal })
      .then((next) => {
        if (!request.signal.aborted) setTitleIndex(next);
      })
      .catch(() => {
        if (!request.signal.aborted) setTitleIndex(null);
      });
    return () => request.abort();
  }, [indexQuery, revision]);

  useEffect(() => {
    const request = new AbortController();
    void Promise.all([
      api<{ items: BookLibrary[] }>('/book-libraries', { signal: request.signal }),
      canEdit
        ? api<{ items: MetadataSource[] }>('/books/metadata/sources', {
            signal: request.signal,
          }).catch(() => null)
        : Promise.resolve(null),
    ])
      .then(([nextLibraries, nextSources]) => {
        setLibraries(nextLibraries.items);
        if (nextSources) {
          setEnabledSources(nextSources.items);
          const enabledIds = nextSources.items.map((item) => item.id);
          setCheckedSources((prev) => {
            const retained = prev.filter((id) => enabledIds.includes(id));
            return retained.length ? retained : enabledIds;
          });
        }
      })
      .catch((cause: Error) => {
        if (!request.signal.aborted) setError(cause.message);
      });
    return () => request.abort();
  }, [canEdit, revision]);

  useEffect(() => {
    const request = new AbortController();
    setSeriesOptions(null);
    setSeriesOptionsError('');
    void (async () => {
      const items: SeriesSummary[] = [];
      let more = true;
      while (more) {
        const query = new URLSearchParams({
          limit: String(BOOKS_PAGE_SIZE),
          offset: String(items.length),
        });
        if (libraryId) query.set('library_id', libraryId);
        const page = await api<BooksResponse<SeriesSummary>>(`/books/series?${query}`, {
          signal: request.signal,
        });
        items.push(...page.items);
        more = Boolean(page.items.length && page.has_more);
      }
      if (!request.signal.aborted) setSeriesOptions(items);
    })().catch((cause: Error) => {
      if (!request.signal.aborted) setSeriesOptionsError(cause.message);
    });
    return () => request.abort();
  }, [libraryId, revision]);

  async function fetchShelf(offset: number, signal: AbortSignal) {
    const page = await api<BooksResponse<ShelfEntry | { entry_kind: 'book'; book: Book }>>(
      buildBooksQuery(offset),
      { signal },
    );
    return {
      ...page,
      items: page.items.map((item) =>
        'entry_kind' in item && item.entry_kind === 'book' ? item.book : item,
      ),
    };
  }

  const shelfQuery = buildBooksQuery(0);
  const loadedQuery = useRef('');
  useEffect(() => {
    // Returning to an unchanged tab keeps all loaded pages, including the scroll anchor.
    if (loadedQuery.current === shelfQuery && loadedRevision.current === revision) {
      setLoadingMore(false);
      return;
    }
    loadedQuery.current = '';
    loadMoreController.current?.abort();
    loadMoreController.current = null;
    const request = new AbortController();
    setLoading(true);
    setLoadingMore(false);
    setPageOffset(0);
    setError('');
    void fetchShelf(0, request.signal)
      .then((nextBooks) => {
        if (request.signal.aborted) return;
        loadedQuery.current = shelfQuery;
        setBooks(nextBooks.items);
        setSeriesTotal(nextBooks.total ?? nextBooks.items.length);
        setGroupedResume(nextBooks.resume_book);
        setHasMore(nextBooks.has_more ?? nextBooks.items.length === BOOKS_PAGE_SIZE);
      })
      .catch((cause: Error) => {
        if (!request.signal.aborted) {
          setBooks(null);
          setError(cause.message);
        }
      })
      .finally(() => {
        if (!request.signal.aborted) {
          loadedRevision.current = revision;
          setLoading(false);
        }
      });
    return () => request.abort();
  }, [shelfQuery, revision]);

  useEffect(() => {
    if (returnFocusDetail.current && !reading && selected) {
      returnFocusDetail.current = false;
      readActionRef.current?.focus();
      return;
    }
    const bookId = returnFocusBook.current;
    if (!bookId || reading || selected || loading || loadedRevision.current !== revision) return;
    returnFocusBook.current = null;
    const card = shelfRef.current?.querySelector<HTMLButtonElement>(
      `[data-book-id="${CSS.escape(bookId)}"]`,
    );
    (card ?? searchRef.current)?.focus();
  }, [reading, selected, loading, revision]);

  useEffect(() => {
    if (!showBookEdit || !selected || selected.has_ebook === selected.has_audiobook) {
      setPairCandidates(null);
      return;
    }
    const request = new AbortController();
    const params = new URLSearchParams({
      library_id: selected.library_id,
      limit: String(BOOKS_PAGE_SIZE),
    });
    void api<BooksResponse>(`/books?${params.toString()}`, { signal: request.signal })
      .then((result) => setPairCandidates(result.items))
      .catch(() => {
        if (!request.signal.aborted) setPairCandidates(null);
      });
    return () => request.abort();
  }, [
    showBookEdit,
    selected?.id,
    selected?.library_id,
    selected?.has_ebook,
    selected?.has_audiobook,
  ]);

  async function loadMoreBooks() {
    if (!books || loadingMore || !hasMore) return;
    loadMoreController.current?.abort();
    const request = new AbortController();
    loadMoreController.current = request;
    setLoadingMore(true);
    setError('');
    try {
      const next = await fetchShelf(pageOffset + books.length, request.signal);
      if (request.signal.aborted) return;
      if (next.resume_book) {
        const book = next.resume_book;
        setGroupedResume((current) => latestResume(current, book));
      }
      setBooks((prev) => {
        const current = prev || [];
        const key = (item: ShelfEntry) =>
          'entry_kind' in item ? `series:${item.series_name}` : item.id;
        const seen = new Set(current.map(key));
        return [...current, ...next.items.filter((item) => !seen.has(key(item)))];
      });
      setHasMore(next.has_more ?? next.items.length === BOOKS_PAGE_SIZE);
    } catch (cause) {
      if (!request.signal.aborted) setError((cause as Error).message);
    } finally {
      if (loadMoreController.current === request) {
        loadMoreController.current = null;
      }
      if (!request.signal.aborted) setLoadingMore(false);
    }
  }

  async function jumpToTitleOffset(offset: number) {
    loadMoreController.current?.abort();
    const request = new AbortController();
    loadMoreController.current = request;
    setLoading(true);
    setError('');
    try {
      const next = await fetchShelf(offset, request.signal);
      if (request.signal.aborted) return;
      setPageOffset(offset);
      setBooks(next.items);
      setSeriesTotal(next.total ?? next.items.length);
      setHasMore(next.has_more ?? next.items.length === BOOKS_PAGE_SIZE);
      shelfRef.current?.scrollIntoView({ block: 'start' });
    } catch (cause) {
      if (!request.signal.aborted) setError((cause as Error).message);
    } finally {
      if (loadMoreController.current === request) loadMoreController.current = null;
      if (!request.signal.aborted) setLoading(false);
    }
  }

  function leaveReading() {
    const bookId = openReaderBook.current;
    if (!bookId) return;
    openReaderBook.current = null;
    returnFocusDetail.current = true;
    setReading(false);
    setInitialPosition(null);
    setListening(false);
    refreshDetail(bookId);
    refresh((value) => value + 1);
  }

  useEffect(() => {
    const route = () => {
      readerRequest.current?.abort();
      const readerId = readingBookId();
      const bookId = new URLSearchParams(location.search).get('book');
      const identity = readerId ?? (bookId && /^[a-zA-Z0-9_-]+$/.test(bookId) ? bookId : null);
      if (readerId && readerId === openReaderBook.current) return;
      const wasReading = openReaderBook.current;
      leaveReading();
      if (wasReading && identity === wasReading) return;
      if (!identity) {
        setSelected((current) => {
          returnFocusBook.current = current?.id ?? null;
          return null;
        });
        setStaleNotice('');
        endBookEdit();
        return;
      }
      endBookEdit();
      const request = new AbortController();
      readerRequest.current = request;
      void api<Book>(`/books/${encodeURIComponent(identity)}`, { signal: request.signal })
        .then((book) => {
          if (request.signal.aborted) return;
          openReaderBook.current = readerId && book.has_ebook ? book.id : null;
          returnFocusBook.current = null;
          setStaleNotice('');
          setError('');
          setSelected(book);
          const position = readerId && window.history.state?.readerPosition;
          setInitialPosition(position ?? null);
          // Consume the jump once so reload resumes the latest progress.
          if (position)
            window.history.replaceState({ ...window.history.state, readerPosition: null }, '');
          setReading(Boolean(readerId && book.has_ebook));
        })
        .catch((cause: Error) => {
          if (request.signal.aborted) return;
          if (cause instanceof ApiError && cause.status === 404) {
            window.history.replaceState(
              { ...window.history.state, workspaceDetail: false },
              '',
              '/',
            );
            setReading(false);
            setSelected(null);
            setError('');
            setStaleNotice(t('bookshelf.staleBookLink'));
          } else {
            setError(cause.message);
          }
        });
    };
    route();
    window.addEventListener('popstate', route);
    window.addEventListener(workspaceLocationChanged, route);
    return () => {
      readerRequest.current?.abort();
      window.removeEventListener('popstate', route);
      window.removeEventListener(workspaceLocationChanged, route);
    };
  }, [routeAttempt, t]);

  function enterReading(book: Book, spineIndex: number | null = null) {
    setAlignmentPrompt('');
    readerRequest.current?.abort();
    detailRequest.current?.abort();
    openReaderBook.current = book.id;
    returnFocusBook.current = null;
    returnFocusDetail.current = false;
    setInitialPosition(
      spineIndex == null ? null : { spine_index: spineIndex, block_index: 0, char_offset: 0 },
    );
    setReading(true);
    if (readingBookId() !== book.id) {
      pushWorkspaceDetail({ book: '' }, `/books/${book.id}/read`);
    }
  }

  function closeReader() {
    readerRequest.current?.abort();
    leaveReading();
    if (window.history.state?.workspaceDetail) {
      window.history.back();
    } else if (readingBookId()) {
      window.history.replaceState({ ...window.history.state, workspaceDetail: false }, '', '/');
    }
  }

  async function write(operation: () => Promise<void>, reportError = setError) {
    setError('');
    setPending(true);
    try {
      await operation();
      refresh((value) => value + 1);
    } catch (cause) {
      reportError((cause as Error).message);
    } finally {
      setPending(false);
    }
  }

  async function closeBookEdit() {
    if (pending) return;
    if (
      (bookRecovery || dirtyBookFields.length) &&
      !(await confirmAction(t('common.discardUnsavedChanges')))
    )
      return;
    setError('');
    endBookEdit();
  }

  function endBookEdit() {
    bookEditSession.current?.controller.abort();
    bookEditSession.current = undefined;
    setShowBookEdit(false);
    setBookEditBase(null);
    setBookDraft({});
    setBookPending(false);
    setBookRecovery(undefined);
    setBookChoices({});
    setCheckBookAgain(undefined);
    setBookEditError('');
    setCandidates(null);
  }

  function resetBookEdit(book: Book, clearDraft: boolean) {
    setBookEditBase(book);
    if (clearDraft) setBookDraft({});
    setBookRecovery(undefined);
    setBookChoices({});
    setCheckBookAgain(undefined);
    setBookEditError('');
    setCandidates(null);
  }

  function showBookConflict(
    base: Book,
    latest: Book,
    intent: Values,
    groups: string[][],
    candidate: boolean,
  ) {
    setBookIntent(intent);
    setBookChoices({});
    setBookRecovery({ kind: 'conflict', latest, base, groups, candidate });
  }

  function advanceCandidateBase(base: Book, result: Book, applied: Values, submitted: BookDraft) {
    const draft = bookDraftRef.current;
    const intent = bookDraftChanges(base, draft);
    for (const key of Object.keys(applied) as MetadataField[]) {
      if (draft[key] === submitted[key]) delete intent[key];
    }
    const remainingDraft = Object.fromEntries(
      Object.keys(intent).map((key) => [key, draft[key as MetadataField]]),
    );
    const groups = conflictGroups(
      Object.keys(intent),
      changedBookFields(base, result),
      bookLinkedFields,
    );
    resetBookEdit(result, false);
    setBookDraft(remainingDraft);
    if (groups.length) showBookConflict(base, result, intent, groups, false);
  }

  async function openBookEdit(book: Book) {
    endBookEdit();
    const session = { id: book.id, controller: new AbortController() };
    bookEditSession.current = session;
    setBookPending(true);
    setError('');
    try {
      const base =
        book.overrides || !hasRole(book.role, 'editor')
          ? book
          : await api<Book>(`/books/${book.id}`, {
              signal: session.controller.signal,
            });
      if (bookEditSession.current !== session) return;
      resetBookEdit(base, true);
      setShowBookEdit(true);
    } catch (reason) {
      if (bookEditSession.current === session) setError((reason as Error).message);
    } finally {
      if (bookEditSession.current === session) setBookPending(false);
    }
  }

  async function saveBookMetadata(base: Book, values: Values, automatic = true, candidate = false) {
    const session = bookEditSession.current;
    if (!session || session.id !== base.id) return;
    const formBase = bookEditBase ?? base;
    const submitted = bookDraftRef.current;
    const signal = session.controller.signal;
    const active = () => bookEditSession.current === session;
    const stopPending = () => {
      if (active()) setBookPending(false);
    };
    setBookPending(true);
    setBookEditError('');
    const path = `/books/${encodeURIComponent(base.id)}`;
    const reportError = (reason: unknown) => {
      if (active())
        setBookEditError(reason instanceof Error ? reason.message : t('common.actionError'));
    };
    function finish(result: Book, applied: Values) {
      if (!active()) return;
      setSelected((current) => {
        if (current?.id !== base.id) return current;
        const fields = Object.fromEntries(
          [...coreMetadata, ...otherMetadata].map((key) => [key, result[key]]),
        );
        return {
          ...current,
          ...fields,
          metadata_version: result.metadata_version,
          locked_fields: result.locked_fields,
          overrides: result.overrides,
        };
      });
      refreshDetail(base.id);
      if (candidate) {
        advanceCandidateBase(formBase, result, applied, submitted);
      } else {
        endBookEdit();
      }
      refresh((value) => value + 1);
    }
    async function patch(attempt: Book, intent: Values) {
      const response = await api<Partial<Book>>(`${path}/metadata`, {
        method: 'PATCH',
        signal,
        body: JSON.stringify({ ...intent, metadata_version: attempt.metadata_version }),
      });
      finish(
        {
          ...attempt,
          ...response,
          overrides: { ...attempt.overrides, ...intent },
        },
        intent,
      );
    }
    async function inspect(attempt: Book, intent: Values, uncertain: boolean, mayMerge: boolean) {
      let current: Book;
      try {
        current = await api<Book>(path, { signal });
      } catch {
        if (!active()) return;
        setBookRecovery({ kind: 'unchecked' });
        setCheckBookAgain(() => () => {
          if (!active()) return;
          setBookPending(true);
          setBookEditError('');
          void inspect(attempt, intent, uncertain, mayMerge)
            .catch(reportError)
            .finally(stopPending);
        });
        return;
      }
      if (!active()) return;
      setCheckBookAgain(undefined);
      const keys = Object.keys(intent);
      const remote = changedBookFields(attempt, current);
      const groups = conflictGroups(keys, remote, bookLinkedFields);
      const matches = (key: string) => bookFieldSatisfied(current, key, intent[key]);
      if (keys.every(matches) && !conflictGroups(keys, remote, bookLinkedFields, matches).length) {
        finish(current, intent);
        return;
      }
      const comparisons = conflictGroups(
        keys,
        changedBookFields(base, current),
        bookLinkedFields,
        matches,
      );
      if (uncertain && current.metadata_version === attempt.metadata_version) {
        if (attempt === bookEditBase && !bookConflict) setBookRecovery(undefined);
        else showBookConflict(base, current, intent, comparisons, candidate);
        setBookEditError(t('editRecovery.retry'));
        return;
      }
      if (mayMerge && !groups.length) {
        await writePatch(current, intent, false);
        return;
      }
      showBookConflict(base, current, intent, comparisons, candidate);
    }
    async function writePatch(attempt: Book, intent: Values, mayMerge: boolean) {
      try {
        await patch(attempt, intent);
      } catch (reason) {
        if (!active()) return;
        if (!needsRecovery(reason, 'book_metadata_version_conflict')) throw reason;
        await inspect(attempt, intent, reason instanceof NetworkError, mayMerge);
      }
    }
    try {
      if (Object.keys(values).length) await writePatch(base, values, automatic);
      else finish(base, values);
    } catch (reason) {
      reportError(reason);
    } finally {
      stopPending();
    }
  }

  function clearBookSelection() {
    setCheckedBooks(new Set());
    selectionAnchor.current = null;
  }

  function selectBook(bookId: string, range: boolean) {
    const items = visible;
    const start = items.findIndex((book) => book.id === selectionAnchor.current);
    const end = items.findIndex((book) => book.id === bookId);
    const next = new Set(checkedBooks);
    if (range && start >= 0) {
      for (const book of items.slice(Math.min(start, end), Math.max(start, end) + 1)) {
        next.add(book.id);
      }
    } else {
      if (next.has(bookId)) next.delete(bookId);
      else next.add(bookId);
      selectionAnchor.current = bookId;
    }
    setCheckedBooks(next);
  }

  function closeBatchDialog() {
    setBatchEditing(false);
    setBatchError('');
  }

  async function runBatch(action: BatchAction, metadata?: BatchMetadata) {
    const bookIds = [...checkedBooks];
    const destructive =
      action === 'delete' || action === 'removeEbook' || action === 'removeAudiobook';
    if (
      destructive &&
      !(await confirmAction(t(`bookshelf.batch.confirm.${action}`, { count: bookIds.length })))
    )
      return;
    const carrier =
      action === 'removeEbook' ? 'ebook' : action === 'removeAudiobook' ? 'audiobook' : undefined;
    const requestAction = carrier ? 'remove_carrier' : action;
    setBatchError('');
    setStaleNotice('');
    void write(
      async () => {
        const counts = { succeeded: 0, skipped: 0, failed: 0, requeued: 0 };
        let unconfirmed = 0;
        try {
          for (let offset = 0; offset < bookIds.length; offset += BOOK_BATCH_SIZE) {
            const ids = bookIds.slice(offset, offset + BOOK_BATCH_SIZE);
            const session = currentAudioSession.current;
            if (
              session.book &&
              ids.includes(session.book.id) &&
              (action === 'delete' ||
                (carrier === 'audiobook' &&
                  visible.some(
                    (book) => book.id === session.book?.id && book.has_ebook && book.has_audiobook,
                  )))
            ) {
              session.discard();
            }
            const batch = await api<BatchResult>('/books/batch', {
              method: 'POST',
              timeoutMs: 0,
              body: JSON.stringify({ book_ids: ids, action: requestAction, carrier, metadata }),
            });
            const next = batchCounts(batch);
            counts.succeeded += next.succeeded;
            counts.skipped += next.skipped;
            counts.failed += next.failed;
            counts.requeued += next.requeued;
          }
        } catch (cause) {
          const processed = counts.succeeded + counts.skipped + counts.failed;
          if (!processed) throw cause;
          unconfirmed = bookIds.length - processed;
        }
        clearBookSelection();
        closeBatchDialog();
        const parts = [t('bookshelf.batch.result', counts)];
        if (counts.requeued > 0) {
          parts.push(t('bookshelf.batch.requeued', { count: counts.requeued }));
        }
        if (unconfirmed) {
          parts.push(t('bookshelf.batch.unconfirmed', { count: unconfirmed }));
        }
        onNotice(parts.join(' · '));
      },
      metadata ? setBatchError : setError,
    );
  }

  async function bookAction(
    book: Book,
    action: 'delete' | 'rescan' | 'clear' | 'complete' | 'trash' | 'withdraw',
  ) {
    setOpenActions(null);
    const confirmation =
      action === 'delete'
        ? 'bookshelf.confirmDeleteBook'
        : action === 'trash'
          ? 'sharing.confirmTrash'
          : action === 'withdraw'
            ? 'sharing.confirmWithdraw'
            : '';
    if (confirmation && !(await confirmAction(t(confirmation, { title: book.title })))) return;
    void write(async () => {
      const prefix = `/books/${book.id}`;
      await api(
        prefix +
          {
            delete: '',
            trash: '/trash',
            withdraw: '/withdraw',
            rescan: '/rescan',
            clear: '/progress',
            complete: '/progress/complete',
          }[action],
        {
          method: action === 'delete' || action === 'clear' ? 'DELETE' : 'POST',
          body: action === 'trash' || action === 'withdraw' ? '{}' : undefined,
          timeoutMs: action === 'rescan' ? 0 : undefined,
        },
      );
      if (action === 'delete' || action === 'trash' || action === 'withdraw') {
        if (audioSession.book?.id === book.id) audioSession.discard();
        setBooks(
          (items) => items?.filter((item) => 'entry_kind' in item || item.id !== book.id) ?? null,
        );
        if (selected?.id === book.id) changeBook(null);
      } else if (selected?.id === book.id) {
        if (action === 'rescan') setRescanRevision((value) => value + 1);
        window.dispatchEvent(new CustomEvent('book-chapter-saved', { detail: prefix }));
        refreshDetail(book.id);
      }
    });
  }

  async function removeCarrier(book: Book, carrier: 'ebook' | 'audiobook') {
    const ebook = carrier === 'ebook';
    const confirmation = ebook
      ? 'bookshelf.confirmRemoveEbook'
      : 'bookshelf.confirmRemoveAudiobook';
    if (!(await confirmAction(t(confirmation, { title: book.title })))) return;

    void write(async () => {
      const { requeued_skipped } = await api<{ requeued_skipped: boolean }>(
        `/books/${book.id}/carriers/${carrier}`,
        { method: 'DELETE' },
      );
      const session = currentAudioSession.current;
      if (!ebook && session.book?.id === book.id) session.discard();
      const changes = ebook
        ? { has_ebook: false, ebook_summary: null, reading_progress: null }
        : { has_audiobook: false, audiobook_summary: null, listening_progress: null };
      setBooks(
        (items) =>
          items?.map((item) =>
            !('entry_kind' in item) && item.id === book.id ? { ...item, ...changes } : item,
          ) ?? null,
      );
      setSelected((item) => (item?.id === book.id ? { ...item, ...changes } : item));
      refreshDetail(book.id);
      setCurationRevision((value) => value + 1);
      if (!dirtyBookFields.length && !bookRecovery) endBookEdit();
      onNotice(
        t(
          requeued_skipped
            ? 'bookshelf.ebookRemovedAndRequeued'
            : ebook
              ? 'bookshelf.ebookRemoved'
              : 'bookshelf.audiobookRemoved',
        ),
      );
    });
  }

  function bookActions(book: Book, placement: 'card' | 'detail') {
    const id = `${placement}-${book.id}`;
    return (
      <div
        className={`book-actions-menu book-actions-${placement}`}
        onBlur={(event) => {
          if (!event.currentTarget.contains(event.relatedTarget)) setOpenActions(null);
        }}
        onKeyDown={(event) => {
          if (event.key === 'Escape') {
            setOpenActions(null);
            event.currentTarget.querySelector('button')?.focus();
          }
        }}
      >
        <button
          type="button"
          aria-expanded={openActions === id}
          aria-label={t('bookshelf.bookActions')}
          onClick={() => setOpenActions(openActions === id ? null : id)}
        >
          <Icon name="more" />
        </button>
        {openActions === id && (
          <ControlRow size="sm" className="book-actions-options">
            {book.progress_status !== 'finished' && (
              <button type="button" disabled={pending} onClick={() => bookAction(book, 'complete')}>
                {t('bookshelf.markComplete')}
              </button>
            )}
            {book.progress_status !== 'unread' && (
              <button type="button" disabled={pending} onClick={() => bookAction(book, 'clear')}>
                {t('bookshelf.clearProgress')}
              </button>
            )}
            {book.can_withdraw && (
              <button type="button" disabled={pending} onClick={() => bookAction(book, 'withdraw')}>
                {t('sharing.withdrawBook')}
              </button>
            )}
            {book.role === 'manager' && (
              <>
                <hr />
                {libraries.find((library) => library.id === book.library_id)?.storage_backend !==
                  'gdrive' && (
                  <button
                    type="button"
                    disabled={pending}
                    onClick={() => bookAction(book, 'rescan')}
                  >
                    {t('bookshelf.rescanBook')}
                  </button>
                )}
                <button type="button" disabled={pending} onClick={() => bookAction(book, 'trash')}>
                  {t('sharing.moveToTrash')}
                </button>
                {book.can_delete && (
                  <button
                    type="button"
                    disabled={pending}
                    className="danger"
                    onClick={() => bookAction(book, 'delete')}
                  >
                    {t('bookshelf.deleteBook')}
                  </button>
                )}
              </>
            )}
          </ControlRow>
        )}
      </div>
    );
  }

  function changeBook(book: Book | null) {
    setAlignmentPrompt('');
    curationRequest.current?.abort();
    readerRequest.current?.abort();
    detailRequest.current?.abort();
    openReaderBook.current = null;
    returnFocusDetail.current = false;
    returnFocusBook.current = book ? null : (selected?.id ?? null);
    if (book) pushWorkspaceDetail({ view: 'books', book: book.id });
    else {
      const url = new URL(location.href);
      url.searchParams.delete('book');
      window.history.replaceState(
        { ...window.history.state, workspaceDetail: false },
        '',
        '/' + url.search,
      );
    }
    setReading(false);
    setInitialPosition(null);
    setListening(false);
    endBookEdit();
    setOpenActions(null);
    setStaleNotice('');
    setSelected(book);
    setCandidates(null);
    if (!book) {
      refresh((value) => value + 1);
      return;
    }
    refreshDetail(book.id);
  }

  function curationApplied(book: Book) {
    refreshDetail(book.id);
    setCurationRevision((value) => value + 1);
    onNotice(t('bookCuration.updated'));
    if (!book.has_audiobook) return;
    curationRequest.current?.abort();
    const request = new AbortController();
    curationRequest.current = request;
    void api<AudioManifest>(`/books/${book.id}/audiobook`, { signal: request.signal })
      .then((manifest) => {
        if (request.signal.aborted) return;
        setAudioManifest(manifest);
        setAudioError(false);
        audioSession.refreshChapters(book.id, manifest, false);
      })
      .catch(() => {
        if (!request.signal.aborted) setAudioError(true);
      });
  }

  async function uploadBookFiles(files: File[], kind: 'ebook' | 'audio', attach?: Book) {
    if (!attach && !uploadTarget) return;
    const body = new FormData();
    for (const file of files) body.append('file', file);
    if (kind === 'ebook' && !attach && uploadTarget) {
      body.append('library_id', uploadTarget.id);
    }
    const path =
      kind === 'audio'
        ? `/book-libraries/${uploadTarget!.id}/audiobooks`
        : attach
          ? `/books/${attach.id}/ebook`
          : '/books';
    setUploading(kind);
    try {
      await write(async () => {
        const result = await api<UploadResult>(path, { method: 'POST', body, timeoutMs: 0 });
        if ('status' in result) {
          onNotice(t('sharing.submitted', { name: uploadTarget?.name }));
          return;
        }
        if (!attach && (!uploadTarget?.displayed || (libraryId && libraryId !== uploadTarget.id))) {
          onNotice(t('sharing.added', { name: uploadTarget?.name }));
          return;
        }
        const book = await api<Book>(`/books/${result.id}`);
        if (attach) setSelected(book);
        else changeBook(book);
      });
    } finally {
      setUploading(undefined);
    }
  }

  async function uploadCoverFile(file: File, targetBook: Book) {
    const body = new FormData();
    body.append('file', file);
    await write(async () => {
      await api(`/books/${targetBook.id}/cover`, { method: 'POST', body });
      setSelected(await api<Book>(`/books/${targetBook.id}`));
    });
  }

  const sparse = !!books && books.length <= 2;
  const visible = (books ?? []).filter((item): item is Book => !('entry_kind' in item));
  const checked = visible.filter((book) => checkedBooks.has(book.id));
  const oneTarget = checked.every((book) => book.library_id === checked[0]?.library_id);
  const batchEdit =
    oneTarget &&
    (checked.length
      ? checked.every((book) => hasRole(book.role, 'editor'))
      : visible.some((book) => hasRole(book.role, 'editor')));
  const batchManage =
    oneTarget &&
    (checked.length
      ? checked.every((book) => book.role === 'manager')
      : visible.some((book) => book.role === 'manager'));
  const activeSeries = seriesOptions?.find((item) => item.series_name === seriesNameFilter);

  function openSeries(name: string) {
    clearBookSelection();
    setOpenActions(null);
    if (name) {
      setFilter('');
      setDebouncedFilter('');
      setFormat('all');
      setStatus('all');
    }
    setSeriesNameFilter(name);
  }

  const resume =
    !debouncedFilter.trim() && format === 'all' && status === 'all'
      ? visible.reduce<Book | undefined>(
          latestResume,
          groupedResume?.resume_kind ? groupedResume : undefined,
        )
      : undefined;

  const resumeLabel =
    resume &&
    t(resume.resume_kind === 'reading' ? 'bookshelf.resumeReading' : 'bookshelf.resumeListening', {
      title: resume.title,
    });

  const isPdf = selected?.ebook_summary?.format === 'pdf';
  const showAudioChapters = Boolean(
    selected?.has_audiobook && (!selected.has_ebook || isPdf || chapterTab === 'audio'),
  );
  const readingVisits = useChapterVisits(
    reading || isPdf || showAudioChapters ? undefined : selected?.id,
    'reading',
  );

  const audioPositionMs = usePlaybackPosition(
    audioSession.positionMs,
    !reading && audioSession.book?.id === selected?.id,
  );
  if (selected && reading) {
    return (
      <ModalShell
        layout="custom"
        className="book-reader-layout"
        aria-label={selected.title}
        onClose={closeReader}
        restoreFocus={false}
      >
        <Feedback
          id="book-reader"
          position="top-right"
          duration={2600}
          toastOptions={{ className: 'feedback-toast' }}
        />
        {selected.ebook_summary?.format === 'pdf' ? (
          <PdfReader
            key={selected.id}
            book={selected}
            initialSpine={initialPosition?.spine_index}
            onClose={closeReader}
            onProgressSaved={(progress) =>
              updateProgress(selected.id, { reading_progress: progress })
            }
          />
        ) : (
          <BookReader
            key={selected.id}
            book={selected}
            initialPosition={initialPosition}
            renderAssistant={renderAssistant}
            onClose={closeReader}
            onProgressSaved={(progress) =>
              updateProgress(selected.id, { reading_progress: progress })
            }
            listening={listening}
            onToggleListen={() => {
              if (!listening) audioSession.open(selected);
              setListening(!listening);
            }}
            audioSession={audioSession}
            canEdit={hasRole(selected.role, 'editor')}
          />
        )}
      </ModalShell>
    );
  }

  const secondaryMetadata = selected
    ? otherMetadata.filter((field) => metadataText(selected, field))
    : [];
  const hasMoreMetadata =
    secondaryMetadata.length || (!isPdf && selected?.ebook_summary) || selected?.audiobook_summary;
  const selectedMeta = selected
    ? [
        isPdf
          ? 'PDF · ' + t('pdf.pages', { count: selected.ebook_summary!.spine_count })
          : selected.has_ebook && t('bookshelf.ebook'),
        selected.has_audiobook && t('bookshelf.audiobook'),
        progressLabel(t, selected.progress_status),
      ]
        .filter(Boolean)
        .join(' · ')
    : '';
  const isSelectedAudioLoaded = Boolean(selected && audioSession.book?.id === selected.id);

  const isSelectedPlaying = Boolean(isSelectedAudioLoaded && audioSession.playing);
  const readingProgress = selected?.reading_progress;
  const savedListeningProgress = selected?.listening_progress;
  const liveAudioTotal =
    isSelectedAudioLoaded && audioSession.chapters?.length
      ? audioSession.chapters.reduce((sum, chapter) => sum + chapter.duration_ms, 0)
      : 0;
  const listeningProgress =
    isSelectedAudioLoaded && audioSession.current
      ? {
          chapter_index: audioSession.current.chapter_index,
          chapter_title: audioSession.current.title,
          chapter_position_ms: audioPositionMs,
          book_position_ms: audioSession.current.start_book_ms + audioPositionMs,
          total_duration_ms: liveAudioTotal,
          overall_ratio:
            liveAudioTotal > 0
              ? Math.min(1, (audioSession.current.start_book_ms + audioPositionMs) / liveAudioTotal)
              : 0,
          playback_rate: audioSession.rate,
          completed: false,
          updated_at: savedListeningProgress?.updated_at ?? Date.now() / 1000,
        }
      : savedListeningProgress;
  const canAlignAudio =
    !isPdf &&
    selected?.has_ebook &&
    selected.has_audiobook &&
    readingProgress &&
    alignmentAvailable(readingProgress, savedListeningProgress);

  const alignableChapters =
    canAlignAudio && alignmentPrompt === selected?.id
      ? (audioChapters ?? []).filter((chapter) => !chapter.hidden)
      : null;
  const audioMatch =
    alignableChapters &&
    readingProgress &&
    matchingChapter(alignableChapters, readingProgress.chapter_title, readingProgress.spine_index);
  const listeningPrimary = Boolean(
    selected?.has_audiobook &&
    (!selected.has_ebook || selected.resume_kind === 'listening' || isSelectedPlaying),
  );

  function playBook(book: Book) {
    setAlignmentPrompt('');
    if (audioSession.book?.id === book.id && !book.listening_progress?.completed) {
      audioSession.togglePlay();
      return;
    }
    audioSession.open(
      book,
      true,
      book.listening_progress?.completed || !book.listening_progress
        ? (audioChapters?.find((chapter) => !chapter.hidden)?.chapter_index ??
            (book.listening_progress?.completed ? 0 : undefined))
        : undefined,
    );
  }

  function alignAudio() {
    if (!selected || !readingProgress || !audioChapters?.length || !audioMatch) return;
    const match = audioMatch.chapter;
    const last = audioChapters[audioChapters.length - 1];
    const position = Math.round(
      readingProgress.overall_ratio * (last.start_book_ms + last.duration_ms),
    );
    const chapter =
      match ??
      alignableChapters.find(
        (_, index) => (alignableChapters[index + 1]?.start_book_ms ?? Infinity) > position,
      );
    if (!chapter) return;
    const offset = match
      ? 0
      : Math.max(0, Math.min(chapter.duration_ms, position - chapter.start_book_ms));
    audioSession.open(selected, false, chapter.chapter_index, {
      position: offset,
      onAligned: (previous) =>
        setAudioReturn({
          bookId: selected.id,
          index: previous.chapter_index,
          position: previous.chapter_position_ms,
          destination: chapter.title,
        }),
    });
    setAlignmentPrompt('');
  }

  function resumeBook(book: Book, kind: 'reading' | 'listening') {
    changeBook(book);
    if (kind === 'reading') enterReading(book, book.reading_progress?.completed ? 0 : null);
    else {
      audioSession.open(book, true, book.listening_progress?.completed ? 0 : undefined);
      setListening(true);
    }
  }

  const readAction = selected?.has_ebook ? (
    <button
      key="read"
      ref={readActionRef}
      type="button"
      className={listeningPrimary ? undefined : 'primary'}
      aria-pressed={reading}
      onClick={() => enterReading(selected, readingProgress?.completed ? 0 : null)}
    >
      {t(
        readingProgress?.completed
          ? 'bookshelf.readAgain'
          : readingProgress
            ? 'bookshelf.continueReading'
            : 'bookshelf.read',
      )}
    </button>
  ) : null;
  const listenAction = selected?.has_audiobook ? (
    <button
      key="listen"
      type="button"
      className={listeningPrimary ? 'primary' : undefined}
      aria-pressed={isSelectedPlaying}
      onClick={() => {
        if (canAlignAudio && !isSelectedPlaying) setAlignmentPrompt(selected.id);
        else playBook(selected);
      }}
    >
      {t(
        isSelectedPlaying
          ? 'bookshelf.pauseListening'
          : savedListeningProgress?.completed
            ? 'bookshelf.listenAgain'
            : savedListeningProgress || isSelectedAudioLoaded
              ? 'bookshelf.continueListening'
              : 'bookshelf.listen',
      )}
    </button>
  ) : null;

  const pairableBooks =
    showBookEdit && selected
      ? (pairCandidates ?? visible).filter(
          (book) =>
            book.id !== selected.id &&
            book.library_id === selected.library_id &&
            book.has_ebook !== selected.has_ebook &&
            book.has_audiobook !== selected.has_audiobook,
        )
      : [];

  const pairLabels = pairableBooks.map((book) => {
    const audio = book.audiobook_summary;
    const ebook = book.ebook_summary;
    return [
      book.title,
      book.subtitle,
      book.authors?.join(' / ') || t('bookshelf.unknownAuthor'),
      book.has_audiobook ? t('bookshelf.audiobook') : t('bookshelf.ebook'),
      ebook?.format.toUpperCase(),
      ebook &&
        t(ebook.format === 'pdf' ? 'pdf.pages' : 'bookshelf.chapterCount', {
          count: ebook.chapter_count,
        }),
      audio && time(audio.total_duration_ms / 1000),
      book.narrators?.length &&
        t('bookshelf.credit', {
          role: t('bookshelf.field.narrators'),
          names: book.narrators.join(' / '),
        }),
    ]
      .filter(Boolean)
      .join(' · ');
  });

  const ebookToc = ebookChapters && ebookContents(ebookChapters);
  const displayedAudioChapters =
    selected && audioSession.book?.id === selected.id && audioSession.chapters
      ? audioSession.chapters
      : audioChapters;
  const total = audioRemainingMs(displayedAudioChapters ?? [], -1, 0);
  const remaining = listeningProgress?.completed
    ? 0
    : audioRemainingMs(
        displayedAudioChapters ?? [],
        listeningProgress?.chapter_index ?? -1,
        listeningProgress?.chapter_position_ms ?? 0,
      );
  const elapsed = Math.max(0, total - remaining);
  return (
    <BrowseShell className="workspace-page bookshelf" ref={shelfRef}>
      {!selected && (
        <PageHeader
          className="bookshelf-heading"
          title={seriesNameFilter || t('bookshelf.title')}
          search={
            <Input
              className="bookshelf-query"
              ref={searchRef}
              type="search"
              aria-label={t(
                searchMode === 'notes' ? 'pdf.noteSearchPlaceholder' : 'bookshelf.find',
              )}
              placeholder={t(
                searchMode === 'notes' ? 'pdf.noteSearchPlaceholder' : 'bookshelf.find',
              )}
              value={filter}
              disabled={pending}
              onChange={(event) => {
                clearBookSelection();
                setFilter(event.target.value);
              }}
            />
          }
          action={
            <ControlRow
              size="md"
              className="bookshelf-heading-actions"
              aria-busy={loading || !loadedLibraries}
            >
              {!selecting && uploadTargets.length > 0 && (
                <>
                  <Select
                    className="book-upload-target"
                    title={uploadTarget?.name}
                    aria-label={t('sharing.destination')}
                    value={uploadTarget?.id ?? ''}
                    disabled={pending}
                    onValueChange={setUploadId}
                    items={[
                      { value: '', label: t('sharing.chooseBook') },
                      ...uploadTargets.map((target) => ({ value: target.id, label: target.name })),
                    ]}
                  />
                  {canUploadAudio && (
                    <>
                      <input
                        ref={audioUploadInputRef}
                        className="sr-only"
                        type="file"
                        tabIndex={-1}
                        aria-hidden="true"
                        multiple
                        accept=".mp3,.m4a,.m4b,.flac,.ogg,.opus,.wav"
                        onChange={(event) => {
                          const files = Array.from(event.currentTarget.files ?? []);
                          event.currentTarget.value = '';
                          if (files.length) void uploadBookFiles(files, 'audio');
                        }}
                      />
                      <button
                        type="button"
                        className="bookshelf-upload-btn"
                        disabled={pending}
                        onClick={async () => {
                          if (
                            await confirmAction(
                              t('sharing.uploadDirect', { name: uploadTarget.name }),
                            )
                          )
                            audioUploadInputRef.current?.click();
                        }}
                      >
                        <ActionLabel
                          active={uploading === 'audio'}
                          label={t('bookshelf.uploadAudio')}
                          alternate={t('bookshelf.uploading')}
                        />
                      </button>
                    </>
                  )}
                  <input
                    ref={uploadInputRef}
                    className="sr-only"
                    type="file"
                    tabIndex={-1}
                    aria-hidden="true"
                    accept=".epub,.txt,.pdf,.mobi,.azw3,application/epub+zip,text/plain,application/pdf,application/x-mobipocket-ebook,application/vnd.amazon.ebook"
                    onChange={(event) => {
                      const file = event.currentTarget.files?.[0];
                      event.currentTarget.value = '';
                      if (file) void uploadBookFiles([file], 'ebook');
                    }}
                  />
                  <button
                    type="button"
                    className="bookshelf-upload-btn tonal"
                    disabled={pending || !uploadTarget}
                    onClick={async () => {
                      if (
                        uploadTarget &&
                        (await confirmAction(
                          t(
                            requiresConfirmation ? 'sharing.uploadReview' : 'sharing.uploadDirect',
                            {
                              name: uploadTarget.name,
                            },
                          ),
                        ))
                      )
                        uploadInputRef.current?.click();
                    }}
                  >
                    <ActionLabel
                      active={uploading === 'ebook'}
                      label={t('bookshelf.upload')}
                      alternate={t('bookshelf.uploading')}
                    />
                  </button>
                </>
              )}
            </ControlRow>
          }
        />
      )}
      {!selected && spaceBack}
      {selected && (
        <div className="book-detail-topbar">
          <button
            type="button"
            onClick={() => {
              if (window.history.state?.workspaceDetail) window.history.back();
              else changeBook(null);
            }}
          >
            {bookBackLabel(t, seriesNameFilter ? 'bookshelf.backToSeries' : 'bookshelf.back')}
          </button>
        </div>
      )}
      {error && !showBookEdit && (
        <p role="alert" className="bookshelf-banner bookshelf-banner-error">
          <span>{error}</span>
          <ControlRow as="span" className="bookshelf-banner-actions">
            <button
              type="button"
              onClick={() => {
                if (readingBookId() || new URLSearchParams(location.search).has('book'))
                  retryRoute((value) => value + 1);
                refresh((value) => value + 1);
              }}
            >
              {t('bookshelf.retry')}
            </button>
            <button type="button" onClick={() => setError('')}>
              {t('common.close')}
            </button>
          </ControlRow>
        </p>
      )}
      {!selected && loadedLibraries && !uploadTargets.length && (
        <p id="book-upload-unavailable" className="bookshelf-banner bookshelf-banner-notice">
          {t('sharing.noTargets')}
        </p>
      )}
      {!selected && pendingCount > 0 && onOpenBookIntake && (
        <p className="bookshelf-banner bookshelf-banner-notice">
          <span className="tnum">{t('organizeIntake.bookNotice', { count: pendingCount })}</span>
          <button type="button" onClick={() => onOpenBookIntake(selection?.id)}>
            {t('organizeIntake.review')}
          </button>
        </p>
      )}
      {staleNotice && (
        <p role="status" className="bookshelf-banner bookshelf-banner-notice">
          <span>{staleNotice}</span>
          <button type="button" onClick={() => setStaleNotice('')}>
            {t('common.close')}
          </button>
        </p>
      )}
      {selected ? (
        <div className="book-detail">
          <DetailHeroShell
            className="book-detail-hero"
            artworkId={selected.id}
            cover={
              <BookCoverCard
                className="book-detail-cover"
                entityId={selected.id}
                audiobook={selected.has_audiobook}
                src={selected.has_cover ? `/api/v1/books/${selected.id}/cover` : undefined}
              />
            }
          >
            <div className="book-detail-main">
              <h1>{selected.title}</h1>
              {!!selected.authors?.length && (
                <p className="book-detail-meta">
                  {t('bookshelf.credit', {
                    role: t('bookshelf.field.authors'),
                    names: selected.authors.join(' · '),
                  })}
                </p>
              )}
              {!!selected.narrators?.length && (
                <p className="book-detail-meta">
                  {t('bookshelf.credit', {
                    role: t('bookshelf.field.narrators'),
                    names: selected.narrators.join(' · '),
                  })}
                </p>
              )}
              {selectedMeta && <p className="book-detail-meta">{selectedMeta}</p>}
              <ControlRow
                as="nav"
                className="book-detail-actions"
                aria-label={t('bookshelf.title')}
              >
                {listeningPrimary ? [listenAction, readAction] : [readAction, listenAction]}
                {isPdf && (
                  <PdfContents
                    bookId={selected.id}
                    page={readingProgress?.spine_index}
                    onSelect={(index) => enterReading(selected, index)}
                  />
                )}
                {onAsk && (
                  <button
                    type="button"
                    onClick={() =>
                      onAsk({
                        kind: 'book',
                        title: selected.title,
                        by: selected.authors?.join(' / '),
                        ebookId: selected.has_ebook ? selected.id : undefined,
                        chapterTitles: ebookChapters
                          ? Object.fromEntries(ebookChapters.map((c) => [c.spine_index, c.title]))
                          : undefined,
                      })
                    }
                  >
                    {t('companion.ask')}
                  </button>
                )}
                {selected.has_ebook && (
                  <a
                    className="book-action-link"
                    href={`/api/v1/books/${selected.id}/ebook/download`}
                  >
                    {t('bookshelf.download')}
                  </a>
                )}
                <ControlRow size="lg" className="book-detail-tools">
                  {canEdit && (
                    <button
                      type="button"
                      aria-haspopup="dialog"
                      disabled={pending || bookPending}
                      onClick={(event) => {
                        event.currentTarget.focus({ preventScroll: true });
                        void openBookEdit(selected);
                      }}
                    >
                      {t('bookshelf.editBook')}
                    </button>
                  )}
                  {canEdit && (
                    <BookCurationAction
                      key={selected.id}
                      bookId={selected.id}
                      onApplied={() => curationApplied(selected)}
                      onConnections={onConnections}
                    />
                  )}
                  {bookActions(selected, 'detail')}
                </ControlRow>
              </ControlRow>
              {(readingProgress || listeningProgress) && (
                <ul className="book-carrier-progress">
                  {readingProgress && (
                    <li>
                      {t('bookshelf.readingSummary', {
                        chapter: isPdf
                          ? t('pdf.page', { number: readingProgress.spine_index + 1 })
                          : readingProgress.chapter_title || t('bookshelf.ebook'),
                        percent: Math.round(readingProgress.overall_ratio * 100),
                      })}
                    </li>
                  )}
                  {listeningProgress && (
                    <li>
                      {t('bookshelf.listeningSummary', {
                        chapter: listeningProgress.chapter_title || t('bookshelf.audiobook'),
                        percent: Math.round(
                          (total ? elapsed / total : listeningProgress.overall_ratio) * 100,
                        ),
                      })}
                    </li>
                  )}
                </ul>
              )}
              {selected.has_audiobook && total > 0 && (
                <div className="book-total-progress tnum">
                  <span>
                    {t('bookshelf.bookProgress')}
                    <span>
                      {time(elapsed / 1000)} / {time(total / 1000)}
                    </span>
                  </span>
                  <Progress
                    label={t('bookshelf.bookProgress')}
                    max={total}
                    value={elapsed}
                    aria-valuetext={t('playerPage.progressTimeAria', {
                      elapsed: time(elapsed / 1000),
                      total: time(total / 1000),
                    })}
                  />
                </div>
              )}
              {audioReturn?.bookId === selected.id && isSelectedAudioLoaded && (
                <BookJumpNotice
                  chapter={audioReturn.destination}
                  previousTitle={audioChapters?.[audioReturn.index]?.title}
                  alignment
                  onReturn={() => {
                    audioSession.open(selected, false, audioReturn.index, {
                      position: audioReturn.position,
                    });
                    setAudioReturn(null);
                  }}
                  onDismiss={() => setAudioReturn(null)}
                />
              )}
              {audioMatch && (
                <BookAlignmentNotice
                  source="reading"
                  method={audioMatch.method}
                  progress={readingProgress}
                  onAlign={alignAudio}
                  onDismiss={() => playBook(selected)}
                  dismissLabel={t('bookshelf.keepListeningPosition')}
                  disabled={!alignableChapters.length}
                />
              )}
            </div>
          </DetailHeroShell>
          {renderQuick?.(selected)}
          {canManage && selectedLibrary?.storage_backend !== 'gdrive' && (
            <BookIntakeQueue
              key={selected.id}
              updateKey={String(curationRevision)}
              libraryId={selected.library_id}
              detail={{ id: selected.id, hasEbook: selected.has_ebook }}
              onResolved={() => refreshDetail(selected.id)}
            />
          )}
          {(selected.description || seriesName || hasMoreMetadata) && (
            <div className="book-detail-information">
              {seriesName && (
                <details>
                  <summary className="tnum">
                    {seriesName}
                    {selected.series_index != null &&
                      ` · ${t('bookshelf.seriesVolume', { index: selected.series_index })}`}
                  </summary>
                  {seriesError ? (
                    <p role="alert">{seriesError}</p>
                  ) : seriesBooks === null ? (
                    <LoadingPlaceholder as="p" role="status">
                      {t('bookshelf.loading')}
                    </LoadingPlaceholder>
                  ) : (
                    <ul className="book-series-list">
                      {seriesBooks.map((item) => (
                        <li key={item.id}>
                          <button
                            type="button"
                            disabled={item.id === selected.id}
                            onClick={() => changeBook(item)}
                          >
                            {item.title}
                            {item.series_index != null &&
                              ` · ${t('bookshelf.seriesVolume', { index: item.series_index })}`}
                          </button>
                        </li>
                      ))}
                    </ul>
                  )}
                </details>
              )}
              {selected.description && (
                <details>
                  <summary>{t('bookshelf.field.description')}</summary>
                  <p className="book-description">{selected.description}</p>
                </details>
              )}
              {hasMoreMetadata && !showBookEdit && (
                <details>
                  <summary>{t('bookshelf.moreMetadata')}</summary>
                  <dl className="book-detail-secondary">
                    {secondaryMetadata.map((field) => (
                      <div key={field}>
                        <dt>{t(`bookshelf.field.${field}`)}</dt>
                        <dd>{metadataText(selected, field)}</dd>
                      </div>
                    ))}
                    {selected.ebook_summary && !isPdf && (
                      <div>
                        <dt>{t('bookshelf.ebook')}</dt>
                        <dd>
                          {selected.ebook_summary.format.toUpperCase()} ·{' '}
                          {t('bookshelf.characterCount', {
                            count: selected.ebook_summary.total_chars,
                          })}
                        </dd>
                      </div>
                    )}
                    {selected.audiobook_summary && (
                      <div>
                        <dt>{t('bookshelf.audiobook')}</dt>
                        <dd>
                          {selected.audiobook_summary.codec_summary?.toUpperCase()} ·{' '}
                          {time(selected.audiobook_summary.total_duration_ms / 1000)}
                        </dd>
                      </div>
                    )}
                  </dl>
                </details>
              )}
            </div>
          )}
          {showBookEdit && canEdit && (
            <BookEditDialog
              onClose={closeBookEdit}
              pending={pending}
              saveDisabled={
                !bookRecovery ? pending || bookPending || !dirtyBookFields.length : undefined
              }
              error={bookEditError || error}
            >
              {bookEditBase?.id === selected.id && (
                <BookMetadataForm
                  book={bookEditBase}
                  pending={pending || bookPending}
                  draft={bookDraft}
                  setDraft={setBookDraft}
                  onSave={(changes) => void saveBookMetadata(bookEditBase, changes)}
                  recovery={
                    bookRecovery && (
                      <RecoveryPanel busy={pending || bookPending} onCheck={checkBookAgain}>
                        {bookConflict && (
                          <>
                            <FieldChoices
                              busy={pending || bookPending}
                              groups={bookConflict.groups}
                              label={(key) => t(`bookshelf.field.${key}`)}
                              mine={(key) =>
                                Object.hasOwn(bookIntent, key)
                                  ? bookIntent[key]
                                  : bookConflict.base[key as MetadataField]
                              }
                              server={(key) => bookConflict.latest[key as MetadataField]}
                              choices={bookChoices}
                              onChoice={(key, choice) =>
                                setBookChoices({ ...bookChoices, [key]: choice })
                              }
                            />
                            <ControlRow size="lg" className="edit-recovery-actions">
                              <button
                                type="button"
                                className="primary"
                                disabled={
                                  pending ||
                                  bookPending ||
                                  bookConflict.groups.some((group) => !bookChoices[group[0]])
                                }
                                onClick={() => {
                                  const serverFields = bookConflict.groups
                                    .filter((group) => bookChoices[group[0]] === 'server')
                                    .flat();
                                  const mine = Object.fromEntries(
                                    Object.entries(bookIntent).filter(
                                      ([key]) => !serverFields.includes(key),
                                    ),
                                  );
                                  for (const group of bookConflict.groups.filter(
                                    (group) => group.length > 1 && bookChoices[group[0]] === 'mine',
                                  )) {
                                    for (const key of group) {
                                      if (!Object.hasOwn(mine, key))
                                        mine[key] = bookConflict.base[key as MetadataField] ?? null;
                                    }
                                  }
                                  void saveBookMetadata(
                                    bookConflict.latest,
                                    mine,
                                    false,
                                    bookConflict.candidate,
                                  );
                                }}
                              >
                                {t('editRecovery.save')}
                              </button>
                              <button
                                type="button"
                                disabled={pending || bookPending}
                                onClick={async () => {
                                  if (!(await confirmAction(t('common.discardUnsavedChanges'))))
                                    return;
                                  setSelected(bookConflict.latest);
                                  if (bookConflict.candidate) {
                                    advanceCandidateBase(bookEditBase, bookConflict.latest, {}, {});
                                  } else {
                                    resetBookEdit(bookConflict.latest, true);
                                  }
                                }}
                              >
                                {t('editRecovery.discard')}
                              </button>
                            </ControlRow>
                          </>
                        )}
                      </RecoveryPanel>
                    )
                  }
                />
              )}
              <section className="book-edit-row book-edit-row-stack">
                <h3>{t('bookshelf.metadataSearch')}</h3>
                <ControlRow className="book-edit-row-controls">
                  <div
                    className="source-checkbox-group"
                    role="group"
                    aria-label={t('bookshelf.metadataSearch')}
                  >
                    <div className="source-checkbox-list">
                      {enabledSources.map((source) => (
                        <label className="check-label" key={source.id}>
                          <input
                            type="checkbox"
                            checked={checkedSources.includes(source.id)}
                            onChange={(event) =>
                              setCheckedSources((prev) =>
                                event.target.checked
                                  ? [...prev, source.id]
                                  : prev.filter((item) => item !== source.id),
                              )
                            }
                          />
                          {source.name}
                        </label>
                      ))}
                    </div>
                  </div>
                  <button
                    type="button"
                    disabled={pending || bookPending || !checkedSources.length}
                    onClick={async () => {
                      const session = bookEditSession.current;
                      if (!session) return;
                      setBookPending(true);
                      setBookEditError('');
                      try {
                        const selectedIds = enabledSources
                          .map((item) => item.id)
                          .filter((id) => checkedSources.includes(id));
                        const query = (
                          bookDraft.title ??
                          bookEditBase?.title ??
                          selected.title
                        ).trim();
                        const qs = new URLSearchParams({
                          sources: selectedIds.join(','),
                          ...(query ? { q: query } : {}),
                        });
                        const result = await api<{ items: Candidate[] }>(
                          `/books/${session.id}/metadata/search?${qs.toString()}`,
                          { signal: session.controller.signal },
                        );
                        if (bookEditSession.current === session) setCandidates(result.items);
                      } catch (reason) {
                        if (bookEditSession.current === session)
                          setBookEditError((reason as Error).message);
                      } finally {
                        if (bookEditSession.current === session) setBookPending(false);
                      }
                    }}
                  >
                    {t('bookshelf.search')}
                  </button>
                </ControlRow>
                {candidates?.length === 0 && <p role="status">{t('bookshelf.metadataEmpty')}</p>}
                {!!candidates?.length && (
                  <ul className="bookshelf-grid book-candidate-grid">
                    {candidates.map((candidate) => (
                      <li key={candidate.provider + candidate.external_id + candidate.fields.title}>
                        <button
                          type="button"
                          disabled={pending || bookPending || !!bookRecovery || !bookEditBase}
                          onClick={async () => {
                            if (!bookEditBase) return;
                            if (
                              dirtyBookFields.some((key) => Object.hasOwn(candidate.fields, key)) &&
                              !(await confirmAction(t('editRecovery.replaceCandidateFields')))
                            )
                              return;
                            void saveBookMetadata(bookEditBase, candidate.fields, true, true);
                          }}
                        >
                          <div className="bookshelf-card-body">
                            <strong>{candidate.fields.title}</strong>
                            <span className="bookshelf-card-authors">
                              {[
                                candidate.fields.authors?.join(', '),
                                candidate.provider_name || candidate.provider,
                              ]
                                .filter(Boolean)
                                .join(' · ')}
                            </span>
                          </div>
                        </button>
                      </li>
                    ))}
                  </ul>
                )}
              </section>
              <section className="book-edit-row book-edit-row-stack">
                <h3>{t('bookshelf.editFiles')}</h3>
                <div className="book-edit-row">
                  <span className="book-edit-label">{t('bookshelf.cover')}</span>
                  <input
                    ref={coverInputRef}
                    className="sr-only"
                    type="file"
                    tabIndex={-1}
                    aria-hidden="true"
                    accept="image/jpeg,image/png,image/webp"
                    onChange={(event) => {
                      const file = event.currentTarget.files?.[0];
                      event.currentTarget.value = '';
                      if (file) void uploadCoverFile(file, selected);
                    }}
                  />
                  <ControlRow className="book-edit-row-actions">
                    <button
                      type="button"
                      disabled={pending}
                      onClick={() => coverInputRef.current?.click()}
                    >
                      {t('bookshelf.changeCover')}
                    </button>
                  </ControlRow>
                </div>
                {attachBlocked && !selected.has_ebook && (
                  <p className="muted">{t('organizeIntake.attachUnavailable')}</p>
                )}
                {!attachBlocked && !selected.has_ebook && (
                  <div className="book-edit-row">
                    <span className="book-edit-label">{t('bookshelf.ebook')}</span>
                    <input
                      ref={attachEbookInputRef}
                      className="sr-only"
                      type="file"
                      tabIndex={-1}
                      aria-hidden="true"
                      accept=".epub,.txt,.pdf,.mobi,.azw3,application/epub+zip,text/plain,application/pdf,application/x-mobipocket-ebook,application/vnd.amazon.ebook"
                      onChange={(event) => {
                        const file = event.currentTarget.files?.[0];
                        event.currentTarget.value = '';
                        if (file) void uploadBookFiles([file], 'ebook', selected);
                      }}
                    />
                    <ControlRow className="book-edit-row-actions">
                      <button
                        type="button"
                        disabled={pending}
                        onClick={() => attachEbookInputRef.current?.click()}
                      >
                        <ActionLabel
                          active={uploading === 'ebook'}
                          label={t('bookshelf.upload')}
                          alternate={t('bookshelf.uploading')}
                        />
                      </button>
                    </ControlRow>
                  </div>
                )}
                {canManage &&
                  ((selected.has_ebook && selected.has_audiobook) || pairableBooks.length > 0) && (
                    <div className="book-edit-row">
                      {selected.has_ebook && selected.has_audiobook ? (
                        <>
                          <span className="book-edit-label">
                            {t('bookshelf.carrierActionsLabel')}
                          </span>
                          <ControlRow className="book-edit-row-actions book-edit-carrier-actions">
                            <button
                              type="button"
                              disabled={pending}
                              onClick={() =>
                                void write(async () => {
                                  await api(`/books/${selected.id}/split`, {
                                    method: 'POST',
                                    body: JSON.stringify({ carrier: 'audiobook' }),
                                  });
                                  setSelected(await api<Book>(`/books/${selected.id}`));
                                })
                              }
                            >
                              {t('bookshelf.splitFormats')}
                            </button>
                            <button
                              type="button"
                              className="danger-text"
                              disabled={pending}
                              onClick={() => removeCarrier(selected, 'ebook')}
                            >
                              {t('bookshelf.removeEbook')}
                            </button>
                            <button
                              type="button"
                              className="danger-text"
                              disabled={pending}
                              onClick={() => removeCarrier(selected, 'audiobook')}
                            >
                              {t('bookshelf.removeAudiobook')}
                            </button>
                          </ControlRow>
                        </>
                      ) : (
                        <>
                          <span className="book-edit-label">{t('bookshelf.carrierPairLabel')}</span>
                          <form
                            className="book-edit-inline-form"
                            onSubmit={(event) => {
                              event.preventDefault();
                              const other = new FormData(event.currentTarget).get('book');
                              void write(async () => {
                                await api(`/books/${selected.id}/pair`, {
                                  method: 'POST',
                                  body: JSON.stringify({ other_book_id: other }),
                                });
                                setSelected(await api<Book>(`/books/${selected.id}`));
                              });
                            }}
                          >
                            <Select
                              name="book"
                              required
                              aria-label={t('bookshelf.carrierPairLabel')}
                              defaultValue=""
                              items={[
                                {
                                  value: '',
                                  label: t(
                                    selected.has_audiobook
                                      ? 'bookshelf.selectEbookToMerge'
                                      : 'bookshelf.selectAudiobookToMerge',
                                  ),
                                },
                                ...pairableBooks.map((book, index) => {
                                  const label = pairLabels[index];
                                  return {
                                    value: book.id,
                                    label:
                                      pairLabels.indexOf(label) === pairLabels.lastIndexOf(label)
                                        ? label
                                        : `${label} · #${book.id.slice(-6)}`,
                                  };
                                }),
                              ]}
                            />
                            <button type="submit" disabled={pending}>
                              {t('bookshelf.pairAction')}
                            </button>
                          </form>
                        </>
                      )}
                    </div>
                  )}
              </section>
            </BookEditDialog>
          )}
          {editingChapters && audioManifest && canEdit && (
            <BookChaptersEditor
              key={selected.id}
              bookId={selected.id}
              manifest={audioManifest}
              canManage={canManage}
              local={selectedLibrary?.storage_backend !== 'gdrive'}
              onClose={() => setEditingChapters(false)}
              onPreview={(index) => audioSession.open(selected, true, index)}
              onSave={(manifest, structural) => {
                setAudioManifest(manifest);
                audioSession.refreshChapters(selected.id, manifest, structural);
                if (structural) refreshDetail(selected.id);
              }}
            />
          )}
          {(selected.has_audiobook || (selected.has_ebook && !isPdf)) && (
            <section className="book-chapters-section">
              <div className="book-chapters-header">
                {!isPdf && selected.has_ebook && selected.has_audiobook ? (
                  <Tabs
                    label={t('bookshelf.chapters')}
                    value={chapterTab}
                    onValueChange={setChapterTab}
                    items={[
                      {
                        value: 'audio',
                        label: t('bookshelf.audioChapters', {
                          count: displayedAudioChapters?.length ?? 0,
                        }),
                      },
                      {
                        value: 'ebook',
                        label: t('bookshelf.ebookContents', { count: ebookToc?.length ?? 0 }),
                      },
                    ]}
                  />
                ) : (
                  <>
                    <h2>
                      {t(selected.has_audiobook ? 'bookshelf.chapters' : 'bookshelf.contents')}
                    </h2>
                    <span className="muted tnum">
                      {t('bookshelf.chapterCount', {
                        count: (showAudioChapters ? displayedAudioChapters : ebookToc)?.length ?? 0,
                      })}
                    </span>
                  </>
                )}
                {showAudioChapters && audioManifest && (
                  <ControlRow size="lg" className="book-chapter-tools">
                    <span className="muted tnum">
                      {t('bookshelf.timeRemaining', {
                        time: time(remaining / 1000),
                      })}
                    </span>
                    {canEdit && (
                      <button type="button" onClick={() => setEditingChapters(true)}>
                        {t('bookshelf.manageChapters')}
                      </button>
                    )}
                  </ControlRow>
                )}
              </div>
              {showAudioChapters ? (
                audioError ? (
                  <ControlRow size="lg" className="book-chapter-tools">
                    <p role="alert">{t('bookshelf.audioListLoadFailed')}</p>
                    <button type="button" onClick={() => setAudioAttempt((attempt) => attempt + 1)}>
                      {t('bookshelf.retry')}
                    </button>
                  </ControlRow>
                ) : displayedAudioChapters === null ? (
                  <LoadingPlaceholder as="p" role="status" className="muted">
                    {t('bookshelf.loading')}
                  </LoadingPlaceholder>
                ) : displayedAudioChapters.length === 0 ? (
                  <p role="status" className="muted">
                    {t('bookshelf.empty')}
                  </p>
                ) : (
                  <AudioChapterList
                    key={selected.id}
                    chapters={displayedAudioChapters}
                    bookId={selected.id}
                    positionMs={listeningProgress?.chapter_position_ms}
                    currentIndex={
                      listeningProgress?.completed ? undefined : listeningProgress?.chapter_index
                    }
                    playing={isSelectedPlaying}
                    onChoose={(index, position) =>
                      audioSession.open(selected, true, index, position ? { position } : undefined)
                    }
                  />
                )
              ) : ebookChapters === null ? (
                <LoadingPlaceholder as="p" role="status" className="muted">
                  {t('bookshelf.loading')}
                </LoadingPlaceholder>
              ) : ebookChapters.length === 0 ? (
                <p role="status" className="muted">
                  {t('bookshelf.empty')}
                </p>
              ) : (
                <ol className="book-detail-chapter-list">
                  {ebookToc?.map((chapter) => {
                    const active =
                      !readingProgress?.completed &&
                      readingProgress?.spine_index === chapter.spine_index;
                    return (
                      <li
                        key={chapter.spine_index}
                        className={`book-detail-chapter-row ${active ? 'is-active' : ''}`}
                      >
                        <button
                          type="button"
                          className="book-detail-chapter-play"
                          data-level={chapter.level}
                          aria-current={active || undefined}
                          onClick={() =>
                            enterReading(
                              selected,
                              active ? null : (chapter.target_spine_index ?? chapter.spine_index),
                            )
                          }
                        >
                          <span className="book-detail-chapter-title">{chapter.title}</span>
                          {!chapter.is_group && chapter.block_count !== 0 && (
                            <ReadingStatus
                              visits={readingVisits}
                              index={chapter.spine_index}
                              active={active}
                            />
                          )}
                          {chapter.is_group && (
                            <span aria-hidden="true" className="muted">
                              ↳
                            </span>
                          )}
                        </button>
                      </li>
                    );
                  })}
                </ol>
              )}
            </section>
          )}
        </div>
      ) : (
        <>
          {seriesNameFilter && (
            <div className="bookshelf-series-heading">
              <button type="button" onClick={() => openSeries('')}>
                <Icon name="back" />
                {t('bookshelf.back')}
              </button>
              {!loading && !error && (
                <span className="tnum muted">
                  {t('bookshelf.seriesCount', { count: activeSeries?.book_count ?? seriesTotal })}
                </span>
              )}
            </div>
          )}
          {loading ||
          books?.length ||
          filter ||
          debouncedFilter ||
          seriesNameFilter ||
          format !== 'all' ||
          status !== 'all' ||
          searchMode === 'notes' ? (
            <ControlStrip
              className="bookshelf-filter-bar"
              filters={
                <>
                  {libraryFilter}
                  {searchMode === 'books' && (
                    <>
                      <FilterPill
                        aria-label={t('bookshelf.sortLabel')}
                        value={sort}
                        disabled={pending}
                        onValueChange={(selectedValue) => {
                          clearBookSelection();
                          setSort(selectedValue as 'default' | 'title');
                        }}
                        items={[
                          { value: 'default', label: t('bookshelf.sortDefault') },
                          { value: 'title', label: t('bookshelf.sortTitle') },
                        ]}
                      />
                      <FilterPill
                        aria-label={t('bookshelf.format')}
                        value={format}
                        disabled={pending}
                        onValueChange={(selectedValue) => {
                          clearBookSelection();
                          setFormat(selectedValue);
                        }}
                        items={[
                          { value: 'all', label: t('bookshelf.allFormats') },
                          { value: 'ebook', label: t('bookshelf.ebook') },
                          { value: 'audio', label: t('bookshelf.audiobook') },
                        ]}
                      />
                      <FilterPill
                        aria-label={t('bookshelf.status')}
                        value={status}
                        disabled={pending}
                        onValueChange={(selectedValue) => {
                          clearBookSelection();
                          setStatus(selectedValue);
                        }}
                        items={[
                          { value: 'all', label: t('bookshelf.allStatuses') },
                          { value: 'unread', label: t('bookshelf.unread') },
                          { value: 'in_progress', label: t('bookshelf.inProgress') },
                          { value: 'finished', label: t('bookshelf.finished') },
                        ]}
                      />
                      <FilterPill
                        className="bookshelf-series-filter"
                        aria-label={t('bookshelf.allSeries')}
                        value={seriesNameFilter}
                        disabled={pending || (!seriesOptions && !seriesNameFilter)}
                        onValueChange={openSeries}
                        items={[
                          { value: '', label: t('bookshelf.allSeries') },
                          ...(seriesNameFilter && !activeSeries
                            ? [{ value: seriesNameFilter, label: seriesNameFilter }]
                            : []),
                          ...(seriesOptions?.map((series) => ({
                            value: series.series_name,
                            label: t('bookshelf.seriesOption', {
                              name: series.series_name,
                              count: series.book_count,
                            }),
                          })) ?? []),
                        ]}
                      />
                      <ControlRow
                        className="bookshelf-view-toggle"
                        role="group"
                        aria-label={t('bookshelf.shelfView')}
                      >
                        <button
                          type="button"
                          aria-pressed={groupBySeries}
                          disabled={pending || Boolean(seriesNameFilter) || selecting}
                          onClick={() => setShelfView('series')}
                        >
                          {t('bookshelf.groupBySeries')}
                        </button>
                        <button
                          type="button"
                          aria-pressed={!groupBySeries}
                          disabled={pending || Boolean(seriesNameFilter) || selecting}
                          onClick={() => setShelfView('flat')}
                        >
                          {t('bookshelf.flatView')}
                        </button>
                      </ControlRow>
                      {(Boolean(books?.length) || selecting) && (
                        <button
                          type="button"
                          className="bookshelf-batch-toggle"
                          disabled={pending}
                          onClick={() => {
                            setSelecting(!selecting);
                            clearBookSelection();
                            setOpenActions(null);
                          }}
                        >
                          {t(selecting ? 'bookshelf.batch.done' : 'bookshelf.batch.manage')}
                        </button>
                      )}
                    </>
                  )}
                </>
              }
            >
              <SegmentedControl
                label={t('pdf.search')}
                value={searchMode}
                onValueChange={setSearchMode}
                items={[
                  { value: 'books', label: t('pdf.modeBooks') },
                  { value: 'notes', label: t('pdf.modeNotes') },
                ]}
              />
            </ControlStrip>
          ) : (
            libraryFilter
          )}
          {seriesOptionsError && (
            <div className="bookshelf-series-heading" role="alert">
              <span>{t('bookshelf.seriesLoadError', { error: seriesOptionsError })}</span>
              <button type="button" onClick={() => refresh((value) => value + 1)}>
                {t('bookshelf.retry')}
              </button>
            </div>
          )}
          {selecting && !loading && visible.length > 0 && (
            <div className="bookshelf-batch-bar">
              <ControlRow className="book-batch-controls">
                <span className="tnum" role="status">
                  {t('bookshelf.batch.selected', { count: checkedBooks.size })}
                </span>
                <button
                  type="button"
                  disabled={pending || checkedBooks.size === visible.length}
                  onClick={() => setCheckedBooks(new Set(visible.map((book) => book.id)))}
                >
                  {t('bookshelf.batch.selectCurrent')}
                </button>
                <button
                  type="button"
                  disabled={pending || !checkedBooks.size}
                  onClick={clearBookSelection}
                >
                  {t('bookshelf.batch.clear')}
                </button>
              </ControlRow>
              <ControlRow className="bookshelf-batch-actions">
                <ControlRow className="book-batch-controls">
                  {!oneTarget && <span role="status">{t('sharing.oneTarget')}</span>}
                  {batchEdit && enabledConnections.length > 0 && (
                    <button
                      type="button"
                      disabled={pending || !checked.length || curationBatch.running}
                      onClick={() => {
                        curationBatch.clear();
                        setBatchCurationOpen(true);
                      }}
                    >
                      {t('bookCurationBatch.title')}
                    </button>
                  )}
                  {batchEdit && (
                    <button
                      type="button"
                      disabled={pending || !checkedBooks.size}
                      onClick={() => {
                        setBatchError('');
                        setBatchEditing(true);
                      }}
                    >
                      {t('bookshelf.batch.metadata')}
                    </button>
                  )}
                  <button
                    type="button"
                    disabled={pending || !checkedBooks.size}
                    onClick={() => runBatch('mark_complete')}
                  >
                    {t('bookshelf.batch.mark_complete')}
                  </button>
                  <button
                    type="button"
                    disabled={pending || !checkedBooks.size}
                    onClick={() => runBatch('clear_progress')}
                  >
                    {t('bookshelf.batch.clear_progress')}
                  </button>
                </ControlRow>
                {batchManage && (
                  <ControlRow className="book-batch-controls">
                    <button
                      type="button"
                      disabled={pending || !checkedBooks.size}
                      onClick={() => runBatch('rescan')}
                    >
                      {t('bookshelf.rescanBook')}
                    </button>
                    {(['removeEbook', 'removeAudiobook', 'delete'] as const)
                      .filter(
                        (action) => action !== 'delete' || checked.every((book) => book.can_delete),
                      )
                      .map((action) => (
                        <button
                          type="button"
                          className="danger"
                          key={action}
                          disabled={pending || !checkedBooks.size}
                          onClick={() => runBatch(action)}
                        >
                          {t(`bookshelf.batch.${action}`)}
                        </button>
                      ))}
                  </ControlRow>
                )}
              </ControlRow>
            </div>
          )}
          {batchCurationOpen ? (
            <BookCurationBatchDialog
              books={checked}
              connections={enabledConnections}
              batch={curationBatch}
              onOpenDrafts={onOpenDrafts}
              onClose={() => setBatchCurationOpen(false)}
            />
          ) : (
            (curationBatch.running || curationBatch.job || curationBatch.error) && (
              <div className="bookshelf-banner">
                <BookCurationBatchStatus batch={curationBatch} onOpenDrafts={onOpenDrafts} />
                <small className="muted">{t('bookCurationBatch.refresh')}</small>
                {!curationBatch.running && (
                  <button type="button" onClick={curationBatch.clear}>
                    {t('common.close')}
                  </button>
                )}
              </div>
            )
          )}
          {batchEditing && (
            <BookBatchDialog
              count={checkedBooks.size}
              busy={pending}
              error={batchError}
              onClose={closeBatchDialog}
              onSave={(metadata) => runBatch('metadata', metadata)}
            />
          )}
          {searchMode === 'notes' && noteSettings.value && (
            <label className="management-checkbox">
              <Switch
                size="sm"
                aria-label={t('bookSemantic.consent')}
                checked={!!noteConsent}
                disabled={pending || noteSettings.loading}
                onCheckedChange={(allow) =>
                  void write(async () => {
                    const next = await api<NonNullable<typeof noteSettings.value>>(
                      '/books/note-settings',
                      {
                        method: 'PUT',
                        body: JSON.stringify({
                          ...noteSettings.value,
                          allow_worker_note_processing: allow,
                        }),
                      },
                    );
                    noteSettings.setValue(next);
                  })
                }
              />
              {t('bookSemantic.consent')}
            </label>
          )}
          {searchMode === 'notes' && noteResults && filter === debouncedFilter && (
            <BookSearchStatus available={noteResults.semantic_available} />
          )}
          {searchMode === 'notes' ? (
            noteSearching || filter !== debouncedFilter ? (
              <LoadingPlaceholder as="p" role="status" className="muted">
                {t('bookshelf.loading')}
              </LoadingPlaceholder>
            ) : noteSearchError ? (
              <p role="alert" className="workspace-empty">
                {t('pdf.noteSearchError')}
              </p>
            ) : !debouncedFilter.trim() ? (
              <p className="workspace-empty">{t('pdf.noteSearchEmpty')}</p>
            ) : !noteResults?.items.length ? (
              <p className="workspace-empty">{t('pdf.noteSearchNoMatches')}</p>
            ) : (
              <ul className="bookshelf-note-search-list">
                {noteResults.items.map((hit) => (
                  <li key={hit.id}>
                    <button
                      type="button"
                      className="bookshelf-note-search-card"
                      onClick={() => {
                        void api<Book>(`/books/${hit.book_id}`).then((book) => {
                          setSelected(book);
                          enterReading(book, hit.page ?? hit.spine_index ?? 0);
                        });
                      }}
                    >
                      <div className="bookshelf-note-search-meta">
                        <strong>{hit.book_title}</strong>
                        <span className="tnum muted">
                          {hit.page != null
                            ? t('pdf.page', { number: hit.page + 1 })
                            : (hit.chapter_title ?? '')}
                        </span>
                        <span className="bookshelf-note-kind">
                          {t(
                            hit.kind === 'pdf_ink'
                              ? 'pdf.noteKindInk'
                              : hit.kind === 'annotation_note'
                                ? 'pdf.noteKindNote'
                                : hit.kind === 'highlight'
                                  ? 'pdf.noteKindHighlight'
                                  : 'pdf.noteKindBookmark',
                          )}
                          {hit.edited ? ` · ${t('pdf.noteEdited')}` : ''}
                          {hit.match_kind === 'semantic' && ' · ' + t('bookSemantic.match')}
                        </span>
                      </div>
                      <p>{hit.excerpt}</p>
                    </button>
                  </li>
                ))}
              </ul>
            )
          ) : loading ? (
            <LoadingPlaceholder className="bookshelf-loading">
              <p role="status" className="muted">
                {t('bookshelf.loading')}
              </p>
              <ul className="bookshelf-grid shelf-volumes" aria-hidden="true">
                {[0, 1, 2, 3, 4, 5].map((skeleton) => (
                  <li key={skeleton} className="bookshelf-skeleton-card" />
                ))}
              </ul>
            </LoadingPlaceholder>
          ) : books?.length ? (
            <>
              <ul className="bookshelf-grid shelf-volumes" data-sparse={sparse || undefined}>
                {books.map((book) =>
                  'entry_kind' in book ? (
                    <li key={`series:${book.series_name}`}>
                      <button
                        type="button"
                        className="bookshelf-series-card"
                        aria-label={`${book.series_name} · ${t('bookshelf.seriesCount', { count: book.book_count })}`}
                        onClick={() => openSeries(book.series_name)}
                      >
                        <BookCoverCard
                          className="bookshelf-card-cover bookshelf-series-stack"
                          entityId={book.cover_book_id || book.series_name}
                          audiobook={book.has_audiobook}
                          src={
                            book.has_cover && book.cover_book_id
                              ? `/api/v1/books/${book.cover_book_id}/cover`
                              : undefined
                          }
                          badge={
                            resume?.series_name === book.series_name ? undefined : (
                              <Icon name="book" />
                            )
                          }
                        />
                        <div className="bookshelf-card-body">
                          <strong>{book.series_name}</strong>
                          <small className="tnum">
                            {t('bookshelf.seriesCount', { count: book.book_count })}
                          </small>
                          {book.authors.length > 0 && (
                            <small>
                              {t('bookshelf.field.authors')} · {book.authors.join(' · ')}
                            </small>
                          )}
                          {book.narrators.length > 0 && (
                            <small>
                              {t('bookshelf.field.narrators')} · {book.narrators.join(' · ')}
                            </small>
                          )}
                          <small>
                            {[
                              book.has_ebook && t('bookshelf.ebook'),
                              book.has_audiobook && t('bookshelf.audiobook'),
                              progressLabel(t, book.progress_status),
                            ]
                              .filter(Boolean)
                              .join(' · ')}
                          </small>
                          {book.sample_titles.length > 0 && (
                            <small>
                              {book.sample_titles.join(
                                i18n.language.startsWith('zh') ? '、' : ', ',
                              )}
                            </small>
                          )}
                        </div>
                      </button>
                      {!selecting && resume?.series_name === book.series_name && (
                        <ControlRow
                          className="bookshelf-card-actions"
                          role="group"
                          aria-label={book.series_name}
                        >
                          <button
                            type="button"
                            className="primary"
                            aria-label={resumeLabel || undefined}
                            title={resumeLabel || undefined}
                            onClick={() => resumeBook(resume, resume.resume_kind!)}
                          >
                            <Icon name={resume.resume_kind === 'reading' ? 'book' : 'play'} />
                            <span>
                              {t(
                                resume.resume_kind === 'reading'
                                  ? 'bookshelf.continueReading'
                                  : 'bookshelf.continueListening',
                              )}
                            </span>
                          </button>
                        </ControlRow>
                      )}
                    </li>
                  ) : (
                    <li key={book.id}>
                      <button
                        type="button"
                        data-book-id={book.id}
                        role={selecting ? 'checkbox' : undefined}
                        aria-checked={selecting ? checkedBooks.has(book.id) : undefined}
                        disabled={selecting && pending}
                        onClick={(event) => {
                          if (selecting) selectBook(book.id, event.shiftKey);
                          else changeBook(book);
                        }}
                      >
                        {selecting && <span className="bookshelf-card-check" aria-hidden="true" />}
                        <BookCoverCard
                          className="bookshelf-card-cover"
                          entityId={book.id}
                          audiobook={book.has_audiobook}
                          src={book.has_cover ? `/api/v1/books/${book.id}/cover` : undefined}
                          progress={
                            book.resume_kind === 'listening'
                              ? book.listening_progress?.overall_ratio
                              : book.reading_progress?.overall_ratio
                          }
                        />
                        <div className="bookshelf-card-body">
                          <strong>{book.title}</strong>
                          {book.subtitle && <span>{book.subtitle}</span>}
                          {!!book.authors?.length && (
                            <span className="bookshelf-card-authors">
                              {book.authors.join(' · ')}
                            </span>
                          )}
                          {sparse && (book.ebook_summary || book.audiobook_summary) && (
                            <span className="shelf-edition tnum">
                              {[
                                book.ebook_summary?.format.toUpperCase(),
                                book.ebook_summary &&
                                  t(
                                    book.ebook_summary.format === 'pdf'
                                      ? 'pdf.pages'
                                      : 'bookshelf.chapterCount',
                                    { count: book.ebook_summary.chapter_count },
                                  ),
                                book.audiobook_summary &&
                                  time(book.audiobook_summary.total_duration_ms / 1000),
                              ]
                                .filter(Boolean)
                                .join(' · ')}
                            </span>
                          )}
                          {book.resume_kind ? (
                            <CardProgress book={book} />
                          ) : (
                            <small>
                              {[
                                book.has_ebook && t('bookshelf.ebook'),
                                book.has_audiobook && t('bookshelf.audiobook'),
                                progressLabel(t, book.progress_status),
                              ]
                                .filter(Boolean)
                                .join(' · ')}
                            </small>
                          )}
                        </div>
                      </button>
                      {!selecting && (book.resume_kind || sparse) && (
                        <ControlRow
                          className="bookshelf-card-actions"
                          role="group"
                          aria-label={book.title}
                        >
                          {(['reading', 'listening'] as const).map((kind) => {
                            const reading = kind === 'reading';
                            const progress = reading
                              ? book.reading_progress
                              : book.listening_progress;
                            if (
                              !progress &&
                              !(sparse && (reading ? book.has_ebook : book.has_audiobook))
                            )
                              return null;
                            const label = reading
                              ? progress?.completed
                                ? t('bookshelf.readAgain')
                                : progress
                                  ? t('bookshelf.continueReading')
                                  : t('bookshelf.read')
                              : progress?.completed
                                ? t('bookshelf.listenAgain')
                                : progress
                                  ? t('bookshelf.continueListening')
                                  : t('bookshelf.listen');
                            return (
                              <button
                                key={kind}
                                type="button"
                                title={label}
                                className={
                                  (book.resume_kind ??
                                    (book.has_ebook ? 'reading' : 'listening')) === kind
                                    ? 'primary'
                                    : undefined
                                }
                                onClick={() => resumeBook(book, kind)}
                              >
                                <Icon name={reading ? 'book' : 'play'} />
                                <span>{label}</span>
                              </button>
                            );
                          })}
                        </ControlRow>
                      )}
                      {!selecting && bookActions(book, 'card')}
                    </li>
                  ),
                )}
              </ul>
              {hasMore && (
                <div className="bookshelf-pagination">
                  <button
                    type="button"
                    disabled={loadingMore || pending}
                    onClick={() => void loadMoreBooks()}
                  >
                    {loadingMore ? t('bookshelf.loadingMore') : t('bookshelf.loadMore')}
                  </button>
                </div>
              )}
              {sort === 'title' && titleIndex && !selecting && (
                <AlphabetRail
                  index={titleIndex}
                  onJump={(offset) => void jumpToTitleOffset(offset)}
                />
              )}
            </>
          ) : (
            !error && (
              <p className="workspace-empty">
                {libraries.length
                  ? t('bookshelf.empty')
                  : t(owner ? 'bookshelf.emptyOwner' : 'bookshelf.noPermission')}
              </p>
            )
          )}
        </>
      )}
    </BrowseShell>
  );
}
