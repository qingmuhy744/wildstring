import { confirmAction } from './ui/confirmation';
import { Feedback, LoadingPlaceholder, toast } from './ui/feedback';
import { ControlRow, Select } from './ui/controls';
import { useTranslation } from 'react-i18next';
import { HelpText } from './desktop-help';
import { hints } from './help-content';
import { Menu, MenuSurface, ModalShell } from './ui/overlays';
import { Icon } from './icons';
import { managementLibrary } from './library-context';
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { api, ApiError, eventId } from './api';
import type { AgentPage } from './agent-api';
import { ReviewCovers, useReviewCovers, type CoverChoice } from './metadata-review-covers';
import { ReviewLyrics, type ReviewLyric } from './metadata-review-lyrics';
import { MetadataRefreshDialog, useRefreshProgress } from './metadata-refresh';
import { errorFeedback, errorText } from './workspace-ui';
import { JobDiagnostics, jobStatus, type ProviderJob } from './provider-diagnostics';
import './metadata-review.css';

type Values = Record<string, unknown>;
type Candidate = {
  id: string;
  metadata_version: number;
  fields: Values;
  provider: string;
  source_url: string | null;
  cover_url: string | null;
  candidate_digest: string;
  fill_fields: string[];
  field_keys: Record<string, string>;
  match: Values & { cover_providers?: string[] };
};
export type ReviewTrack = {
  library_id: string;
  id: string;
  title: string;
  album: string;
  album_id: string;
  album_track_count: number;
  artists: string[];
  metadata_version: number;
  has_cover: boolean;
  current: Values;
  original: Values;
  overrides: Values;
  suggestions: Candidate[];
  lyric_candidate_count: number;
  lyric_file_version: string;
  disc_number: number | null;
  track_number: number | null;
};
type Album = { id: string; title: string; artists: string[]; count: number };
type ReviewPage = AgentPage<ReviewTrack> & {
  album_id: string;
  batch_id?: string | null;
  provider_names: Record<string, string>;
  release_lock?: {
    album_id: string;
    provider: string;
    release_id: string;
    source_url: string;
    version: number;
    snapshot: Values;
  } | null;
};
const reviewPageSize = 100;
const fieldKeys: Record<string, string> = {
  title: 'metadataReview.fieldTitle',
  artists: 'metadataReview.fieldArtists',
  album: 'metadataReview.fieldAlbum',
  album_artists: 'metadataReview.fieldAlbumArtists',
  artist_credit: 'metadataReview.fieldArtistCredit',
  album_artist_credit: 'metadataReview.fieldAlbumArtistCredit',
  track_number: 'metadataReview.fieldTrackNumber',
  disc_number: 'metadataReview.fieldDiscNumber',
  track_total: 'metadataReview.fieldTrackTotal',
  disc_total: 'metadataReview.fieldDiscTotal',
  release_date: 'metadataReview.fieldReleaseDate',
  original_date: 'metadataReview.fieldOriginalDate',
  composers: 'metadataReview.fieldComposers',
  lyricists: 'metadataReview.fieldLyricists',
  arrangers: 'metadataReview.fieldArrangers',
  vocalists: 'metadataReview.fieldVocalists',
  genres: 'metadataReview.fieldGenres',
  tags: 'metadataReview.fieldTags',
  external_ids: 'metadataReview.fieldExternalIds',
  description: 'metadataReview.fieldDescription',
  label: 'metadataReview.fieldLabel',
  catalog_number: 'metadataReview.fieldCatalogNumber',
};
const fieldName = (field: string, t: (key: string) => string) =>
  fieldKeys[field] ? t(fieldKeys[field]) : field;
const display = (v: unknown, t: (key: string) => string): string =>
  v == null || v === ''
    ? t('metadataReview.notSet')
    : Array.isArray(v)
      ? v.join(' / ') || t('metadataReview.notSet')
      : typeof v === 'object'
        ? JSON.stringify(v)
        : String(v);
function QueryHistory({ trackId, initialOpen }: { trackId: string; initialOpen: boolean }) {
  const { t } = useTranslation();
  const [jobs, setJobs] = useState<ProviderJob[]>();
  const [error, setError] = useState('');
  const [open, setOpen] = useState(initialOpen);
  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    setError('');
    void api<{ jobs: ProviderJob[] }>(`/manage/providers/tracks/${encodeURIComponent(trackId)}`, {
      signal: controller.signal,
    })
      .then((value) => {
        if (!controller.signal.aborted) setJobs(value.jobs);
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setError(errorText(reason));
      });
    return () => controller.abort();
  }, [trackId, open]);
  return (
    <details open={open} onToggle={(e) => setOpen(e.currentTarget.open)}>
      <summary>{t('metadataReview.recentQueries')}</summary>
      {error ? (
        <p className="error" role="alert">
          {error}
        </p>
      ) : !jobs ? (
        <LoadingPlaceholder as="p" role="status">
          {t('metadataTasks.loading')}
        </LoadingPlaceholder>
      ) : jobs.length ? (
        jobs.map((job) => (
          <div key={job.id}>
            {t(jobStatus[job.status] || 'providerDiagnostics.reasonUnknownError')}
            <JobDiagnostics job={job} />
          </div>
        ))
      ) : (
        <p>{t('metadataReview.noRecentQueries')}</p>
      )}
    </details>
  );
}

