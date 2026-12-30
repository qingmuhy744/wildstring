import { BookCoverCard, PageHeader, SectionHeader } from './ui/presentation';
import { ControlRow } from './ui/controls';
import { LoadingPlaceholder } from './ui/feedback';
import { useLayoutEffect, type ReactNode, type RefObject } from 'react';
import { useTranslation } from 'react-i18next';
import { artist, type Album, type Track } from './api';
import type { Book } from './book-session';
import type { CastController } from './cast';
import { Cover } from './cover';
import { PlaybackGlyph } from './playback-glyph';
import { Icon } from './icons';
import type { Player } from './player';
import { queueTrack, type QueueEpisode } from './podcast-remote';
import { useSharingResource, useSpaces, type Sharing } from './sharing';

interface Home {
  resume_track: Track | null;
  position_ms: number;
  resume_episode: QueueEpisode | null;
  resume_book: Book | null;
  episodes: QueueEpisode[];
  albums: Album[];
  books: Book[];
}

export interface HomeProps {
  restoreScroll: RefObject<number | null>;
  sharing: ReturnType<typeof useSharingResource<Sharing>>;
  owner: boolean;
  player: Player;
  cast: CastController;
  playingBookId?: string;
  onBook: (book: Book, resume: boolean) => void;
  onAlbum: (album: Album) => void;
  onPodcasts: () => void;
  onAssistant?: () => void;
  onDisplay: () => void;
  onOpenMusicLibraries: () => void;
}

function BookArtwork({ book }: { book: Book }) {
  return (
    <BookCoverCard
      className="home-book-cover"
      title={book.title}
      author={book.authors?.join(' · ')}
      src={book.has_cover ? `/api/v1/books/${book.id}/cover` : undefined}
      progress={
        book.resume_kind === 'listening'
          ? book.listening_progress?.overall_ratio
          : book.reading_progress?.overall_ratio
      }
    />
  );
}

