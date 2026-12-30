import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, listeningTime, type ListeningSummary, type User } from './api';
import { AccountAvatar } from './avatar';
import type { Favorites } from './favorites';
import { ListeningRankings } from './listening-rankings';
import { offlineTracks } from './offline';
import type { Player } from './player';
import { BrowseShell, Button, PageHeader, ProfileFootprintCard } from './ui';

export function PersonalFootprint({
  user,
  view,
  onOpen,
  player,
  favorites,
}: {
  user: User;
  view: 'profile' | 'stats';
  onOpen: (target: 'listening' | 'stats' | 'offline') => void;
  player: Player;
  favorites: Favorites;
}) {
  const { t } = useTranslation();
  const [stats, setStats] = useState<ListeningSummary>();
  const [failed, setFailed] = useState(false);
  const [revision, setRevision] = useState(0);
  const [offlineCount, setOfflineCount] = useState<number>();
  useEffect(() => {
    const refresh = () => setRevision((n) => n + 1);
    window.addEventListener('wildstring:listening-updated', refresh);
    window.addEventListener('wildstring:library-access-changed', refresh);
    window.addEventListener('online', refresh);
    return () => {
      window.removeEventListener('wildstring:listening-updated', refresh);
      window.removeEventListener('wildstring:library-access-changed', refresh);
      window.removeEventListener('online', refresh);
    };
  }, []);
  useEffect(() => {
    const controller = new AbortController();
    setFailed(false);
    void api<ListeningSummary>('/listening/summary', { signal: controller.signal })
      .then(setStats)
      .catch(() => {
        if (!controller.signal.aborted) setFailed(true);
      });
    return () => controller.abort();
  }, [revision, favorites.change]);
  useEffect(() => {
    if (view !== 'profile') return;
    let active = true;
    const update = () => {
      void offlineTracks()
        .then((records) => {
          if (active) setOfflineCount(records.filter((item) => item.state === 'complete').length);
        })
        .catch(() => {
          if (active) setOfflineCount(undefined);
        });
    };
    update();
    window.addEventListener('wildstring:offline-updated', update);
    return () => {
      active = false;
      window.removeEventListener('wildstring:offline-updated', update);
    };
  }, [view]);

  return (
    <BrowseShell className="footprint-page" header={<PageHeader title={t('views.' + view)} />}>
      {failed && (
        <div className="browse-error" role="alert">
          <span>{t('library.listeningLoadFailed')}</span>
          <Button onClick={() => setRevision((n) => n + 1)}>{t('library.retryLoad')}</Button>
        </div>
      )}
      {view === 'profile' ? (
        <ProfileFootprintCard
          avatar={<AccountAvatar user={user} />}
          name={user.display_name || user.username}
          items={[
            {
              label: t('views.listening'),
              value: stats?.tracks_played ?? '—',
              onClick: () => onOpen('listening'),
            },
            {
              label: t('views.offline'),
              value: offlineCount ?? '—',
              onClick: () => onOpen('offline'),
            },
            {
              label: t('views.stats'),
              value: stats ? listeningTime(stats.listened_ms) : '—',
              onClick: () => onOpen('stats'),
            },
          ]}
        />
      ) : (
        <>
          <div className="listening-summary tnum" aria-label={t('library.listeningStatsAria')}>
            <div>
              <strong>{stats?.play_count ?? '—'}</strong>
              <span data-help={t('library.playCountHelp')}>{t('library.playCount')}</span>
            </div>
            <div>
              <strong>{stats ? listeningTime(stats.listened_ms) : '—'}</strong>
              <span>{t('library.totalListening')}</span>
            </div>
            <div>
              <strong>{stats?.tracks_played ?? '—'}</strong>
              <span>{t('library.tracksPlayed')}</span>
            </div>
            <div>
              <strong>{stats?.favorites ?? '—'}</strong>
              <span>{t('library.favoriteTracks')}</span>
            </div>
          </div>

          <ListeningRankings player={player} favorites={favorites} />
        </>
      )}
    </BrowseShell>
  );
}
