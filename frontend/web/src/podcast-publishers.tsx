import { ControlRow, Select } from './ui/controls';
import { useEffect, useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError } from './api';
import { ModalShell } from './ui/overlays';
import type { PodcastDetail, PodcastSummary } from './podcasts';

export interface PodcastPublisher {
  id: string;
  name: string;
}

export interface PublisherSummary extends PodcastPublisher {
  podcast_count: number;
}

export interface PublisherDetail {
  publisher: PublisherSummary;
  podcasts: PodcastSummary[];
}

export function PodcastByline({
  podcast,
  onOpen,
}: {
  podcast: PodcastSummary;
  onOpen: (publisher: PodcastPublisher) => void;
}) {
  const { t } = useTranslation();
  const { publisher } = podcast;
  const author = podcast.author.trim();
  const separateAuthor = author && author.toLowerCase() !== publisher?.name.toLowerCase();
  if (!author && !publisher) return null;
  return (
    <div className="podcast-meta-subline">
      {separateAuthor && <p className="podcast-meta-author">{author}</p>}
      {publisher && (
        <span className="podcast-publisher-affiliation">
          {separateAuthor && t('podcastPublishers.label')}
          <button
            type="button"
            className="podcast-publisher-link"
            onClick={() => onOpen(publisher)}
          >
            {publisher.name}
          </button>
        </span>
      )}
    </div>
  );
}

export function PublisherEditor({
  podcast,
  onClose,
  onSaved,
}: {
  podcast: PodcastSummary;
  onClose: () => void;
  onSaved: (detail: PodcastDetail) => void;
}) {
  const { t } = useTranslation();
  const choiceId = useId();
  const nameId = useId();
  const [current, setCurrent] = useState(podcast);
  const [publishers, setPublishers] = useState<PublisherSummary[]>([]);
  const [choice, setChoice] = useState(podcast.publisher?.id || 'new');
  const [name, setName] = useState(podcast.author || '');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [conflict, setConflict] = useState(false);
  useEffect(() => {
    let active = true;
    void api<PublisherSummary[]>('/podcasts/publishers')
      .then((items) => {
        if (active) setPublishers(items);
      })
      .catch(() => {
        if (active) setError(t('podcastPublishers.loadListFailed'));
      });
    return () => {
      active = false;
    };
  }, []);

  async function reload() {
    setBusy(true);
    try {
      const fresh = await api<PodcastDetail>(`/podcasts/${encodeURIComponent(podcast.id)}`);
      setCurrent(fresh.podcast);
      setChoice(fresh.podcast.publisher?.id || 'new');
      setName(fresh.podcast.publisher?.name || fresh.podcast.author || '');
      setConflict(false);
      setError('');
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('podcastPublishers.loadDetailsFailed'));
    } finally {
      setBusy(false);
    }
  }

  async function save() {
    if (busy || conflict) return;
    setBusy(true);
    setError('');
    const selection =
      choice === 'new'
        ? { name: name.trim() }
        : { publisher_id: choice === 'none' ? null : choice };
    try {
      const detail = await api<PodcastDetail>(
        `/podcasts/${encodeURIComponent(podcast.id)}/publisher`,
        {
          method: 'PUT',
          body: JSON.stringify({ version: current.publisher_version ?? 1, ...selection }),
        },
      );
      onSaved(detail);
    } catch (reason) {
      setConflict(reason instanceof ApiError && reason.status === 409);
      setError(reason instanceof Error ? reason.message : t('podcastPublishers.saveFailed'));
    } finally {
      setBusy(false);
    }
  }

  return (
    <ModalShell
      layout="custom"
      className="podcasts-modal podcast-publisher-editor scroll-dialog"
      aria-labelledby="publisher-editor-title"
      title={t('podcastPublishers.dialogTitle')}
      titleId="publisher-editor-title"
      closeLabel={t('podcastPublishers.closeDialog')}
      onClose={onClose}
      closeDisabled={busy}
    >
      <form
        className="scroll-dialog-frame"
        onSubmit={(event) => {
          event.preventDefault();
          void save();
        }}
      >
        <div className="podcast-publisher-form scroll-dialog-body">
          <p>{podcast.title}</p>
          <p className="publisher-help">
            {t('podcastPublishers.sourceAuthorNotice', {
              author: podcast.author || t('podcastPublishers.notProvided'),
            })}
          </p>
          <p className="publisher-help">
            {t('podcastPublishers.currentAffiliation', {
              name: current.publisher?.name || t('podcastPublishers.unconfirmed'),
            })}
          </p>
          <div className="publisher-field">
            <label htmlFor={choiceId}>{t('podcastPublishers.selectPublisher')}</label>
            <Select
              aria-label={t('podcastPublishers.selectPublisher')}
              id={choiceId}
              value={choice}
              onValueChange={setChoice}
              disabled={busy}
              items={[
                { value: 'new', label: t('podcastPublishers.inputPublisherName') },
                ...(current.publisher &&
                !publishers.some((item) => item.id === current.publisher!.id)
                  ? [{ value: current.publisher.id, label: current.publisher.name }]
                  : []),
                ...publishers.map((item) => ({
                  value: item.id,
                  label: t('podcastPublishers.publisherItem', {
                    name: item.name,
                    count: item.podcast_count,
                  }),
                })),
                { value: 'none', label: t('podcastPublishers.unlinkPublisher') },
              ]}
            />
          </div>
          {choice === 'new' && (
            <div className="publisher-field">
              <label htmlFor={nameId}>{t('podcastPublishers.publisherNameLabel')}</label>
              <input
                id={nameId}
                value={name}
                onChange={(event) => setName(event.target.value)}
                required
                maxLength={120}
                disabled={busy}
              />
            </div>
          )}
          {error && <p role="alert">{error}</p>}
          {conflict && (
            <button
              type="button"
              className="modal-cancel-btn"
              disabled={busy}
              onClick={() => void reload()}
            >
              {t('podcastPublishers.reloadCurrent')}
            </button>
          )}
        </div>
        <ControlRow as="footer" className="publisher-form-actions scroll-dialog-footer">
          <button type="button" className="modal-cancel-btn" disabled={busy} onClick={onClose}>
            {t('podcastPublishers.cancel')}
          </button>
          <button
            type="submit"
            className="modal-submit-btn"
            disabled={busy || conflict || (choice === 'new' && !name.trim())}
          >
            {busy ? t('podcastPublishers.saving') : t('podcastPublishers.confirmAndSave')}
          </button>
        </ControlRow>
      </form>
    </ModalShell>
  );
}