function releaseId(candidate: Candidate): string {
  if (typeof candidate.match.release_id === 'string') return candidate.match.release_id;
  const external = candidate.fields.external_ids;
  return external && typeof external === 'object' && !Array.isArray(external)
    ? typeof (external as Values).release === 'string'
      ? ((external as Values).release as string)
      : ''
    : '';
}

type Choice = { id: string; digest: string; checked: boolean };
type Edits = { fields: Record<string, Choice>; cover?: CoverChoice };
type Decision =
  | { status: 'applied' | 'ignored'; undo_id: string }
  | {
      status: 'conflict';
      conflicts: { track_id: string; error_code: string }[];
    };
type Notice = { text: string; undo?: { id: string; trackId: string; batchId?: string } };
type LoadOptions = {
  query?: string;
  target?: string;
  refresh?: boolean;
  position?: number;
  nextAlbum?: boolean;
};

function albumQuery(id: string) {
  return 'album_id=' + encodeURIComponent(id);
}

function pageQuery(page: ReviewPage, offset = page.offset) {
  const scope = page.batch_id
    ? 'batch_id=' + encodeURIComponent(page.batch_id)
    : page.album_id
      ? albumQuery(page.album_id)
      : 'track_id=' + encodeURIComponent(page.items[0].id);
  return scope + '&offset=' + offset;
}

function fieldRows(track: ReviewTrack, edits?: Edits) {
  const fields = new Map<string, Map<string, Candidate[]>>();
  for (const source of track.suggestions) {
    for (const [field, key] of Object.entries(source.field_keys)) {
      if (!fields.has(field)) fields.set(field, new Map());
      const options = fields.get(field)!;
      if (!options.has(key)) options.set(key, []);
      options.get(key)!.push(source);
    }
  }
  return Array.from(fields, ([field, values]) => {
    const options = [...values.values()];
    const saved = edits?.fields[field];
    const selected = options.find(
      ([source]) => source.id === saved?.id && source.candidate_digest === saved.digest,
    );
    const sources = selected || options[0];
    const fill = sources[0].fill_fields.includes(field);
    return { field, options, sources, fill, checked: selected ? saved!.checked : fill };
  });
}

function acceptedFields(rows: ReturnType<typeof fieldRows>) {
  return rows
    .filter((row) => row.checked)
    .map(({ field, sources: [source] }) => ({
      field,
      suggestion_id: source.id,
      candidate_digest: source.candidate_digest,
    }));
}

