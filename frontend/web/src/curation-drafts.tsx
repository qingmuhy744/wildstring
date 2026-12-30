import type { AgentDraft, Evidence } from './agent-api';
import { useState } from 'react';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { time } from './api';

export function LyricsRevisionPreview({ draft }: { draft: AgentDraft }) {
  const { t } = useTranslation();
  const before = draft.before as {
    title: string;
    artists: string[];
    patches: { index: number; text: string; time_ms: number | null; word_timed: boolean }[];
  };
  const patches = draft.payload.patches as { line_id: string; after: string; reason: string }[];
  return (
    <section className="transcript-review" aria-label={t('lyricsRevision.title')}>
      <strong>{[before.title, ...before.artists].join(' · ')}</strong>
      <table className="workspace-diff">
        <thead>
          <tr>
            <th scope="col">{t('lyricsRevision.line')}</th>
            <th scope="col">{t('agentWorkbench.tableCurrent')}</th>
            <th scope="col">{t('agentWorkbench.tableSuggested')}</th>
          </tr>
        </thead>
        <tbody>
          {patches.map((patch, index) => {
            const line = before.patches[index];
            return (
              <tr key={patch.line_id}>
                <th scope="row" className="tnum">
                  {line.index + 1}
                  {line.time_ms != null && <div>{time(line.time_ms / 1000)}</div>}
                </th>
                <td>{line.text}</td>
                <td>
                  <strong>{patch.after}</strong>
                  <div className="muted">{patch.reason}</div>
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
      {before.patches.some((line) => line.word_timed) && (
        <p className="muted">{t('lyricsRevision.timing')}</p>
      )}
    </section>
  );
}

interface SpeakerAlias {
  cluster_id: string;
  speaker: string;
}

export function TranscriptDraftPreview({ draft }: { draft: AgentDraft }) {
  const { t } = useTranslation();
  const changes = draft.payload as {
    review_scope: 'partial' | 'complete';
    speaker_aliases: SpeakerAlias[];
    patches: { index: number; speaker?: string; text?: string }[];
  };
  const before = draft.before as {
    book_title?: string;
    chapter_title?: string;
    podcast_title: string;
    episode_title: string;
    speaker_aliases: SpeakerAlias[];
    patches: {
      start: number;
      end: number;
      speaker: string;
      cluster_id: string | null;
      speaker_overridden: boolean;
      text: string;
    }[];
  };
  const names = new Map(
    (changes.speaker_aliases ?? []).map((item) => [item.cluster_id, item.speaker]),
  );
  return (
    <section className="transcript-review" aria-label={t('transcriptReview.title')}>
      <strong>
        {before.book_title ?? before.podcast_title} · {before.chapter_title ?? before.episode_title}
      </strong>
      {draft.kind !== 'book_transcript_review' && (
        <p className="muted">
          {t(
            changes.review_scope === 'complete'
              ? 'transcriptReview.complete'
              : 'transcriptReview.partial',
          )}
        </p>
      )}
      {changes.patches.length || names.size ? (
        <table className="workspace-diff">
          <thead>
            <tr>
              <th scope="col">{t('transcriptReview.range')}</th>
              <th scope="col">{t('agentWorkbench.tableCurrent')}</th>
              <th scope="col">{t('agentWorkbench.tableSuggested')}</th>
            </tr>
          </thead>
          <tbody>
            {(changes.speaker_aliases ?? []).map((item, index) => (
              <tr key={item.cluster_id}>
                <th scope="row">{t('transcriptReview.alias')}</th>
                <td>{before.speaker_aliases[index].speaker}</td>
                <td>{item.speaker}</td>
              </tr>
            ))}
            {changes.patches.map((patch, index) => {
              const old = before.patches[index];
              const alias =
                !old.speaker_overridden && old.cluster_id ? names.get(old.cluster_id) : undefined;
              return (
                <tr key={patch.index}>
                  <th scope="row" className="tnum">
                    {time(old.start)} – {time(old.end)}
                  </th>
                  <td>
                    <strong>{old.speaker}</strong>
                    {patch.text && <div>{old.text}</div>}
                  </td>
                  <td>
                    <strong>{patch.speaker ?? alias ?? old.speaker}</strong>
                    {patch.text && <div>{patch.text}</div>}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      ) : (
        <p>{t('transcriptReview.unchanged')}</p>
      )}
    </section>
  );
}

interface BatchItem {
  track_id: string;
  metadata_version: number;
  overrides: Record<string, unknown>;
}
interface BeforeItem {
  track_id: string;
  title: string;
  effective: Record<string, unknown>;
}
interface CoverBeforeItem {
  track_id: string;
  title: string;
  has_cover?: boolean;
}
interface LyricLine {
  text: string;
  translation?: string;
}
interface LyricsBatchBeforeItem {
  item_id: string;
  track_id: string;
  title?: string;
  candidate_id: string;
  offset_ms?: number;
  provider: string;
  match?: unknown;
  current_quality?: { level?: number; label?: string };
  candidate_quality?: { level?: number; label?: string };
  current_lines?: LyricLine[];
  candidate_lines?: LyricLine[];
}

const lyricLevelKeys = [
  'lyricScans.levelNone',
  'lyricScans.levelStatic',
  'lyricScans.levelSyncedLine',
  'lyricScans.levelBilingualLine',
  'lyricScans.levelSyncedWord',
  'lyricScans.levelBilingualWord',
];

export const lyricQualityLabel = (t: TFunction, value: unknown) => {
  const q = value as { level?: number; label?: string } | undefined;
  if (!q) return '';
  if (typeof q.level === 'number' && lyricLevelKeys[q.level]) return t(lyricLevelKeys[q.level]);
  return String(q.label || '');
};

export function LyricLinesDiff({
  currentLines,
  candidateLines,
}: {
  currentLines?: LyricLine[];
  candidateLines?: LyricLine[];
}) {
  const { t } = useTranslation();
  const current = (currentLines || []).map((line) => line.text).join('\n');
  const candidate = (candidateLines || [])
    .map((line) => [line.text, line.translation].filter(Boolean).join(' / '))
    .join('\n');
  return (
    <div className="workspace-diff">
      <strong>{t('agentWorkbench.lyricsCurrentPreview')}</strong>
      <pre className={current ? undefined : 'muted'}>
        {current || t('curationDrafts.emptyValue')}
      </pre>
      <strong>{t('agentWorkbench.lyricsCandidatePreview')}</strong>
      <pre className={candidate ? undefined : 'muted'}>
        {candidate || t('curationDrafts.emptyValue')}
      </pre>
    </div>
  );
}

const valueText = (value: unknown, empty = '') =>
  Array.isArray(value) ? value.join(' / ') || empty : value == null ? empty : String(value);

export function CurationDraftPreview({
  draft,
  fields,
  onPreviewReady,
}: {
  draft: AgentDraft;
  fields: Record<string, string>;
  onPreviewReady: (ready: boolean) => void;
}) {
  const { t } = useTranslation();
  const [failed, setFailed] = useState(false);
  if (draft.kind === 'cover') {
    const reuseSource = draft.before?.provider === 'album_track';
    const uploaded = Boolean(draft.payload.upload_asset_id);
    const {
      book_id: book,
      podcast_id: podcast,
      library_id: library,
      album_id: album,
    } = draft.payload;
    const current = book
      ? `books/${encodeURIComponent(String(book))}/cover`
      : podcast
        ? `podcasts/${encodeURIComponent(String(podcast))}/cover?library_id=${encodeURIComponent(String(library))}`
        : draft.before?.track_id
          ? `tracks/${encodeURIComponent(String(draft.before.track_id))}/cover?size=320`
          : undefined;
    const label = book
      ? t('curationDrafts.book')
      : podcast
        ? t('curationDrafts.show')
        : album
          ? t('curationDrafts.album')
          : t('curationDrafts.song');
    const targetItems = Array.isArray(draft.before?.items)
      ? (draft.before.items as CoverBeforeItem[])
      : [];
    return (
      <div className="cover-draft-preview" key={`${draft.id}:${draft.version}`}>
        <p>
          {uploaded
            ? t('curationDrafts.uploaded', {
                label,
                title: String(draft.before?.title || draft.title),
              })
            : reuseSource
              ? t('curationDrafts.reuseTrackInfo', {
                  source: String(draft.before?.source_title || draft.before?.source_track_id || ''),
                  count: targetItems.length,
                })
              : t('curationDrafts.trackInfo', {
                  title: String(draft.before?.title || ''),
                  provider: String(draft.before?.provider || ''),
                })}
        </p>
        <div className="cover-draft-images">
          {current && draft.before?.has_cover === true && targetItems.length <= 1 && (
            <figure>
              <img
                className="ws-art-edge"
                src={`/api/v1/${current}`}
                alt={t('curationDrafts.currentCoverAlt')}
              />
              <figcaption>{t('curationDrafts.currentCoverRealtime')}</figcaption>
            </figure>
          )}
          <figure>
            <img
              className="ws-art-edge"
              src={`/api/v1/agent/drafts/${encodeURIComponent(draft.id)}/cover-preview?v=${draft.version}`}
              alt={t('curationDrafts.draftCoverAlt')}
              onLoad={() => {
                setFailed(false);
                onPreviewReady(true);
              }}
              onError={() => {
                setFailed(true);
                onPreviewReady(false);
              }}
            />
            <figcaption>{t('curationDrafts.targetCover')}</figcaption>
          </figure>
        </div>
        {(reuseSource || uploaded) && targetItems.length > 0 && (
          <details open={targetItems.length <= 10}>
            <summary>
              {t('curationDrafts.reuseTargetsLabel', { count: targetItems.length })}
            </summary>
            <ul className="draft-track-list">
              {targetItems.map((item) => (
                <li key={item.track_id}>
                  <strong>{item.title || item.track_id}</strong>
                </li>
              ))}
            </ul>
          </details>
        )}
        {failed && <p role="alert">{t('curationDrafts.coverLoadFailed')}</p>}
        <p className="muted">
          {uploaded ? t('curationDrafts.uploadNote') : t('curationDrafts.coverNote')}
        </p>
      </div>
    );
  }
  if (draft.kind === 'lyrics_batch') {
    const items = (draft.before?.items || []) as LyricsBatchBeforeItem[];
    return (
      <div className="batch-draft-preview">
        <p>{t('curationDrafts.lyricsBatchSummary', { count: items.length })}</p>
        {items.map((item) => (
          <details key={item.item_id} open={items.length <= 20}>
            <summary>
              {t('curationDrafts.lyricsBatchItemSummary', {
                title: item.title || item.track_id,
                provider: item.provider,
              })}
            </summary>
            <p>
              {t('agentWorkbench.lyricsSourceOffset', {
                provider: item.provider,
                offset: Number(item.offset_ms || 0),
              })}
            </p>
            <p>
              {t('agentWorkbench.lyricsQuality', {
                current: lyricQualityLabel(t, item.current_quality),
                candidate: lyricQualityLabel(t, item.candidate_quality),
              })}
            </p>
            <p>{t('agentWorkbench.lyricsMatchBasis', { match: JSON.stringify(item.match) })}</p>
            <LyricLinesDiff
              currentLines={item.current_lines}
              candidateLines={item.candidate_lines}
            />
          </details>
        ))}
        <p className="muted">{t('curationDrafts.lyricsBatchNote')}</p>
      </div>
    );
  }
  const items = (draft.payload.items || []) as BatchItem[];
  const before = new Map(
    ((draft.before?.items || []) as BeforeItem[]).map((item) => [item.track_id, item]),
  );
  return (
    <div className="batch-draft-preview">
      {typeof draft.payload.cover_draft_id === 'string' && (
        <CurationDraftPreview
          draft={{
            ...draft,
            id: draft.payload.cover_draft_id,
            kind: 'cover',
            payload: draft.payload.cover_snapshot as Record<string, unknown>,
            before: draft.before?.cover as Record<string, unknown>,
          }}
          fields={fields}
          onPreviewReady={onPreviewReady}
        />
      )}
      <p>{t('curationDrafts.batchSummary', { count: items.length })}</p>
      {items.map((item) => (
        <details key={item.track_id} open={items.length <= 20}>
          <summary>
            {t('curationDrafts.itemSummary', {
              title: before.get(item.track_id)?.title || item.track_id,
              version: item.metadata_version,
            })}
          </summary>
          <table className="workspace-diff">
            <thead>
              <tr>
                <th>{t('curationDrafts.field')}</th>
                <th>{t('curationDrafts.currentInfo')}</th>
                <th>{t('curationDrafts.suggestedValue')}</th>
              </tr>
            </thead>
            <tbody>
              {Object.entries(item.overrides).map(([field, value]) => (
                <tr key={field}>
                  <th>{fields[field] || field}</th>
                  <td>
                    {valueText(
                      before.get(item.track_id)?.effective[field],
                      t('curationDrafts.emptyValue'),
                    )}
                  </td>
                  <td>{valueText(value, t('curationDrafts.emptyValue'))}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </details>
      ))}
      <p className="muted">{t('curationDrafts.batchNote')}</p>
    </div>
  );
}

export function DraftEvidence({ evidence }: { evidence: Evidence[] }) {
  const { t } = useTranslation();
  return (
    <>
      <h3>{t('agentWorkbench.evidenceHeading')}</h3>
      {evidence.length ? (
        <ul className="draft-evidence">
          {evidence.map((item, index) => (
            <li key={index}>
              <strong>{item.source}</strong>
              <p>{item.summary}</p>
              {item.url && /^https?:\/\//.test(item.url) && (
                <a href={item.url} target="_blank" rel="noopener noreferrer">
                  {t('agentWorkbench.viewSource')}
                </a>
              )}
            </li>
          ))}
        </ul>
      ) : (
        <p className="muted">{t('agentWorkbench.noEvidence')}</p>
      )}
    </>
  );
}
