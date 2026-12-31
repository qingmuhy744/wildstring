import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import type { ArchiveHit } from './agent-api';
import { ApiError, time } from './api';
import { Icon } from './icons';
import { Button } from './ui/controls';
import { errorFeedback } from './workspace-ui';

export function ArchiveCard({
  hit,
  onOpen,
}: {
  hit: ArchiveHit;
  onOpen: (signal: AbortSignal) => Promise<void>;
}) {
  const { t } = useTranslation();
  const titleId = useId();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<ReactNode>();
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  const playAt = (seconds: number) =>
    t('assistant.archive.playAt', { time: time(seconds).padStart(5, '0') });
  let title: string;
  let action: string;
  let play = true;
  if (hit.kind === 'podcast') {
    title = [hit.podcast_title, hit.episode_title, hit.speaker].filter(Boolean).join(' · ');
    action = hit.start_sec == null ? t('podcasts.playEpisode') : playAt(hit.start_sec);
  } else if (hit.kind === 'lyrics') {
    title = [hit.title, hit.artist].filter(Boolean).join(' · ');
    action = t('assistant.archive.playSong');
  } else if (hit.kind === 'audiobook' || hit.format === 'audiobook') {
    title =
      hit.book_title +
      ' · ' +
      (hit.chapter_title || t('bookshelf.chapterAt', { number: hit.chapter_index + 1 }));
    action = playAt(hit.start_sec);
  } else {
    const location =
      hit.format === 'pdf'
        ? t('pdf.page', { number: hit.page + 1 })
        : t('bookshelf.chapterAt', { number: hit.spine_index + 1 });
    title = hit.book_title + ' · ' + location;
    action = t('assistant.archive.openPage');
    play = false;
  }

  async function open() {
    const controller = new AbortController();
    request.current = controller;
    setLoading(true);
    setError(null);
    try {
      await onOpen(controller.signal);
    } catch (reason) {
      if (!controller.signal.aborted)
        setError(
          reason instanceof ApiError && reason.status === 403
            ? t('companion.denied')
            : errorFeedback(reason),
        );
    } finally {
      setLoading(false);
    }
  }

  return (
    <li className="archive-card">
      <strong id={titleId}>{title}</strong>
      <p>{hit.snippet}</p>
      <Button size="sm" aria-describedby={titleId} loading={loading} onClick={open}>
        {play && <Icon name="play" />}
        {action}
      </Button>
      {error && <div role="alert">{error}</div>}
    </li>
  );
}
