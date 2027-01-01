import { HoldButton } from './ui/confirmation';
import { ControlRow, Select } from './ui/controls';
import { LoadingPlaceholder, Progress } from './ui/feedback';
import { useModelConnections } from './model-connection';
import { useEffect, useRef, useState } from 'react';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { BookRuleDraftPreview, GenerateRule } from './book-library-rules';
import { useSpaces } from './sharing';
import { Icon } from './icons';
import { LyricsAlignment } from './lyrics-alignment';
import {
  CurationDraftPreview,
  TranscriptDraftPreview,
  LyricsRevisionPreview,
  DraftEvidence,
  LyricLinesDiff,
  lyricQualityLabel,
} from './curation-drafts';
import { BookCurationBatchDraftPreview, BookCurationDraftPreview } from './book-curation-draft';
import { MetadataReviewDialog } from './metadata-review';
import { notifyInboxChanged } from './notifications';
import { api, ApiError, errorCodeMessage, eventId, type Track } from './api';
import type {
  AgentDraft,
  DraftReviewScope,
  AgentPage,
  AgentSchedule,
  AgentTask,
  InspectionResult,
} from './agent-api';
import {
  DiagnosticId,
  errorFeedback,
  batchRevertMessage,
  formatRevertError,
  localDate,
  RefreshWorkspace,
  StateBadge,
  useWorkspaceResource,
  WorkspaceNotice,
} from './workspace-ui';

const fieldKeys: Record<string, string> = {
  title: 'agentWorkbench.fieldTitle',
  artists: 'agentWorkbench.fieldArtists',
  album: 'agentWorkbench.fieldAlbum',
  album_artists: 'agentWorkbench.fieldAlbumArtists',
  composers: 'agentWorkbench.fieldComposers',
  lyricists: 'agentWorkbench.fieldLyricists',
  arrangers: 'agentWorkbench.fieldArrangers',
  vocalists: 'agentWorkbench.fieldVocalists',
  genres: 'agentWorkbench.fieldGenres',
  track_number: 'agentWorkbench.fieldTrackNumber',
  disc_number: 'agentWorkbench.fieldDiscNumber',
  release_date: 'agentWorkbench.fieldReleaseDate',
  artist_credit: 'agentWorkbench.fieldArtistCredit',
  album_artist_credit: 'agentWorkbench.fieldAlbumArtistCredit',
};
const format = (v: unknown, empty = '') =>
  Array.isArray(v) ? v.join(' / ') : v == null ? empty : String(v);
const issueKeys: Record<string, string> = {
  inspection_failed: 'agentWorkbench.checkIncompleteError',
  missing_album: 'agentWorkbench.issueMissingAlbum',
  missing_cover: 'agentWorkbench.issueMissingCover',
  missing_lyrics: 'agentWorkbench.issueMissingLyrics',
  missing_artist: 'agentWorkbench.issueMissingArtist',
  missing_title: 'agentWorkbench.issueMissingTitle',
  missing_track_number: 'agentWorkbench.issueMissingTrackNumber',
  track_number_conflict: 'agentWorkbench.issueTrackNumberConflict',
  track_number_out_of_range: 'agentWorkbench.issueTrackNumberOutOfRange',
  disc_number_out_of_range: 'agentWorkbench.issueDiscNumberOutOfRange',
  missing_disc_number: 'agentWorkbench.issueMissingDiscNumber',
  same_title_versions: 'agentWorkbench.issueSameTitleVersions',
  possible_duplicate_recording: 'agentWorkbench.issuePossibleDuplicateRecording',
  possible_multidisc_split: 'agentWorkbench.issuePossibleMultidiscSplit',
  possible_album_split: 'agentWorkbench.issuePossibleAlbumSplit',
  inspection_context_limited: 'agentWorkbench.issueInspectionContextLimited',
  metadata_conflict: 'agentWorkbench.issueMetadataConflict',
  object_version_changed: 'agentWorkbench.issueObjectVersionChanged',
};
const findingKeys: Record<string, string> = {
  inspection_context_limited: 'agentWorkbench.findingInspectionContextLimited',
  missing_title: 'agentWorkbench.findingMissingTitle',
  missing_artist: 'agentWorkbench.findingMissingArtist',
  missing_album: 'agentWorkbench.findingMissingAlbum',
  missing_cover: 'agentWorkbench.findingMissingCover',
  missing_lyrics: 'agentWorkbench.findingMissingLyrics',
  missing_track_number: 'agentWorkbench.findingMissingTrackNumber',
  track_number_conflict: 'agentWorkbench.findingTrackNumberConflict',
  track_number_out_of_range: 'agentWorkbench.findingTrackNumberOutOfRange',
  disc_number_out_of_range: 'agentWorkbench.findingDiscNumberOutOfRange',
  missing_disc_number: 'agentWorkbench.findingMissingDiscNumber',
  same_title_versions: 'agentWorkbench.findingSameTitleVersions',
  possible_duplicate_recording: 'agentWorkbench.findingPossibleDuplicateRecording',
  possible_multidisc_split: 'agentWorkbench.findingPossibleMultidiscSplit',
  possible_album_split: 'agentWorkbench.findingPossibleAlbumSplit',
};
const localizeAnalysis = (t: TFunction, text: string) => {
  const skipped = text.match(/^本地规则已检查 (\d+) 首，未发现待解释的问题，已跳过本次 AI 分析。/);
  if (skipped) return t('agentWorkbench.ruleCheckSkippedAi', { count: Number(skipped[1]) });
  const progress = text.match(/^已完成 (\d+) 次受控工具调用，请查看草案及实际应用状态。$/);
  if (progress) return t('agentWorkbench.toolCallsProgress', { count: Number(progress[1]) });
  return text;
};

