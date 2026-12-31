import { Select } from './ui/controls';
import { useEffect, useLayoutEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { bindManagementLibrary } from './library-context';
import { getMusicUploadsSnapshot, resetMusicUploadManager } from './upload-manager';
import { readPreference, writePreference } from './user-preferences';
import { type Space, useSharingResource, useSpaces } from './sharing';
import { Pagination } from './track-list';
import { Icon } from './icons';

type Kind = Space['kind'];
type Library = Pick<Space, 'kind' | 'id' | 'name'> & { role: Space['role'] | '' };
export type ManagementScope = {
  libraries: Library[];
  selected?: Library;
  choose: (id: string) => void;
};

export function ManagementRange({
  kind,
  onPodcastScope,
  children,
}: {
  kind: Kind;
  onPodcastScope: (id: string) => void;
  children: (scope: ManagementScope) => ReactNode;
}) {
  const { t } = useTranslation();
  const key = 'wildstring:management-library:' + kind;
  const [choice, setChoice] = useState(() => readPreference(key) ?? '');
  const { data, feedback, refresh } = useSharingResource<{ items: Library[] }>(
    '/manage/library-scopes',
  );
  const grants = useSpaces();
  useEffect(() => {
    window.addEventListener('wildstring:libraries-updated', refresh);
    window.addEventListener('focus', refresh);
    return () => {
      window.removeEventListener('wildstring:libraries-updated', refresh);
      window.removeEventListener('focus', refresh);
    };
  }, [refresh]);
  const libraries = data?.items.filter((l) => l.kind === kind) ?? [];
  const selected = libraries.length === 1 ? libraries[0] : libraries.find((l) => l.id === choice);
  const podcast = kind === 'podcast' && libraries.length > 1 ? (selected?.id ?? '') : '';
  useEffect(() => {
    if (data && kind === 'podcast') onPodcastScope(podcast);
  }, [data, kind, podcast, onPodcastScope]);
  const musicId = selected?.id ?? '';
  const [bound, setBound] = useState<string>();
  useLayoutEffect(() => {
    if (kind !== 'music' || !data) return;
    const uploadLibrary = getMusicUploadsSnapshot().libraryId;
    if (uploadLibrary && (musicId !== uploadLibrary || selected?.role !== 'manager'))
      resetMusicUploadManager();
    const clear = bindManagementLibrary(musicId);
    setBound(musicId);
    return clear;
  }, [data, kind, musicId, selected?.role]);
  function choose(id: string) {
    writePreference(key, id);
    setChoice(id);
  }
  if (!data) return feedback;
  if (kind === 'music' && bound !== musicId) return null;
  const roleKey = grants
    .filter((g) => g.kind === kind)
    .map((g) => g.id + ':' + g.role)
    .join('/');
  return (
    <>
      {libraries.length > 1 && (
        <label className="management-scope">
          <span>{t('sharing.' + kind)}</span>
          <Select
            aria-label={t('manageScope.' + kind)}
            value={selected?.id ?? ''}
            onValueChange={choose}
            items={[
              {
                value: '',
                label: t(
                  kind === 'music'
                    ? 'sharing.allMusic'
                    : kind === 'book'
                      ? 'sharing.allBooks'
                      : 'podcasts.allLibraries',
                ),
              },
              ...libraries.map((l) => ({ value: l.id, label: l.name })),
            ]}
          />
        </label>
      )}
      <div
        key={JSON.stringify([selected?.id, selected?.role, roleKey])}
        className="management-scope-body"
      >
        {children({ libraries, selected, choose })}
      </div>
    </>
  );
}

type Totals = {
  id: string;
  tracks: number;
  albums: number;
  size_bytes: number;
  unavailable: number;
  books: number;
  ebooks: number;
  audiobooks: number;
};
export function LibrarySummary({
  kind,
  scope,
  formatSize,
}: {
  kind: 'music' | 'book';
  scope: ManagementScope;
  formatSize: (value: number) => string;
}) {
  const { t } = useTranslation();
  const { selected, libraries, choose } = scope;
  const query = selected ? '?library_id=' + encodeURIComponent(selected.id) : '';
  const { data, feedback } = useSharingResource<{ items: Totals[] }>(
    '/manage/library-summary/' + kind + query,
  );
  if (!data) return feedback;
  const totals = new Map(data.items.map((row) => [row.id, row]));
  const sum = (field: Exclude<keyof Totals, 'id'>) =>
    data.items.reduce((n, row) => n + row[field], 0);
  const music = kind === 'music';
  const metrics = music
    ? [
        [sum('tracks'), t('management.metricTracks')],
        [sum('albums'), t('management.metricAlbums')],
        [formatSize(sum('size_bytes')), t('management.metricMusicSize')],
        [sum('unavailable'), t('manageScope.unavailable')],
      ]
    : [
        [sum('books'), t('manageScope.books')],
        [sum('ebooks'), t('manageScope.ebooks')],
        [sum('audiobooks'), t('manageScope.audiobooks')],
      ];
  return (
    <>
      <section
        className={music ? 'management-metrics' : 'management-metrics book-scope-metrics'}
        aria-label={t(music ? 'management.libraryOverviewAria' : 'manageScope.catalog')}
      >
        {metrics.map(([n, label]) => (
          <div key={label}>
            <strong>{n}</strong>
            <span>{label}</span>
          </div>
        ))}
      </section>
      {music && !selected && (
        <ul className="scope-breakdown">
          {libraries.map((l) => {
            const row = totals.get(l.id);
            return (
              row && (
                <li key={l.id}>
                  <button onClick={() => choose(l.id)}>
                    <Icon name="music" />
                    <strong>{l.name}</strong>
                    <span>
                      {t('manageScope.trackCount', { count: row.tracks })} ·{' '}
                      {formatSize(row.size_bytes)}
                    </span>
                    <Icon name="chevron" />
                  </button>
                </li>
              )
            );
          })}
        </ul>
      )}
    </>
  );
}

type BookRow = { id: string; library_id: string; title: string; authors: string[] };
export function ManagedBooks({ scope }: { scope: ManagementScope }) {
  const { t } = useTranslation();
  const [draft, setDraft] = useState('');
  const [query, setQuery] = useState('');
  const [offset, setOffset] = useState(0);
  const params = new URLSearchParams({ q: query, limit: '25', offset: String(offset) });
  if (scope.selected) params.set('library_id', scope.selected.id);
  const { data, feedback, loading } = useSharingResource<{
    items: BookRow[];
    limit: number;
    offset: number;
    total: number;
  }>('/manage/books?' + params);
  const names = new Map(scope.libraries.map((l) => [l.id, l.name]));
  return (
    <section className="management-card">
      <div className="management-section-heading">
        <h2>{t('manageScope.catalog')}</h2>
        <form
          className="manage-search"
          onSubmit={(e) => {
            e.preventDefault();
            setQuery(draft.trim());
            setOffset(0);
          }}
        >
          <input
            aria-label={t('manageScope.findBook')}
            value={draft}
            onChange={(e) => setDraft(e.target.value)}
            placeholder={t('manageScope.findBook')}
            maxLength={256}
          />
          <button>{t('manageScope.search')}</button>
        </form>
      </div>
      {!scope.selected && scope.libraries.some((l) => l.role !== 'manager') && (
        <p className="muted">{t('manageScope.limited')}</p>
      )}
      {feedback}
      {!loading &&
        data &&
        (data.total ? (
          <>
            <ul className="manage-track-list">
              {data.items.map((book) => (
                <li key={book.id}>
                  <div>
                    <strong>{book.title}</strong>
                    <span>
                      {[book.authors.join(' / '), names.get(book.library_id)]
                        .filter(Boolean)
                        .join(' · ')}
                    </span>
                  </div>
                </li>
              ))}
            </ul>
            <Pagination page={data} onOffset={setOffset} unit={t('manageScope.bookUnit')} />
          </>
        ) : (
          <p className="muted">{t('manageScope.noBooks')}</p>
        ))}
    </section>
  );
}
