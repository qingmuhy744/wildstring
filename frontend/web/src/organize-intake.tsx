import { Select } from './ui/controls';
import { LoadingPlaceholder } from './ui/feedback';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { BookIntakeQueue } from './book-intake';
import type { BookLibrary } from './bookshelf';
import { IntakePanel } from './intake-panel';
import { selectedLibrary } from './library-context';
import type { MusicLibrary } from './music-libraries';

export type IntakeLocation = { scope?: 'books' | 'music'; bookLibraryId?: string };

export function OrganizeIntake({
  location,
  owner,
  onBookSettings,
  onMusicSettings,
  onMusicLibraries,
}: {
  location: IntakeLocation;
  owner: boolean;
  onBookSettings: () => void;
  onMusicSettings: (id: string) => void;
  onMusicLibraries: () => void;
}) {
  const { t } = useTranslation();
  const [scope, setScope] = useState<IntakeLocation['scope']>();
  const [bookId, setBookId] = useState('');
  const [books, setBooks] = useState<BookLibrary[]>();
  const [music, setMusic] = useState<MusicLibrary[]>();
  const [musicTotal, setMusicTotal] = useState<number>();
  const [bookError, setBookError] = useState(false);
  const [musicError, setMusicError] = useState(false);
  const [bookRevision, setBookRevision] = useState(0);
  const [musicRevision, setMusicRevision] = useState(0);
  const musicSelection = selectedLibrary();
  useEffect(() => {
    const request = new AbortController();
    setBookError(false);
    void api<{ items: BookLibrary[] }>('/book-libraries', { signal: request.signal })
      .then(({ items }) => {
        if (!request.signal.aborted)
          setBooks(
            items.filter((item) => item.role === 'manager' && item.storage_backend !== 'gdrive'),
          );
      })
      .catch(() => {
        if (!request.signal.aborted) setBookError(true);
      });
    return () => request.abort();
  }, [bookRevision]);
  useEffect(() => {
    const request = new AbortController();
    setMusicError(false);
    void api<MusicLibrary[]>('/libraries', { signal: request.signal })
      .then((items) => {
        if (!request.signal.aborted) setMusic(items.filter((item) => item.role === 'manager'));
      })
      .catch(() => {
        if (!request.signal.aborted) setMusicError(true);
      });
    return () => request.abort();
  }, [musicRevision]);
  useEffect(() => {
    const refresh = () => {
      setMusicRevision((value) => value + 1);
      setBookRevision((value) => value + 1);
    };
    window.addEventListener('wildstring:libraries-updated', refresh);
    window.addEventListener('wildstring:library-access-changed', refresh);
    return () => {
      window.removeEventListener('wildstring:libraries-updated', refresh);
      window.removeEventListener('wildstring:library-access-changed', refresh);
    };
  }, []);
  const bookTotal = books?.reduce((sum, item) => sum + (item.pending_skipped_count ?? 0), 0);
  const book =
    books?.find((item) => item.id === (bookId || location.bookLibraryId)) ??
    books?.find((item) => item.pending_skipped_count) ??
    books?.[0];
  const musicLibrary =
    music?.find((item) => item.id === musicSelection) ??
    music?.find((item) => item.storage_backend !== 'gdrive');
  const localMusicId = musicLibrary?.storage_backend !== 'gdrive' ? musicLibrary?.id : undefined;
  const active =
    scope ?? location.scope ?? (bookTotal === 0 && localMusicId && musicTotal ? 'music' : 'books');

  return (
    <section aria-label={t('views.intake')}>
      <div
        className="workspace-tabs organize-intake-scopes"
        role="group"
        aria-label={t('organizeIntake.media')}
      >
        {(['books', 'music'] as const).map((media) => (
          <button key={media} aria-pressed={active === media} onClick={() => setScope(media)}>
            {t(`organizeIntake.${media}`)}{' '}
            <span className="tnum">
              {media === 'books'
                ? (bookTotal ?? '…')
                : localMusicId
                  ? (musicTotal ?? '…')
                  : music
                    ? 0
                    : '…'}
            </span>
          </button>
        ))}
      </div>
      {active === 'books' && (
        <>
          {bookError && (
            <p className="error" role="alert">
              {t('organizeIntake.loadBooksFailed')}{' '}
              <button onClick={() => setBookRevision((value) => value + 1)}>
                {t('organizeIntake.retry')}
              </button>
            </p>
          )}
          {!books && !bookError && (
            <LoadingPlaceholder as="p" className="workspace-empty" role="status">
              {t('organizeIntake.loading')}
            </LoadingPlaceholder>
          )}
          {book && (
            <>
              {books && books.length > 1 && (
                <Select
                  className="organize-book-select tnum"
                  aria-label={t('organizeIntake.books')}
                  value={book.id}
                  onValueChange={setBookId}
                  items={books.map((item) => ({
                    value: item.id,
                    label: `${item.name} (${item.pending_skipped_count ?? 0})`,
                  }))}
                />
              )}
              <BookIntakeQueue
                key={book.id}
                libraryId={book.id}
                onResolved={() => {
                  setScope('books');
                  setBookId(book.id);
                  setBookRevision((value) => value + 1);
                }}
              />
            </>
          )}
          {books && !book && (
            <div className="workspace-empty">
              <p>{t(owner ? 'organizeIntake.noBooksOwner' : 'organizeIntake.noBooksMember')}</p>
              {owner && <button onClick={onBookSettings}>{t('organizeIntake.manageBooks')}</button>}
            </div>
          )}
        </>
      )}
      <div hidden={active !== 'music'}>
        {musicError && (
          <p className="error" role="alert">
            {t('organizeIntake.loadMusicFailed')}{' '}
            <button onClick={() => setMusicRevision((value) => value + 1)}>
              {t('organizeIntake.retry')}
            </button>
          </p>
        )}
        {!music && !musicError && (
          <LoadingPlaceholder as="p" className="workspace-empty" role="status">
            {t('organizeIntake.loading')}
          </LoadingPlaceholder>
        )}
        {localMusicId ? (
          <IntakePanel
            key={localMusicId}
            libraryId={localMusicId}
            showSettings={false}
            onTotalChange={setMusicTotal}
            onOpenSettings={() => onMusicSettings(localMusicId)}
          />
        ) : (
          music && (
            <div className="workspace-empty">
              <p>
                {t(
                  music.length > 0
                    ? 'organizeIntake.driveMusic'
                    : owner
                      ? 'organizeIntake.noMusicOwner'
                      : 'organizeIntake.noMusicMember',
                )}
              </p>
              {owner && (
                <button onClick={onMusicLibraries}>{t('organizeIntake.manageMusic')}</button>
              )}
            </div>
          )
        )}
      </div>
    </section>
  );
}
