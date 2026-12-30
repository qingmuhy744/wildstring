import { Button, ControlRow } from './ui/controls';
import { useEffect, useState, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, eventId, time, type Track } from './api';
import type { AgentDraft } from './agent-api';
import { Icon } from './icons';
import { StateBadge } from './workspace-ui';

export interface DraftActions {
  onDraft: (id: string) => void;
  play: (tracks: Track[]) => void;
  append: (tracks: Track[]) => void;
  next: (track: Track) => void;
  onApplied: () => void;
}

function ids(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((id) => typeof id === 'string' && id.trim()) : [];
}

export function ReplyDraft({ id, actions }: { id: string; actions: DraftActions }) {
  const { t } = useTranslation();
  const [draft, setDraft] = useState<AgentDraft>();
  const [tracks, setTracks] = useState<(Track | null)[]>();
  const [attempt, reload] = useState(0);
  const [expanded, expand] = useState(false);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const request = useRef<AbortController | null>(null);
  const key = useRef('');
  const path = '/agent/drafts/' + encodeURIComponent(id);
  function failed(reason: unknown) {
    const status = reason instanceof ApiError ? reason.status : 0;
    setError(
      status === 403
        ? t('companion.denied')
        : status === 409
          ? t('companion.conflict')
          : t('companion.failed'),
    );
  }
  useEffect(() => {
    const controller = new AbortController();
    request.current = controller;
    const { signal } = controller;
    setDraft(undefined);
    setTracks(undefined);
    setError('');
    void api<AgentDraft>(path, { signal })
      .then(async (value) => {
        if (signal.aborted) return;
        setDraft(value);
        if (value.kind !== 'playlist') return;
        const p = value.payload;
        const results = await Promise.allSettled(
          ids(p.operation === 'patch' ? p.add_track_ids : p.track_ids).map((trackId) =>
            api<Track>('/tracks/' + encodeURIComponent(trackId), { signal }),
          ),
        );
        if (!signal.aborted)
          setTracks(
            results.map((r) =>
              r.status === 'fulfilled' && r.value.status === 'available' ? r.value : null,
            ),
          );
      })
      .catch((reason) => {
        if (!signal.aborted) failed(reason);
      });
    return () => controller.abort();
  }, [path, attempt]);
  async function update(value: AgentDraft, action: 'accept' | 'revert') {
    const signal = request.current!.signal;
    setSaving(true);
    try {
      const updated = await api<AgentDraft>(path + '/' + action, {
        method: 'POST',
        signal,
        body: JSON.stringify(
          action === 'revert'
            ? { version: value.version }
            : {
                version: value.version,
                idempotency_key: (key.current ||= eventId()),
                preview_digest: value.preview_digest || undefined,
              },
        ),
      });
      if (signal.aborted) return;
      setDraft(updated);
      if (updated.status === 'applied' || updated.status === 'reverted') actions.onApplied();
    } catch (reason) {
      if (!signal.aborted) failed(reason);
    } finally {
      if (!signal.aborted) setSaving(false);
    }
  }
  const patch = draft?.kind === 'playlist' && draft.payload.operation === 'patch';
  const available = tracks?.filter((track): track is Track => !!track) ?? [];
  const retry = (
    <button
      disabled={saving}
      onClick={() => {
        key.current = '';
        reload(attempt + 1);
      }}
    >
      {t('companion.reload')}
    </button>
  );
  const detail = <button onClick={() => actions.onDraft(id)}>{t('assistant.viewDraft')}</button>;
  if (draft && draft.kind !== 'playlist')
    return (
      <section className="reply-draft">
        <strong>{draft.title}</strong>
        <ControlRow size="sm" className="companion-actions">
          <StateBadge state={draft.status} />
          <Button onClick={() => actions.onDraft(id)}>{t('quickAI.review')}</Button>
        </ControlRow>
      </section>
    );
  return (
    <section className="reply-draft">
      {!draft && !error && <span role="status">{t('common.loading')}</span>}
      {draft && (
        <>
          <strong>{draft.title}</strong>
          {draft.payload.playlist_id != null && (
            <div>
              {patch
                ? t('companion.patch', {
                    added: ids(draft.payload.add_track_ids).length,
                    removed: ids(draft.payload.remove_track_ids).length,
                  })
                : t('companion.replace')}{' '}
              · {String(draft.before?.name || draft.payload.playlist_id)}
              {draft.payload.name && draft.payload.name !== draft.before?.name
                ? ' → ' + String(draft.payload.name)
                : ''}
            </div>
          )}
          {draft.evidence?.length > 0 && (
            <div className="muted">
              {t('companion.basis')}{' '}
              {draft.evidence
                .map((e) => [e.source, e.summary].filter(Boolean).join(' · '))
                .join(' / ')}
            </div>
          )}
          {!tracks ? (
            <span role="status">{t('companion.loading')}</span>
          ) : (
            <>
              <ControlRow className="companion-actions">
                {!!available.length && (
                  <>
                    <button className="primary" onClick={() => actions.play(available)}>
                      {patch ? t('companion.preview') : t('companion.listen')}
                    </button>
                    <button onClick={() => actions.append(available)}>
                      {t('companion.append')}
                    </button>
                  </>
                )}
                {['pending', 'approved'].includes(draft.status) ? (
                  <button disabled={saving || !!error} onClick={() => void update(draft, 'accept')}>
                    {draft.payload.playlist_id ? t('companion.accept') : t('companion.save')}
                  </button>
                ) : draft.status === 'applied' ? (
                  <>
                    <strong role="status">{t('companion.saved')}</strong>
                    {draft.revertible && (
                      <>
                        <span aria-hidden="true">·</span>
                        <Button
                          variant="ghost"
                          disabled={saving || !!error}
                          onClick={() => void update(draft, 'revert')}
                        >
                          {t('companion.undo')}
                        </Button>
                      </>
                    )}
                  </>
                ) : (
                  <StateBadge state={draft.status} />
                )}
                {available.length < tracks.length && !error && retry}
                {detail}
              </ControlRow>
              {tracks.slice(0, expanded ? undefined : 5).map((track, i) => (
                <div className="reply-track" key={i}>
                  <span>{i + 1}</span>
                  {track ? (
                    <>
                      <span title={track.title}>
                        {track.title} <span className="muted">{track.artists.join(' / ')}</span>
                      </span>
                      <span>{time(track.duration_ms / 1000)}</span>
                      <button
                        aria-label={t('companion.playOne', { title: track.title })}
                        onClick={() => actions.play([track])}
                      >
                        <Icon name="play" />
                      </button>
                      <button
                        aria-label={t('trackActions.playNext') + ' ' + track.title}
                        onClick={() => actions.next(track)}
                      >
                        {t('trackActions.playNext')}
                      </button>
                    </>
                  ) : (
                    <span>{t('companion.unavailable')}</span>
                  )}
                </div>
              ))}
              {!tracks.length && <span>{t('companion.noTracks')}</span>}
              {tracks.length > 5 && (
                <button aria-expanded={expanded} onClick={() => expand(!expanded)}>
                  {expanded ? t('companion.less') : t('companion.rest', { n: tracks.length - 5 })}
                </button>
              )}
            </>
          )}
        </>
      )}
      {(!tracks || error) && (
        <ControlRow className="companion-actions">
          {!tracks && detail}
          {error && (
            <>
              <span role="alert">{error}</span>
              {retry}
            </>
          )}
        </ControlRow>
      )}
    </section>
  );
}
