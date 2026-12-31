import { confirmAction } from './ui/confirmation';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { editableLibrary, libraryQuery } from './podcast-libraries';
import { SharingDialog } from './sharing';
import type { PodcastDetail, PodcastSummary } from './podcasts';

export function PodcastInfoEditor({
  podcast,
  onClose,
  onSaved,
}: {
  podcast: PodcastSummary;
  onClose: () => void;
  onSaved: (detail: PodcastDetail) => void;
}) {
  const { t } = useTranslation();
  const [title, setTitle] = useState(podcast.title);
  const [description, setDescription] = useState(podcast.description);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const library = editableLibrary(podcast.libraries);
  const dirty = title.trim() !== podcast.title || description !== podcast.description;
  const close = async () => {
    if (!dirty || (await confirmAction(t('common.discardUnsavedChanges')))) onClose();
  };
  async function save() {
    if (!library) return;
    setBusy(true);
    setError('');
    try {
      const detail = await api<PodcastDetail>(
        '/podcasts/' + encodeURIComponent(podcast.id) + '/settings' + libraryQuery(library.id),
        {
          method: 'PUT',
          body: JSON.stringify({
            title: title.trim() !== podcast.title ? title.trim() : undefined,
            description: description !== podcast.description ? description : undefined,
          }),
        },
      );
      onSaved(detail);
    } catch (error) {
      setError((error as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <SharingDialog
      title={t('podcasts.editInfo')}
      busy={busy}
      onClose={close}
      footer={
        <>
          <button disabled={busy} onClick={close}>
            {t('podcasts.cancel')}
          </button>
          <button
            className="primary"
            disabled={!library || !dirty || !title.trim() || busy}
            onClick={() => void save()}
          >
            {t('sharing.edit')}
          </button>
        </>
      }
    >
      <label>
        {t('podcasts.showTitle')}
        <input
          maxLength={256}
          data-initial-focus
          value={title}
          onChange={(event) => setTitle(event.target.value)}
          disabled={busy}
        />
      </label>
      <label>
        {t('podcasts.showDescription')}
        <textarea
          maxLength={20000}
          rows={6}
          value={description}
          onChange={(event) => setDescription(event.target.value)}
          disabled={busy}
        />
      </label>
      {podcast.libraries.length > 1 && <p className="muted">{t('podcasts.sharedInfo')}</p>}
      {error && <p role="alert">{error}</p>}
    </SharingDialog>
  );
}
