import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { favoritePodcastEpisode } from './podcast-remote';
import { isEpisodeFavorited, type PodcastEpisodeTrackSource } from './podcast-track';
import { episodeId } from './podcast-progress';

export function useEpisodeFavorites(
  currentTrackId: string | undefined,
  notice: (message: string) => void,
) {
  const { t } = useTranslation();
  const [restoredId] = useState(() => episodeId(currentTrackId));
  const [changes, setChanges] = useState(new Map<string, boolean>());
  const [pending, setPending] = useState(new Map<string, boolean>());

  // Fresh episodes carry their flag. Only a queue restored on startup may be stale.
  useEffect(() => {
    if (!restoredId) return;
    const controller = new AbortController();
    api<{ ids: string[] }>('/podcasts/favorites/ids', { signal: controller.signal })
      .then(({ ids }) => {
        if (controller.signal.aborted) return;
        setChanges((previous) =>
          previous.has(restoredId)
            ? previous
            : new Map(previous).set(restoredId, ids.includes(restoredId)),
        );
      })
      .catch(() => {
        // Offline restoration keeps the saved episode flag.
      });
    return () => controller.abort();
  }, [restoredId]);

  const isFavorite = useCallback(
    (episode: Pick<PodcastEpisodeTrackSource, 'id' | 'favorite' | 'favorited' | 'loved'>) =>
      pending.get(episode.id) ?? changes.get(episode.id) ?? isEpisodeFavorited(episode),
    [pending, changes],
  );

  async function toggle(id: string, loved: boolean, feedback: 'toast' | 'inline' = 'toast') {
    if (pending.has(id)) return;
    setPending((previous) => new Map(previous).set(id, !loved));
    try {
      const result = await favoritePodcastEpisode(id, !loved);
      setChanges((previous) => new Map(previous).set(id, result.favorite));
      if (feedback === 'toast')
        notice(result.favorite ? t('podcasts.favoriteAdded') : t('podcasts.favoriteRemoved'));
    } catch {
      notice(t('podcasts.favoriteUpdateFailed'));
    } finally {
      setPending((previous) => {
        const next = new Map(previous);
        next.delete(id);
        return next;
      });
    }
  }

  function applyMany(ids: string[], value: boolean) {
    setChanges((previous) => {
      const next = new Map(previous);
      for (const id of ids) next.set(id, value);
      return next;
    });
  }

  return { isFavorite, pending, toggle, applyMany };
}

export type EpisodeFavorites = ReturnType<typeof useEpisodeFavorites>;
