import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, artist, type Track, type TrackPage, type Playlist } from './api';
import { DesktopDialog } from './shortcuts';
import { ReorderHandle } from './reorder-handle';

export function PlaylistReorder({
  playlist,
  filtered,
  updated,
}: {
  playlist: Playlist;
  filtered: boolean;
  updated: (list: Playlist) => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  return (
    <>
      <button
        disabled={filtered}
        aria-describedby={filtered ? 'order-filter' : undefined}
        onClick={() => setOpen(true)}
      >
        {t('order.edit')}
      </button>
      {filtered && (
        <small id="order-filter" className="muted">
          {t('order.filtered')}
        </small>
      )}
      {open && <OrderEditor playlist={playlist} updated={updated} close={() => setOpen(false)} />}
    </>
  );
}

function OrderEditor({
  playlist,
  updated,
  close,
}: {
  playlist: Playlist;
  updated: (list: Playlist) => void;
  close: () => void;
}) {
  const { t } = useTranslation();
  const base = '/playlists/' + playlist.id;
  const [retry, setRetry] = useState(0);
  const [snapshot, setSnapshot] = useState<{ tracks: Track[]; version: number } | null>(null);
  const [tracks, setTracks] = useState<Track[]>([]);
  const [selected, setSelected] = useState(new Set<string>());
  const listRef = useRef<HTMLOListElement>(null);
  const focusAfterMove = useRef<HTMLElement | null>(null);
  useLayoutEffect(() => {
    const handle = focusAfterMove.current;
    focusAfterMove.current = null;
    handle?.focus({ preventScroll: true });
    (handle ?? listRef.current?.querySelector('[data-selected=true]'))?.scrollIntoView({
      block: 'nearest',
    });
  }, [tracks]);
  const anchor = useRef<string | null>(null);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    async function load() {
      // The unfiltered endpoint omits unavailable slots. Only publish a complete snapshot.
      const { version, track_count } = await api<Playlist>(base, { signal });
      const all: Track[] = [];
      do {
        const page = await api<TrackPage>(base + '/tracks?limit=200&offset=' + all.length, {
          signal,
        });
        if (
          page.total !== track_count ||
          page.offset !== all.length ||
          (!page.items.length && all.length < page.total)
        )
          throw new Error();
        all.push(...page.items);
      } while (all.length < track_count);
      const ids = new Set(all.map((track) => track.id));
      if (all.length !== track_count || ids.size !== track_count) throw new Error();
      if (signal.aborted) return;
      setSnapshot({ tracks: all, version });
      setTracks(all);
      setSelected((old) => new Set([...old].filter((id) => ids.has(id))));
    }
    void load().catch((reason) => {
      if (!signal.aborted)
        setError(
          reason instanceof ApiError && reason.status === 403 ? 'order.denied' : 'order.loadFailed',
        );
    });
    return () => controller.abort();
  }, [base, retry]);

  function move(ids: Set<string>, target: 'up' | 'down' | number) {
    if (
      document.activeElement instanceof HTMLElement &&
      document.activeElement.matches('.reorder-grip')
    )
      focusAfterMove.current = document.activeElement;

    if (typeof target === 'number') {
      const moving = tracks.filter((track) => ids.has(track.id));
      const remaining = tracks.filter((track) => !ids.has(track.id));
      const position = tracks.slice(0, target).filter((track) => !ids.has(track.id)).length;
      remaining.splice(position, 0, ...moving);
      setTracks(remaining);
    } else {
      const next = [...tracks];
      const down = target === 'down';
      for (let i = 1; i < next.length; i++) {
        const left = down ? next.length - i - 1 : i - 1;
        if (ids.has(next[left].id) === down && ids.has(next[left + 1].id) !== down)
          [next[left], next[left + 1]] = [next[left + 1], next[left]];
      }
      setTracks(next);
    }
  }
  async function save() {
    if (!snapshot) return;
    setSaving(true);
    setError('');
    try {
      const list = await api<Playlist>(base + '/order', {
        method: 'PUT',
        body: JSON.stringify({
          version: snapshot.version,
          track_ids: tracks.map((track) => track.id),
        }),
      });
      updated(list);
      close();
    } catch (reason) {
      setTracks(snapshot.tracks);
      setError(
        reason instanceof ApiError && reason.status === 409
          ? 'order.conflict'
          : reason instanceof ApiError && reason.status === 403
            ? 'order.denied'
            : 'order.saveFailed',
      );
      setSaving(false);
    }
  }
  const reload = error === 'order.conflict' || error === 'order.loadFailed';
  const disabled = saving || reload || error === 'order.denied';
  const changed = snapshot && tracks.some((track, i) => snapshot.tracks[i].id !== track.id);
  return (
    <DesktopDialog className="order-editor" title={t('order.edit')} close={close} busy={saving}>
      <header>
        <h2>{t('order.edit')}</h2>
        <span className="ellipsis">{playlist.name}</span>
      </header>
      {error && (
        <div role="alert">
          {t(error)}
          {reload && (
            <button
              onClick={() => {
                setError('');
                setSnapshot(null);
                setTracks([]);
                setRetry((n) => n + 1);
              }}
            >
              {t('library.retryLoad')}
            </button>
          )}
        </div>
      )}
      {!snapshot ? (
        !error && <p role="status">{t('order.loading')}</p>
      ) : !tracks.length ? (
        <p role="status">{t('order.empty')}</p>
      ) : (
        <>
          <div className="order-tools">
            <span>{t('order.selected', { count: selected.size })}</span>
            {(['top', 'up', 'down', 'bottom'] as const).map((action) => (
              <button
                key={action}
                disabled={disabled || !selected.size}
                onClick={() =>
                  move(
                    selected,
                    action === 'top' ? 0 : action === 'bottom' ? tracks.length : action,
                  )
                }
              >
                {t('order.' + action)}
              </button>
            ))}
          </div>
          <ol ref={listRef} data-reorder-scroll="">
            {tracks.map((track, i) => {
              function moveRow(target: 'up' | 'down' | number) {
                const ids = selected.has(track.id) ? selected : new Set([track.id]);
                setSelected(ids);
                move(ids, target);
              }
              return (
                <li key={track.id} data-selected={selected.has(track.id)}>
                  <ReorderHandle
                    label={t('order.drag', { index: i + 1 })}
                    index={i}
                    disabled={disabled}
                    drop={moveRow}
                    step={(direction) => moveRow(direction < 0 ? 'up' : 'down')}
                  />
                  <label>
                    <input
                      type="checkbox"
                      checked={selected.has(track.id)}
                      disabled={disabled}
                      onChange={(e) => {
                        const next = new Set(selected);
                        const start = (e.nativeEvent as MouseEvent).shiftKey
                          ? tracks.findIndex((item) => item.id === anchor.current)
                          : -1;
                        if (start < 0) anchor.current = track.id;
                        for (const item of start < 0
                          ? [track]
                          : tracks.slice(Math.min(start, i), Math.max(start, i) + 1)) {
                          if (e.target.checked) next.add(item.id);
                          else next.delete(item.id);
                        }
                        setSelected(next);
                      }}
                    />
                    <span>{i + 1}</span>
                    <strong className="ellipsis">{track.title}</strong>
                    <small className="ellipsis">{artist(track)}</small>
                  </label>
                </li>
              );
            })}
          </ol>
        </>
      )}
      <footer>
        <button disabled={saving} onClick={close}>
          {t('common.cancel')}
        </button>
        <button className="primary" disabled={disabled || !changed} onClick={() => void save()}>
          {t(saving ? 'order.saving' : 'order.save')}
        </button>
      </footer>
    </DesktopDialog>
  );
}
