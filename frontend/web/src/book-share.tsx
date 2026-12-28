import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import type { Book } from './book-session';
import type { BookLibrary } from './bookshelf';
import { SharingDialog, type UploadResult } from './sharing';

const metadata = [
  'authors',
  'tags',
  'description',
  'publisher',
  'language',
  'series_name',
  'published_year',
] as const;

export function BookShare({
  book,
  targets,
  onClose,
  onShared,
}: {
  book: Book;
  targets: BookLibrary[];
  onClose: () => void;
  onShared: (message: string) => void;
}) {
  const { t } = useTranslation();
  const [targetId, setTargetId] = useState(targets.length === 1 ? targets[0].id : '');
  const [fields, setFields] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const target = targets.find((item) => item.id === targetId);
  const available = metadata.filter((name) => String(book[name] ?? '').trim());
  async function share() {
    if (!target) return;
    setBusy(true);
    setError('');
    try {
      const result = await api<UploadResult>('/books/' + encodeURIComponent(book.id) + '/share', {
        method: 'POST',
        body: JSON.stringify({ library_id: target.id, fields }),
        timeoutMs: 0,
      });
      onShared(
        t('status' in result ? 'sharing.submitted' : 'sharing.publishedTo', { name: target.name }),
      );
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <SharingDialog
      title={t('sharing.shareBook')}
      busy={busy}
      onClose={onClose}
      footer={
        <>
          {error && <p role="alert">{error}</p>}
          <button onClick={onClose} disabled={busy}>
            {t('common.cancel')}
          </button>
          <button className="primary" disabled={busy || !target} onClick={() => void share()}>
            {t(
              busy
                ? 'bookshelf.uploading'
                : target?.mode === 'collaboration'
                  ? 'sharing.submit'
                  : 'sharing.publish',
            )}
          </button>
        </>
      }
    >
      <strong>{book.title}</strong>
      {targets.length ? (
        <>
          <label className="sharing-line">
            {t('sharing.destination')}
            <select
              disabled={busy}
              value={targetId}
              onChange={(event) => setTargetId(event.target.value)}
            >
              <option value="" disabled>
                {t('sharing.chooseBook')}
              </option>
              {targets.map((item) => (
                <option key={item.id} value={item.id}>
                  {item.name} · {t('sharing.' + item.mode)}
                </option>
              ))}
            </select>
          </label>
          <p className="muted">
            {t(available.length ? 'sharing.bookScopeWithFields' : 'sharing.bookScope')}
          </p>
          {available.length > 0 && (
            <div className="sharing-stack">
              {available.map((name) => (
                <label className="sharing-line" key={name}>
                  <input
                    type="checkbox"
                    disabled={busy}
                    checked={fields.includes(name)}
                    onChange={(event) =>
                      setFields(
                        event.target.checked
                          ? [...fields, name]
                          : fields.filter((field) => field !== name),
                      )
                    }
                  />
                  {t('bookshelf.field.' + name)}
                  <span className="muted">
                    {Array.isArray(book[name]) ? book[name].join(' · ') : book[name]}
                  </span>
                </label>
              ))}
            </div>
          )}
        </>
      ) : (
        <p>{t('sharing.noTargets')}</p>
      )}
    </SharingDialog>
  );
}