export function HomeRecommendations({
  player,
  cast,
  playingBookId,
  onAlbum,
  onBook,
  onAssistant,
  onPodcasts,
  sharing,
  owner,
  onDisplay,
  onOpenMusicLibraries,
  restoreScroll,
  musicPending,
  dailyEmpty,
  children,
}: HomeProps & { musicPending: boolean; dailyEmpty: boolean; children: ReactNode }) {
  const { t } = useTranslation();
  const spaces = useSpaces();
  const { data, loading, error, refresh } = useSharingResource<Home>('/recommendations/home');
  useLayoutEffect(() => {
    if (restoreScroll.current === null || loading || musicPending) return;
    window.scrollTo({ top: restoreScroll.current, behavior: 'instant' });
    restoreScroll.current = null;
  }, [loading, musicPending, restoreScroll]);

  const casting = !!cast.activeTargetId;
  const current = casting ? cast.activeTrack : player.current;
  const playing = casting ? cast.playing : player.wantsPlayback;
  const localTrack =
    current &&
    !current.podcast_id &&
    current.status === 'available' &&
    spaces.some(
      (space) => space.kind === 'music' && space.displayed && space.id === current.library_id,
    ) &&
    (playing || (casting ? cast.position : player.position).read() > 0) &&
    (casting || !player.audio.current?.ended)
      ? current
      : null;
  const track = localTrack ?? data?.resume_track;
  const episode = data?.resume_episode;
  const book = data?.resume_book;
  const resume = track || episode || book;
  const bookProgress =
    book?.resume_kind === 'reading' ? book.reading_progress : book?.listening_progress;
  const updates = data?.episodes;
  const showMusic = !!children && (!dailyEmpty || !data || data.albums.length > 0 || !!track);
  const empty =
    sharing.data && data && !resume && !updates?.length && !showMusic && !data.books.length;
  const hidden = spaces.some((space) => !space.displayed);

  function playbackButton(item: Track, subtitle: string, continuing = false) {
    const active = item.id === current?.id && !player.activeBookId;
    const pause = active && playing;
    return (
      <button
        key={item.id}
        className="home-row"
        title={item.title}
        aria-pressed={pause}
        aria-label={t(
          pause ? 'discover.home.pause' : continuing ? 'discover.home.play' : 'discover.row.play',
          { title: item.title },
        )}
        onClick={() => {
          if (active && (item.podcast_id || localTrack)) {
            if (casting) void cast.toggleRemote();
            else player.toggle();
          } else if (item.podcast_id) void player.playPodcastEpisode(item);
          else if (localTrack)
            void player.start(player.queue, player.index, player.position.read());
          else void player.start([item], 0, data!.position_ms / 1000);
        }}
      >
        <Cover
          trackId={item.id}
          source={item.cover_url}
          title={item.podcast_id && item.album ? item.album : item.title}
        />
        <span>
          <strong>{item.title}</strong>
          <small>{subtitle}</small>
        </span>
        <PlaybackGlyph playing={pause} buffering={active && player.buffering} />
      </button>
    );
  }

  return (
    <section className="completion-page music-discovery" aria-label={t('views.discover')}>
      <PageHeader title={t('views.discover')} className="discovery-hero sharing-line sharing-row">
        {onAssistant && (
          <button className="home-assistant" onClick={onAssistant}>
            <Icon name="assistant" />
            {t('discover.home.assistant')}
          </button>
        )}
      </PageHeader>
      {sharing.error && (
        <p role="alert" className="error">
          {t('organizeIntake.loadMusicFailed')}{' '}
          <button onClick={sharing.refresh}>{t('discover.reload')}</button>
        </p>
      )}
      {loading && (
        <LoadingPlaceholder role="status" className="home-loading">
          {t('discover.daily.preparing')}
        </LoadingPlaceholder>
      )}
      {error && (
        <p role="alert" className="error">
          {t('discover.messages.loadError')}{' '}
          <button onClick={refresh}>{t('discover.reload')}</button>
        </p>
      )}
      {resume && (
        <section className="home-section" aria-label={t('discover.home.resume')}>
          <SectionHeader title={t('discover.home.resume')} />
          <div className="home-rows home-continue">
            {track && playbackButton(track, artist(track), true)}
            {episode && playbackButton(queueTrack(episode), episode.podcast_title, true)}
            {book && (
              <button
                className="home-row"
                onClick={() => onBook(book, true)}
                title={book.title}
                aria-pressed={
                  book.resume_kind === 'listening' ? playingBookId === book.id : undefined
                }
              >
                <BookArtwork key={book.id} book={book} />
                <span>
                  <strong>{book.title}</strong>
                  <small>
                    {t(
                      book.resume_kind === 'reading'
                        ? 'bookshelf.continueReading'
                        : playingBookId === book.id
                          ? 'playerPage.pause'
                          : 'bookshelf.continueListening',
                    )}
                    {bookProgress?.chapter_title && ` · ${bookProgress.chapter_title}`}
                  </small>
                </span>
                {book.resume_kind === 'reading' ? (
                  <Icon name="chevron" />
                ) : (
                  <PlaybackGlyph playing={playingBookId === book.id} buffering={false} />
                )}
              </button>
            )}
          </div>
        </section>
      )}
      {showMusic && children}
      {!!updates?.length && (
        <section className="home-section">
          <SectionHeader title={t('discover.home.episodes')} />
          <div className="home-rows">
            {updates.map((item) => playbackButton(queueTrack(item), item.podcast_title))}
          </div>
        </section>
      )}
      <div className="home-additions">
        {!!data?.albums.length && (
          <section className="home-section">
            <SectionHeader title={t('discover.home.albums')} />
            <div className="home-grid">
              {data.albums.map((album) => (
                <button key={album.id} title={album.title} onClick={() => onAlbum(album)}>
                  <Cover trackId={album.cover_track_id} title={album.title} size={320} />
                  <strong>{album.title}</strong>
                  <small>{album.artists.join(' / ') || t('library.unknownArtist')}</small>
                </button>
              ))}
            </div>
          </section>
        )}
        {!!data?.books.length && (
          <section className="home-section">
            <SectionHeader title={t('discover.home.books')} />
            <div className="home-grid">
              {data.books.map((item) => (
                <button key={item.id} title={item.title} onClick={() => onBook(item, false)}>
                  <BookArtwork book={item} />
                  <strong>{item.title}</strong>
                  <small>{item.authors?.join(' / ') || t('bookshelf.unknownAuthor')}</small>
                </button>
              ))}
            </div>
          </section>
        )}
      </div>
      {empty && (
        <div className="workspace-empty">
          <p>
            {t(
              hidden
                ? 'discover.home.hidden'
                : !owner && !spaces.length
                  ? 'discover.home.noAccess'
                  : 'discover.home.empty',
            )}
          </p>
          <ControlRow className="home-empty-actions">
            {hidden && <button onClick={onDisplay}>{t('settings.display')}</button>}
            {owner && !hidden && (
              <button onClick={onOpenMusicLibraries}>{t('organizeIntake.manageMusic')}</button>
            )}
            {spaces.some((space) => space.kind === 'podcast' && space.displayed) && (
              <button onClick={onPodcasts}>{t('settings.openPodcasts')}</button>
            )}
          </ControlRow>
        </div>
      )}
    </section>
  );
}