function DraftDetail({
  draft,
  onUpdated,
  onApplied,
  onGenerated,
  onDefer,
}: {
  onDefer?: () => void;
  draft: AgentDraft;
  onUpdated: (
    value: AgentDraft,
    kind: 'accept' | 'reject' | 'edit' | 'revert',
  ) => void | Promise<void>;
  onApplied: () => void;
  onGenerated: (draft: AgentDraft) => void;
}) {
  const { t } = useTranslation();
  const fields = Object.fromEntries(Object.entries(fieldKeys).map(([k, key]) => [k, t(key)]));
  const [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>(''),
    [ruleStale, setRuleStale] = useState(false),
    [editing, setEditing] = useState(false),
    [aligning, setAligning] = useState(false),
    [confirmRevert, setConfirmRevert] = useState(false),
    [coverReady, setCoverReady] = useState(false),
    [name, setName] = useState(draft.title),
    [values, setValues] = useState<Record<string, string>>({}),
    [tracks, setTracks] = useState<Track[]>([]);
  const isPlaylistPatch = draft.kind === 'playlist' && draft.payload.operation === 'patch';
  const original = useWorkspaceResource<{ effective: Record<string, unknown> }>(
    draft.kind === 'metadata' && draft.can_apply
      ? `/manage/tracks/${encodeURIComponent(String(draft.payload.track_id))}/metadata`
      : null,
  );
  const idempotency = useRef(eventId());
  useEffect(() => {
    setName(
      String(draft.payload.name ?? (isPlaylistPatch ? (draft.before?.name ?? '') : draft.title)),
    );
    setValues(
      Object.fromEntries(
        Object.entries((draft.payload.overrides || {}) as Record<string, unknown>).map(([k, v]) => [
          k,
          Array.isArray(v) ? v.join('\n') : v == null ? '' : String(v),
        ]),
      ),
    );
    setRuleStale(false);
    setEditing(false);
    setAligning(false);
    setConfirmRevert(false);
    setCoverReady(false);
    setError('');
    idempotency.current = eventId();
  }, [draft.id, draft.version]);
  async function revert() {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      const result = await api<AgentDraft>(`/agent/drafts/${draft.id}/revert`, {
        method: 'POST',
        body: JSON.stringify({ version: draft.version }),
      });
      setConfirmRevert(false);
      if (draft.kind === 'lyrics_revision')
        window.dispatchEvent(
          new CustomEvent('wildstring:lyrics-updated', { detail: draft.payload.track_id }),
        );
      onApplied();
      notifyInboxChanged();
      await onUpdated(result, 'revert');
    } catch (reason) {
      setError(formatRevertError(reason, t));
    } finally {
      setBusy(false);
    }
  }
  useEffect(() => {
    const controller = new AbortController();
    setTracks([]);
    if (draft.kind === 'playlist') {
      const ids = isPlaylistPatch
        ? [
            ...new Set([
              ...(Array.isArray(draft.payload.add_track_ids)
                ? (draft.payload.add_track_ids as string[])
                : []),
              ...(Array.isArray(draft.payload.remove_track_ids)
                ? (draft.payload.remove_track_ids as string[])
                : []),
            ]),
          ]
        : [
            ...new Set([
              ...(Array.isArray(draft.payload.track_ids)
                ? (draft.payload.track_ids as string[])
                : []),
              ...(Array.isArray(draft.before?.track_ids)
                ? (draft.before.track_ids as string[])
                : []),
            ]),
          ];
      void Promise.all(
        ids.map((id) =>
          api<Track>(`/tracks/${encodeURIComponent(id)}`, { signal: controller.signal }),
        ),
      )
        .then((items) => {
          if (!controller.signal.aborted) setTracks(items);
        })
        .catch((reason) => {
          if (!controller.signal.aborted) setError(errorFeedback(reason));
        });
    }
    return () => controller.abort();
  }, [draft.id, draft.version]);
  async function aligned() {
    onApplied();
    notifyInboxChanged();
    try {
      const saved = await api<AgentDraft>(`/agent/drafts/${draft.id}`);
      await onUpdated(saved, 'accept');
    } catch (reason) {
      setError(errorFeedback(reason));
    }
  }
  async function action(kind: 'accept' | 'reject' | 'edit' | 'approve') {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      let payload = draft.payload;
      if (kind === 'edit' && draft.kind !== 'book_rule') {
        if (draft.kind === 'playlist') {
          if (isPlaylistPatch) {
            const trimmed = name.trim();
            const baseName = String(draft.before?.name ?? '');
            if (trimmed && trimmed !== baseName) payload = { ...payload, name: trimmed };
            else {
              const { name: _drop, ...rest } = payload;
              payload = rest;
            }
          } else {
            payload = { ...payload, name };
          }
        } else
          payload = {
            ...payload,
            overrides: Object.fromEntries(
              Object.entries(values).map(([key, value]) => {
                const prior = (draft.payload.overrides as Record<string, unknown>)[key];
                return [
                  key,
                  Array.isArray(prior)
                    ? value
                        .split('\n')
                        .map((v) => v.trim())
                        .filter(Boolean)
                    : typeof prior === 'number'
                      ? Number(value)
                      : value || null,
                ];
              }),
            ),
          };
      }
      const result = await api<AgentDraft>(
        `/agent/drafts/${draft.id}${kind === 'edit' ? '' : `/${kind}`}`,
        {
          method: kind === 'edit' ? 'PATCH' : 'POST',
          body: JSON.stringify({
            version: draft.version,
            ...((kind === 'accept' || kind === 'approve') && draft.preview_digest
              ? { preview_digest: draft.preview_digest }
              : {}),
            ...(kind === 'accept' ? { idempotency_key: idempotency.current } : {}),
            ...(kind === 'edit' && draft.kind !== 'book_rule'
              ? {
                  payload,
                  title: draft.kind === 'playlist' && !isPlaylistPatch ? name : draft.title,
                }
              : {}),
          }),
        },
      );
      if (result.status === 'applied') {
        if (draft.kind === 'lyrics_revision')
          window.dispatchEvent(
            new CustomEvent('wildstring:lyrics-updated', { detail: draft.payload.track_id }),
          );
        onApplied();
      } else notifyInboxChanged();
      await onUpdated(result, kind === 'approve' ? 'edit' : kind);
    } catch (reason) {
      if (
        draft.kind === 'book_rule' &&
        reason instanceof ApiError &&
        reason.code === 'book_rule_preview_stale'
      ) {
        setRuleStale(true);
        setError(errorCodeMessage(reason.code));
      } else setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }
  const bookCuration = draft.kind === 'book_curation' || draft.kind === 'book_curation_batch';
  const sourceLibrary = draft.before?.library_id;
  const ruleManager = useSpaces().some(
    (space) => space.kind === 'book' && space.id === sourceLibrary && space.role === 'manager',
  );
  const needsRuleRefresh =
    (ruleStale && draft.status !== 'rejected' && draft.status !== 'reverted') ||
    (draft.kind === 'book_rule' && draft.result?.reason === 'book_rule_preview_stale');
  const permitted = draft.can_apply;
  return (
    <article
      className={bookCuration ? 'workspace-card book-curation-workbench' : 'workspace-card'}
      aria-label={t('agentWorkbench.draftAriaLabel')}
    >
      <div className="workspace-card-head">
        <div>
          <h2>{draft.title}</h2>
          <small>
            {
              {
                playlist: t('agentWorkbench.kindPlaylist'),
                metadata: t('agentWorkbench.kindMetadata'),
                intake: t('agentWorkbench.kindIntake'),
                lyrics: t('agentWorkbench.kindLyrics'),
                lyrics_batch: t('agentWorkbench.kindLyricsBatch'),
                lyrics_revision: t('lyricsRevision.title'),
                book_transcript_review: t('bookStage.review'),
                podcast_transcript_review: t('transcriptReview.title'),
                cover: t('agentWorkbench.kindCover'),
                album_metadata: t('agentWorkbench.kindAlbumMetadata'),
                metadata_batch: t('agentWorkbench.kindMetadataBatch'),
                book_rule: t('agentWorkbench.kindBookRule'),
                book_curation: t('agentWorkbench.kindBookCuration'),
                book_curation_batch: t('bookCurationBatch.kind'),
              }[draft.kind]
            }
          </small>
        </div>
        <StateBadge state={draft.status} />
      </div>
      {draft.kind === 'album_metadata' && (
        <div className="draft-album-target">
          <strong>
            {t('agentWorkbench.targetAlbum')} {format(draft.before?.album_title)}
          </strong>
          {format(draft.before?.artists) && <div>{format(draft.before?.artists)}</div>}
        </div>
      )}
      <WorkspaceNotice error={error} />
      {draft.status !== 'pending' && (
        <p className="muted">
          {draft.status === 'applied'
            ? draft.result?.application_mode === 'automatic'
              ? t('agentWorkbench.statusAppliedAuto')
              : t('agentWorkbench.statusApplied')
            : draft.status === 'reverted'
              ? draft.reverted_at
                ? t('agentWorkbench.statusRevertedAt', { date: localDate(draft.reverted_at) })
                : t('agentWorkbench.statusReverted')
              : draft.status === 'rejected'
                ? t(
                    draft.result?.superseded_by
                      ? 'agentWorkbench.statusSuperseded'
                      : 'agentWorkbench.statusRejected',
                  )
                : draft.status === 'approved'
                  ? t('agentWorkbench.statusApproved')
                  : null}
        </p>
      )}
      {bookCuration &&
        draft.status === 'applied' &&
        ruleManager &&
        typeof sourceLibrary === 'string' && (
          <GenerateRule libraryId={sourceLibrary} sourceId={draft.id} onDraft={onGenerated} />
        )}
      {draft.kind === 'playlist' ? (
        isPlaylistPatch ? (
          <>
            {(() => {
              const addIds = Array.isArray(draft.payload.add_track_ids)
                ? (draft.payload.add_track_ids as string[])
                : [];
              const removeIds = Array.isArray(draft.payload.remove_track_ids)
                ? (draft.payload.remove_track_ids as string[])
                : [];
              const beforeName = String(draft.before?.name || '');
              const afterName =
                typeof draft.payload.name === 'string' && draft.payload.name
                  ? draft.payload.name
                  : beforeName;
              const trackById = new Map(tracks.map((item) => [item.id, item]));
              const renderPatchTrack = (id: string) => {
                const item = trackById.get(id);
                return (
                  <li key={id}>
                    <strong>{item ? item.title : id}</strong>
                    {item && (
                      <span>
                        {item.artists.join(' / ')} ·{' '}
                        {item.album || t('agentWorkbench.unknownAlbum')}
                      </span>
                    )}
                  </li>
                );
              };
              return (
                <>
                  <p>
                    {t('agentWorkbench.playlistPatchSummary', {
                      name: afterName || draft.title,
                      addCount: addIds.length,
                      removeCount: removeIds.length,
                    })}
                  </p>
                  {editing && (
                    <label>
                      {t('agentWorkbench.playlistNameLabel')}
                      <input
                        aria-label={t('agentWorkbench.playlistNameAriaLabel')}
                        value={name}
                        onChange={(e) => setName(e.target.value)}
                        maxLength={100}
                      />
                    </label>
                  )}
                  {draft.before?.name != null && (
                    <p className="muted">
                      {t('agentWorkbench.playlistPatchDiffNote', {
                        beforeName,
                        beforeCount: Number(draft.before.track_count || 0),
                        afterName,
                      })}
                    </p>
                  )}
                  {removeIds.length > 0 && (
                    <details open>
                      <summary>{t('agentWorkbench.tracksToRemove')}</summary>
                      <ul className="draft-track-list">{removeIds.map(renderPatchTrack)}</ul>
                    </details>
                  )}
                  {addIds.length > 0 && (
                    <details open>
                      <summary>{t('agentWorkbench.tracksToAdd')}</summary>
                      <ol className="draft-track-list">{addIds.map(renderPatchTrack)}</ol>
                    </details>
                  )}
                </>
              );
            })()}
          </>
        ) : (
          <>
            <p>
              {t('agentWorkbench.playlistSummary', {
                name: String(draft.payload.name || draft.title),
                count: Array.isArray(draft.payload.track_ids) ? draft.payload.track_ids.length : 0,
              })}
            </p>
            {editing && (
              <label>
                {t('agentWorkbench.playlistNameLabel')}
                <input
                  aria-label={t('agentWorkbench.playlistNameAriaLabel')}
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  maxLength={100}
                />
              </label>
            )}
            {draft.before?.name != null && (
              <p className="muted">
                {t('agentWorkbench.playlistDiffNote', {
                  beforeName: String(draft.before.name),
                  beforeCount: Array.isArray(draft.before.track_ids)
                    ? draft.before.track_ids.length
                    : 0,
                  afterName: String(draft.payload.name || draft.title),
                  afterCount: Array.isArray(draft.payload.track_ids)
                    ? draft.payload.track_ids.length
                    : 0,
                })}
              </p>
            )}
            {Array.isArray(draft.before?.track_ids) &&
              tracks.some(
                (track) =>
                  (draft.before!.track_ids as string[]).includes(track.id) &&
                  !(draft.payload.track_ids as string[]).includes(track.id),
              ) && (
                <details open>
                  <summary>{t('agentWorkbench.tracksToRemove')}</summary>
                  <ul>
                    {tracks
                      .filter(
                        (track) =>
                          (draft.before!.track_ids as string[]).includes(track.id) &&
                          !(draft.payload.track_ids as string[]).includes(track.id),
                      )
                      .map((track) => (
                        <li key={track.id}>
                          {track.title} · {track.artists.join(' / ')}
                        </li>
                      ))}
                  </ul>
                </details>
              )}
            <ol className="draft-track-list">
              {tracks
                .filter((track) => ((draft.payload.track_ids as string[]) || []).includes(track.id))
                .map((track) => (
                  <li key={track.id}>
                    <strong>{track.title}</strong>
                    <span>
                      {track.artists.join(' / ')} ·{' '}
                      {track.album || t('agentWorkbench.unknownAlbum')}
                    </span>
                  </li>
                ))}
            </ol>
          </>
        )
      ) : draft.kind === 'lyrics_revision' ? (
        <LyricsRevisionPreview draft={draft} />
      ) : draft.kind === 'book_transcript_review' || draft.kind === 'podcast_transcript_review' ? (
        <TranscriptDraftPreview draft={draft} />
      ) : draft.kind === 'book_rule' ? (
        <BookRuleDraftPreview draft={draft} />
      ) : draft.kind === 'book_curation_batch' ? (
        <BookCurationBatchDraftPreview draft={draft} />
      ) : bookCuration ? (
        <BookCurationDraftPreview draft={draft} />
      ) : draft.kind === 'cover' ||
        draft.kind === 'metadata_batch' ||
        draft.kind === 'lyrics_batch' ? (
        <CurationDraftPreview
          key={`${draft.id}:${draft.version}`}
          draft={draft}
          fields={fields}
          onPreviewReady={setCoverReady}
        />
      ) : draft.kind === 'lyrics' ? (
        <div>
          <p>
            {t('agentWorkbench.lyricsTrack', {
              title: String(draft.before?.title || draft.before?.track_id || ''),
            })}
          </p>
          <p>
            {t('agentWorkbench.lyricsSourceOffset', {
              provider: String(draft.before?.provider || ''),
              offset: Number(draft.payload.offset_ms || 0),
            })}
          </p>
          <p>
            {t('agentWorkbench.lyricsQuality', {
              current: lyricQualityLabel(t, draft.before?.current_quality),
              candidate: lyricQualityLabel(t, draft.before?.candidate_quality),
            })}
          </p>
          <p>
            {t('agentWorkbench.lyricsMatchBasis', { match: JSON.stringify(draft.before?.match) })}
          </p>
          <LyricLinesDiff
            currentLines={draft.before?.current_lines as { text: string }[]}
            candidateLines={
              draft.before?.candidate_lines as { text: string; translation?: string }[]
            }
          />
          <p className="muted">{t('agentWorkbench.lyricsNote')}</p>
        </div>
      ) : draft.kind === 'album_metadata' ? (
        <dl className="draft-description">
          <dt>{t('agentWorkbench.tableCurrent')}</dt>
          <dd>{format(draft.before?.description) || t('agentWorkbench.emptyValue')}</dd>
          <dt>{t('agentWorkbench.tableSuggested')}</dt>
          <dd>{format(draft.payload.description) || t('agentWorkbench.emptyValue')}</dd>
        </dl>
      ) : (
        <table className="workspace-diff" data-kind={draft.kind}>
          <thead>
            <tr>
              <th>{t('agentWorkbench.tableField')}</th>
              <th>{t('agentWorkbench.tableCurrent')}</th>
              <th>{t('agentWorkbench.tableSuggested')}</th>
            </tr>
          </thead>
          <tbody>
            {Object.entries((draft.payload.overrides || {}) as Record<string, unknown>).map(
              ([key, value]) => (
                <tr key={key}>
                  <th>{fields[key] || key}</th>
                  <td>
                    {draft.before
                      ? format(draft.before[key], t('agentWorkbench.emptyValue'))
                      : original.value
                        ? format(original.value.effective[key], t('agentWorkbench.emptyValue'))
                        : t('agentWorkbench.readingMetadata')}
                  </td>
                  <td>
                    {editing ? (
                      <textarea
                        aria-label={t('agentWorkbench.draftFieldAriaLabel', {
                          field: fields[key] || key,
                        })}
                        value={values[key] || ''}
                        onChange={(e) => setValues({ ...values, [key]: e.target.value })}
                      />
                    ) : (
                      format(value, t('agentWorkbench.emptyValue'))
                    )}
                  </td>
                </tr>
              ),
            )}
          </tbody>
        </table>
      )}
      {draft.kind === 'intake' && (
        <p className="muted">
          {t('agentWorkbench.intakeNote', { source: String(draft.before?.source_path || '') })}
        </p>
      )}
      {!bookCuration && draft.kind !== 'book_rule' && <DraftEvidence evidence={draft.evidence} />}
      {draft.kind === 'lyrics_revision' &&
        draft.status === 'approved' &&
        permitted &&
        draft.preview_digest && (
          <LyricsAlignment
            key={`alignment:${draft.id}`}
            trackId={String(draft.payload.track_id)}
            revision={{
              draft_id: draft.id,
              draft_version: draft.version,
              preview_digest: draft.preview_digest,
            }}
            onOpen={setAligning}
            onApplied={() => void aligned()}
          />
        )}
      {needsRuleRefresh && permitted && (
        <ControlRow className="workspace-actions">
          <button disabled={busy} onClick={() => void action('edit')}>
            {t('bookRules.refresh')}
          </button>
          <button
            disabled={busy || draft.status === 'rejected'}
            onClick={() => void action('reject')}
          >
            {t(onDefer ? 'review.reject' : 'agentWorkbench.rejectDraft')}
          </button>
        </ControlRow>
      )}
      {!aligning && !needsRuleRefresh && actionable(draft) && (
        <ControlRow className="workspace-actions">
          {editing ? (
            <>
              <button className="primary" disabled={busy} onClick={() => void action('edit')}>
                {t('agentWorkbench.saveAndReconfirm')}
              </button>
              <button disabled={busy} onClick={() => setEditing(false)}>
                {t('agentWorkbench.cancelChanges')}
              </button>
            </>
          ) : (
            <>
              <button
                className="primary"
                disabled={
                  busy ||
                  !permitted ||
                  ((draft.kind === 'cover' || !!draft.payload.cover_draft_id) && !coverReady)
                }
                onClick={() => void action('accept')}
              >
                {busy
                  ? t('agentWorkbench.applying')
                  : draft.kind === 'lyrics_revision'
                    ? t('lyricsRevision.apply')
                    : t(onDefer ? 'review.accept' : 'agentWorkbench.acceptAndApply')}
              </button>
              {draft.kind === 'lyrics_revision' && draft.status === 'pending' && (
                <button disabled={busy || !permitted} onClick={() => void action('approve')}>
                  {t('lyricsAlignment.revise')}
                </button>
              )}
              {draft.kind !== 'book_rule' &&
                draft.kind !== 'lyrics_revision' &&
                draft.kind !== 'album_metadata' &&
                draft.kind !== 'book_transcript_review' &&
                draft.kind !== 'podcast_transcript_review' && (
                  <button
                    disabled={
                      busy ||
                      !permitted ||
                      bookCuration ||
                      ['lyrics', 'lyrics_batch', 'cover', 'metadata_batch'].includes(draft.kind)
                    }
                    onClick={() => setEditing(true)}
                  >
                    {t('agentWorkbench.editDraft')}
                  </button>
                )}
              {onDefer && (
                <button disabled={busy} onClick={onDefer}>
                  {t('review.skip')}
                </button>
              )}
              <button disabled={busy || !permitted} onClick={() => void action('reject')}>
                {t(onDefer ? 'review.reject' : 'agentWorkbench.rejectDraft')}
              </button>
            </>
          )}
        </ControlRow>
      )}
      {onDefer && needsRuleRefresh && actionable(draft) && (
        <button disabled={busy} onClick={onDefer}>
          {t('review.skip')}
        </button>
      )}
      {!permitted &&
        (draft.status === 'pending' || draft.status === 'approved' || draft.revertible) && (
          <p role="alert">
            {t(bookCuration ? 'bookCuration.permission' : 'agentWorkbench.permission')}
          </p>
        )}
      {Boolean(draft.result?.automatic_error) && (
        <p role="alert">
          {t('agentWorkbench.autoError', {
            error: errorCodeMessage(String(draft.result?.automatic_error)),
          })}
        </p>
      )}
      {draft.result && draft.status === 'applied' && (
        <p role="status">
          {t('agentWorkbench.resultPrefix')}
          {draft.result.playlist_id
            ? t('agentWorkbench.resultPlaylistSaved')
            : draft.kind === 'album_metadata'
              ? t('library.albumSaved')
              : draft.result.book_id || draft.result.book_ids
                ? t('bookCuration.updated')
                : draft.result.track_id ||
                    (Array.isArray(draft.result.track_ids) && draft.result.track_ids.length > 0)
                  ? t('agentWorkbench.resultTrackUpdated')
                  : t('agentWorkbench.resultRecorded')}
        </p>
      )}
      {draft.status === 'applied' &&
        permitted &&
        (draft.revertible ? (
          batchRevertMessage(draft.kind, t) && confirmRevert ? (
            <div className="workspace-confirm">
              <p>
                {draft.title} ·{' '}
                {Array.isArray(draft.payload.items) &&
                  t('agentWorkbench.revertScope', { count: draft.payload.items.length })}{' '}
                {batchRevertMessage(draft.kind, t)}
              </p>
              <ControlRow className="workspace-actions">
                <button
                  type="button"
                  className="danger"
                  disabled={busy}
                  onClick={() => void revert()}
                >
                  {busy ? t('agentWorkbench.reverting') : t('agentWorkbench.revertConfirmAction')}
                </button>
                <button type="button" disabled={busy} onClick={() => setConfirmRevert(false)}>
                  {t('agentWorkbench.revertCancel')}
                </button>
              </ControlRow>
            </div>
          ) : (
            <ControlRow className="workspace-actions">
              <button
                type="button"
                disabled={busy}
                onClick={() =>
                  batchRevertMessage(draft.kind, t) ? setConfirmRevert(true) : void revert()
                }
              >
                {busy ? t('agentWorkbench.reverting') : t('agentWorkbench.revert')}
              </button>
            </ControlRow>
          )
        ) : (
          <p className="muted">{t('agentWorkbench.statusNotRevertible')}</p>
        ))}
      <details key={draft.id} className="draft-technical">
        <summary>{t('agentWorkbench.technicalDetails')}</summary>
        <p>
          {t('agentWorkbench.draftMeta', {
            version: draft.version,
            date: localDate(draft.updated_at),
          })}
        </p>
        {draft.kind === 'album_metadata' && (
          <code>{format(draft.before?.album_id || draft.payload.album_id)}</code>
        )}
        {Boolean(draft.result?.automatic_error) && (
          <DiagnosticId id={draft.trace_id} code={String(draft.result?.automatic_error)} />
        )}
      </details>
    </article>
  );
}
type DraftProps = {
  selectedId?: string;
  initialFilter?: 'pending' | 'history';
  onChanged: () => void;
};

