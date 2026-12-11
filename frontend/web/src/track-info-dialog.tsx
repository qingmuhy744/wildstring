import { useEffect, useId, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import type { Track } from './api';
import { Cover } from './cover';
import { DialogCloseButton } from './dialog-close';

export type TrackFilter = 'tag' | 'genre' | 'label';

const creditRoles = [
  ['vocalist', 'vocalists', 'library.roleVocalist'],
  ['lyricist', 'lyricists', 'library.roleLyricist'],
  ['composer', 'composers', 'library.roleComposer'],
  ['arranger', 'arrangers', 'library.roleArranger'],
  ['album_artist', 'album_artists', 'library.roleAlbumArtist'],
  ['artist', 'artists', 'library.roleArtist'],
] as const;

export function TrackInfoDialog({
  track,
  onClose,
  onFilter,
  onArtist,
  onAlbum,
  onEdit,
}: {
  track: Track;
  onClose: () => void;
  onFilter: (filter: TrackFilter, value: string) => void;
  onArtist: (name: string, role: string) => void;
  onAlbum: () => void;
  onEdit?: () => void;
}) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  const title = useId();
  useEffect(() => {
    const node = dialog.current;
    node?.showModal();
    return () => node?.close();
  }, []);
  const dates = [
    ['metadataEditor.fieldReleaseDate', track.release_date],
    ['metadataEditor.fieldOriginalDate', track.original_date],
    ['metadataEditor.fieldCatalogNumber', track.catalog_number],
  ] as const;
  const filterRows = [
    ['tag', 'metadataEditor.fieldTags', track.tags, 128],
    ['genre', 'metadataEditor.fieldGenres', track.genres, 128],
    ['label', 'metadataEditor.fieldLabel', track.label ? [track.label] : [], 256],
  ] as const;
  const hasFields =
    dates.some(([, value]) => value) || filterRows.some(([, , values]) => values?.length);
  const hasDetails =
    hasFields ||
    creditRoles.slice(0, 4).some(([, field]) => track[field]?.length) ||
    track.description;
  const hasCredits = creditRoles.some(([, field]) => track[field]?.length);
  return (
    <dialog
      ref={dialog}
      className="modal-dialog scroll-dialog track-info-dialog"
      aria-labelledby={title}
      onCancel={(event) => {
        event.preventDefault();
        event.stopPropagation();
        onClose();
      }}
    >
      <header className="scroll-dialog-header editor-heading">
        <h2 id={title}>{t('trackInfo.title')}</h2>
        <DialogCloseButton aria-label={t('trackInfo.close')} onClick={onClose} />
      </header>
      <div className="scroll-dialog-body track-info-content">
        <div className="track-info-heading">
          <Cover trackId={track.id} title={track.title} source={track.cover_url} />
          <div>
            <h3>{track.title}</h3>
            {track.artist_credit && track.artist_credit !== track.artists?.join(' / ') && (
              <p className="muted">{track.artist_credit}</p>
            )}
            {track.album_id ? (
              <button type="button" className="track-info-link" onClick={onAlbum}>
                {track.album || t('library.unknownAlbum')}
              </button>
            ) : track.album ? (
              <p className="muted">{track.album}</p>
            ) : null}
          </div>
        </div>
        {!hasDetails && <p className="muted">{t('trackInfo.empty')}</p>}
        {hasFields && (
          <dl className="track-info-fields">
            {dates.map(([key, value]) =>
              value ? (
                <div key={key}>
                  <dt>{t(key)}</dt>
                  <dd>{value}</dd>
                </div>
              ) : null,
            )}
            {filterRows.map(([filter, key, values, maxLength]) =>
              values?.length ? (
                <div key={key}>
                  <dt>{t(key)}</dt>
                  <dd className="track-info-values">
                    {values.map((value) =>
                      value.length <= maxLength ? (
                        <button
                          key={value}
                          type="button"
                          className="track-info-chip"
                          onClick={() => onFilter(filter, value)}
                        >
                          {value}
                        </button>
                      ) : (
                        <span key={value}>{value}</span>
                      ),
                    )}
                  </dd>
                </div>
              ) : null,
            )}
          </dl>
        )}
        {hasCredits && (
          <section className="track-info-section">
            <h4>{t('trackInfo.credits')}</h4>
            <dl className="track-info-fields">
              {creditRoles.map(([role, field, label]) =>
                track[field]?.length ? (
                  <div key={role}>
                    <dt>{t(label)}</dt>
                    <dd className="track-info-values">
                      {track[field].map((name) => (
                        <button
                          key={name}
                          type="button"
                          className="track-info-link"
                          onClick={() => onArtist(name, role)}
                        >
                          {name}
                        </button>
                      ))}
                    </dd>
                  </div>
                ) : null,
              )}
            </dl>
          </section>
        )}
        {track.description && (
          <section className="track-info-section">
            <h4>{t('metadataEditor.fieldDescription')}</h4>
            <p className="track-info-description">{track.description}</p>
          </section>
        )}
      </div>
      {onEdit && (
        <footer className="scroll-dialog-footer track-info-footer">
          <button type="button" onClick={onEdit}>
            {t('trackActions.editTrack')}
          </button>
        </footer>
      )}
    </dialog>
  );
}
