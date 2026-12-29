import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { HelpText } from './desktop-help';
import { hints } from './help-content';
import { Menu } from '@base-ui/react/menu';
import { Icon } from './icons';
import { managementLibrary } from './library-context';
import { useEffect, useRef, useState } from 'react';
import { api, ApiError, eventId } from './api';
import type { AgentDraft, AgentPage } from './agent-api';
import { OnlineLyrics } from './source-plugins';
import { MetadataRefreshDialog } from './metadata-refresh';
import { DialogTitleBar } from './dialog-title-bar';
import { openModalDialog } from './modal-dialog';
import { errorText } from './workspace-ui';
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
  duplicate_count?: number;
  match: Record<string, unknown>;
  stale?: boolean;
  stale_reason?: string | null;
};
export type ReviewTrack = {
  library_id: string;
  id: string;
  title: string;
  album: string;
  album_id: string;
  artists: string[];
  metadata_version: number;
  has_cover: boolean;
  current: Values;
  original: Values;
  overrides: Values;
  suggestions: Candidate[];
  lyric_candidate_count: number;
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
type Choice = { source: string; digest: string; fields: string[] };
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
const same = (a: unknown, b: unknown) => JSON.stringify(a ?? null) === JSON.stringify(b ?? null);
const candidateStale = (candidate: Candidate, track: ReviewTrack) =>
  candidate.stale ?? candidate.metadata_version !== track.metadata_version;
const display = (v: unknown, t: (key: string) => string): string =>
  v == null
    ? t('metadataReview.notSet')
    : Array.isArray(v)
      ? v.join(' / ') || t('metadataReview.notSet')
      : typeof v === 'object'
        ? JSON.stringify(v)
        : String(v);
function candidateLabel(
  candidate: Candidate,
  track: ReviewTrack,
  providers: Record<string, string>,
  t: TFunction,
) {
  const album =
    typeof candidate.fields.album === 'string' && candidate.fields.album
      ? candidate.fields.album
      : t('metadataReview.noAlbumProvided');
  const title =
    typeof candidate.fields.title === 'string' && candidate.fields.title !== track.title
      ? candidate.fields.title
      : '';
  const date =
    typeof candidate.fields.release_date === 'string' ? candidate.fields.release_date : '';
  const score = candidate.match.score;
  return [
    providers[candidate.provider] || candidate.provider,
    title,
    album,
    date,
    typeof score === 'number' && Number.isFinite(score)
      ? t('metadataReview.matchScore', { score: Math.round(score <= 1 ? score * 100 : score) })
      : '',
    candidate.match.album_release_lock ? t('metadataReview.conflictWithReleaseLock') : '',
    candidate.stale_reason ||
      (candidateStale(candidate, track) ? t('metadataReview.queryBasisChanged') : ''),
  ]
    .filter(Boolean)
    .join(' · ');
}

function changes(track: ReviewTrack, source?: Candidate) {
  if (!source || candidateStale(source, track)) return [];
  return Object.keys(source.fields).filter(
    (field) => !same(track.current[field], source.fields[field]),
  );
}
function pendingCandidate(track: ReviewTrack) {
  return track.suggestions.find(
    (source) =>
      !candidateStale(source, track) && (source.cover_url || changes(track, source).length),
  );
}
function defaultChoice(
  track: ReviewTrack,
  source = pendingCandidate(track) ?? track.suggestions.find((s) => !candidateStale(s, track)),
): Choice {
  return {
    source: source?.id || '',
    digest: source?.candidate_digest || '',
    fields: changes(track, source).filter((field) => !Object.hasOwn(track.overrides, field)),
  };
}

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
        <p role="status">{t('metadataTasks.loading')}</p>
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

function releaseId(candidate: Candidate | undefined): string {
  if (!candidate) return '';
  if (typeof candidate.match.release_id === 'string') return candidate.match.release_id;
  const external = candidate.fields.external_ids;
  return external && typeof external === 'object' && !Array.isArray(external)
    ? typeof (external as Values).release === 'string'
      ? ((external as Values).release as string)
      : ''
    : '';
}

export function MetadataReviewWorkbench({
  initialTrackId,
  initialBatchId,
  onApplied,
  onBusy,
}: {
  initialTrackId?: string;
  initialBatchId?: string;
  onApplied?: () => void | Promise<void>;
  onBusy?: (busy: boolean) => void;
}) {
  const { t } = useTranslation();
  const [albums, setAlbums] = useState<Album[]>([]),
    [albumTotal, setAlbumTotal] = useState(0),
    [filter, setFilter] = useState('');
  const [page, setPage] = useState<ReviewPage | null>(null),
    [active, setActive] = useState(''),
    [choices, setChoices] = useState<Record<string, Choice>>({});
  const [loading, setLoading] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(''),
    [notice, setNotice] = useState('');
  const [onlyChanges, setOnlyChanges] = useState(true),
    [tab, setTab] = useState('fields'),
    [cover, setCover] = useState<AgentDraft | null>(null),
    [coverAll, setCoverAll] = useState(false),
    [coverReady, setCoverReady] = useState(false);
  const [showAll, setShowAll] = useState(false);
  const [refresh, setRefresh] = useState(false),
    [conflicts, setConflicts] = useState<Record<string, string>>({});
  const [albumLoading, setAlbumLoading] = useState(true);
  const [albumError, setAlbumError] = useState('');
  const [failedQuery, setFailedQuery] = useState<Parameters<typeof load>>();
  const [loadingAlbum, setLoadingAlbum] = useState('');
  const workbench = useRef<HTMLElement>(null);
  const reviewPane = useRef<HTMLElement>(null);
  const songList = useRef<HTMLDivElement>(null);
  const sequence = useRef(0),
    request = useRef(false),
    key = useRef({ signature: '', value: eventId() });
  // Keep only the choices and focus for visited pages. Writes use the current page.
  const visited = useRef(new Map<number, { active: string; choices: Record<string, Choice> }>());
  const items = page?.items ?? [];
  const pending = items.filter(pendingCandidate);
  const visible = showAll ? items : pending;
  const current = visible.find((track) => track.id === active);
  const candidate = current?.suggestions.find((s) => s.id === choices[current.id]?.source);
  const changed = current ? changes(current, candidate) : [];
  const selected = items.filter((track) => choices[track.id]?.fields.length);
  const fieldCount = selected.reduce((n, track) => n + choices[track.id].fields.length, 0);
  const filteredAlbums = albums.filter((album) =>
    `${album.title} ${album.artists.join(' ')}`.toLowerCase().includes(filter.trim().toLowerCase()),
  );
  useEffect(() => {
    reviewPane.current?.scrollTo(0, 0);
    songList.current
      ?.querySelector('[aria-current="true"]')
      ?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }, [current?.id, page, showAll]);
  useEffect(() => {
    onBusy?.(busy);
    return () => onBusy?.(false);
  }, [busy, onBusy]);

  function resetCover() {
    setCover(null);
    setCoverReady(false);
    setCoverAll(false);
  }
  function focusTrack(id: string) {
    setActive(id);
    setTab('fields');
    setError('');
    setNotice('');
    resetCover();
  }
  function reportError(reason: unknown) {
    if (reason instanceof ApiError && reason.status === 403) {
      setPage(null);
      visited.current.clear();
      setAlbums([]);
      setAlbumTotal(0);
      resetCover();
      return t('metadataReview.permissionError');
    }
    return errorText(reason);
  }
  async function loadAlbums(append = false) {
    setAlbumLoading(true);
    setAlbumError('');
    try {
      const result = await api<AgentPage<Album>>(
        `/agent/metadata-review/albums?limit=100&offset=${append ? albums.length : 0}`,
      );
      setAlbums((prior) => (append ? [...prior, ...result.items] : result.items));
      setAlbumTotal(result.total);
      return result.items;
    } catch (reason) {
      setAlbumError(reportError(reason));
      return null;
    } finally {
      setAlbumLoading(false);
    }
  }
  async function load(query: string, next?: string, mode?: 'preserve' | 'advance' | 'reload') {
    const generation = ++sequence.current;
    setLoading(true);
    setLoadingAlbum(new URLSearchParams(query).get('album_id') ?? '');
    setFailedQuery(undefined);
    setError('');
    if (!mode) {
      visited.current.clear();
      setNotice('');
    } else if (page) visited.current.set(page.offset, { active, choices });
    const readPage = (params: string) =>
      api<ReviewPage>(`/agent/metadata-review?limit=${reviewPageSize}&${params}`);
    try {
      let result = await readPage(query);
      // Keep the full album page available for cover targets. A large album
      // can have its first genuine change beyond the first page.
      while (
        !mode &&
        !next &&
        generation === sequence.current &&
        result.offset + result.limit < result.total &&
        !result.items.some(pendingCandidate)
      ) {
        result = await readPage(pageQuery(result, result.offset + result.limit));
      }
      if (generation !== sequence.current) return;
      const saved = visited.current.get(result.offset);
      const keepAll = mode
        ? showAll
        : !!next && result.items.some((item) => item.id === next && !pendingCandidate(item));
      const list = keepAll ? result.items : result.items.filter(pendingCandidate);
      const index = result.items.findIndex((item) => item.id === next);
      const following =
        mode === 'advance' || (mode === 'preserve' && !list.some((item) => item.id === next));
      const target = following
        ? [...result.items.slice(index + 1), ...result.items.slice(0, index + 1)].find(
            pendingCandidate,
          )
        : list.find((item) => item.id === (next ?? saved?.active));
      setActive(target?.id || list[0]?.id || '');
      setShowAll(keepAll);
      setTab('fields');
      setPage(result);
      setChoices(
        Object.fromEntries(
          result.items.map((track) => {
            const choice = saved?.choices[track.id];
            if (
              (mode !== 'preserve' || track.id !== next) &&
              choice &&
              track.suggestions.some(
                (source) =>
                  source.id === choice.source &&
                  source.candidate_digest === choice.digest &&
                  !candidateStale(source, track),
              )
            )
              return [track.id, choice];
            const fallback = defaultChoice(track);
            return [
              track.id,
              mode === 'preserve' && track.id === next ? { ...fallback, fields: [] } : fallback,
            ];
          }),
        ),
      );
      resetCover();
      setConflicts({});
    } catch (reason) {
      if (generation === sequence.current) {
        setPage(null);
        resetCover();
        setError(reportError(reason));
        setFailedQuery([query, next, mode]);
      }
    } finally {
      if (generation === sequence.current) setLoading(false);
    }
  }
  function pageQuery(value: ReviewPage, offset = value.offset) {
    return value.batch_id
      ? `batch_id=${encodeURIComponent(value.batch_id)}&offset=${offset}`
      : value.album_id
        ? `album_id=${encodeURIComponent(value.album_id)}&offset=${offset}`
        : `track_id=${encodeURIComponent(value.items[0]?.id ?? '')}`;
  }
  async function reload() {
    const generation = ++sequence.current;
    const albums = await loadAlbums();
    if (!albums || generation !== sequence.current) return;
    if (page) await load(pageQuery(page), current?.id, 'reload');
    else if (failedQuery) await load(...failedQuery);
    else if (initialTrackId)
      await load(`track_id=${encodeURIComponent(initialTrackId)}`, initialTrackId);
    else if (initialBatchId) await load(`batch_id=${encodeURIComponent(initialBatchId)}`);
    else if (albums.length) await load(`album_id=${encodeURIComponent(albums[0].id)}`);
  }
  useEffect(() => {
    void reload();
    return () => {
      sequence.current++;
    };
  }, [initialTrackId, initialBatchId]);
  function choose(id: string, fields: string[]) {
    setChoices((old) => ({ ...old, [id]: { ...old[id], fields } }));
  }
  function nextItem() {
    if (!current) return;
    choose(current.id, []);
    focusTrack(visible[(visible.indexOf(current) + 1) % visible.length].id);
  }
  async function rejectAlbum() {
    if (request.current || busy || loading || !page || !page.album_id) return;
    request.current = true;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await api('/agent/metadata-review/reject', {
        method: 'POST',
        body: JSON.stringify({ album_id: page.album_id }),
      });
      const updatedAlbums = await loadAlbums();
      const next = updatedAlbums?.find((a) => a.id !== page.album_id);
      if (next) {
        await load(`album_id=${encodeURIComponent(next.id)}`);
      } else {
        setPage(null);
        resetCover();
      }
      setNotice(t('metadataReview.rejectAlbumNotice'));
    } catch (reason) {
      setError(reportError(reason));
    } finally {
      request.current = false;
      setBusy(false);
    }
  }
  async function rejectTrack(trackId: string) {
    if (request.current || busy || loading || !page) return;
    request.current = true;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const result = await api<{ already_ignored: boolean }>('/agent/metadata-review/reject', {
        method: 'POST',
        body: JSON.stringify({ track_id: trackId }),
      });
      await load(pageQuery(page), trackId, 'advance');
      await loadAlbums();
      setNotice(
        t(
          result.already_ignored
            ? 'metadataReview.noPendingTrackSuggestions'
            : 'metadataReview.rejectTrackNotice',
        ),
      );
    } catch (reason) {
      setError(reportError(reason));
    } finally {
      request.current = false;
      setBusy(false);
    }
  }
  async function rejectCurrent() {
    if (request.current || busy || loading || !current || !candidate || !page) return;
    request.current = true;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await api('/agent/metadata-review/reject', {
        method: 'POST',
        body: JSON.stringify({
          track_id: current.id,
          suggestion_id: candidate.id,
          metadata_version: current.metadata_version,
          candidate_digest: candidate.candidate_digest,
        }),
      });
      await load(pageQuery(page), active, 'preserve');
      await loadAlbums();
      setNotice(t('metadataReview.rejectCurrentNotice'));
    } catch (reason) {
      setError(reportError(reason));
    } finally {
      request.current = false;
      setBusy(false);
    }
  }
  async function accept() {
    if (request.current || busy || loading || albumLoading || !page || (cover && !coverReady))
      return;
    if (!selected.length && !cover) return;
    request.current = true;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const items = selected.map((t) => {
        const c = t.suggestions.find((s) => s.id === choices[t.id].source)!;
        return {
          track_id: t.id,
          suggestion_id: c.id,
          metadata_version: t.metadata_version,
          candidate_digest: c.candidate_digest,
          fields: choices[t.id].fields,
        };
      });
      const signature = JSON.stringify([items, cover?.id]);
      if (signature !== key.current.signature) key.current = { signature, value: eventId() };
      if (items.length) {
        const result = await api<{
          status: string;
          conflicts?: { track_id: string; error_code: string }[];
        }>('/agent/metadata-review/accept', {
          method: 'POST',
          body: JSON.stringify({
            items,
            idempotency_key: key.current.value,
            ...(cover ? { cover_draft_id: cover.id } : {}),
          }),
        });
        if (result.status !== 'applied') {
          setConflicts(
            Object.fromEntries((result.conflicts || []).map((c) => [c.track_id, c.error_code])),
          );
          setError(t('metadataReview.conflictError'));
          return;
        }
      } else if (cover)
        await api(`/agent/drafts/${cover.id}/accept`, {
          method: 'POST',
          body: JSON.stringify({
            version: cover.version,
            preview_digest: cover.preview_digest,
            idempotency_key: key.current.value,
          }),
        });
      setNotice(
        t('metadataReview.appliedNotice', {
          trackCount: selected.length,
          fieldCount: items.reduce((n, i) => n + i.fields.length, 0),
          coverSuffix: cover ? t('metadataReview.coverSuffix') : '',
        }),
      );
      setChoices((previous) => {
        const remaining = { ...previous };
        for (const track of selected) delete remaining[track.id];
        return remaining;
      });
      setActive('');
      setCover(null);
      setCoverReady(false);
      await load(pageQuery(page), active, 'advance');
      await loadAlbums();
      window.dispatchEvent(new Event('wildstring:artwork-updated'));
      await onApplied?.();
    } catch (reason) {
      setError(reportError(reason));
    } finally {
      request.current = false;
      setBusy(false);
    }
  }
  useEffect(() => {
    function shortcut(e: KeyboardEvent) {
      if (!refresh && (e.ctrlKey || e.metaKey) && e.key === 'Enter') {
        e.preventDefault();
        void accept();
      }
    }
    window.addEventListener('keydown', shortcut);
    return () => window.removeEventListener('keydown', shortcut);
  });
  async function prepareCover() {
    if (!current || !candidate || busy || !page) return;
    setBusy(true);
    setError('');
    setCoverReady(false);
    try {
      const targets = (coverAll ? coverTracks : [current]).map((t) => ({
        track_id: t.id,
        metadata_version: t.metadata_version,
      }));
      const result = await api<AgentDraft>('/agent/metadata-review/cover', {
        method: 'POST',
        body: JSON.stringify({
          kind: 'cover',
          title: t('metadataReview.coverDraftTitle', { name: current.album || current.title }),
          payload: {
            suggestion_id: candidate.id,
            metadata_version: current.metadata_version,
            targets,
          },
        }),
      });
      setCover(result);
    } catch (e) {
      setError(reportError(e));
    } finally {
      setBusy(false);
    }
  }
  async function updateReleaseLock(clear = false) {
    if (!page || busy) return;
    setBusy(true);
    setError('');
    try {
      if (clear) {
        const query = page.release_lock ? `?version=${page.release_lock.version}` : '';
        await api(`/manage/albums/${encodeURIComponent(page.album_id)}/release-lock${query}`, {
          method: 'DELETE',
        });
      } else {
        const id = releaseId(candidate);
        if (!candidate || !id) {
          setError(t('metadataReview.noReleaseLockId'));
          return;
        }
        await api(`/manage/albums/${encodeURIComponent(page.album_id)}/release-lock`, {
          method: 'PUT',
          body: JSON.stringify({
            provider: candidate.provider,
            release_id: id,
            source_url: candidate.source_url || '',
            snapshot: { album: current?.album, track_count: page.total, match: candidate.match },
            ...(page.release_lock ? { version: page.release_lock.version } : {}),
          }),
        });
      }
      await load(pageQuery(page), active, 'reload');
      setNotice(clear ? t('metadataReview.releaseLockCleared') : t('metadataReview.releaseLocked'));
    } catch (reason) {
      setError(reportError(reason));
    } finally {
      setBusy(false);
    }
  }
  async function purgeStale() {
    if (busy || loading) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const res = await api<{ status: string; purged_count: number; remaining_pending: number }>(
        '/agent/metadata-review/stale/purge',
        { method: 'POST' },
      );
      setNotice(
        res.purged_count > 0
          ? t('metadataReview.stalePurged', {
              purgedCount: res.purged_count,
              remainingPending: res.remaining_pending,
            })
          : t('metadataReview.noStaleCandidates'),
      );
      await reload();
    } catch (e) {
      setError(reportError(e));
    } finally {
      setBusy(false);
    }
  }
  const disabled = busy || loading || albumLoading;
  const target = current ?? items[0];
  const refreshTarget = target
    ? {
        scope: target.album_id ? ('album' as const) : ('track' as const),
        libraryId: target.library_id,
        id: target.album_id || target.id,
        label: target.album || target.title,
      }
    : {
        scope: 'library' as const,
        libraryId: managementLibrary(),
        label: t('metadataReview.library'),
      };
  const coverTracks = current?.album_id
    ? items.filter(
        (item) => item.library_id === current.library_id && item.album_id === current.album_id,
      )
    : [];
  const coverPending = !!(current && candidate?.cover_url && !candidateStale(candidate, current));
  const lyrics = current?.lyric_candidate_count ?? 0;
  const canQuery = (!!refreshTarget.libraryId || !!target) && !failedQuery && !albumError;
  const more = t('common.moreActions', { label: t('metadataReview.headingTitle') });

  return (
    <section
      ref={workbench}
      className="metadata-review"
      aria-label={t('metadataReview.workbenchAria')}
    >
      <Menu.Root modal={false}>
        <Menu.Trigger className="icon-button review-more" aria-label={more} disabled={disabled}>
          <Icon name="more" />
        </Menu.Trigger>
        <Menu.Portal container={workbench}>
          <Menu.Positioner
            className="menu-positioner"
            align="end"
            sideOffset={4}
            collisionPadding={8}
          >
            <Menu.Popup className="row-action-menu" aria-label={more}>
              <Menu.Item onClick={() => void reload()}>
                {t('metadataReview.reloadCandidates')}
              </Menu.Item>
              <Menu.Item disabled={!canQuery} onClick={() => setRefresh(true)}>
                {t('metadataReview.requery')}
              </Menu.Item>
              <Menu.Item
                onClick={() => void purgeStale()}
                title={t('metadataReview.purgeStaleTitle')}
              >
                {t('metadataReview.purgeStale')}
              </Menu.Item>
              {page?.album_id &&
                !page.batch_id &&
                (page.release_lock ? (
                  <Menu.Item onClick={() => void updateReleaseLock(true)}>
                    {t('metadataReview.unlockRelease')} · {page.release_lock.provider}
                  </Menu.Item>
                ) : (
                  <Menu.Item
                    disabled={!current || !releaseId(candidate)}
                    onClick={() => void updateReleaseLock()}
                  >
                    {t('metadataReview.lockRelease')}
                  </Menu.Item>
                ))}
              <Menu.Item
                disabled={!pending.length}
                onClick={() => {
                  setChoices(
                    Object.fromEntries(
                      items.map((item) => [
                        item.id,
                        defaultChoice(
                          item,
                          item.suggestions.find((source) => source.id === choices[item.id]?.source),
                        ),
                      ]),
                    ),
                  );
                }}
              >
                {t('metadataReview.selectPageChanges')}
              </Menu.Item>
              <Menu.Item
                disabled={!selected.length}
                onClick={() =>
                  setChoices((old) =>
                    Object.fromEntries(
                      Object.entries(old).map(([id, choice]) => [id, { ...choice, fields: [] }]),
                    ),
                  )
                }
              >
                {t('metadataReview.clearSelection')}
              </Menu.Item>
              <Menu.Item
                className="destructive"
                disabled={!current?.suggestions.length}
                onClick={() => current && void rejectTrack(current.id)}
                title={t('metadataReview.rejectTrackTitle')}
              >
                {t('metadataReview.rejectTrack')}
              </Menu.Item>
              {page?.album_id && (
                <Menu.Item
                  className="destructive"
                  disabled={!pending.length}
                  onClick={() => void rejectAlbum()}
                  title={t('metadataReview.rejectAlbumTitle')}
                >
                  {t('metadataReview.rejectAlbum')}
                </Menu.Item>
              )}
            </Menu.Popup>
          </Menu.Positioner>
        </Menu.Portal>
      </Menu.Root>
      {error && (
        <p role="alert" className="error">
          {error}
          {failedQuery && (
            <button disabled={disabled} onClick={() => void reload()}>
              {t('metadataReview.reloadCandidates')}
            </button>
          )}
        </p>
      )}
      {notice && <p role="status">{notice}</p>}
      <div className="review-layout">
        <aside aria-label={t('metadataReview.albumsAsideAria')}>
          <input
            type="search"
            aria-label={t('metadataReview.filterAlbumsLabel')}
            placeholder={t('metadataReview.filterAlbumsLabel')}
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
          />
          {albumLoading && <p role="status">{t('metadataReview.loadingAlbums')}</p>}
          {albumError && (
            <p role="alert" className="error">
              {albumError}
              <button disabled={disabled} onClick={() => void reload()}>
                {t('metadataReview.reloadCandidates')}
              </button>
            </p>
          )}
          {!albumLoading && !albumError && !filteredAlbums.length && (
            <p className="muted">
              {t(filter ? 'metadataReview.noAlbumMatch' : 'metadataReview.noPendingAlbums')}
            </p>
          )}
          <ul>
            {filteredAlbums.map((album) => (
              <li key={album.id}>
                <button
                  disabled={busy}
                  aria-pressed={album.id === (loading ? loadingAlbum : page?.album_id)}
                  onClick={() => void load(`album_id=${encodeURIComponent(album.id)}`)}
                >
                  <strong>{album.title}</strong>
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
            <button disabled={disabled} onClick={() => void loadAlbums(true)}>
              {t('metadataReview.moreAlbums')}
            </button>
          )}
        </aside>
        <section className="review-tracks" aria-label={t('metadataReview.albumSongsAria')}>
          {page && !loading && (
            <>
              <div className="review-album">
                <strong>
                  {t(
                    page.total > page.limit
                      ? 'metadataReview.pagePending'
                      : page.batch_id
                        ? 'metadataReview.batchTrackCount'
                        : 'metadataReview.tracksPending',
                    { count: pending.length },
                  )}
                </strong>
                <label className="check-label">
                  <input
                    type="checkbox"
                    checked={showAll}
                    disabled={disabled}
                    onChange={(e) => {
                      setShowAll(e.target.checked);
                      if (e.target.checked && !current) focusTrack(items[0]?.id ?? '');
                      if (!e.target.checked && current && !pending.includes(current))
                        focusTrack(pending[0]?.id ?? '');
                    }}
                  />
                  {t('metadataReview.allTracks')}
                </label>
              </div>
              <div className="review-song-list" ref={songList}>
                {visible.map((track) => {
                  const choice = choices[track.id];
                  const source = track.suggestions.find((s) => s.id === choice?.source);
                  const fields = changes(track, source);
                  const summary = [
                    fields.length
                      ? t('metadataReview.changedFields', { count: fields.length })
                      : '',
                    source?.cover_url && !candidateStale(source, track)
                      ? t('metadataReview.coverChange')
                      : '',
                    track.lyric_candidate_count ? t('metadataReview.lyricChange') : '',
                  ]
                    .filter(Boolean)
                    .join(' · ');
                  return (
                    <div key={track.id} className={current?.id === track.id ? 'active' : ''}>
                      <input
                        type="checkbox"
                        aria-label={t('metadataReview.selectTrackAria', { title: track.title })}
                        checked={!!choice?.fields.length}
                        disabled={
                          disabled ||
                          (!choice?.fields.length && !defaultChoice(track, source).fields.length)
                        }
                        onChange={(e) =>
                          choose(
                            track.id,
                            e.target.checked ? defaultChoice(track, source).fields : [],
                          )
                        }
                      />
                      <button
                        aria-current={track.id === current?.id}
                        disabled={disabled}
                        onClick={() => focusTrack(track.id)}
                      >
                        <span>
                          {track.track_number
                            ? `${track.disc_number ? track.disc_number + '.' : ''}${track.track_number}  `
                            : ''}
                          {track.title}
                        </span>
                        <small>
                          {conflicts[track.id]
                            ? t('metadataReview.conflictNotice')
                            : summary || t('metadataReview.noValidCandidate')}
                        </small>
                      </button>
                    </div>
                  );
                })}
              </div>
              {(page.offset > 0 || page.total > page.limit) && (
                <div className="workspace-actions">
                  <button
                    disabled={disabled || page.offset === 0}
                    onClick={() =>
                      void load(
                        pageQuery(page, Math.max(0, page.offset - page.limit)),
                        undefined,
                        'reload',
                      )
                    }
                  >
                    {t('metadataReview.prevPage')}
                  </button>
                  <button
                    disabled={disabled || page.offset + page.limit >= page.total}
                    onClick={() =>
                      void load(pageQuery(page, page.offset + page.limit), undefined, 'reload')
                    }
                  >
                    {t('metadataReview.nextPage')}
                  </button>
                </div>
              )}
            </>
          )}
        </section>
        <main ref={reviewPane} aria-busy={loading}>
          {loading && <p role="status">{t('metadataReview.loadingDiff')}</p>}
          {!loading && !albumLoading && !error && !albumError && !current && (
            <div className="review-empty">
              <p>{t('metadataReview.noReviewableTracks')}</p>
              {canQuery && (
                <button onClick={() => setRefresh(true)}>{t('metadataReview.requery')}</button>
              )}
            </div>
          )}
          {page && current && !loading && (
            <article
              key={current.id}
              className="review-detail"
              aria-label={t('metadataReview.trackDiffAria')}
            >
              <div className="review-song-heading">
                <h3>{current.title}</h3>
                <span className="review-count">
                  {t('metadataReview.trackPosition', {
                    position: page.offset + items.indexOf(current) + 1,
                    total: page.total,
                  })}
                </span>
              </div>
              <p className="muted">
                {[current.artists.join(' / '), current.album].filter(Boolean).join(' · ')}
              </p>
              {current.suggestions.length > 0 && (
                <div className="review-sources">
                  <select
                    aria-label={t('metadataReview.candidateSourceAria')}
                    value={choices[current.id]?.source || ''}
                    disabled={disabled}
                    onChange={(e) => {
                      const source = current.suggestions.find((s) => s.id === e.target.value)!;
                      setChoices((old) => ({
                        ...old,
                        [current.id]: defaultChoice(current, source),
                      }));
                      setError('');
                      setNotice('');
                      resetCover();
                    }}
                  >
                    <option value="" disabled>
                      {t('metadataReview.selectSourcePlaceholder')}
                    </option>
                    {current.suggestions.map((c) => (
                      <option key={c.id} value={c.id}>
                        {candidateLabel(c, current, page.provider_names, t)}
                      </option>
                    ))}
                  </select>
                  {candidate?.source_url && (
                    <a href={candidate.source_url} target="_blank" rel="noreferrer">
                      {t('metadataReview.colSource')} ↗
                    </a>
                  )}
                </div>
              )}
              {page.release_lock && (
                <small className="muted">
                  {t('metadataReview.releaseLockedLabel', {
                    provider: page.release_lock.provider,
                    releaseId: page.release_lock.release_id,
                  })}
                </small>
              )}
              <nav className="review-tabs" aria-label={t('metadataReview.reviewContentAria')}>
                {[
                  ['fields', t('metadataReview.tabFields'), String(changed.length)],
                  ['cover', t('metadataReview.tabCover'), coverPending ? '1' : '0'],
                  ['lyrics', t('metadataReview.tabLyrics'), String(lyrics)],
                ].map(([id, label, count]) => (
                  <button key={id} aria-pressed={tab === id} onClick={() => setTab(id)}>
                    {label}
                    <span>{count}</span>
                  </button>
                ))}
              </nav>
              {tab === 'fields' &&
                (candidate && !candidateStale(candidate, current) ? (
                  <>
                    {changed.length === 0 && (
                      <p className="review-empty">
                        {t('metadataReview.noTextChanges')}
                        {coverPending && (
                          <button onClick={() => setTab('cover')}>
                            {t('metadataReview.openCover')}
                          </button>
                        )}
                        {lyrics > 0 && (
                          <button onClick={() => setTab('lyrics')}>
                            {t('metadataReview.openLyrics')}
                          </button>
                        )}
                        {!coverPending && !lyrics && (
                          <button disabled={disabled} onClick={() => void rejectCurrent()}>
                            {t('metadataReview.dismissUnchanged')}
                          </button>
                        )}
                      </p>
                    )}
                    {Object.keys(candidate.fields).length > changed.length && (
                      <label className="check-label">
                        <input
                          type="checkbox"
                          checked={onlyChanges}
                          onChange={(e) => setOnlyChanges(e.target.checked)}
                        />
                        {t('metadataReview.onlyChanges')}
                      </label>
                    )}
                    {(changed.length > 0 ||
                      (!onlyChanges && Object.keys(candidate.fields).length > 0)) && (
                      <table className="review-diff">
                        <thead>
                          <tr>
                            <th>{t('metadataReview.colField')}</th>
                            <th>{t('metadataReview.colCurrent')}</th>
                            <th>{t('metadataReview.colSuggested')}</th>
                            {pending.length > 1 && <th>{t('metadataReview.batchFields')}</th>}
                          </tr>
                        </thead>
                        <tbody>
                          {Object.entries(candidate.fields)
                            .filter(([k]) => !onlyChanges || changed.includes(k))
                            .map(([field, value]) => {
                              const checked = choices[current.id].fields.includes(field);
                              return (
                                <tr key={field}>
                                  <th>
                                    <label>
                                      <input
                                        type="checkbox"
                                        checked={checked}
                                        aria-label={t('metadataReview.adoptFieldAria', {
                                          field: fieldName(field, t),
                                        })}
                                        disabled={disabled || !changed.includes(field)}
                                        onChange={(e) =>
                                          choose(
                                            current.id,
                                            e.target.checked
                                              ? [...choices[current.id].fields, field]
                                              : choices[current.id].fields.filter(
                                                  (k) => k !== field,
                                                ),
                                          )
                                        }
                                      />
                                      {fieldName(field, t)}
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
                                    {display(current.current[field], t)}
                                  </td>
                                  <td data-label={t('metadataReview.colSuggested')}>
                                    {changed.includes(field) && <span aria-hidden="true">→</span>}
                                    {display(value, t)}
                                  </td>
                                  {pending.length > 1 && (
                                    <td>
                                      <button
                                        disabled={disabled || !changed.includes(field)}
                                        aria-label={t('metadataReview.batchFieldToggle', {
                                          action: t(
                                            checked
                                              ? 'metadataReview.actionUncheck'
                                              : 'metadataReview.actionCheck',
                                          ),
                                          field: fieldName(field, t),
                                        })}
                                        onClick={() =>
                                          setChoices((old) =>
                                            Object.fromEntries(
                                              items.map((item) => {
                                                const choice = old[item.id];
                                                const source = item.suggestions.find(
                                                  (s) => s.id === choice.source,
                                                );
                                                if (!changes(item, source).includes(field))
                                                  return [item.id, choice];
                                                return [
                                                  item.id,
                                                  {
                                                    ...choice,
                                                    fields: checked
                                                      ? choice.fields.filter((k) => k !== field)
                                                      : [...new Set([...choice.fields, field])],
                                                  },
                                                ];
                                              }),
                                            ),
                                          )
                                        }
                                      >
                                        {t(
                                          checked
                                            ? 'metadataReview.actionUncheck'
                                            : 'metadataReview.actionCheck',
                                        )}
                                      </button>
                                    </td>
                                  )}
                                </tr>
                              );
                            })}
                        </tbody>
                      </table>
                    )}
                    {(candidate.duplicate_count || 1) > 1 && (
                      <p className="muted">
                        {t('metadataReview.duplicateCountNote', {
                          count: candidate.duplicate_count,
                        })}
                      </p>
                    )}
                    <details>
                      <summary>{t('metadataReview.originalValuesDetails')}</summary>
                      <dl>
                        {Object.entries(current.original).map(([k, v]) => (
                          <div key={k}>
                            <dt>{fieldName(k, t)}</dt>
                            <dd>{display(v, t)}</dd>
                          </div>
                        ))}
                      </dl>
                      <pre>{JSON.stringify(candidate.match, null, 2)}</pre>
                    </details>
                  </>
                ) : (
                  <p className="review-stale-notice" role="status">
                    {t(
                      current.suggestions.length
                        ? 'metadataReview.staleCandidateNotice'
                        : 'metadataReview.noCandidates',
                    )}
                    <button disabled={disabled} onClick={() => setRefresh(true)}>
                      {t('metadataReview.requery')}
                    </button>
                  </p>
                ))}
              {tab === 'cover' && (
                <>
                  {candidate?.cover_url && coverTracks.length > 1 && (
                    <label className="check-label">
                      <input
                        type="checkbox"
                        checked={coverAll}
                        onChange={(e) => {
                          setCoverAll(e.target.checked);
                          setCover(null);
                          setCoverReady(false);
                        }}
                        disabled={disabled}
                      />
                      {t('metadataReview.applyCoverToAlbumTracks', {
                        count: coverTracks.length,
                      })}
                    </label>
                  )}
                  {candidate?.cover_url ? (
                    <button
                      disabled={disabled || candidateStale(candidate, current)}
                      onClick={() => void prepareCover()}
                    >
                      {t('metadataReview.pinAndPreviewCover')}
                    </button>
                  ) : (
                    <p>{t('metadataReview.noCoverInCandidate')}</p>
                  )}
                  <div className="review-covers">
                    <figure>
                      {current.has_cover ? (
                        <img
                          src={`/api/v1/tracks/${current.id}/cover?size=320&v=${current.metadata_version}`}
                          alt={t('metadataReview.currentCoverAlt')}
                        />
                      ) : (
                        <div className="review-no-cover">{t('metadataReview.noCover')}</div>
                      )}
                      <figcaption>{t('metadataReview.currentCoverFigcaption')}</figcaption>
                    </figure>
                    <figure>
                      {cover ? (
                        <img
                          key={cover.id}
                          src={`/api/v1/agent/drafts/${cover.id}/cover-preview?v=${cover.version}`}
                          alt={t('metadataReview.pinnedCoverAlt')}
                          onLoad={() => setCoverReady(true)}
                          onError={() => {
                            setCoverReady(false);
                            setError(t('metadataReview.coverLoadError'));
                          }}
                        />
                      ) : (
                        <div className="review-no-cover">
                          {t('metadataReview.previewCandidateFirst')}
                        </div>
                      )}
                      <figcaption>
                        {t('metadataReview.coverToApplyFigcaption')}
                        {cover
                          ? t('metadataReview.coverTracksCount', {
                              count: Array.isArray(cover.payload.targets)
                                ? cover.payload.targets.length
                                : 1,
                            })
                          : ''}
                      </figcaption>
                    </figure>
                  </div>
                </>
              )}
              {tab === 'lyrics' && (
                <OnlineLyrics
                  key={current.id}
                  trackId={current.id}
                  applied={() => {
                    setPage(
                      (old) =>
                        old && {
                          ...old,
                          items: old.items.map((track) =>
                            track.id === current.id
                              ? { ...track, lyric_candidate_count: 0 }
                              : track,
                          ),
                        },
                    );
                    void onApplied?.();
                  }}
                />
              )}
              <QueryHistory trackId={current.id} initialOpen={current.id === initialTrackId} />
            </article>
          )}
        </main>
      </div>
      <footer className="review-actions">
        <span>
          {t('metadataReview.selectedSummary', {
            trackCount: selected.length,
            fieldCount,
            coverSuffix: cover ? t('metadataReview.coverPreviewedSuffix') : '',
          })}
        </span>
        <div>
          <button disabled={disabled || !current} data-help={hints.reviewSkip} onClick={nextItem}>
            {t('metadataReview.skipNext')}
          </button>
          <button
            disabled={disabled || !candidate}
            onClick={() => void rejectCurrent()}
            data-help={hints.reviewReject}
          >
            {t('metadataReview.rejectCurrent')}
          </button>
          <button
            className="primary"
            disabled={disabled || (!selected.length && !cover) || (!!cover && !coverReady)}
            data-help={hints.reviewAccept}
            onClick={() => void accept()}
          >
            {busy ? t('metadataReview.applying') : t('metadataReview.acceptSelected')}
          </button>
        </div>
      </footer>
      {refresh && (
        <MetadataRefreshDialog
          target={refreshTarget}
          onClose={() => setRefresh(false)}
          onQueued={() => setNotice(t('metadataReview.refreshQueuedNotice'))}
        />
      )}
    </section>
  );
}

export function MetadataReviewDialog({
  trackId,
  batchId,
  onClose,
  onApplied,
}: {
  trackId?: string;
  batchId?: string;
  onClose: () => void;
  onApplied?: () => void | Promise<void>;
}) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => openModalDialog(dialog.current), []);
  return (
    <dialog
      className="metadata-review-dialog"
      ref={dialog}
      aria-label={t('metadataReview.dialogAria')}
      onCancel={(e) => {
        e.preventDefault();
        if (!busy && e.target === e.currentTarget) onClose();
      }}
    >
      <DialogTitleBar
        title={t('metadataReview.headingTitle')}
        closeLabel={t('metadataReview.closeAria')}
        onClose={onClose}
        disabled={busy}
      />
      <MetadataReviewWorkbench
        initialTrackId={trackId}
        initialBatchId={batchId}
        onApplied={onApplied}
        onBusy={setBusy}
      />
    </dialog>
  );
}
