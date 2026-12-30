import { Select } from './ui/controls';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, type Lyrics } from './api';
import { errorFeedback } from './workspace-ui';

export type ReviewLyric = {
  id: string;
  plugin_id: string;
  file_version: string;
  lyrics_version: number;
  match: { title: string; artists: string[] };
  normalized: Lyrics;
};
type Comparison = {
  current: Lyrics;
  items: ReviewLyric[];
  sources: { id: string; name: string }[];
};

function lines(lyrics: Lyrics) {
  return lyrics.lines
    .map((line) => [line.text, line.translation, line.romanization].filter(Boolean).join('\n'))
    .join('\n');
}

export function ReviewLyrics({
  trackId,
  libraryId,
  fileVersion,
  disabled,
  onApply,
  onDenied,
}: {
  trackId: string;
  libraryId: string;
  fileVersion: string;
  disabled: boolean;
  onApply: (candidate: ReviewLyric) => void;
  onDenied: () => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [comparison, setComparison] = useState<Comparison>();
  const [error, setError] = useState<unknown>();
  const [index, setIndex] = useState(0);
  const [retry, setRetry] = useState(0);

  useEffect(() => {
    if (!open || comparison) return;
    const controller = new AbortController();
    const options = { libraryId, signal: controller.signal };
    const root = `/manage/tracks/${encodeURIComponent(trackId)}`;
    setError(undefined);
    void Promise.all([
      api<{ effective: Lyrics; version: number }>(root + '/lyrics', options),
      api<Pick<Comparison, 'items' | 'sources'>>(root + '/online-lyrics', options),
    ])
      .then(([record, result]) => {
        if (!controller.signal.aborted)
          setComparison({
            current: record.effective,
            sources: result.sources,
            items: result.items.filter(
              (item) => item.lyrics_version === record.version && item.file_version === fileVersion,
            ),
          });
      })
      .catch((reason) => {
        if (controller.signal.aborted) return;
        if (reason instanceof ApiError && reason.status === 403) onDenied();
        else setError(reason);
      });
    return () => controller.abort();
  }, [trackId, open, retry]);

  const candidate = comparison?.items[index];
  const name = (item: ReviewLyric) =>
    [
      comparison?.sources.find((source) => source.id === item.plugin_id)?.name || item.plugin_id,
      item.match.title,
      item.match.artists.join(' / '),
    ]
      .filter(Boolean)
      .join(' · ');
  return (
    <section className="review-lyrics">
      <div className="review-section-heading">
        <h4>{t('metadataReview.lyrics')}</h4>
        <button aria-expanded={open} onClick={() => setOpen(!open)}>
          {t(open ? 'metadataReview.collapseLyrics' : 'metadataReview.expandLyrics')}
        </button>
      </div>
      {open &&
        (error ? (
          <div className="error" role="alert">
            {errorFeedback(error)}
            <button onClick={() => setRetry(retry + 1)}>{t('sourcePlugins.retry')}</button>
          </div>
        ) : !comparison ? (
          <p role="status">{t('sourcePlugins.queryingLyrics')}</p>
        ) : !candidate ? (
          <p role="status">{t('sourcePlugins.lyricsNeedSearch')}</p>
        ) : (
          <div className="review-lyric-body">
            <div className="review-section-heading">
              {comparison.items.length > 1 ? (
                <Select
                  aria-label={t('metadataReview.lyricSource')}
                  value={String(index)}
                  disabled={disabled}
                  onValueChange={(selectedValue) => setIndex(Number(selectedValue))}
                  items={comparison.items.map((item, i) => ({
                    value: String(i),
                    label: name(item),
                  }))}
                />
              ) : (
                <span>{name(candidate)}</span>
              )}
              <button disabled={disabled} onClick={() => onApply(candidate)}>
                {t('metadataReview.applyLyrics')}
              </button>
            </div>
            <div className="review-lyric-compare">
              <div>
                <strong>{t('metadataReview.currentLyrics')}</strong>
                <p>{lines(comparison.current) || t('metadataReview.notSet')}</p>
              </div>
              <div>
                <strong>{t('metadataReview.candidateLyrics')}</strong>
                <p>{lines(candidate.normalized)}</p>
              </div>
            </div>
          </div>
        ))}
    </section>
  );
}