export function Drafts({
  reviewScope,
  onExitScope,
  onGenerated,
  ...props
}: DraftProps & {
  reviewScope?: DraftReviewScope;
  onExitScope: () => void;
  onGenerated: (draft: AgentDraft) => void;
}) {
  const ids = reviewScope?.draftIds;
  if (!ids?.length) return <GlobalDrafts {...props} />;
  return (
    <TaskDrafts
      key={JSON.stringify(ids)}
      scope={reviewScope!}
      ids={ids}
      onChanged={props.onChanged}
      exit={onExitScope}
      onGenerated={onGenerated}
    />
  );
}

function actionable(draft: AgentDraft) {
  return draft.status === 'pending' || draft.status === 'approved';
}

function TaskDrafts({
  scope,
  ids,
  onChanged,
  exit,
  onGenerated,
}: {
  scope: DraftReviewScope;
  ids: string[];
  onChanged: () => void;
  exit: () => void;
  onGenerated: (draft: AgentDraft) => void;
}) {
  const { t } = useTranslation();
  const [drafts, setDrafts] = useState<AgentDraft[]>([]);
  const [failures, setFailures] = useState<{ index: number; missing: boolean }[]>([]);
  const [held, setHeld] = useState<string[]>([]);
  const [selected, select] = useState<string>();
  const [all, showAll] = useState(false);
  const [loading, setLoading] = useState(true);
  const [revision, reload] = useState(0);
  const top = useRef<HTMLElement>(null);
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setLoading(true);
    void Promise.allSettled(
      ids.map((id) => api<AgentDraft>('/agent/drafts/' + encodeURIComponent(id), { signal })),
    ).then((results) => {
      if (signal.aborted) return;
      const loaded = results.flatMap((r) => (r.status === 'fulfilled' ? [r.value] : []));
      setDrafts(loaded);
      setFailures(
        results.flatMap((r, i) =>
          r.status === 'rejected'
            ? [
                {
                  index: i + 1,
                  missing: r.reason instanceof ApiError && [403, 404].includes(r.reason.status),
                },
              ]
            : [],
        ),
      );
      setHeld((current) =>
        current.filter((id) => loaded.some((d) => d.id === id && actionable(d))),
      );
      select(undefined);
      setLoading(false);
    });
    return () => controller.abort();
  }, [ids, revision]);
  const pending = drafts.filter((d) => actionable(d) && !held.includes(d.id));
  const current = drafts.find((d) => d.id === selected) ?? pending[0];
  const done = drafts.filter((d) => !actionable(d)).length;
  const summary = !current;
  const count = t('review.counts', { done, held: held.length });
  function advance(remaining: AgentDraft[]) {
    const index = ids.indexOf(current.id);
    const next = remaining.find((d) => ids.indexOf(d.id) > index) ?? remaining[0];
    select(next?.id);
    showAll(false);
    top.current?.scrollIntoView({ block: 'nearest' });
  }
  function updated(value: AgentDraft) {
    const archived = value.result?.superseded_draft_ids;
    const superseded = Array.isArray(archived) ? archived : [];
    setDrafts(
      drafts.map((d) =>
        d.id === value.id
          ? value
          : superseded.includes(d.id)
            ? { ...d, status: 'rejected', result: { superseded_by: value.id } }
            : d,
      ),
    );
    if (actionable(value)) return;
    setHeld(held.filter((id) => id !== value.id && !superseded.includes(id)));
    advance(pending.filter((d) => d.id !== value.id && !superseded.includes(d.id)));
  }
  if (loading)
    return (
      <LoadingPlaceholder as="p" role="status">
        {t('common.loading')}
      </LoadingPlaceholder>
    );
  return (
    <section className="task-review" aria-label={t('review.scope')}>
      <header ref={top} className="workspace-card">
        <div className="workspace-card-head">
          <h2>{scope.title || t('review.scope')}</h2>
          <button onClick={exit}>{t('review.all')}</button>
        </div>
        {scope.summary && <p>{scope.summary}</p>}
        {summary && <h3>{t('review.summary')}</h3>}
        <ControlRow className="companion-actions tnum" role="status">
          {current && (
            <strong>
              {t('review.progress', { index: ids.indexOf(current.id) + 1, n: ids.length })}
            </strong>
          )}
          <span>{count}</span>
          {summary && !!held.length && (
            <button
              className="primary"
              onClick={() => {
                setHeld([]);
                showAll(false);
              }}
            >
              {t('review.resume')}
            </button>
          )}
          {!summary && (
            <button
              aria-expanded={all}
              onClick={() => {
                showAll(!all);
                if (all) select(undefined);
              }}
            >
              {t(all ? (pending.length ? 'review.pending' : 'review.summary') : 'review.show')}
            </button>
          )}
          <button onClick={() => reload(revision + 1)}>{t('review.refresh')}</button>
        </ControlRow>
        {failures.map((f) => (
          <p role="alert" key={f.index}>
            {t(f.missing ? 'review.missing' : 'review.failed', { index: f.index })}
          </p>
        ))}
        {(all || summary) && (
          <div className="task-members">
            {drafts.map((d) => (
              <button
                key={d.id}
                aria-pressed={d.id === current?.id}
                onClick={() => {
                  select(d.id);
                  showAll(true);
                }}
              >
                {d.title}{' '}
                {held.includes(d.id) ? (
                  <span className="workspace-badge state-pending">{t('review.deferred')}</span>
                ) : (
                  <StateBadge state={d.status} />
                )}
              </button>
            ))}
          </div>
        )}
      </header>
      {current && (
        <DraftDetail
          key={current.id}
          draft={current}
          onApplied={onChanged}
          onUpdated={updated}
          onGenerated={onGenerated}
          onDefer={() => {
            setHeld([...new Set([...held, current.id])]);
            advance(pending.filter((d) => d.id !== current.id));
          }}
        />
      )}
    </section>
  );
}

