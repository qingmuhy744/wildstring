import { PodcastCover } from './podcast-cover';
import { PodcastTranscript, useEpisodeTranscript } from './podcast-transcript';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { DialogTitleBar } from './dialog-title-bar';
import { openModalDialog } from './modal-dialog';
import { Icon } from './icons';
import { renderPodcastDescription, useEpisodeDescription } from './podcast-description';
import type { EpisodeFavorites } from './podcast-favorites';
import type { PodcastEpisode, PodcastSummary } from './podcasts';
import './podcast-episode-dialog.css';

export function PodcastEpisodeDialog({
  episode,
  initialTranscript,
  podcast,
  date,
  duration,
  onClose,
  onPlay,
  onQueue,
  onSave,
  favorites,
}: {
  episode: PodcastEpisode;
  initialTranscript: boolean;
  podcast: PodcastSummary;
  date: string;
  duration: string;
  onClose: () => void;
  onPlay: () => void;
  onQueue: (next: boolean) => void;
  onSave: () => void;
  favorites: EpisodeFavorites;
}) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  const [transcript, setTranscript] = useState(initialTranscript);
  const { description, status } = useEpisodeDescription(
    transcript ? null : episode.id,
    episode.description_truncated ? undefined : (episode.description ?? ''),
  );
  const session = useEpisodeTranscript(transcript ? episode.id : null);
  useEffect(() => openModalDialog(dialog.current), []);
  const extension = new URL(episode.audio_url, location.href).pathname.match(
    /\.(mp3|m4a|aac|ogg|opus|flac|wav|webm)$/i,
  )?.[1];
  const isFavorited = favorites.isFavorite(episode);
  return (
    <dialog
      ref={dialog}
      className="podcast-episode-dialog"
      aria-labelledby="podcast-episode-heading"
      onCancel={(event) => {
        if (event.target === event.currentTarget) onClose();
      }}
      onClick={(event) => {
        if (event.target === event.currentTarget) {
          const bounds = event.currentTarget.getBoundingClientRect();
          if (
            event.clientX < bounds.left ||
            event.clientX > bounds.right ||
            event.clientY < bounds.top ||
            event.clientY > bounds.bottom
          )
            onClose();
        }
      }}
    >
      <DialogTitleBar
        title={t('podcastEpisodeDialog.title')}
        closeLabel={t('podcastEpisodeDialog.closeDetails')}
        onClose={onClose}
      />
      <header className="episode-dialog-header">
        <div className="episode-dialog-identity">
          <div className="episode-dialog-cover" aria-hidden="true">
            <PodcastCover src={podcast.cover_url} />
          </div>
          <div className="episode-dialog-heading">
            <span className="episode-dialog-programme">{podcast.title}</span>
            <h2 id="podcast-episode-heading">{episode.title}</h2>
          </div>
        </div>
        <div className="episode-dialog-meta">
          {date && <span>{t('podcastEpisodeDialog.publishedAt', { date })}</span>}
          {duration && <span>{t('podcastEpisodeDialog.duration', { duration })}</span>}
          <span className="episode-dialog-availability">
            {episode.download_status === 'downloaded'
              ? t('podcastEpisodeDialog.serverDownloaded')
              : t('podcastEpisodeDialog.onlineAudio')}
          </span>
        </div>
      </header>
      <section
        className="episode-dialog-description"
        aria-label={t(
          transcript ? 'podcastStage.transcript' : 'podcastEpisodeDialog.descriptionAriaLabel',
        )}
        tabIndex={0}
      >
        <div className="episode-dialog-views">
          <button type="button" aria-pressed={!transcript} onClick={() => setTranscript(false)}>
            {t('podcastEpisodeDialog.descriptionHeading')}
          </button>
          <button type="button" aria-pressed={transcript} onClick={() => setTranscript(true)}>
            {t('podcastStage.transcript')}
          </button>
        </div>
        {transcript ? (
          <PodcastTranscript
            session={session}
            segments={session.remote?.transcript?.segments ?? null}
          />
        ) : (
          status ||
          renderPodcastDescription(description ?? '') || (
            <p>{t('podcastEpisodeDialog.noDescription')}</p>
          )
        )}
      </section>
      <footer className="episode-dialog-footer">
        <div className="episode-dialog-playback">
          <button type="button" className={transcript ? undefined : 'primary'} onClick={onPlay}>
            <Icon name="play" />
            {t('podcastEpisodeDialog.playEpisode')}
          </button>
          <button type="button" onClick={() => onQueue(true)}>
            <Icon name="next" />
            {t('podcastEpisodeDialog.playNext')}
          </button>
          <button type="button" onClick={() => onQueue(false)}>
            <Icon name="queue" />
            {t('podcastEpisodeDialog.addToQueue')}
          </button>
        </div>
        <div className="episode-dialog-files">
          <a
            href={`/api/v1/podcasts/episodes/${encodeURIComponent(episode.id)}/stream?download=1`}
            download
            title={t('podcastEpisodeDialog.downloadTooltip')}
          >
            <Icon name="download" />
            {extension
              ? t('podcastEpisodeDialog.downloadExtension', { extension: extension.toUpperCase() })
              : t('podcastEpisodeDialog.downloadAudio')}
          </a>
          <button
            type="button"
            aria-pressed={isFavorited}
            className={`episode-favorite-btn${isFavorited ? ' active' : ''}`}
            disabled={favorites.pending.has(episode.id)}
            onClick={() => void favorites.toggle(episode.id, isFavorited)}
            title={
              isFavorited
                ? t('podcastEpisodeDialog.unfavoriteTooltip')
                : t('podcastEpisodeDialog.favoriteTooltip')
            }
          >
            <Icon name="heart" />
            {isFavorited
              ? t('podcastEpisodeDialog.unfavorite')
              : t('podcastEpisodeDialog.favorite')}
          </button>
          <button type="button" className="episode-save-btn" onClick={onSave}>
            {episode.resource_saved
              ? t('podcastEpisodeDialog.unsaveResource')
              : t('podcastEpisodeDialog.saveToServer')}
          </button>
        </div>
      </footer>
    </dialog>
  );
}