export function MetadataReviewDialog({
  trackId: initialTrackId,
  batchId: initialBatchId,
  watchBatch = false,
  onClose,
  onApplied,
}: {
  trackId?: string;
  batchId?: string;
  watchBatch?: boolean;
  onClose: () => void;
  onApplied?: () => void | Promise<void>;
}) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  const workbench = useRef<HTMLElement>(null);
  const reviewPane = useRef<HTMLElement>(null);
  const songList = useRef<HTMLDivElement>(null);
  const [albums, setAlbums] = useState<Album[]>([]);
  const [albumTotal, setAlbumTotal] = useState(0);
  const [filter, setFilter] = useState('');
  const [page, setPage] = useState<ReviewPage>();
  const [active, setActive] = useState('');
  const [edits, setEdits] = useState<Record<string, Edits>>({});
  const [multiple, setMultiple] = useState(false);
  const [selected, setSelected] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<ReactNode>();
  const [failed, setFailed] = useState<LoadOptions>();
  const [denied, setDenied] = useState(false);
  const [notice, setNotice] = useState<Notice>();
  const [refresh, setRefresh] = useState(false);
  const [showDiagnostics, setShowDiagnostics] = useState(false);
  const [conflicts, setConflicts] = useState<string[]>([]);
  const sequence = useRef(0);
  const key = useRef({ signature: '', value: '' });
  const visited = useRef(new Map<string, string>());
  const items = page?.items ?? [];
  const current = items.find((track) => track.id === active);
  const waitingId = watchBatch && !current && !error ? (page?.batch_id ?? undefined) : undefined;
  const { batch: progress, statusError, retryProgress } = useRefreshProgress(waitingId);
  const previews = useReviewCovers(current);
  const draft = multiple ? undefined : edits[active];
  const rows = useMemo(() => (current ? fieldRows(current, draft) : []), [current, draft]);
  const fields = acceptedFields(rows);
  const cover = draft?.cover && previews.covers.get(draft.cover.sha256);
  const selectionCount = fields.length + Number(!!cover);
  const batch = useMemo(
    () =>
      items
        .filter((track) => selected.includes(track.id))
        .map((track) => ({
          track_id: track.id,
          metadata_version: track.metadata_version,
          fields: acceptedFields(fieldRows(track)),
        }))
        .filter((item) => item.fields.length),
    [items, selected],
  );
  const disabled = busy || loading || denied;
  const canAccept =
    !disabled && (multiple ? batch.length > 0 : !!selectionCount && (!draft?.cover || !!cover));
  const filteredAlbums = albums.filter((album) =>
    `${album.title} ${album.artists.join(' ')}`.toLowerCase().includes(filter.trim().toLowerCase()),
  );
  const getProvider = (source: Candidate) =>
    page?.provider_names[source.provider] || source.provider;

  useEffect(() => {
    reviewPane.current?.scrollTo(0, 0);
    songList.current
      ?.querySelector('[aria-current="true"]')
      ?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }, [current?.id, page?.offset]);
  useEffect(() => {
    workbench.current
      ?.querySelector('aside [aria-pressed="true"]')
      ?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }, [page?.album_id]);
  useEffect(() => {
    if (!notice) return;
    const previous = notice.undo;
    const id = toast(<span role="status">{notice.text}</span>, {
      toasterId: 'review',
      id: 'review-decision',
      duration: previous ? 10000 : 5000,
      action: previous ? (
        <button type="button" disabled={disabled} onClick={() => void undo(previous)}>
          <Icon name="undo" />
          {t('metadataReview.undo')}
        </button>
      ) : undefined,
      onAutoClose: () => setNotice(undefined),
    });
    return () => {
      toast.dismiss(id);
    };
  }, [notice, disabled]);

  function permissionDenied() {
    setDenied(true);
    setPage(undefined);
    setAlbums([]);
    setAlbumTotal(0);
    setSelected([]);
    setEdits({});
    setNotice(undefined);
    setError(t('metadataReview.permissionError'));
  }
  function report(reason: unknown) {
    if (reason instanceof ApiError && (reason.status === 403 || reason.status === 401))
      permissionDenied();
    else {
      if (reason instanceof ApiError && (reason.status === 409 || reason.status === 410)) {
        setConflicts([active]);
      }
      setError(errorFeedback(reason));
    }
  }
  async function close() {
    if (
      !busy &&
      (!Object.keys(edits).length || (await confirmAction(t('common.discardUnsavedChanges'))))
    )
      onClose();
  }
  function focusTrack(id: string) {
    setActive(id);
    setError(undefined);
    setShowDiagnostics(false);
    if (page) visited.current.set(pageQuery(page), id);
  }
  function toggleMulti(enabled: boolean) {
    setMultiple(enabled);
    setSelected([]);
  }

  async function readAlbums(start: Album[] = []) {
    let list = start;
    let total: number;
    // Refresh the same number of album pages after a decision so navigation
    // continues from the current album, even past the first hundred.
    do {
      const result = await api<AgentPage<Album>>(
        `/agent/metadata-review/albums?limit=100&offset=${list.length}`,
      );
      list = list.concat(result.items);
      total = result.total;
      if (start.length || !result.items.length || list.length >= total) break;
    } while (list.length < albums.length);
    setAlbumTotal(total);
    setAlbums(list);
    return { list, total };
  }

  async function load(options: LoadOptions) {
    const generation = ++sequence.current;
    setLoading(true);
    setFailed(undefined);
    setError(undefined);
    try {
      const { list, total } = options.refresh
        ? await readAlbums()
        : { list: albums, total: albumTotal };
      let query = options.query;
      if (!query && list.length) query = albumQuery(list[0].id);
      const readPage = (params: string) =>
        api<ReviewPage>(`/agent/metadata-review?limit=${reviewPageSize}&${params}`);
      let result = query && !options.nextAlbum ? await readPage(query) : undefined;
      let position = options.position;
      if (
        page &&
        position !== undefined &&
        (options.nextAlbum || !result || position >= result.total)
      ) {
        const index = list.findIndex((album) => album.id === page.album_id);
        const nextIndex =
          index >= 0
            ? index + 1
            : Math.max(
                0,
                albums.findIndex((album) => album.id === page.album_id),
              );
        let next = list[nextIndex];
        if (!page.batch_id && !next && list.length < total)
          next = (await readAlbums(list)).list[nextIndex];
        position = 0;
        if (page.batch_id) {
          if (result?.total && result.offset) result = await readPage(pageQuery(page, 0));
        } else if (next || list.length) {
          result = await readPage(albumQuery((next || list[0]).id));
          setFilter('');
        } else if (result?.total) result = await readPage(pageQuery(page, 0));
      }
      if (generation !== sequence.current) return;
      const target =
        options.target ?? (result?.items.length && visited.current.get(pageQuery(result)));
      const focused =
        result &&
        (position !== undefined
          ? result.items[position - result.offset]
          : result.items.find((track) => track.id === target));
      setShowDiagnostics(!!initialTrackId && options.target === initialTrackId && !focused);
      setActive(focused?.id ?? result?.items[0]?.id ?? '');
      setPage(result);
      setSelected([]);
      setConflicts([]);
    } catch (reason) {
      if (generation !== sequence.current) return;
      report(reason);
      setFailed(options);
      setPage(undefined);
    } finally {
      if (generation === sequence.current) setLoading(false);
    }
  }

  function reload() {
    if (failed) return load(failed);
    if (page?.items.length) return load({ query: pageQuery(page), target: active, refresh: true });
    if (initialTrackId)
      return load({
        query: 'track_id=' + encodeURIComponent(initialTrackId),
        target: initialTrackId,
        refresh: true,
      });
    if (initialBatchId)
      return load({ query: 'batch_id=' + encodeURIComponent(initialBatchId), refresh: true });
    return load({ refresh: true });
  }
  useEffect(() => {
    void reload();
    return () => {
      sequence.current++;
    };
  }, [initialTrackId, initialBatchId]);
  useEffect(() => {
    if (waitingId && progress?.completed)
      void load({ query: 'batch_id=' + encodeURIComponent(waitingId) });
  }, [waitingId, progress?.completed]);

  function advance(removed: string[], wholeAlbum = false) {
    if (!page || !current) return;
    const index = items.indexOf(current);
    // Removed rows close up. The next pending song now occupies the old
    // position, shifted left by any earlier rows included in the batch.
    const position =
      page.offset +
      index -
      items.slice(0, index).filter((track) => removed.includes(track.id)).length;
    return load({
      query: pageQuery(page),
      position,
      refresh: true,
      nextAlbum: wholeAlbum && !page.batch_id,
    });
  }
  function skip() {
    if (!page || !current) return;
    const index = items.indexOf(current) + 1;
    if (index < items.length) {
      focusTrack(items[index].id);
      return;
    }
    const position = page.offset + index;
    const end = position === page.total;
    void load({
      query: pageQuery(page, end ? 0 : position),
      position: end && page.batch_id ? 0 : position,
      nextAlbum: end && !page.batch_id,
    });
  }

  useEffect(() => {
    if (previews.denied) permissionDenied();
    if (!current || disabled || previews.pending.length) return;
    if (draft?.cover && !cover && !previews.failed.length) edit(draft.fields);
    if (!previews.missing) return;
    if (!rows.length) {
      void advance([current.id]);
      return;
    }
    setPage(
      (old) =>
        old && {
          ...old,
          items: old.items.map((track) =>
            track.id !== active
              ? track
              : {
                  ...track,
                  suggestions: track.suggestions.map((source) => ({ ...source, cover_url: null })),
                },
          ),
        },
    );
  }, [previews.missing, previews.denied, previews.pending.length, disabled, draft?.cover]);

  function edit(fields: Record<string, Choice>, cover?: CoverChoice) {
    const next = { ...edits };
    if (Object.keys(fields).length || cover) next[active] = { fields, cover };
    else delete next[active];
    setEdits(next);
  }

  async function perform(action: () => Promise<void>) {
    if (disabled) return;
    setBusy(true);
    setError(undefined);
    try {
      await action();
    } catch (reason) {
      report(reason);
    } finally {
      setBusy(false);
    }
  }

  async function decide(action: 'accept' | 'reject' | 'album') {
    if (!page || !current || (action === 'accept' && !canAccept)) return;
    const accepting = action === 'accept';
    const wholeAlbum = action === 'album';
    const ids =
      multiple && !wholeAlbum
        ? accepting
          ? batch.map((item) => item.track_id)
          : selected
        : [active];
    const affected = wholeAlbum ? page.total : ids.length;
    const payload = accepting
      ? {
          items: multiple
            ? batch
            : [
                {
                  track_id: active,
                  metadata_version: current.metadata_version,
                  fields,
                  ...(cover && {
                    cover_suggestion_id: cover.source.id,
                    cover_digest: cover.source.candidate_digest,
                    cover_sha256: cover.sha256,
                    apply_cover_to_album: draft?.cover?.album,
                  }),
                },
              ],
          ...(multiple && { fill_only: true }),
        }
      : wholeAlbum
        ? { album_id: current.album_id }
        : { track_ids: ids };
    const signature = JSON.stringify(payload);
    if (accepting && signature !== key.current.signature)
      key.current = { signature, value: eventId() };
    await perform(async () => {
      const result = await api<Decision>(
        '/agent/metadata-review/' + (accepting ? 'accept' : 'reject'),
        {
          method: 'POST',
          body: JSON.stringify({
            ...payload,
            ...(accepting && { idempotency_key: key.current.value }),
          }),
        },
      );
      if (result.status === 'conflict') {
        setConflicts(result.conflicts.map((conflict) => conflict.track_id));
        setError(t('metadataReview.conflictError'));
        return;
      }
      key.current = { signature: '', value: '' };
      const remaining = { ...edits };
      for (const id of ids) delete remaining[id];
      setEdits(wholeAlbum ? {} : remaining);
      toggleMulti(false);
      await advance(ids, wholeAlbum);
      setNotice({
        text: t(accepting ? 'metadataReview.appliedNotice' : 'metadataReview.ignoredNotice', {
          count: accepting && cover && draft?.cover?.album ? current.album_track_count : affected,
        }),
        undo: { id: result.undo_id, trackId: ids[0], batchId: page.batch_id || undefined },
      });
      if (accepting) window.dispatchEvent(new Event('wildstring:artwork-updated'));
      await onApplied?.();
    });
  }

  async function undo(previous: NonNullable<Notice['undo']>) {
    await perform(async () => {
      const result = await api<{ status: string }>('/agent/metadata-review/undo', {
        method: 'POST',
        body: JSON.stringify({ undo_id: previous.id }),
      });
      if (result.status === 'conflict') {
        setError(t('metadataReview.undoConflict'));
        return;
      }
      setNotice({ text: t('metadataReview.undone') });
      await load({
        query: previous.batchId
          ? 'batch_id=' + encodeURIComponent(previous.batchId)
          : 'track_id=' + encodeURIComponent(previous.trackId),
        target: previous.trackId,
        refresh: true,
      });
      window.dispatchEvent(new Event('wildstring:artwork-updated'));
      await onApplied?.();
    });
  }

  async function applyLyrics(candidate: ReviewLyric) {
    if (!current) return;
    await perform(async () => {
      await api(`/manage/lyric-candidates/${encodeURIComponent(candidate.id)}/apply`, {
        method: 'POST',
        libraryId: current.library_id,
        body: JSON.stringify({
          version: candidate.lyrics_version,
          file_version: candidate.file_version,
          offset_ms: 0,
        }),
      });
      setPage(
        (old) =>
          old && {
            ...old,
            items: old.items.map((track) =>
              track.id === active ? { ...track, lyric_candidate_count: 0 } : track,
            ),
          },
      );
      setNotice({ text: t('sourcePlugins.lyricsSavedNotice') });
      window.dispatchEvent(new CustomEvent('wildstring:lyrics-updated', { detail: active }));
      await onApplied?.();
    });
  }

  useEffect(() => {
    function shortcut(e: KeyboardEvent) {
      if (
        !(e.ctrlKey || e.metaKey) ||
        e.key !== 'Enter' ||
        refresh ||
        (e.target instanceof Element &&
          (e.target.closest('dialog') !== dialog.current ||
            e.target.closest('.review-lyrics, [role="menu"]')))
      )
        return;
      e.preventDefault();
      if (canAccept) void decide('accept');
    }
    window.addEventListener('keydown', shortcut);
    return () => window.removeEventListener('keydown', shortcut);
  });
  async function updateReleaseLock(source?: Candidate) {
    if (!current || !page) return;
    await perform(async () => {
      const path = `/manage/albums/${encodeURIComponent(current.album_id)}/release-lock`;
      if (source) {
        await api(path, {
          method: 'PUT',
          libraryId: current.library_id,
          body: JSON.stringify({
            provider: source.provider,
            release_id: releaseId(source),
            source_url: source.source_url || '',
            snapshot: {
              album: current.album,
              track_count: current.album_track_count,
              match: source.match,
            },
          }),
        });
      } else {
        await api(path + '?version=' + page.release_lock!.version, {
          method: 'DELETE',
          libraryId: current.library_id,
        });
      }
      await reload();
      setNotice({
        text: t(source ? 'metadataReview.releaseLocked' : 'metadataReview.releaseLockCleared'),
      });
    });
  }
  async function purgeStale() {
    await perform(async () => {
      const result = await api<{ purged_count: number; remaining_pending: number }>(
        '/agent/metadata-review/stale/purge',
        { method: 'POST' },
      );
      await reload();
      setNotice({
        text: result.purged_count
          ? t('metadataReview.stalePurged', {
              purgedCount: result.purged_count,
              remainingPending: result.remaining_pending,
            })
          : t('metadataReview.noStaleCandidates'),
      });
    });
  }
  const releases = new Map<string, Candidate>();
  for (const source of current?.suggestions ?? []) {
    const id = releaseId(source);
    if (id) releases.set(source.provider + ':' + id, source);
  }
  const refreshTarget = current
    ? {
        scope: current.album_id ? ('album' as const) : ('track' as const),
        libraryId: current.library_id,
        id: current.album_id || current.id,
        label: current.album || current.title,
      }
    : initialTrackId
      ? {
          scope: 'track' as const,
          id: initialTrackId,
          label: t('metadataRefresh.defaultTrackTitle'),
        }
      : {
          scope: 'library' as const,
          libraryId: managementLibrary(),
          label: t('metadataReview.library'),
        };
  const canQuery = (!!refreshTarget.libraryId || !!refreshTarget.id) && !failed && !waitingId;
  const placeholders = loading && !current && (
    <LoadingPlaceholder className="review-placeholders" aria-hidden="true">
      {[1, 2, 3].map((row) => (
        <div key={row} className="skeleton-track" />
      ))}
    </LoadingPlaceholder>
  );
  const more = t('common.moreActions', { label: t('metadataReview.headingTitle') });
  return (
    <ModalShell
      layout="custom"
      className="metadata-review-dialog"
      data-compact={denied || (!!failed && !albums.length && !notice) || undefined}
      ref={dialog}
      aria-label={t('metadataReview.dialogAria')}
      title={t('metadataReview.headingTitle')}
      closeLabel={t('metadataReview.closeAria')}
      onClose={close}
      closeDisabled={busy}
    >
      <Feedback id="review" position="bottom-center" offset={84} mobileOffset={120} />
      <section
        ref={workbench}
        className="metadata-review"
        aria-label={t('metadataReview.workbenchAria')}
      >
        {!denied && (
          <Menu.Root modal={false}>
            <Menu.Trigger className="icon-button review-more" aria-label={more} disabled={disabled}>
              <Icon name="more" />
            </Menu.Trigger>
            <Menu.Portal container={workbench}>
              <MenuSurface aria-label={more}>
                <Menu.Item onClick={() => void reload()}>
                  {t('metadataReview.reloadCandidates')}
                </Menu.Item>
                <Menu.Item disabled={!canQuery} onClick={() => setRefresh(true)}>
                  {t('metadataReview.requery')}
                </Menu.Item>
                {page?.album_id &&
                  !page.batch_id &&
                  (page.release_lock ? (
                    <Menu.Item onClick={() => void updateReleaseLock()}>
                      {t('metadataReview.unlockRelease')} · {page.release_lock.provider}
                    </Menu.Item>
                  ) : releases.size ? (
                    <Menu.Group className="review-releases">
                      <Menu.GroupLabel>{t('metadataReview.lockRelease')}</Menu.GroupLabel>
                      {[...releases.values()].map((source) => (
                        <Menu.Item
                          key={source.id}
                          aria-label={[
                            t('metadataReview.lockRelease'),
                            getProvider(source),
                            releaseId(source),
                          ].join(' · ')}
                          onClick={() => void updateReleaseLock(source)}
                        >
                          {getProvider(source)}
                          <small>{releaseId(source)}</small>
                        </Menu.Item>
                      ))}
                    </Menu.Group>
                  ) : (
                    <Menu.Item disabled>{t('metadataReview.lockRelease')}</Menu.Item>
                  ))}
                <Menu.Item
                  onClick={() => void purgeStale()}
                  title={t('metadataReview.purgeStaleTitle')}
                >
                  {t('metadataReview.purgeStale')}
                </Menu.Item>
                {page?.album_id && current && (
                  <Menu.Item disabled={multiple} onClick={() => void decide('album')}>
                    {t('metadataReview.rejectAlbum')}
                  </Menu.Item>
                )}
              </MenuSurface>
            </Menu.Portal>
          </Menu.Root>
        )}
        {error && (
          <div className="error" role="alert">
            {error}
            {!denied && (failed || conflicts.length > 0) && (
              <button disabled={disabled} onClick={() => void reload()}>
                {t('metadataReview.reloadCandidates')}
              </button>
            )}
          </div>
        )}
        <div className="review-layout">
          <aside aria-label={t('metadataReview.albumsAsideAria')}>
            <input
              type="search"
              aria-label={t('metadataReview.filterAlbumsLabel')}
              placeholder={t('metadataReview.filterAlbumsLabel')}
              value={filter}
              onChange={(e) => setFilter(e.target.value)}
              disabled={denied}
            />
            {!albums.length && placeholders}
            {!loading && !error && !filteredAlbums.length && (
              <p className="muted">
                {t(filter ? 'metadataReview.noAlbumMatch' : 'metadataReview.noPendingAlbums')}
              </p>
            )}
            <ul>
              {filteredAlbums.map((album) => (
                <li key={album.id}>
                  <button
                    disabled={disabled}
                    aria-pressed={album.id === page?.album_id}
                    onClick={async () => {
                      if (album.id === page?.album_id && !page.batch_id) return;
                      if (
                        Object.keys(edits).length &&
                        !(await confirmAction(t('common.discardUnsavedChanges')))
                      )
                        return;
                      setEdits({});
                      toggleMulti(false);
                      visited.current.clear();
                      void load({ query: albumQuery(album.id) });
                    }}
                  >
                    <strong title={album.title}>{album.title}</strong>
                    <small>
                      {[
                        album.artists.join(' / '),
                        t('metadataReview.tracksPending', { count: album.count }),
                      ]
                        .filter(Boolean)
                        .join(' · ')}
                    </small>
                  </button>
                </li>
              ))}
            </ul>
            {albums.length < albumTotal && (
              <button
                disabled={disabled}
                onClick={() =>
                  void perform(async () => {
                    await readAlbums(albums);
                  })
                }
              >
                {t('metadataReview.moreAlbums')}
              </button>
            )}
          </aside>
          <section className="review-tracks" aria-label={t('metadataReview.albumSongsAria')}>
            {placeholders}
            {page && page.total > 0 && (
              <>
                <div className="review-album">
                  <strong>
                    {t(
                      page.batch_id
                        ? 'metadataReview.batchTrackCount'
                        : 'metadataReview.tracksPending',
                      { count: page.total },
                    )}
                  </strong>
                  {!!items.length && (
                    <button
                      aria-pressed={multiple}
                      disabled={disabled}
                      onClick={() => toggleMulti(!multiple)}
                    >
                      {t(multiple ? 'metadataReview.stopMulti' : 'metadataReview.multi')}
                    </button>
                  )}
                </div>
                {multiple && (
                  <label className="check-label">
                    <input
                      type="checkbox"
                      disabled={disabled}
                      checked={selected.length === items.length}
                      onChange={(e) =>
                        setSelected(e.target.checked ? items.map((track) => track.id) : [])
                      }
                    />
                    {t('metadataReview.selectPage')}
                  </label>
                )}
                <div className="review-song-list" ref={songList}>
                  {items.map((track) => {
                    const count = new Set(
                      track.suggestions.flatMap((source) => Object.keys(source.field_keys)),
                    ).size;
                    const summary = [
                      count ? t('metadataReview.changedFields', { count }) : '',
                      track.suggestions.some((source) => source.cover_url)
                        ? t('metadataReview.coverChange')
                        : '',
                      track.lyric_candidate_count ? t('metadataReview.lyricChange') : '',
                    ]
                      .filter(Boolean)
                      .join(' · ');
                    return (
                      <div key={track.id} className={track.id === active ? 'active' : ''}>
                        {multiple && (
                          <label>
                            <input
                              type="checkbox"
                              aria-label={t('metadataReview.selectTrackAria', {
                                title: track.title,
                              })}
                              checked={selected.includes(track.id)}
                              disabled={disabled}
                              onChange={(e) =>
                                setSelected(
                                  e.target.checked
                                    ? [...selected, track.id]
                                    : selected.filter((id) => id !== track.id),
                                )
                              }
                            />
                          </label>
                        )}
                        <button
                          aria-current={track.id === active}
                          disabled={disabled}
                          onClick={() => focusTrack(track.id)}
                        >
                          <span title={track.title}>
                            {track.track_number &&
                              `${track.disc_number ? track.disc_number + '.' : ''}${track.track_number}  `}
                            {track.title}
                          </span>
                          <small>
                            {conflicts.includes(track.id)
                              ? t('metadataReview.conflictNotice')
                              : summary}
                          </small>
                        </button>
                      </div>
                    );
                  })}
                </div>
                {(page.offset > 0 || page.total > page.limit) && (
                  <ControlRow className="workspace-actions">
                    <button
                      disabled={disabled || page.offset === 0}
                      onClick={() =>
                        void load({ query: pageQuery(page, Math.max(0, page.offset - page.limit)) })
                      }
                    >
                      {t('metadataReview.prevPage')}
                    </button>
                    <button
                      disabled={disabled || page.offset + page.limit >= page.total}
                      onClick={() =>
                        void load({ query: pageQuery(page, page.offset + page.limit) })
                      }
                    >
                      {t('metadataReview.nextPage')}
                    </button>
                  </ControlRow>
                )}
              </>
            )}
          </section>
          <main ref={reviewPane} aria-busy={loading}>
            {loading && !current && (
              <LoadingPlaceholder as="p" role="status">
                {t(albums.length ? 'metadataReview.loadingDiff' : 'metadataReview.loadingAlbums')}
              </LoadingPlaceholder>
            )}
            {placeholders}
            {!loading && !error && !current && (
              <div className="review-empty">
                {statusError ? (
                  <>
                    <p role="alert">{statusError}</p>
                    <button onClick={retryProgress}>{t('metadataRefresh.retryProgress')}</button>
                  </>
                ) : waitingId && !progress ? (
                  <LoadingPlaceholder as="p" role="status">
                    {t('metadataRefresh.loadingProgress')}
                  </LoadingPlaceholder>
                ) : waitingId && progress && progress.queued + progress.running > 0 ? (
                  <p role="status">
                    {t('metadataTasks.queueStatus', {
                      queued: progress.queued,
                      running: progress.running,
                    })}
                  </p>
                ) : (
                  <p>{t('metadataReview.noReviewableTracks')}</p>
                )}
                {canQuery && (
                  <button onClick={() => setRefresh(true)}>{t('metadataReview.requery')}</button>
                )}
              </div>
            )}
            {showDiagnostics && initialTrackId && (
              <QueryHistory trackId={initialTrackId} initialOpen />
            )}
            {page && current && (
              <article
                key={active}
                className="review-detail"
                aria-label={t('metadataReview.trackDiffAria')}
              >
                <header>
                  <div className="review-song-heading">
                    <h3>{current.title}</h3>
                    <span className="review-count" aria-live="polite">
                      {t('metadataReview.trackPosition', {
                        position: page.offset + items.indexOf(current) + 1,
                        total: page.total,
                      })}
                    </span>
                  </div>
                  <p>{[current.artists.join(' / '), current.album].filter(Boolean).join(' · ')}</p>
                  {page.release_lock && (
                    <small className="muted">
                      {t('metadataReview.releaseLockedLabel', {
                        provider: page.release_lock.provider,
                        releaseId: page.release_lock.release_id,
                      })}
                    </small>
                  )}
                </header>
                <ReviewCovers
                  track={current}
                  names={page.provider_names}
                  previews={previews}
                  choice={cover ? draft?.cover : undefined}
                  disabled={disabled || multiple}
                  onChange={(next) => edit(draft?.fields ?? {}, next)}
                />
                {!!rows.length && (
                  <section>
                    <h4>{t('metadataReview.metadata')}</h4>
                    <table className="review-diff">
                      <thead>
                        <tr>
                          <th>{t('metadataReview.colField')}</th>
                          <th>{t('metadataReview.colCurrent')}</th>
                          <th>{t('metadataReview.colSuggested')}</th>
                          <th>{t('metadataReview.colSource')}</th>
                        </tr>
                      </thead>
                      <tbody>
                        {rows.map(({ field, options, sources, fill, checked }) => {
                          const source = sources[0];
                          const name = fieldName(field, t);
                          const badges = new Map(
                            sources.map((source) => [source.provider, source]),
                          );
                          function choose(value: Candidate, select: boolean) {
                            const choices = { ...draft?.fields };
                            if (value === options[0][0] && select === fill) delete choices[field];
                            else
                              choices[field] = {
                                id: value.id,
                                digest: value.candidate_digest,
                                checked: select,
                              };
                            edit(choices, draft?.cover);
                          }
                          return (
                            <tr key={field} className={checked ? 'is-selected' : ''}>
                              <th scope="row">
                                <label>
                                  <input
                                    type="checkbox"
                                    aria-label={t('metadataReview.adoptFieldAria', { field: name })}
                                    checked={checked}
                                    disabled={disabled || multiple}
                                    onChange={(e) => choose(source, e.target.checked)}
                                  />
                                  <span>{name}</span>
                                  <span className={fill ? 'review-fill' : 'review-conflict'}>
                                    {t(fill ? 'metadataReview.fill' : 'metadataReview.conflict')}
                                  </span>
                                </label>
                                {Object.hasOwn(current.overrides, field) && (
                                  <small>
                                    <HelpText hint="manualValue">
                                      {t('metadataReview.manualValue')}
                                    </HelpText>
                                  </small>
                                )}
                              </th>
                              <td data-label={t('metadataReview.colCurrent')}>
                                {fill
                                  ? t('metadataReview.notSet')
                                  : display(current.current[field], t)}
                              </td>
                              <td data-label={t('metadataReview.colSuggested')}>
                                {options.length > 1 ? (
                                  <Select
                                    aria-label={t('metadataReview.pickField', { field: name })}
                                    value={source.id}
                                    disabled={disabled || multiple}
                                    title={display(source.fields[field], t)}
                                    onValueChange={(selectedValue) =>
                                      choose(
                                        options.find(
                                          ([candidate]) => candidate.id === selectedValue,
                                        )![0],
                                        checked,
                                      )
                                    }
                                    items={options.map(([option]) => ({
                                      value: option.id,
                                      label: display(option.fields[field], t),
                                    }))}
                                  />
                                ) : (
                                  display(source.fields[field], t)
                                )}
                              </td>
                              <td data-label={t('metadataReview.colSource')}>
                                <div className="review-badges">
                                  {[...badges.values()].map((item) =>
                                    item.source_url ? (
                                      <a
                                        key={item.provider}
                                        href={item.source_url}
                                        target="_blank"
                                        rel="noreferrer"
                                      >
                                        {getProvider(item)}
                                      </a>
                                    ) : (
                                      <span key={item.provider}>{getProvider(item)}</span>
                                    ),
                                  )}
                                </div>
                              </td>
                            </tr>
                          );
                        })}
                      </tbody>
                    </table>
                  </section>
                )}
                {current.lyric_candidate_count > 0 && (
                  <ReviewLyrics
                    trackId={active}
                    libraryId={current.library_id}
                    key={current.lyric_file_version}
                    fileVersion={current.lyric_file_version}
                    disabled={disabled || multiple}
                    onApply={(candidate) => void applyLyrics(candidate)}
                    onDenied={permissionDenied}
                  />
                )}
                <div className="review-diagnostics">
                  <details>
                    <summary>{t('metadataReview.originalValuesDetails')}</summary>
                    <dl>
                      {Object.entries(current.original).map(([field, value]) => (
                        <div key={field}>
                          <dt>{fieldName(field, t)}</dt>
                          <dd>{display(value, t)}</dd>
                        </div>
                      ))}
                    </dl>
                    {current.suggestions.map((source) => (
                      <div key={source.id}>
                        <strong>{getProvider(source)}</strong>
                        <pre>{JSON.stringify(source.match, null, 2)}</pre>
                      </div>
                    ))}
                  </details>
                  <QueryHistory trackId={active} initialOpen={initialTrackId === active} />
                </div>
              </article>
            )}
          </main>
        </div>
        <ControlRow as="footer" className="review-actions">
          {multiple ? (
            <>
              <span>
                {t('metadataReview.selectedTracks', {
                  count: selected.length,
                  fillCount: batch.length,
                })}
              </span>
              <div>
                <button disabled={disabled} onClick={() => toggleMulti(false)}>
                  {t('metadataReview.cancelMulti')}
                </button>
                <button
                  disabled={disabled || !selected.length}
                  onClick={() => void decide('reject')}
                >
                  {t('metadataReview.batchIgnore')}
                </button>
                <button
                  className="primary"
                  disabled={!canAccept}
                  onClick={() => void decide('accept')}
                >
                  {t('metadataReview.batchFill')}
                </button>
              </div>
            </>
          ) : (
            <>
              <span>
                {current &&
                  (cover && draft?.cover?.album
                    ? t('metadataReview.albumSummary', {
                        count: current.album_track_count,
                        fieldCount: fields.length,
                      })
                    : t('metadataReview.selectedSummary', { count: selectionCount }))}
              </span>
              <div>
                <button disabled={disabled || !current} onClick={skip} data-help={hints.reviewSkip}>
                  {t('metadataReview.skipNext')}
                </button>
                <button
                  disabled={disabled || !current}
                  onClick={() => void decide('reject')}
                  data-help={hints.reviewReject}
                >
                  {t('metadataReview.rejectCurrent')}
                </button>
                <button
                  className="primary"
                  disabled={!canAccept}
                  onClick={() => void decide('accept')}
                  data-help={
                    cover && draft?.cover?.album ? hints.reviewAlbumCover : hints.reviewAccept
                  }
                >
                  {t('metadataReview.acceptSelected')}
                </button>
              </div>
            </>
          )}
        </ControlRow>
        {refresh && (
          <MetadataRefreshDialog
            forceOnline
            target={refreshTarget}
            onClose={() => setRefresh(false)}
            onQueued={() => setNotice({ text: t('metadataReview.refreshQueuedNotice') })}
          />
        )}
      </section>
    </ModalShell>
  );
}