function GlobalDrafts({ selectedId, initialFilter, onChanged }: DraftProps) {
  const { t } = useTranslation();
  const [filter, setFilter] = useState<string>(initialFilter || 'pending'),
    [offset, setOffset] = useState(0),
    [selected, setSelected] = useState<AgentDraft | null>(null),
    [error, setError] = useState<React.ReactNode>(''),
    [queueNotice, setQueueNotice] = useState(''),
    [queueBusy, setQueueBusy] = useState(false);
  const queueSeq = useRef(0);
  const pendingEdgeSelection = useRef<'first' | 'last' | null>(null);
  const mountedRef = useRef(true);
  const userSelectedFilter = useRef(Boolean(initialFilter));
  const autoDefaulted = useRef(false);
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      ++queueSeq.current;
    };
  }, []);
  const policy = useWorkspaceResource<{ mode: 'manual' | 'automatic'; kinds: string[] }>(
    '/agent/application-policy',
  );
  useEffect(() => {
    if (initialFilter === 'pending') {
      userSelectedFilter.current = true;
      setFilter('pending');
      setOffset(0);
      setSelected(null);
    }
  }, [initialFilter]);
  useEffect(() => {
    if (
      initialFilter ||
      selectedId ||
      userSelectedFilter.current ||
      autoDefaulted.current ||
      policy.value?.mode !== 'automatic'
    ) {
      return;
    }
    autoDefaulted.current = true;
    setFilter('history');
    setOffset(0);
  }, [initialFilter, selectedId, policy.value?.mode]);
  const list = useWorkspaceResource<AgentPage<AgentDraft>>(
    `/agent/drafts?limit=20&offset=${offset}${filter ? `&status=${filter}` : ''}`,
  );
  const pendingSummary = useWorkspaceResource<AgentPage<AgentDraft>>(
    filter !== 'pending' ? '/agent/drafts?limit=1&status=pending' : null,
  );
  const pendingCount = !pendingSummary.error ? (pendingSummary.value?.total ?? 0) : 0;
  const fetchDraftPage = (targetOffset: number, targetFilter = filter) =>
    api<AgentPage<AgentDraft>>(
      `/agent/drafts?limit=20&offset=${targetOffset}${targetFilter ? `&status=${targetFilter}` : ''}`,
    );
  const { loading, error: listError } = list;
  const items = list.value?.items ?? [];
  const total = list.value?.total ?? 0;
  const selectedIndex = selected ? items.findIndex((item) => item.id === selected.id) : -1;
  useEffect(() => {
    if (!selectedId) return;
    const c = new AbortController();
    ++queueSeq.current;
    pendingEdgeSelection.current = null;
    setQueueNotice('');
    setQueueBusy(false);
    void api<AgentDraft>(`/agent/drafts/${encodeURIComponent(selectedId)}`, { signal: c.signal })
      .then((fetched) => {
        autoDefaulted.current = true;
        setFilter(['pending', 'approved'].includes(fetched.status) ? 'pending' : 'history');
        setOffset(0);
        setSelected(fetched);
      })
      .catch((reason) => {
        if (!c.signal.aborted) setError(errorFeedback(reason));
      });
    return () => c.abort();
  }, [selectedId]);
  useEffect(() => {
    const edge = pendingEdgeSelection.current;
    if (!edge || list.loading || !list.value) return;
    pendingEdgeSelection.current = null;
    setQueueBusy(false);
    const loaded = list.value.items;
    if (loaded.length > 0) {
      setSelected(edge === 'first' ? loaded[0] : loaded[loaded.length - 1]);
    }
  }, [list.loading, list.value]);
  useEffect(() => {
    if (!list.loading && list.error && pendingEdgeSelection.current) {
      pendingEdgeSelection.current = null;
      setQueueBusy(false);
    }
  }, [list.loading, list.error]);
  function stepDraft(delta: -1 | 1) {
    if (!selected || selectedIndex < 0 || queueBusy) return;
    const targetIndex = selectedIndex + delta;
    setQueueNotice('');
    ++queueSeq.current;
    if (targetIndex >= 0 && targetIndex < items.length) {
      setSelected(items[targetIndex]);
      return;
    }
    if (delta > 0 && offset + items.length >= total) return;
    if (delta < 0 && offset === 0) return;
    pendingEdgeSelection.current = delta > 0 ? 'first' : 'last';
    setQueueBusy(true);
    setOffset(delta > 0 ? offset + 20 : Math.max(0, offset - 20));
  }
  async function handleDraftUpdated(
    updated: AgentDraft,
    kind: 'accept' | 'reject' | 'edit' | 'revert',
  ) {
    const seq = ++queueSeq.current;
    if (
      kind === 'edit' ||
      kind === 'revert' ||
      filter !== 'pending' ||
      (updated.status !== 'applied' &&
        updated.status !== 'rejected' &&
        updated.status !== 'reverted')
    ) {
      setQueueNotice(kind === 'revert' ? t('agentWorkbench.revertedNotice') : '');
      setSelected(updated);
      void list.reload();
      if (filter !== 'pending') void pendingSummary.reload();
      return;
    }
    const currentIndex = items.findIndex((item) => item.id === updated.id);
    setQueueBusy(true);
    setError('');
    try {
      let targetOffset = offset;
      let fresh = await fetchDraftPage(targetOffset, 'pending');
      if (!mountedRef.current || seq !== queueSeq.current) return;
      if (fresh.items.length === 0 && fresh.total > 0 && targetOffset > 0) {
        targetOffset = Math.max(0, Math.floor((fresh.total - 1) / 20) * 20);
        fresh = await fetchDraftPage(targetOffset, 'pending');
        if (!mountedRef.current || seq !== queueSeq.current) return;
      }
      if (targetOffset !== offset) {
        setOffset(targetOffset);
      } else {
        list.setValue(fresh);
      }
      const remaining = fresh.items.filter(
        (item) => item.id !== updated.id && item.status === 'pending',
      );
      const supersededCount = Array.isArray(updated.result?.superseded_draft_ids)
        ? updated.result.superseded_draft_ids.length
        : 0;
      const supersededText =
        supersededCount > 0
          ? t('agentWorkbench.queueSupersededSuffix', { count: supersededCount })
          : '';
      if (remaining.length > 0) {
        const nextIndex = currentIndex >= 0 ? Math.min(currentIndex, remaining.length - 1) : 0;
        const nextDraft = remaining[nextIndex] ?? remaining[0];
        setSelected(nextDraft);
        const baseNotice = t(
          updated.status === 'applied'
            ? 'agentWorkbench.queueAppliedNext'
            : 'agentWorkbench.queueRejectedNext',
          { title: updated.title, remaining: fresh.total },
        );
        setQueueNotice(supersededText ? `${baseNotice} ${supersededText}` : baseNotice);
      } else {
        setSelected(updated);
        setQueueNotice(supersededText);
      }
    } catch (reason) {
      if (!mountedRef.current || seq !== queueSeq.current) return;
      setSelected(updated);
      setQueueNotice('');
      setError(errorFeedback(reason));
    } finally {
      if (mountedRef.current) setQueueBusy(false);
    }
  }
  return (
    <section aria-label={t('agentWorkbench.pageAriaLabel')}>
      <ControlRow size="lg" className="workspace-actions organize-toolbar">
        {selected && (
          <div className="draft-detail-nav">
            <button
              type="button"
              className="text-button"
              onClick={() => {
                ++queueSeq.current;
                pendingEdgeSelection.current = null;
                setQueueNotice('');
                setQueueBusy(false);
                setSelected(null);
              }}
            >
              <Icon name="back" />
              {t('agentWorkbench.backToList')}
            </button>
            {selectedIndex >= 0 && total > 1 && (
              <ControlRow className="draft-detail-nav-controls">
                <span className="draft-queue-position">
                  {offset + selectedIndex + 1} / {total}
                </span>
                <button
                  type="button"
                  disabled={queueBusy || (offset === 0 && selectedIndex === 0)}
                  onClick={() => stepDraft(-1)}
                >
                  {t('agentWorkbench.prevDraft')}
                </button>
                <button
                  type="button"
                  disabled={queueBusy || offset + selectedIndex + 1 >= total}
                  onClick={() => stepDraft(1)}
                >
                  {t('agentWorkbench.nextDraft')}
                </button>
              </ControlRow>
            )}
          </div>
        )}

        <button
          className="text-button"
          onClick={() => {
            ++queueSeq.current;
            pendingEdgeSelection.current = null;
            userSelectedFilter.current = true;
            setQueueNotice('');
            setQueueBusy(false);
            setFilter(filter === 'pending' ? 'history' : 'pending');
            setOffset(0);
            setSelected(null);
          }}
        >
          {filter === 'pending'
            ? t('agentWorkbench.reviewHistory')
            : pendingCount > 0
              ? t('agentWorkbench.pendingWithCount', { count: pendingCount })
              : t('agentWorkbench.backToPending')}
        </button>
        <RefreshWorkspace
          busy={loading || queueBusy}
          onClick={() => {
            void list.reload();
            if (filter !== 'pending') void pendingSummary.reload();
          }}
        />
      </ControlRow>
      <WorkspaceNotice error={error || listError} unavailable={list.unsupported} />
      {filter !== 'pending' && (
        <div className="workspace-tabs">
          {[
            ['history', t('agentWorkbench.tabAll')],
            ['approved', t('agentWorkbench.tabApproved')],
            ['applied', t('agentWorkbench.tabApplied')],
            ['rejected', t('agentWorkbench.tabRejected')],
            ['reverted', t('agentWorkbench.tabReverted')],
          ].map(([key, label]) => (
            <button
              key={key}
              aria-pressed={filter === key}
              onClick={() => {
                ++queueSeq.current;
                pendingEdgeSelection.current = null;
                userSelectedFilter.current = true;
                setQueueNotice('');
                setQueueBusy(false);
                setFilter(key);
                setOffset(0);
                setSelected(null);
              }}
            >
              {label}
            </button>
          ))}
        </div>
      )}
      {selected && (
        <>
          {queueNotice && <WorkspaceNotice notice={queueNotice} />}
          <DraftDetail
            key={selected.id}
            draft={selected}
            onGenerated={(draft) => {
              setFilter('pending');
              setOffset(0);
              void handleDraftUpdated(draft, 'edit');
            }}
            onUpdated={handleDraftUpdated}
            onApplied={onChanged}
          />
        </>
      )}
      {!selected && !list.unsupported && (!listError || list.value?.items.length) ? (
        <div className="workspace-card">
          {list.value?.items.map((draft) => (
            <div className="workspace-row" key={draft.id}>
              <div className="workspace-row-main">
                <strong>{draft.title}</strong>
                <small>
                  {
                    {
                      playlist: t('agentWorkbench.kindPlaylistShort'),
                      metadata: t('agentWorkbench.kindMetadataShort'),
                      intake: t('agentWorkbench.kindIntakeShort'),
                      lyrics: t('agentWorkbench.kindLyricsShort'),
                      lyrics_batch: t('agentWorkbench.kindLyricsBatchShort'),
                      lyrics_revision: t('lyricsRevision.title'),
                      book_transcript_review: t('bookStage.review'),
                      podcast_transcript_review: t('transcriptReview.title'),
                      cover: t('agentWorkbench.kindCoverShort'),
                      album_metadata: t('albumEditor.fieldDescription'),
                      metadata_batch: t('agentWorkbench.kindMetadataBatchShort'),
                      book_rule: t('agentWorkbench.kindBookRuleShort'),
                      book_curation: t('agentWorkbench.kindBookCurationShort'),
                      book_curation_batch: t('bookCurationBatch.kind'),
                    }[draft.kind]
                  }{' '}
                  · {localDate(draft.updated_at)}
                </small>
              </div>
              <StateBadge state={draft.status} />
              <button
                aria-label={t('agentWorkbench.viewDiffAria', { title: draft.title })}
                onClick={() => {
                  ++queueSeq.current;
                  pendingEdgeSelection.current = null;
                  setQueueNotice('');
                  setQueueBusy(false);
                  setSelected(draft);
                }}
              >
                {t('agentWorkbench.viewDiff')}
              </button>
            </div>
          ))}
          {!list.value?.items.length &&
            (loading ? (
              <LoadingPlaceholder as="p" className="workspace-empty" role="status">
                {t('agentWorkbench.loadingDrafts')}
              </LoadingPlaceholder>
            ) : (
              <p className="workspace-empty">
                {t(
                  filter === 'pending'
                    ? 'agentWorkbench.emptyDrafts'
                    : 'agentWorkbench.emptyReviewHistory',
                )}
              </p>
            ))}
          <WorkspacePagination
            offset={offset}
            total={list.value?.total || 0}
            onOffset={setOffset}
          />
        </div>
      ) : null}
    </section>
  );
}

