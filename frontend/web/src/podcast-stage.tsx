import { Icon } from './icons';
import { ControlRow, Select } from './ui/controls';
import {
  NotesTimeline,
  PodcastTranscript,
  useEpisodeTranscript,
  type Segment,
} from './podcast-transcript';
import type { CastController } from './cast';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { time } from './api';
import { Cover } from './cover';
import i18n from './i18n';
import type { Player } from './player';
import type { PodcastOrder } from './podcast-continuation';
import { renderPodcastDescription, useEpisodeDescription } from './podcast-description';
import { episodeId as rawEpisodeId } from './podcast-progress';
function date(value?: string | null) {
  const parsed = Date.parse(value || '');
  return Number.isFinite(parsed)
    ? new Intl.DateTimeFormat(i18n.language, {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
      }).format(parsed)
    : i18n.t('podcastStage.dateNotProvided');
}

function PlaybackSource({ player }: { player: Player }) {
  const { t } = useTranslation();
  const show = player.current?.album;
  const source =
    player.podcastLine === 'queue'
      ? t('podcastStage.followingQueue')
      : show && t('podcastStage.followingShow', { show });
  return source ? (
    <span className="programme-source" title={source}>
      {source}
    </span>
  ) : null;
}

function Upcoming({ player }: { player: Player }) {
  const { t } = useTranslation();
  const queued = player.queue
    .map((track, index) => ({ track, index }))
    .filter((entry) => entry.index > player.index && entry.track.podcast_queue_origin !== 'auto');
  const followsQueue = player.podcastLine === 'queue';
  const preview = player.podcastPreview;
  const preference = player.podcastPreference;
  const auto = preference.order !== 'off' && preference.autoContinue !== false;
  const direction =
    preference.order === 'follow' ? player.current?.podcast_list_order || 'desc' : preference.order;
  return (
    <aside className="episode-upcoming" aria-label={t('podcastStage.upNextAria')}>
      <header className="programme-heading">
        <div className="programme-heading-main">
          <h2>
            {t('podcastStage.upNextTitle')} <small>{queued.length + preview.length}</small>
          </h2>
          {!followsQueue && (
            <span className="programme-status">
              {direction === 'off' || !auto
                ? t('podcastStage.statusAutoOff')
                : direction === 'asc'
                  ? t('podcastStage.statusOldestFirst')
                  : t('podcastStage.statusNewestFirst')}
            </span>
          )}
          <PlaybackSource player={player} />
        </div>
        {!followsQueue && (
          <div className="programme-settings">
            <label>
              <span className="sr-only">{t('podcastStage.playbackOrderAria')}</span>
              <Select
                aria-label={t('podcastStage.playbackOrderAria')}
                value={!auto ? 'off' : preference.order}
                onValueChange={(selectedValue) =>
                  player.setPodcastPreference({
                    ...preference,
                    order: selectedValue as PodcastOrder,
                  })
                }
                items={[
                  { value: 'follow', label: t('podcastStage.orderFollow') },
                  { value: 'asc', label: t('podcastStage.orderAsc') },
                  { value: 'desc', label: t('podcastStage.orderDesc') },
                  { value: 'off', label: t('podcastStage.orderOff') },
                ]}
              />
            </label>
            <label className="programme-unplayed">
              <input
                type="checkbox"
                checked={preference.skipCompleted}
                onChange={(event) =>
                  player.setPodcastPreference({
                    ...preference,
                    skipCompleted: event.target.checked,
                  })
                }
              />
              {t('podcastStage.skipCompleted')}
            </label>
          </div>
        )}
      </header>
      {(player.podcastSync === 'error' || player.podcastPreferenceFailed) && (
        <div className="programme-sync" role="status">
          <p>{t('podcastStage.syncFailedNotice')}</p>
          <button type="button" onClick={player.retryPodcastSync}>
            {t('podcastStage.retry')}
          </button>
        </div>
      )}
      {player.podcastSync === 'conflict' && (
        <div className="programme-sync" role="status">
          <p>{t('podcastStage.queueConflictNotice')}</p>
          <ControlRow className="programme-sync-actions">
            <button type="button" onClick={() => void player.useServerPodcastQueue()}>
              {t('podcastStage.useServerQueue')}
            </button>
            <button type="button" onClick={() => void player.overwritePodcastQueue()}>
              {t('podcastStage.overwriteWithLocalQueue')}
            </button>
          </ControlRow>
        </div>
      )}
      <div className="programme-list">
        {queued.length > 0 && (
          <section aria-label={t('podcastInbox.inboxTitle')}>
            {preview.length > 0 && <h3>{t('podcastInbox.inboxTitle')}</h3>}
            <ol>
              {queued.map(({ track, index }, i) => (
                <li
                  key={`${track.id}-${index}`}
                  draggable
                  onDragStart={(event) => {
                    event.dataTransfer.setData('text/plain', String(index));
                    event.dataTransfer.effectAllowed = 'move';
                  }}
                  onDragOver={(event) => event.preventDefault()}
                  onDrop={(event) => {
                    event.preventDefault();
                    const from = Number(event.dataTransfer.getData('text/plain'));
                    if (Number.isInteger(from)) player.move(from, index);
                  }}
                >
                  <span className="programme-number">{String(i + 1).padStart(2, '0')}</span>
                  <button
                    className="programme-track"
                    onClick={() => player.start(player.queue, index)}
                  >
                    <strong>{track.title}</strong>
                    <span>
                      {track.podcast_queue_origin === 'rule'
                        ? t('podcastStage.originRule')
                        : t('podcastStage.originManual')}{' '}
                      · {time(track.duration_ms / 1000)}
                      {track.podcast_position_seconds
                        ? t('podcastStage.listenedProgress', {
                            time: time(track.podcast_position_seconds),
                          })
                        : ` · ${date(track.release_date)}`}
                    </span>
                  </button>
                  <span
                    className="programme-reorder"
                    role="group"
                    aria-label={t('podcastStage.adjustQueuedAria', { title: track.title })}
                  >
                    <button
                      type="button"
                      aria-label={t('podcastStage.moveUpQueuedAria', { title: track.title })}
                      disabled={i === 0}
                      onClick={() => player.move(index, queued[i - 1].index)}
                    >
                      <Icon name="up" />
                    </button>
                    <button
                      type="button"
                      aria-label={t('podcastStage.moveDownQueuedAria', { title: track.title })}
                      disabled={i === queued.length - 1}
                      onClick={() => player.move(index, queued[i + 1].index)}
                    >
                      <Icon name="down" />
                    </button>
                  </span>
                  <button
                    className="programme-remove"
                    aria-label={t('podcastStage.removeQueuedAria', { title: track.title })}
                    onClick={() => player.remove(index)}
                  >
                    <Icon name="close" />
                  </button>
                </li>
              ))}
            </ol>
          </section>
        )}
        {preview.length > 0 && (
          <section aria-label={t('podcastStage.autoContinuationSectionAria')}>
            <h3>{t('podcastStage.autoContinuationHeading')}</h3>
            <ol>
              {preview.map((track, i) => (
                <li key={`${track.id}-${i}`}>
                  <span className="programme-number">
                    {String(queued.length + i + 1).padStart(2, '0')}
                  </span>
                  <button
                    className="programme-track"
                    onClick={() =>
                      queued.length
                        ? player.playNext(track)
                        : player.start(
                            [{ ...track, podcast_queue_origin: 'auto' }],
                            0,
                            undefined,
                            true,
                            true,
                          )
                    }
                  >
                    <strong>{track.title}</strong>
                    <span>
                      {time(track.duration_ms / 1000)}
                      {track.podcast_position_seconds
                        ? t('podcastStage.listenedProgress', {
                            time: time(track.podcast_position_seconds),
                          })
                        : ` · ${date(track.release_date)}`}
                    </span>
                  </button>
                  <button
                    className="programme-remove"
                    aria-label={t('podcastStage.dismissPreviewAria', { title: track.title })}
                    onClick={() => player.dismissPodcastPreview(track.id)}
                  >
                    <Icon name="close" />
                  </button>
                </li>
              ))}
            </ol>
          </section>
        )}
        {!queued.length && !preview.length && (
          <p className="programme-empty">
            {followsQueue
              ? t('podcastStage.queueEnd')
              : !auto
                ? t('podcastStage.emptyQueueOff')
                : player.podcastQueueStatus === 'loading'
                  ? t('podcastStage.emptyQueueLoading')
                  : player.podcastQueueStatus === 'error'
                    ? t('podcastStage.emptyQueueError')
                    : t('podcastStage.emptyQueueNoMore')}
          </p>
        )}
      </div>
    </aside>
  );
}

