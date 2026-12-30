import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { libraryUser } from './library-context';
import { DialogTitleBar } from './dialog-title-bar';
import { openModalDialog } from './modal-dialog';
import type { ReviewTrack } from './metadata-review';

type Candidate = ReviewTrack['suggestions'][number];
export type CoverChoice = {
  sha256: string;
  album: boolean;
};
type Preview = { url: string; sha256: string };
type Result = Preview | 'missing' | 'error' | 'denied';
type Cover = Preview & { source: Candidate; providers: Set<string> };

async function preview(source: Candidate, library: string, signal: AbortSignal): Promise<Result> {
  const owner = libraryUser();
  const response = await fetch(
    `/api/v1/manage/providers/suggestions/${encodeURIComponent(source.id)}/cover-preview`,
    {
      headers: {
        'X-Wildstring-Client': 'web',
        'X-Wildstring-Library': library,
        'X-Wildstring-Account': owner,
      },
      signal: AbortSignal.any([signal, AbortSignal.timeout(20000)]),
    },
  );
  if (response.status === 204 || response.status === 410) return 'missing';
  if (response.status === 403 || response.status === 401) return 'denied';
  const sha256 = response.headers.get('X-Cover-SHA256');
  if (!response.ok || !sha256) return 'error';
  const url = URL.createObjectURL(await response.blob());
  signal.addEventListener('abort', () => URL.revokeObjectURL(url), { once: true });
  if (signal.aborted || owner !== libraryUser()) {
    URL.revokeObjectURL(url);
    return 'denied';
  }
  const image = new Image();
  image.src = url;
  await image.decode();
  return { url, sha256 };
}

export function useReviewCovers(track?: ReviewTrack) {
  const sources = useMemo(
    () => track?.suggestions.filter((source) => source.cover_url) ?? [],
    [track?.suggestions],
  );
  const [results, setResults] = useState(new Map<Candidate, Result>());
  const request = useRef<AbortController | null>(null);

  function fetchPreview(source: Candidate) {
    const { signal } = request.current!;
    void preview(source, track!.library_id, signal)
      .catch(() => 'error' as const)
      .then((result) => {
        if (!signal.aborted) setResults((state) => new Map(state).set(source, result));
      });
  }

  useEffect(() => {
    const controller = new AbortController();
    request.current = controller;
    setResults(new Map());
    sources.forEach(fetchPreview);
    return () => controller.abort();
  }, [sources]);

  const covers = new Map<string, Cover>();
  const pending: Candidate[] = [],
    failed: Candidate[] = [];
  let denied = false;
  for (const source of sources) {
    const value = results.get(source);
    if (!value) pending.push(source);
    else if (value === 'denied') denied = true;
    else if (value === 'error') failed.push(source);
    else if (value !== 'missing') {
      const cover = covers.get(value.sha256) ?? { ...value, source, providers: new Set<string>() };
      cover.providers.add(source.provider);
      source.match.cover_providers?.forEach((id) => cover.providers.add(id));
      covers.set(value.sha256, cover);
    }
  }
  return {
    covers,
    pending,
    failed,
    denied,
    missing: !!sources.length && !covers.size && !pending.length && !failed.length && !denied,
    retry(source: Candidate) {
      const remaining = new Map(results);
      remaining.delete(source);
      setResults(remaining);
      fetchPreview(source);
    },
  };
}

function FullCover({ src, title, onClose }: { src: string; title: string; onClose: () => void }) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => openModalDialog(dialog.current), []);
  return (
    <dialog
      ref={dialog}
      className="review-full-cover"
      aria-label={title}
      onCancel={(e) => {
        e.preventDefault();
        e.stopPropagation();
        onClose();
      }}
    >
      <DialogTitleBar title={title} onClose={onClose} />
      {failed ? (
        <div className="review-empty" role="alert">
          {t('metadataReview.coverLoadError')}
          <button onClick={() => setFailed(false)}>{t('sourcePlugins.retry')}</button>
        </div>
      ) : (
        <img src={src} alt={title} onError={() => setFailed(true)} />
      )}
    </dialog>
  );
}