export function MetadataQueue({ onChanged }: { onChanged: () => void }) {
  const { t } = useTranslation();
  const [reviewOpen, setReviewOpen] = useState(false);
  const metadata = useWorkspaceResource<{ total: number }>('/agent/metadata-review/albums?limit=1');
  return (
    <section className="workspace-card" aria-label={t('agentWorkbench.songMetadata')}>
      <div className="workspace-row">
        <div className="workspace-row-main">
          <strong>{t('agentWorkbench.songMetadata')}</strong>
          {metadata.value && (
            <small>
              {t('agentWorkbench.albumsWithSuggestions', { count: metadata.value.total })}
            </small>
          )}
        </div>
        <button
          onClick={() => setReviewOpen(true)}
          disabled={!metadata.value?.total || !!metadata.error}
        >
          {t('agentWorkbench.reviewSongMetadata')}
        </button>
        <RefreshWorkspace busy={metadata.loading} onClick={metadata.reload} />
      </div>
      <WorkspaceNotice error={metadata.error} unavailable={metadata.unsupported} />
      {reviewOpen && (
        <MetadataReviewDialog
          onClose={() => {
            setReviewOpen(false);
            void metadata.reload();
          }}
          onApplied={onChanged}
        />
      )}
    </section>
  );
}

export function WorkspacePagination({
  offset,
  total,
  onOffset,
}: {
  offset: number;
  total: number;
  onOffset: (n: number) => void;
}) {
  const { t } = useTranslation();
  return total > 20 ? (
    <div className="workspace-inline">
      <button disabled={!offset} onClick={() => onOffset(Math.max(0, offset - 20))}>
        {t('agentWorkbench.prevPage')}
      </button>
      <span className="muted">
        {offset + 1}–{Math.min(offset + 20, total)} / {total}
      </span>
      <button disabled={offset + 20 >= total} onClick={() => onOffset(offset + 20)}>
        {t('agentWorkbench.nextPage')}
      </button>
    </div>
  ) : null;
}

