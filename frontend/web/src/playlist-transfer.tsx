import { useState } from 'react';
import { LoadingPlaceholder } from './ui/feedback';
import { useTranslation } from 'react-i18next';
import { api, artist, type Playlist, type Track } from './api';
import { useContinuousBrowse } from './continuous-browse';
import { Icon } from './icons';
import { DesktopDialog } from './shortcuts';

export type PlaylistTransfer =
  | { kind: 'search'; target: Playlist }
  | { kind: 'copy'; source: Playlist }
  | { kind: 'tracks'; tracks: Track[] };

export function PlaylistTransferDialog({
  transfer,
  playlists,
  loading,
  failed,
  reload,
  close,
  saved,
}: {
  transfer: PlaylistTransfer;
  playlists: Playlist[];
  loading: boolean;
  failed: boolean;
  reload: () => void;
  close: () => void;
  saved: (list: Playlist) => void;
}) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [creating, setCreating] = useState(false);
  const [name, setName] = useState('');
  const [query, setQuery] = useState('');
  const [chosen, setChosen] = useState(new Set<string>());
  const searching = transfer.kind === 'search';
  const results = useContinuousBrowse<Track>({
    enabled: searching,
    path: '/tracks?' + new URLSearchParams({ q: query.trim() }),
    identity: query.trim(),
  });
  const title = searching
    ? t('library.addSongs')
    : transfer.kind === 'copy'
      ? t('library.copyPlaylist')
      : t('trackActions.addToPlaylist');

  async function save(target?: Playlist) {
    setBusy(true);
    setError('');
    const input =
      transfer.kind === 'copy'
        ? { source_playlist_id: transfer.source.id, source_version: transfer.source.version }
        : { track_ids: searching ? [...chosen] : transfer.tracks.map((track) => track.id) };
    try {
      const list = await api<Playlist>(
        target ? `/playlists/${target.id}/tracks?include_unavailable=true` : '/playlists',
        {
          method: 'POST',
          body: JSON.stringify(
            target
              ? { version: target.version, ...input }
              : { name: name.trim(), kind: 'manual', ...input },
          ),
        },
      );
      saved(list);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('library.addFailed'));
      setBusy(false);
      reload();
    }
  }

  return (
    <DesktopDialog title={title} className="playlist-transfer" close={close} busy={busy}>
      {searching ? (
        <>
          <header>
            <input
              type="search"
              data-initial-focus=""
              placeholder={t('nav.searchAll')}
              aria-label={t('nav.searchLabel')}
              value={query}
              maxLength={256}
              disabled={busy}
              onChange={(event) => setQuery(event.target.value)}
            />
          </header>
          <div className="playlist-choices" key={query.trim()}>
            {results.page?.items.map((track) => (
              <label key={track.id}>
                <input
                  type="checkbox"
                  disabled={busy}
                  checked={chosen.has(track.id)}
                  onChange={(event) => {
                    const next = new Set(chosen);
                    if (event.target.checked) next.add(track.id);
                    else next.delete(track.id);
                    setChosen(next);
                  }}
                />
                <span className="ellipsis">
                  {track.title}
                  <small className="ellipsis">
                    {[artist(track), track.album].filter(Boolean).join(' · ')}
                  </small>
                </span>
              </label>
            ))}
            {results.error ? (
              <p role="alert">
                {results.error} <button onClick={results.retry}>{t('library.retryLoad')}</button>
              </p>
            ) : results.busy || results.loading ? (
              <LoadingPlaceholder as="p" role="status">
                {t('library.loadingMore')}
              </LoadingPlaceholder>
            ) : !results.page?.items.length ? (
              <p role="status">{t('library.noMatchTracks')}</p>
            ) : (
              results.hasNext && (
                <button onClick={() => void results.loadNext()}>{t('library.loadMore')}</button>
              )
            )}
          </div>
        </>
      ) : (
        <div className="playlist-choices">
          {creating ? (
            <form
              id="create-with-songs"
              onSubmit={(event) => {
                event.preventDefault();
                void save();
              }}
            >
              <label>
                {t('playlistEditor.nameLabel')}
                <input
                  autoFocus
                  required
                  maxLength={120}
                  disabled={busy}
                  value={name}
                  onChange={(event) => setName(event.target.value)}
                />
              </label>
            </form>
          ) : (
            <>
              <button onClick={() => setCreating(true)} disabled={busy}>
                <Icon name="add" />
                {t('trackActions.newPlaylist')}
              </button>
              {failed ? (
                <p role="alert">
                  {t('library.playlistsLoadFailed')}{' '}
                  <button onClick={reload}>{t('library.retryLoad')}</button>
                </p>
              ) : loading ? (
                <LoadingPlaceholder as="p" role="status">
                  {t('library.loadingMore')}
                </LoadingPlaceholder>
              ) : (
                playlists.map((list) => (
                  <button key={list.id} onClick={() => void save(list)} disabled={busy}>
                    <Icon name="playlist" />
                    <span className="ellipsis">{list.name}</span>
                  </button>
                ))
              )}
            </>
          )}
        </div>
      )}
      {error && <div role="alert">{error}</div>}
      <footer>
        <span>{t('library.skipDuplicates')}</span>
        {searching && (
          <button
            className="primary"
            disabled={busy || !chosen.size}
            onClick={() => void save(transfer.target)}
          >
            {busy ? t('library.adding') : t('library.addCount', { count: chosen.size })}
          </button>
        )}
        {creating && (
          <>
            <button disabled={busy} onClick={() => setCreating(false)}>
              {t('common.cancel')}
            </button>
            <button
              type="submit"
              form="create-with-songs"
              className="primary"
              disabled={!name.trim() || busy}
            >
              {busy ? t('library.adding') : t('library.createAndAdd')}
            </button>
          </>
        )}
      </footer>
    </DesktopDialog>
  );
}
