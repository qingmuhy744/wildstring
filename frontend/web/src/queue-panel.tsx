import { EmptyState } from './ui/feedback';
import { ControlRow, Select } from './ui/controls';
import { Icon } from './icons';
import { ReorderHandle } from './reorder-handle';
import { motion, useIsPresent } from 'motion/react';
import { useOverlayMotion, useSurfaceMotion } from './ui/motion';
import { useId, useRef, useLayoutEffect } from 'react';
import { useTranslation } from 'react-i18next';
import { artist } from './api';
import type { CastController } from './cast';
import type { Player } from './player';
import { PlaybackIndicator } from './playback-indicator';
import type { PodcastOrder } from './podcast-continuation';

export function QueuePanel({
  player,
  cast,
  onClose,
  onNotice,
  embedded = false,
}: {
  player: Player;
  cast?: CastController;
  onClose: () => void;
  onNotice: (message: string) => void;
  embedded?: boolean;
}) {
  const present = useIsPresent();
  const { reorder } = useSurfaceMotion();
  const overlay = useOverlayMotion({ x: '100%' });
  const { t } = useTranslation();
  const instruction = useId();
  const closeButton = useRef<HTMLButtonElement>(null);
  useLayoutEffect(() => {
    if (embedded || !present) return;
    const trigger = document.activeElement;
    closeButton.current?.focus({ preventScroll: true });
    return () => {
      if (
        trigger instanceof HTMLElement &&
        trigger.isConnected &&
        (document.activeElement === document.body ||
          document.activeElement?.closest('.queue-panel'))
      )
        trigger.focus({ preventScroll: true });
    };
  }, [embedded, present]);
  const isPodcast = Boolean((cast?.activeTrack ?? player.current)?.podcast_id) && !embedded;
  const casting = !!cast?.activeTargetId;
  const queue = casting ? (cast.remoteQueue?.tracks ?? player.queue) : player.queue;
  const entries = casting ? queue.map((track, id) => ({ id, track })) : player.queueEntries;
  const index = casting ? (cast.remoteQueue?.index ?? -1) : player.index;
  const preview = isPodcast ? player.podcastPreview : [];
  const preference = player.podcastPreference;
  const auto = preference.order !== 'off' && preference.autoContinue !== false;
  const manualAfterCurrent = player.queue
    .slice(player.index + 1)
    .some((track) => track.podcast_queue_origin !== 'auto');

  const list = useRef<HTMLOListElement>(null);
  function locateCurrent(focus: boolean) {
    const row = list.current?.querySelector('[aria-current="true"]');
    row?.scrollIntoView({ block: isPodcast ? 'nearest' : 'center' });
    if (focus)
      row?.querySelector<HTMLButtonElement>('.track-title')?.focus({ preventScroll: true });
  }
  useLayoutEffect(() => {
    if (present) locateCurrent(false);
  }, [present]);

  const restoreFocus = useRef<HTMLElement | null>(null);
  useLayoutEffect(() => {
    const control = restoreFocus.current;
    if (!control) return;
    restoreFocus.current = null;
    const target = control.matches(':disabled')
      ? control.closest('li')?.querySelector<HTMLElement>('.reorder-grip')
      : control;
    target?.focus({ preventScroll: true });
    target?.scrollIntoView({ block: 'nearest' });
  }, [player.queueEntries]);

  function move(from: number, to: number) {
    if (from === to) return;
    const focused = document.activeElement;
    if (focused instanceof HTMLElement && focused.closest('.queue-panel li'))
      restoreFocus.current = focused;
    player.move(from, to);
    onNotice(t('queuePanel.orderAdjusted'));
  }
  return (
    <motion.aside
      {...(embedded ? {} : overlay)}
      onKeyDown={(event) => {
        if (!embedded && event.key === 'Escape' && !event.defaultPrevented) {
          event.preventDefault();
          event.stopPropagation();
          onClose();
        }
      }}
      data-reorder-scroll={isPodcast ? '' : undefined}
      data-music-queue={!isPodcast ? '' : undefined}
      inert={!present}
      aria-hidden={!present || undefined}
      className={`queue-panel ${embedded ? 'embedded-queue' : ''}`}
      aria-label={t(isPodcast ? 'podcastStage.upNextAria' : 'queuePanel.ariaLabel')}
    >
      <ControlRow size="md" className="queue-heading">
        <div>
          <h2>
            {t(
              isPodcast
                ? 'podcastStage.upNextTitle'
                : player.heart
                  ? player.heart.recommended
                    ? 'queuePanel.heartActive'
                    : 'queuePanel.heartAfter'
                  : 'queuePanel.title',
            )}{' '}
            <small>{queue.length}</small>
          </h2>
        </div>
        {!isPodcast && index >= 0 && queue.length > 1 && (
          <button className="text-button queue-locate" onClick={() => locateCurrent(true)}>
            <Icon name="music" />
            {t('queuePanel.locateCurrent')}
          </button>
        )}
        <button
          ref={closeButton}
          className="panel-close"
          onClick={onClose}
          aria-label={t('queuePanel.close')}
        >
          <Icon name="close" />
        </button>
      </ControlRow>
      <p className="sr-only" id={instruction}>
        {t('queuePanel.reorderInstruction')}
      </p>
      {queue.length ? (
        <motion.ol
          layoutScroll
          ref={list}
          data-reorder-scroll={isPodcast ? undefined : ''}
          onKeyDown={(event) => {
            if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
            if (!(event.target instanceof Element) || !event.target.matches('.track-title')) return;
            const row = event.target.closest('li')!;
            const target =
              event.key === 'ArrowDown'
                ? row.nextElementSibling
                : event.key === 'ArrowUp'
                  ? row.previousElementSibling
                  : event.key === 'Home'
                    ? event.currentTarget.firstElementChild
                    : event.key === 'End'
                      ? event.currentTarget.lastElementChild
                      : undefined;
            if (target === undefined) return;
            event.preventDefault();
            target?.querySelector<HTMLButtonElement>('.track-title')?.focus();
          }}
        >
          {entries.map((entry, i) => {
            const { track } = entry;
            return (
              <motion.li
                layout={casting ? false : 'position'}
                layoutDependency={entries}
                transition={reorder}
                key={entry.id}
                aria-current={i === index ? 'true' : undefined}
                className={i === index ? 'selected' : ''}
              >
                {!casting && (
                  <ReorderHandle
                    index={i}
                    label={t('order.drag', { index: i + 1 })}
                    drop={(gap) => move(i, gap > i ? gap - 1 : gap)}
                    step={(direction) => {
                      const to = i + direction;
                      if (to >= 0 && to < entries.length) move(i, to);
                    }}
                  />
                )}
                <span className="queue-index">
                  {i === index ? (
                    <PlaybackIndicator
                      playing={casting ? cast.playing : player.playing}
                      buffering={
                        casting ? cast.activeState?.state === 'buffering' : player.buffering
                      }
                    />
                  ) : (
                    i + 1
                  )}
                </span>
                <button
                  className="track-title"
                  title={track.title}
                  onClick={() =>
                    casting && cast.remoteQueue
                      ? cast.selectRemoteQueueItem(i)
                      : player.start(queue, i)
                  }
                >
                  <strong>{track.title}</strong>
                  <small>{artist(track)}</small>
                </button>
                {!casting && (
                  <>
                    <span
                      className="queue-reorder"
                      role="group"
                      aria-label={t('queuePanel.adjustIndex', { index: i + 1 })}
                    >
                      <button
                        className="icon-button"
                        disabled={i === 0}
                        onClick={() => move(i, i - 1)}
                        aria-label={t('queuePanel.moveUpIndex', { index: i + 1 })}
                        aria-describedby={instruction}
                      >
                        <Icon name="up" />
                      </button>
                      <button
                        className="icon-button"
                        disabled={i === player.queue.length - 1}
                        onClick={() => move(i, i + 1)}
                        aria-label={t('queuePanel.moveDownIndex', { index: i + 1 })}
                        aria-describedby={instruction}
                      >
                        <Icon name="down" />
                      </button>
                    </span>
                    <button
                      className="icon-button"
                      disabled={i === index}
                      onClick={() => player.remove(i)}
                      aria-label={t('queuePanel.removeIndex', { index: i + 1 })}
                    >
                      <Icon name="close" />
                    </button>
                  </>
                )}
              </motion.li>
            );
          })}
        </motion.ol>
      ) : (
        <EmptyState title={t('queuePanel.emptyHint')} />
      )}
      {isPodcast && !casting && player.podcastLine === 'show' && (
        <div
          className="queue-podcast-continuation"
          role="group"
          aria-label={t('queuePanel.autoContinueAria')}
        >
          <ControlRow size="sm" className="queue-continuation-header">
            <strong>{t('queuePanel.autoContinue')}</strong>
            <Select
              aria-label={t('queuePanel.orderAria')}
              value={!auto ? 'off' : preference.order}
              onValueChange={(selectedValue) =>
                player.setPodcastPreference({
                  ...preference,
                  order: selectedValue as PodcastOrder,
                })
              }
              items={[
                { value: 'follow', label: t('queuePanel.orderFollow') },
                { value: 'asc', label: t('queuePanel.orderAsc') },
                { value: 'desc', label: t('queuePanel.orderDesc') },
                { value: 'off', label: t('queuePanel.orderOff') },
              ]}
            />
          </ControlRow>
          {preview.length > 0 ? (
            <div className="queue-continuation-list">
              {preview.map((track, idx) => (
                <div className="queue-continuation-item" key={`${track.id}-${idx}`}>
                  <span className="queue-index">{player.queue.length + idx + 1}</span>
                  <button
                    type="button"
                    className="track-title"
                    onClick={() =>
                      manualAfterCurrent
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
                    <small>
                      {t('queuePanel.autoContinueArtist', {
                        artist: artist(track),
                      })}
                    </small>
                  </button>
                  <button
                    type="button"
                    className="icon-button"
                    onClick={() => {
                      player.enqueue(track);
                      onNotice(t('queuePanel.addedToQueueNotice'));
                    }}
                    aria-label={t('queuePanel.addToQueueAria', {
                      title: track.title,
                    })}
                    title={t('queuePanel.addToQueueTitle')}
                  >
                    <Icon name="add" />
                  </button>
                  <button
                    type="button"
                    className="icon-button"
                    onClick={() => player.dismissPodcastPreview(track.id)}
                    aria-label={t('queuePanel.dismissPreviewAria', {
                      title: track.title,
                    })}
                    title={t('queuePanel.dismissPreviewTitle')}
                  >
                    <Icon name="close" />
                  </button>
                </div>
              ))}
            </div>
          ) : (
            <p className="muted queue-continuation-empty">
              {!auto ? t('queuePanel.autoContinueDisabled') : t('queuePanel.noMoreEpisodes')}
            </p>
          )}
        </div>
      )}
    </motion.aside>
  );
}