export function PodcastStage({
  player,
  cast,
  active,
  showQueue,
  onReadingChapters,
  onOpenPodcast,
  onPreview,
  onImage,
}: {
  player: Player;
  cast?: CastController;
  active: boolean;
  showQueue: boolean;
  onReadingChapters: (visible: boolean) => void;
  onOpenPodcast?: (id: string) => void;
  onPreview: () => void;
  onImage: (image: HTMLImageElement | null) => void;
}) {
  const { t } = useTranslation();
  const track = cast?.activeTrack ?? player.current!;
  const duration = (cast?.duration ?? player.duration) || track.duration_ms / 1000;
  const canSeek = !cast || !!cast.activeDevice?.capabilities.can_seek;
  const reader = useRef<HTMLDivElement>(null);
  const position = cast?.position ?? player.position;
  const [transcriptFor, setTranscriptFor] = useState<string | null>(null);
  const transcript = transcriptFor === track.id;
  const [pinned, setPinned] = useState(false);
  const [loaded, setLoaded] = useState<{ episode: string; segments: Segment[] } | null>(null);
  const session = useEpisodeTranscript(transcript ? rawEpisodeId(track.id) : null);
  const hasLocalOverride = loaded?.episode === track.id;
  const segments = hasLocalOverride
    ? loaded.segments
    : (session.remote?.transcript?.segments ?? null);
  const { description, status } = useEpisodeDescription(
    rawEpisodeId(track.id),
    track.podcast_description_truncated ? undefined : (track.description ?? ''),
  );
  useEffect(() => {
    if (description !== undefined && track.podcast_description_truncated && !cast) {
      player.refreshTrack({ ...track, description, podcast_description_truncated: false });
    }
  }, [description, track, cast]);
  const timeline = new Map<number, string>();
  const seek = canSeek
    ? (seconds: number) => (cast ? void cast.seekRemote(seconds) : player.seek(seconds))
    : undefined;
  const notes = renderPodcastDescription(description ?? '', {
    duration,
    timeline: transcript ? timeline : undefined,
    onTimecode: seek,
  });
  const [focusFor, setFocusFor] = useState<string | null>(null);
  const focused = transcript && !!segments && focusFor === track.id;
  const hasChapters = transcript && !!segments && timeline.size > 0;
  useEffect(() => {
    if (!transcript || showQueue) setFocusFor(null);
  }, [transcript, showQueue]);
  const chapterList = useRef<HTMLDivElement>(null);
  useEffect(() => {
    onReadingChapters(hasChapters);
  }, [hasChapters, onReadingChapters]);
  useEffect(() => {
    if (transcript) return;
    const root = reader.current!;
    const observer = new IntersectionObserver(
      ([entry]) =>
        setPinned(
          !entry.isIntersecting &&
            entry.boundingClientRect.bottom <= root.getBoundingClientRect().top,
        ),
      { root },
    );
    observer.observe(root.querySelector('.episode-notes-episode-title')!);
    return () => observer.disconnect();
  }, [track.id, transcript]);
  const [away, setAway] = useState(false);
  useEffect(() => {
    const root = hasChapters ? chapterList.current : reader.current;
    setAway(false);
    if (!root) return;
    const codes = Array.from(root.querySelectorAll<HTMLElement>('[data-timecode]'))
      .map((node) => ({ node, seconds: Number(node.dataset.timecode) }))
      .sort((a, b) => b.seconds - a.seconds);
    if (!active || !codes.length) return;
    let current: HTMLElement | undefined;
    const observer = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) if (entry.target === current) setAway(!entry.isIntersecting);
      },
      { root },
    );
    const update = () => {
      const time = position.read();
      const next = codes.find((code) => code.seconds <= time)?.node;
      if (current === next) return;
      current?.removeAttribute('aria-current');
      observer.disconnect();
      current = next;
      if (current) {
        current.setAttribute('aria-current', 'time');
        observer.observe(current);
      } else setAway(false);
    };
    update();
    const unsubscribe = position.subscribe(update);
    return () => {
      unsubscribe();
      observer.disconnect();
      current?.removeAttribute('aria-current');
    };
  }, [
    active,
    position,
    track.id,
    description,
    duration,
    canSeek,
    transcript,
    segments,
    hasChapters,
    showQueue,
  ]);
  const backToSection = away && (
    <button
      type="button"
      className="article-return"
      onClick={() => {
        const root = hasChapters ? chapterList.current : reader.current;
        root?.querySelector('[aria-current="time"]')?.scrollIntoView({
          behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : 'smooth',
          block: 'center',
        });
      }}
    >
      {t('podcastStage.jumpSection')}
    </button>
  );
  return (
    <div
      className={transcript && segments ? 'podcast-stage reading-transcript' : 'podcast-stage'}
      data-focused={focused || undefined}
    >
      <div className="episode-art-column">
        <button
          type="button"
          className="episode-artwork"
          aria-label={t('nowPlaying.viewCoverLarge')}
          onClick={onPreview}
        >
          <Cover
            crossfade
            trackId={track.id}
            entityId={track.podcast_id}
            source={track.cover_url}
            size={768}
            onImage={onImage}
          />
        </button>
        {hasChapters && !showQueue && (
          <aside
            className="episode-upcoming episode-chapters"
            aria-label={t('podcastStage.timeline')}
          >
            <header className="programme-heading">
              <h2>{t('podcastStage.timeline')}</h2>
              {backToSection}
            </header>
            <div className="episode-transcript" ref={chapterList}>
              <NotesTimeline timeline={timeline} seek={seek} />
            </div>
          </aside>
        )}
        {showQueue &&
          (cast ? (
            <aside className="episode-upcoming" aria-label={t('podcastStage.upNextAria')}>
              <header className="programme-heading">
                <div className="programme-heading-main">
                  <h2>{t('podcastStage.upNextTitle')}</h2>
                  {track.id === player.current?.id && <PlaybackSource player={player} />}
                </div>
              </header>
              <div className="programme-list">
                <ol>
                  {cast.remoteQueue?.tracks.map((item, index) => (
                    <li key={index}>
                      <span className="programme-number">{String(index + 1).padStart(2, '0')}</span>
                      <button
                        className="programme-track"
                        aria-current={cast.remoteQueue?.index === index ? 'true' : undefined}
                        onClick={() => cast.selectRemoteQueueItem(index)}
                      >
                        <strong>{item.title}</strong>
                        <span>{time(item.duration_ms / 1000)}</span>
                      </button>
                    </li>
                  ))}
                </ol>
              </div>
            </aside>
          ) : (
            <Upcoming player={player} />
          ))}
      </div>
      <article className="episode-content" aria-label={t('podcastStage.episodeContentAria')}>
        <div className="episode-notes-edition">
          <div className="episode-notes-modes">
            <button type="button" aria-pressed={!transcript} onClick={() => setTranscriptFor(null)}>
              {t('podcastStage.notes')}
            </button>
            <button
              type="button"
              aria-pressed={transcript}
              onClick={() => setTranscriptFor(track.id)}
            >
              {t('podcastStage.transcript')}
            </button>
          </div>
          {!hasChapters && backToSection}
          {transcript || pinned ? (
            <span className="pinned-episode" title={track.title}>
              {track.title}
            </span>
          ) : (
            <time>{date(track.release_date)}</time>
          )}
          {transcript && segments && (
            <button
              type="button"
              className="transcript-focus"
              aria-pressed={focused}
              onClick={() => {
                if (!focused && showQueue) onReadingChapters(true);
                if (focused && !hasChapters) onReadingChapters(false);
                setFocusFor(focused ? null : track.id);
              }}
            >
              {t(focused ? 'podcastStage.exitFocus' : 'podcastStage.focus')}
            </button>
          )}
        </div>
        <div
          ref={reader}
          className={transcript ? 'episode-notes-reader is-transcript' : 'episode-notes-reader'}
          key={track.id + transcript}
          tabIndex={0}
          aria-label={t(
            transcript ? 'podcastStage.transcript' : 'podcastStage.episodeDescriptionAria',
          )}
        >
          {!transcript && (
            <header className="episode-notes-article-header">
              <h1 className="episode-notes-episode-title">{track.title}</h1>
              <div className="episode-notes-byline">
                {track.podcast_id && onOpenPodcast ? (
                  <button
                    type="button"
                    className="stage-show-link"
                    aria-label={t('organizeIntake.openShow', {
                      name: track.album || t('podcastStage.podcastShowDefault'),
                    })}
                    onClick={() => onOpenPodcast(track.podcast_id!)}
                  >
                    {track.album || t('podcastStage.podcastShowDefault')}
                  </button>
                ) : (
                  <span>{track.album || t('podcastStage.podcastShowDefault')}</span>
                )}
                <span>
                  {time(duration)} · {track.format.toUpperCase()}
                </span>
              </div>
            </header>
          )}
          <div className="episode-notes-body">
            {transcript ? (
              <PodcastTranscript
                segments={segments}
                hasLocalOverride={hasLocalOverride}
                session={session}
                onLoad={(rows) => setLoaded(rows ? { episode: track.id, segments: rows } : null)}
                timeline={segments ? undefined : timeline}
                position={position}
                seek={seek}
              />
            ) : status ? (
              status
            ) : description ? (
              notes
            ) : (
              <p>{t('podcastStage.noDescriptionText')}</p>
            )}
          </div>
        </div>
      </article>
    </div>
  );
}