type InspectionAlbum = Pick<Track, 'id' | 'album_id' | 'album' | 'artists'>;

function InspectionResultRow({
  result,
  issue,
  onDraft,
  onAlbum,
}: {
  result: InspectionResult;
  issue?: string;
  onDraft?: (id: string) => void;
  onAlbum?: (track: InspectionAlbum) => void;
}) {
  const { t } = useTranslation();
  const { track_id, album_id, album, artists } = result;
  return (
    <div className="workspace-row">
      <div className="workspace-row-main">
        <strong>
          {result.analysis
            ? result.ai_skipped
              ? t('agentWorkbench.ruleCheckDescription')
              : t('agentWorkbench.aiAnalysisResult')
            : result.title || t('agentWorkbench.unreadableTrack')}
        </strong>
        {issue && result.album && <small>{result.album}</small>}
        {result.analysis ? (
          <p>{localizeAnalysis(t, result.analysis)}</p>
        ) : result.error_code ? (
          <small>{errorCodeMessage(result.error_code)}</small>
        ) : (
          !issue && (
            <small>
              {result.issues
                ?.map((code) => (issueKeys[code] ? t(issueKeys[code]) : code))
                .join(' · ') || t('agentWorkbench.noRuleIssues')}
            </small>
          )
        )}
        {result.findings
          ?.filter((finding) => !issue || finding.code === issue)
          .map((finding) => (
            <p className="muted" key={finding.code}>
              {findingKeys[finding.code] ? t(findingKeys[finding.code]) : finding.summary}
            </p>
          ))}
        {result.draft_ids?.map((id) => (
          <button key={id} onClick={() => onDraft?.(id)}>
            {t('agentWorkbench.viewDraftAndResult')}
          </button>
        ))}
      </div>
      {onAlbum && track_id && album_id && (
        <button
          onClick={() =>
            onAlbum({
              id: track_id,
              album_id,
              album: album ?? '',
              artists: artists ?? [],
            })
          }
          aria-label={t('agentWorkbench.openInspectionAlbumLabel', { name: result.album })}
        >
          {t('agentWorkbench.openInspectionAlbum')}
        </button>
      )}
    </div>
  );
}

function InspectionGroups({
  task,
  onAlbum,
}: {
  task: AgentTask;
  onAlbum: (track: InspectionAlbum) => void;
}) {
  const { t } = useTranslation();
  const [issue, setIssue] = useState('');
  const [offset, setOffset] = useState(0);
  const results = useWorkspaceResource<AgentTask>(
    issue
      ? `/agent/tasks/${encodeURIComponent(task.id)}?issue=${encodeURIComponent(issue)}&result_offset=${offset}`
      : null,
    ['queued', 'running', 'retry_wait', 'cancel_requested'].includes(task.status) ? 2000 : 0,
    'job.agent',
  );
  if (!task.issue_groups?.length) {
    return task.status === 'succeeded' ? (
      <p role="status" className="muted">
        {t('agentWorkbench.noInspectionFindings')}
      </p>
    ) : null;
  }
  return (
    <div className="inspection-groups">
      <h3>{t('agentWorkbench.inspectionGroups')}</h3>
      {task.issue_groups.map(({ code, count }) => (
        <div className="inspection-group" key={code}>
          <button
            className="text-button inspection-group-toggle"
            aria-expanded={issue === code}
            onClick={() => {
              setIssue(issue === code ? '' : code);
              setOffset(0);
            }}
          >
            <span>{issueKeys[code] ? t(issueKeys[code]) : code}</span>
            <span className="muted">{t('agentWorkbench.inspectionGroupTracks', { count })}</span>
            <Icon name="chevron" />
          </button>
          {issue === code && (
            <div className="inspection-group-tracks">
              <WorkspaceNotice error={results.error} unavailable={results.unsupported} />
              {results.value ? (
                <>
                  {results.value.results?.map((result) => (
                    <InspectionResultRow
                      result={result}
                      issue={code}
                      key={result.track_id}
                      onAlbum={onAlbum}
                    />
                  ))}
                  <WorkspacePagination
                    offset={offset}
                    total={results.value.result_total ?? count}
                    onOffset={setOffset}
                  />
                </>
              ) : (
                results.loading && (
                  <LoadingPlaceholder as="p" role="status">
                    {t('common.loading')}
                  </LoadingPlaceholder>
                )
              )}
            </div>
          )}
        </div>
      ))}
    </div>
  );
}