export function ReviewCovers({
  track,
  names,
  previews,
  choice,
  onChange,
  disabled,
}: {
  track: ReviewTrack;
  names: Record<string, string>;
  previews: ReturnType<typeof useReviewCovers>;
  choice?: CoverChoice;
  onChange: (choice?: CoverChoice) => void;
  disabled: boolean;
}) {
  const { t } = useTranslation();
  const [zoom, setZoom] = useState<{ src: string; title: string }>();
  const { covers, pending, failed, retry } = previews;
  if (!covers.size && !pending.length && !failed.length) return null;
  const current = track.has_cover
    ? `/api/v1/tracks/${encodeURIComponent(track.id)}/cover?v=${track.metadata_version}`
    : '';
  return (
    <section className="review-cover-section">
      <h4>{t('metadataReview.covers')}</h4>
      <div
        className="review-covers"
        role="radiogroup"
        aria-label={t('metadataReview.coverChoices')}
      >
        {[undefined, ...covers.values()].map((cover) => {
          const labels = cover
            ? Array.from(cover.providers, (id) => names[id] || id)
            : [t('metadataReview.keepCover')];
          const name = labels.join(' / ');
          const url = cover?.url ?? (current && current + '&size=320');
          const original = cover
            ? `/api/v1/manage/providers/suggestions/${encodeURIComponent(cover.source.id)}/cover-preview?size=original`
            : current + '&size=768';
          return (
            <div className="review-cover" key={cover?.sha256 ?? 'current'}>
              <label>
                {url ? (
                  <img
                    className="review-cover-frame"
                    src={url}
                    alt={
                      cover
                        ? t('metadataReview.candidateCoverAlt', { name })
                        : t('metadataReview.currentCoverAlt')
                    }
                  />
                ) : (
                  <span className="review-cover-frame">{t('metadataReview.noCover')}</span>
                )}
                <span className="review-cover-option">
                  <input
                    type="radio"
                    name="review-cover"
                    aria-label={name}
                    disabled={disabled}
                    checked={choice?.sha256 === cover?.sha256}
                    onChange={() => onChange(cover && { sha256: cover.sha256, album: false })}
                  />
                  <span className="review-cover-providers">
                    {labels.map((label, index) => (
                      <span key={label}>
                        {label}
                        {index < labels.length - 1 && ' /'}
                      </span>
                    ))}
                  </span>
                </span>
              </label>
              {url && (
                <button
                  className="review-cover-zoom"
                  aria-label={t('metadataReview.zoomCover')}
                  title={name}
                  onClick={() =>
                    setZoom({
                      src: original,
                      title: cover ? name : t('metadataReview.currentCoverAlt'),
                    })
                  }
                >
                  <svg
                    width="16"
                    height="16"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                    aria-hidden="true"
                  >
                    <path d="M14 4h6v6m0-6-7 7M4 14v6h6m-6 0 7-7" />
                  </svg>
                </button>
              )}
            </div>
          );
        })}
        {pending.map((source) => (
          <div key={source.id} className="review-cover-frame" role="status">
            {t('metadataReview.coverLoading')}
          </div>
        ))}
        {failed.map((source) => (
          <div key={source.id} className="review-cover">
            <div className="review-cover-frame" role="alert">
              {t('metadataReview.coverLoadError')}
              <button onClick={() => retry(source)}>{t('sourcePlugins.retry')}</button>
            </div>
            <span className="review-cover-option">{names[source.provider] || source.provider}</span>
          </div>
        ))}
      </div>
      {choice && track.album_id && track.album_track_count > 1 && (
        <label className="check-label">
          <input
            type="checkbox"
            disabled={disabled}
            checked={choice.album}
            onChange={(e) => onChange({ ...choice, album: e.target.checked })}
          />
          {t('metadataReview.applyCoverToAlbumTracks', {
            album: track.album,
            count: track.album_track_count,
          })}
        </label>
      )}
      {zoom && <FullCover {...zoom} onClose={() => setZoom(undefined)} />}
    </section>
  );
}