export function AgentTasks({
  selectedId,
  onDraft,
  onAlbum,
}: {
  selectedId?: string;
  onDraft?: (id: string) => void;
  onAlbum: (track: InspectionAlbum, taskId: string) => void;
}) {
  const { t } = useTranslation();
  const [editingSchedule, setEditingSchedule] = useState<AgentSchedule | null>(null);
  const [scope, setScope] = useState<'recent' | 'library' | 'selection'>('recent');
  const [resultOffset, setResultOffset] = useState(0);
  const resultHeading = useRef<HTMLHeadingElement>(null);
  const revealTask = useRef(false);
  const [tab, setTab] = useState('tasks'),
    [offset, setOffset] = useState(0),
    [selected, setSelected] = useState<string | null>(selectedId || null),
    [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>(''),
    [notice, setNotice] = useState(''),
    [maxTracks, setMaxTracks] = useState(500),
    [requestAI, setUseAI] = useState(false),
    [connection, setConnection] = useState(''),
    [maxCalls, setMaxCalls] = useState(4),
    [scheduleName, setScheduleName] = useState(() => t('agentWorkbench.defaultScheduleName')),
    [hours, setHours] = useState(24),
    [timezone, setTimezone] = useState(
      Intl.DateTimeFormat().resolvedOptions().timeZone || 'Asia/Shanghai',
    );
  const tasks = useWorkspaceResource<AgentPage<AgentTask>>(
      `/agent/tasks?limit=20&offset=${offset}&summary=true`,
      5000,
      'job.agent',
    ),
    schedules = useWorkspaceResource<AgentPage<AgentSchedule>>('/agent/schedules?limit=100'),
    connections = useModelConnections(),
    detail = useWorkspaceResource<AgentTask>(
      selected
        ? `/agent/tasks/${encodeURIComponent(selected)}?group_by_issue=true&result_offset=${resultOffset}`
        : null,
      2000,
      'job.agent',
    );
  function openTask(id: string | null) {
    revealTask.current = Boolean(id);
    setSelected(id);
    setResultOffset(0);
    if (id && id === selected && resultHeading.current) {
      showTaskProgress();
    }
  }
  function showTaskProgress() {
    revealTask.current = false;
    resultHeading.current?.focus({ preventScroll: true });
    resultHeading.current?.scrollIntoView({ block: 'start' });
  }
  useEffect(() => openTask(selectedId || null), [selectedId]);
  useEffect(() => {
    if (revealTask.current && detail.value?.id === selected && resultHeading.current) {
      showTaskProgress();
    }
  }, [detail.value?.id, selected]);
  async function perform(path: string, method: string, body: unknown, message: string) {
    if (busy) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const response = await api<{ id?: string }>(path, {
        method,
        body: body ? JSON.stringify(body) : undefined,
      });
      if (path === '/agent/tasks' && response.id) openTask(response.id);
      setNotice(message);
      await Promise.all([tasks.reload(), schedules.reload(), detail.reload()]);
      return true;
    } catch (reason) {
      setError(errorFeedback(reason));
      return false;
    } finally {
      setBusy(false);
    }
  }
  const availableConnections =
    tab === 'tasks'
      ? connections.models.filter(
          (model) =>
            !model.read_only ||
            (connections.access?.background_allowed && model.background_allowed),
        )
      : connections.backgroundModels;
  const useAI = requestAI && availableConnections.length > 0;
  const params = {
    ...(scope !== 'selection' ? { scope } : {}),
    ...(scope !== 'library' ? { max_tracks: maxTracks } : {}),
    max_calls: useAI ? maxCalls : 0,
    use_ai: useAI,
    ...(useAI ? { connection_id: connection } : {}),
  };
  const selectedConnectionAvailable = availableConnections.some((c) => c.id === connection);
  const item = detail.value;
  const resultCounts = Object.entries(item?.counts ?? {}).filter(
    ([key, count]) =>
      count > 0 && (item?.counts.total === undefined || !['processed', 'total'].includes(key)),
  );
  const scopeNames = {
    recent: t('agentWorkbench.inspectRecent'),
    library: t('agentWorkbench.inspectLibrary'),
    selection: t('agentWorkbench.inspectSelection'),
  };
  const stageName = (stage: string, status: string) =>
    stage === 'completed' && status !== 'succeeded'
      ? t('agentWorkbench.stageCompletedIncomplete')
      : (
          {
            rules: t('agentWorkbench.stageRules'),
            model_call: t('agentWorkbench.stageModelCall'),
            analysis_complete: t('agentWorkbench.stageAnalysisComplete'),
            completed: t('agentWorkbench.stageCompleted'),
            queued: t('agentWorkbench.stageQueued'),
            paused_authorization: t('agentWorkbench.stagePausedAuth'),
            paused_budget: t('agentWorkbench.stagePausedBudget'),
          } as Record<string, string>
        )[stage] || t('agentWorkbench.stageChecking');
  return (
    <section aria-label={t('agentWorkbench.tasksAriaLabel')}>
      <ControlRow size="lg" className="workspace-actions organize-toolbar">
        <ControlRow className="workspace-actions inspection-modes">
          <button
            aria-pressed={tab === 'tasks'}
            onClick={() => {
              setTab('tasks');
              setEditingSchedule(null);
              if (scope === 'selection') setScope('recent');
            }}
          >
            {t('agentWorkbench.tabTasks')}
          </button>
          <button aria-pressed={tab === 'schedules'} onClick={() => setTab('schedules')}>
            {t('agentWorkbench.tabSchedules')}
          </button>
        </ControlRow>
        <RefreshWorkspace
          busy={tasks.loading}
          onClick={() => {
            void tasks.reload();
            void detail.reload();
            void schedules.reload();
          }}
        />
      </ControlRow>
      <WorkspaceNotice
        error={error || tasks.error || schedules.error || detail.error}
        notice={notice}
        unavailable={tasks.unsupported}
      />
      {!tasks.unsupported && (
        <>
          <form
            id="inspection-form"
            className="workspace-card"
            onSubmit={(e) => {
              e.preventDefault();
              if (useAI && !selectedConnectionAvailable) return;
              void perform(
                tab === 'tasks'
                  ? '/agent/tasks'
                  : editingSchedule
                    ? `/agent/schedules/${editingSchedule.id}`
                    : '/agent/schedules',
                tab === 'schedules' && editingSchedule ? 'PATCH' : 'POST',
                tab === 'tasks'
                  ? params
                  : {
                      name: scheduleName,
                      enabled: editingSchedule?.enabled || false,
                      interval_hours: hours,
                      timezone,
                      parameters: {
                        ...(editingSchedule?.parameters || {}),
                        ...params,
                        ...(scope !== 'selection' ? { track_ids: null } : {}),
                      },
                      ...(editingSchedule ? { version: editingSchedule.version } : {}),
                    },
                tab === 'tasks'
                  ? t('agentWorkbench.taskSubmitted')
                  : editingSchedule
                    ? t('agentWorkbench.scheduleUpdated')
                    : t('agentWorkbench.scheduleSavedDisabled'),
              ).then((success) => {
                if (success && editingSchedule) {
                  setEditingSchedule(null);
                  if (scope === 'selection') setScope('recent');
                }
              });
            }}
          >
            <h2>
              {tab === 'tasks'
                ? t('agentWorkbench.titleStartInspection')
                : editingSchedule
                  ? t('agentWorkbench.titleEditSchedule')
                  : t('agentWorkbench.titleAddSchedule')}
            </h2>
            <div className="workspace-form">
              {tab === 'schedules' && (
                <fieldset className="workspace-form span-all settings-group">
                  <legend>{t('agentWorkbench.timing')}</legend>
                  <label>
                    {t('agentWorkbench.scheduleNameLabel')}
                    <input
                      required
                      maxLength={100}
                      value={scheduleName}
                      onChange={(e) => setScheduleName(e.target.value)}
                    />
                  </label>
                  <label>
                    {t('agentWorkbench.intervalHoursLabel')}
                    <input
                      required
                      type="number"
                      min={1}
                      max={720}
                      value={hours}
                      onChange={(e) => setHours(Number(e.target.value))}
                    />
                  </label>
                  <label>
                    {t('agentWorkbench.timezoneLabel')}
                    <input
                      required
                      value={timezone}
                      onChange={(e) => setTimezone(e.target.value)}
                    />
                  </label>
                </fieldset>
              )}
              <fieldset className="workspace-form span-all settings-group">
                <legend>{t('agentWorkbench.tracksGroup')}</legend>
                <label>
                  {t('agentWorkbench.inspectionScope')}
                  <Select
                    aria-label={t('agentWorkbench.inspectionScope')}
                    value={scope}
                    onValueChange={(selectedValue) => setScope(selectedValue as typeof scope)}
                    items={[
                      { value: 'recent', label: scopeNames.recent },
                      { value: 'library', label: scopeNames.library },
                      ...(editingSchedule?.parameters.track_ids != null
                        ? [{ value: 'selection', label: scopeNames.selection }]
                        : []),
                    ]}
                  />
                </label>
                {scope !== 'library' && (
                  <label>
                    {t(
                      scope === 'recent'
                        ? 'agentWorkbench.recentTracksLabel'
                        : 'agentWorkbench.maxTracksLabel',
                    )}
                    <input
                      aria-label={t('agentWorkbench.maxTracksAriaLabel')}
                      required
                      type="number"
                      min={1}
                      max={5000}
                      value={maxTracks}
                      onChange={(e) => setMaxTracks(Number(e.target.value))}
                    />
                  </label>
                )}
                {scope === 'library' && (
                  <p className="muted inspection-scope-note">
                    {t('agentWorkbench.inspectLibraryHelp')}
                  </p>
                )}
              </fieldset>
              {(availableConnections.length > 0 || useAI) && (
                <fieldset className="workspace-form span-all settings-group">
                  <legend>{t('agentWorkbench.modelGroup')}</legend>
                  {availableConnections.length > 0 && (
                    <label className="workspace-check">
                      <input
                        type="checkbox"
                        checked={useAI}
                        onChange={(e) => setUseAI(e.target.checked)}
                      />
                      {t('agentWorkbench.useAiLabel')}
                    </label>
                  )}
                  {useAI && (
                    <>
                      <label>
                        {tab === 'tasks'
                          ? t('agentWorkbench.currentModelLabel')
                          : t('agentWorkbench.scheduleModelLabel')}
                        <Select
                          aria-label={t('agentWorkbench.modelSelectAriaLabel')}
                          required
                          value={selectedConnectionAvailable ? connection : ''}
                          onValueChange={setConnection}
                          items={[
                            { value: '', label: t('agentWorkbench.selectAiConnection') },
                            ...availableConnections.map((c) => ({
                              value: c.id,
                              label: `${c.name} · ${c.model}`,
                            })),
                          ]}
                        />
                      </label>
                      {!selectedConnectionAvailable && !connections.loading && (
                        <p role="status">{t('agentWorkbench.selectAiConnectionHint')}</p>
                      )}
                      <label>
                        {t('agentWorkbench.maxCallsLabel')}
                        <input
                          required
                          type="number"
                          min={1}
                          max={100}
                          value={maxCalls}
                          onChange={(e) => setMaxCalls(Number(e.target.value))}
                        />
                      </label>
                    </>
                  )}
                </fieldset>
              )}
              <div className="span-all workspace-inline">
                <button
                  className="primary"
                  disabled={busy || (useAI && !selectedConnectionAvailable)}
                >
                  {busy
                    ? t('agentWorkbench.submitting')
                    : tab === 'tasks'
                      ? useAI
                        ? t('agentWorkbench.submitAiInspection')
                        : t('agentWorkbench.submitRuleInspection')
                      : editingSchedule
                        ? t('agentWorkbench.saveScheduleChanges')
                        : t('agentWorkbench.saveDisabledSchedule')}
                </button>
                {editingSchedule && (
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => {
                      setEditingSchedule(null);
                      if (scope === 'selection') setScope('recent');
                    }}
                  >
                    {t('agentWorkbench.cancelEditSchedule')}
                  </button>
                )}
                <span className="muted">
                  {useAI
                    ? tab === 'tasks'
                      ? t('agentWorkbench.aiTasksNotice')
                      : t('agentWorkbench.aiSchedulesNotice')
                    : t('agentWorkbench.rulesNotice')}
                </span>
              </div>
            </div>
          </form>
          {tab === 'tasks' ? (
            <>
              {item && (
                <article
                  className="workspace-card inspection-result"
                  aria-label={t('agentWorkbench.detailAriaLabel')}
                >
                  <div className="workspace-card-head">
                    <div>
                      <h2 ref={resultHeading} tabIndex={-1}>
                        {t('agentWorkbench.inspectionResultTitle')}
                      </h2>
                      <small>{stageName(item.stage, item.status)}</small>
                    </div>
                    <StateBadge state={item.status} />
                  </div>
                  {typeof item.counts.total === 'number' && (
                    <div className="inspection-progress">
                      <span>
                        {t('agentWorkbench.inspectionProgress', {
                          checked: item.counts.processed ?? 0,
                          total: item.counts.total,
                        })}
                      </span>
                      {item.counts.total > 0 && (
                        <Progress
                          label={t('agentWorkbench.inspectionProgressAria')}
                          value={item.counts.processed ?? 0}
                          max={item.counts.total}
                        />
                      )}
                    </div>
                  )}
                  {resultCounts.length > 0 && (
                    <p className="workspace-inline inspection-counts">
                      {resultCounts.map(([k, v]) => (
                        <span key={k}>
                          {(
                            {
                              processed: t('agentWorkbench.countProcessed'),
                              total: t('agentWorkbench.countTotal'),
                              issues: t('agentWorkbench.countIssues'),
                              failed: t('agentWorkbench.countFailed'),
                              drafts: t('agentWorkbench.countDrafts'),
                              skipped: t('agentWorkbench.countSkipped'),
                              calls: t('agentWorkbench.countCalls'),
                            } as Record<string, string>
                          )[k] || k}{' '}
                          {v}
                        </span>
                      ))}
                    </p>
                  )}
                  {item.error_code && <p role="status">{errorCodeMessage(item.error_code)}</p>}
                  {(item.error_code || item.counts.failed > 0) && (
                    <DiagnosticId id={item.trace_id} code={item.error_code} />
                  )}
                  <ControlRow className="workspace-actions">
                    {['queued', 'running', 'retry_wait'].includes(item.status) && (
                      <button
                        disabled={busy}
                        onClick={() =>
                          void perform(
                            `/agent/tasks/${item.id}/cancel`,
                            'POST',
                            {},
                            t('agentWorkbench.cancelRequestedNotice'),
                          )
                        }
                      >
                        {t('agentWorkbench.requestCancel')}
                      </button>
                    )}
                    {[
                      'paused_authorization',
                      'paused_budget',
                      'failed',
                      'interrupted',
                      'partial',
                    ].includes(item.status) && (
                      <button
                        disabled={busy}
                        onClick={() =>
                          void perform(
                            `/agent/tasks/${item.id}/resume`,
                            'POST',
                            {},
                            t('agentWorkbench.resumedNotice'),
                          )
                        }
                      >
                        {t('agentWorkbench.resumeFromProgress')}
                      </button>
                    )}
                  </ControlRow>
                  {item.issue_groups ? (
                    <>
                      <InspectionGroups
                        key={item.id}
                        task={item}
                        onAlbum={(track) => onAlbum(track, item.id)}
                      />
                      {item.analyses?.map((result, index) => (
                        <InspectionResultRow key={index} result={result} onDraft={onDraft} />
                      ))}
                    </>
                  ) : (
                    <>
                      {item.results?.map((result, index) => (
                        <InspectionResultRow
                          key={result.track_id || index}
                          result={result}
                          onDraft={onDraft}
                        />
                      ))}
                      <WorkspacePagination
                        total={item.result_total ?? 0}
                        offset={resultOffset}
                        onOffset={setResultOffset}
                      />
                    </>
                  )}
                </article>
              )}
              <div className="workspace-card">
                {tasks.value?.items.map((task) => (
                  <div className="workspace-row" key={task.id}>
                    <div className="workspace-row-main">
                      <strong>
                        {task.parameters.use_ai
                          ? t('agentWorkbench.taskAiInspection')
                          : t('agentWorkbench.taskRuleInspection')}
                      </strong>
                      <small>
                        {localDate(task.created_at)} · {stageName(task.stage, task.status)}
                      </small>
                    </div>
                    <StateBadge state={task.status} />
                    <button onClick={() => openTask(task.id)}>
                      {t('agentWorkbench.viewTask')}
                    </button>
                  </div>
                ))}
                {tasks.loading && !tasks.value?.items.length ? (
                  <LoadingPlaceholder as="p" role="status">
                    {t('common.loading')}
                  </LoadingPlaceholder>
                ) : tasks.value?.items.length === 0 ? (
                  <p className="workspace-empty">{t('agentWorkbench.emptyTasks')}</p>
                ) : null}
                <WorkspacePagination
                  total={tasks.value?.total || 0}
                  offset={offset}
                  onOffset={setOffset}
                />
              </div>
            </>
          ) : (
            <div className="workspace-card">
              {schedules.value?.items.map((schedule) => (
                <div className="workspace-row" key={schedule.id}>
                  <div className="workspace-row-main">
                    <strong>{schedule.name}</strong>
                    <small>
                      {t('agentWorkbench.scheduleSummary', {
                        hours: schedule.interval_hours,
                        timezone: schedule.timezone,
                        nextRun: localDate(schedule.next_run_at),
                      })}
                    </small>
                  </div>
                  <button
                    disabled={busy}
                    onClick={() => {
                      setEditingSchedule(schedule);
                      setScheduleName(schedule.name);
                      setHours(schedule.interval_hours);
                      setTimezone(schedule.timezone);
                      setMaxTracks(Number(schedule.parameters.max_tracks) || 500);
                      setScope(
                        schedule.parameters.track_ids != null
                          ? 'selection'
                          : schedule.parameters.scope === 'library'
                            ? 'library'
                            : 'recent',
                      );
                      setUseAI(Boolean(schedule.parameters.use_ai));
                      setMaxCalls(Number(schedule.parameters.max_calls) || 4);
                      setConnection(String(schedule.parameters.connection_id || ''));
                      const form = document.getElementById('inspection-form');
                      form?.querySelector('input')?.focus({ preventScroll: true });
                      form?.scrollIntoView({ behavior: 'instant' });
                    }}
                  >
                    {t('agentWorkbench.editSchedule')}
                  </button>
                  <button
                    disabled={busy}
                    aria-pressed={schedule.enabled}
                    onClick={() =>
                      void perform(
                        `/agent/schedules/${schedule.id}`,
                        'PATCH',
                        {
                          name: schedule.name,
                          interval_hours: schedule.interval_hours,
                          timezone: schedule.timezone,
                          parameters: schedule.parameters,
                          version: schedule.version,
                          enabled: !schedule.enabled,
                        },
                        schedule.enabled
                          ? t('agentWorkbench.scheduleDisabledNotice')
                          : t('agentWorkbench.scheduleEnabledNotice'),
                      )
                    }
                  >
                    {schedule.enabled
                      ? t('agentWorkbench.disableSchedule')
                      : t('agentWorkbench.enableSchedule')}
                  </button>
                  <HoldButton
                    disabled={busy}
                    onConfirm={() => {
                      void perform(
                        `/agent/schedules/${schedule.id}`,
                        'DELETE',
                        null,
                        t('agentWorkbench.scheduleDeletedNotice'),
                      );
                    }}
                  >
                    {t('agentWorkbench.deleteSchedule')}
                  </HoldButton>
                </div>
              ))}
              {!schedules.value?.items.length && (
                <p className="workspace-empty">{t('agentWorkbench.emptySchedules')}</p>
              )}
            </div>
          )}
        </>
      )}
    </section>
  );
}
