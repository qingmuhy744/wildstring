import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError } from './api';
import { SharingDialog, useSharingResource, type Sharing, type Submission } from './sharing';
import { SpaceAccess } from './sharing-access';

type Detail = Submission & {
  filename: string;
  description: string;
  author: string;
  preview_url: string;
  preview_type: string;
  source_url: string;
  preview_token: string;
};
type Action = 'approve' | 'return' | 'edit' | 'resolve' | 'resubmit' | 'withdraw';

export function SharingSubmissions({ initialId }: { initialId?: string }) {
  const { t } = useTranslation();
  const { data, feedback, refresh, loading } = useSharingResource<Sharing>('/sharing');
  const [selected, setSelected] = useState(initialId);
  const [filter, setFilter] = useState('');
  const [notice, setNotice] = useState('');
  const assigned = data?.spaces.filter(
    (space) => space.can_manage && !space.can_configure && space.kind !== 'podcast',
  );
  const queue = data?.submissions ?? [];
  const items = queue.filter(
    (item) => !filter || (filter === 'mine' ? item.mine : item.status === filter),
  );
  return (
    <>
      <section className="management-card sharing-stack">
        <div className="sharing-line sharing-row">
          <h3>{t('sharing.submissions')}</h3>
          <div className="sharing-line">
            {queue.length > 0 && (
              <select
                aria-label={t('sharing.filter')}
                value={filter}
                onChange={(event) => setFilter(event.target.value)}
              >
                <option value="">{t('sharing.all')}</option>
                <option value="mine">{t('sharing.mine')}</option>
                {Array.from(new Set(queue.map((item) => item.status))).map((status) => (
                  <option key={status} value={status}>
                    {t('sharing.' + status)}
                  </option>
                ))}
              </select>
            )}
            <button
              disabled={loading}
              onClick={() => {
                setFilter('');
                refresh();
              }}
            >
              {t('common.refresh')}
            </button>
          </div>
        </div>
        {feedback}
        {notice && <p role="status">{notice}</p>}
        {data && !items.length && <p className="muted">{t('sharing.empty')}</p>}
        {items.map((item) => (
          <div key={item.id} className="sharing-line sharing-row">
            <div>
              <strong>{item.title}</strong>
              <p className="muted tnum">
                {item.library_name} · {item.submitter} · {t('sharing.' + item.status)} ·{' '}
                {t('sharing.version', { version: item.version })}
              </p>
              {item.reason && <p>{item.reason}</p>}
            </div>
            <button
              onClick={() => {
                setNotice('');
                setSelected(item.id);
              }}
            >
              {t('sharing.details')}
            </button>
          </div>
        ))}
      </section>
      {selected && (
        <SubmissionDialog
          id={selected}
          onClose={() => setSelected(undefined)}
          onUpdated={(action) => {
            setSelected(undefined);
            setNotice(t('sharing.done.' + action));
            refresh();
          }}
        />
      )}
      {!!assigned?.length && <SpaceAccess spaces={assigned} onChanged={refresh} />}
      {data?.spaces.some((space) => space.kind === 'book' && space.can_manage) && (
        <BookTrash sharing={data} />
      )}
    </>
  );
}

function BookTrash({ sharing }: { sharing: Sharing }) {
  const { t } = useTranslation();
  const { data, feedback, refresh, loading } = useSharingResource<{
    items: { id: string; title: string; library_id: string }[];
  }>('/books/trash');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  async function restore(id: string) {
    setBusy(true);
    setError('');
    try {
      await api('/books/' + encodeURIComponent(id) + '/restore', { method: 'POST', body: '{}' });
      refresh();
      window.dispatchEvent(new Event('wildstring:books-updated'));
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className="management-card sharing-stack">
      <h3>{t('sharing.trash')}</h3>
      {feedback}
      {error && <p role="alert">{error}</p>}
      {data?.items.length === 0 && <p className="muted">{t('sharing.emptyTrash')}</p>}
      {data?.items.map((book) => (
        <div className="sharing-line sharing-row" key={book.id}>
          <div>
            <strong>{book.title}</strong>
            <p className="muted">
              {
                sharing.spaces.find(
                  (space) => space.kind === 'book' && space.id === book.library_id,
                )?.name
              }
            </p>
          </div>
          <button disabled={busy || loading} onClick={() => void restore(book.id)}>
            {t('sharing.restore')}
          </button>
        </div>
      ))}
    </section>
  );
}

function SubmissionDialog({
  id,
  onClose,
  onUpdated,
}: {
  id: string;
  onClose: () => void;
  onUpdated: (action: Action) => void;
}) {
  const { t } = useTranslation();
  const path = '/sharing/submissions/' + encodeURIComponent(id);
  const { data: item, feedback, refresh, loading } = useSharingResource<Detail>(path);
  const [error, setError] = useState('');
  const [stale, setStale] = useState(false);
  const [busy, setBusy] = useState(false);
  const [title, setTitle] = useState<string>();
  const [reason, setReason] = useState('');
  const [preview, setPreview] = useState<'loading' | 'download' | 'ready' | 'failed'>('loading');
  const [attempt, retry] = useState(0);
  const draftTitle = (title ?? item?.title ?? '').trim();
  const ready =
    !!item?.preview_token && preview === 'ready' && !stale && !loading && draftTitle === item.title;
  async function act(action: Action) {
    if (!item) return;
    if (
      action === 'withdraw' &&
      !window.confirm(t('sharing.confirmWithdraw', { title: item.title }))
    )
      return;
    setBusy(true);
    setError('');
    try {
      await api(path + '/' + action, {
        method: 'POST',
        body: JSON.stringify({
          version: item.version,
          ...(action === 'approve' || action === 'return'
            ? { preview_token: item.preview_token }
            : {}),
          ...(action === 'return' ? { reason: reason.trim() } : {}),
          ...(['edit', 'resolve', 'resubmit'].includes(action) ? { title: draftTitle } : {}),
        }),
      });
      onUpdated(action);
    } catch (cause) {
      setError((cause as Error).message);
      if (cause instanceof ApiError && [403, 404, 409].includes(cause.status)) setStale(true);
    } finally {
      setBusy(false);
    }
  }
  return (
    <SharingDialog
      title={t('sharing.details')}
      busy={busy}
      onClose={onClose}
      footer={
        item && (
          <>
            {error && <p role="alert">{error}</p>}
            {stale ? (
              <button
                onClick={() => {
                  setTitle(undefined);
                  setReason('');
                  setStale(false);
                  setError('');
                  setPreview('loading');
                  refresh();
                }}
              >
                {t('common.refresh')}
              </button>
            ) : (
              <>
                {item.can_withdraw && (
                  <button
                    disabled={busy || loading}
                    className="danger"
                    onClick={() => void act('withdraw')}
                  >
                    {t('sharing.withdraw')}
                  </button>
                )}
                {item.can_edit && !item.can_resolve && !item.can_resubmit && (
                  <button
                    disabled={busy || loading || !draftTitle || draftTitle === item.title}
                    onClick={() => void act('edit')}
                  >
                    {t('sharing.edit')}
                  </button>
                )}
                {item.can_resolve && (
                  <button
                    disabled={busy || loading || !draftTitle}
                    onClick={() => void act('resolve')}
                  >
                    {t('sharing.resolve')}
                  </button>
                )}
                {item.can_resubmit && (
                  <button
                    className="primary"
                    disabled={busy || loading || !draftTitle}
                    onClick={() => void act('resubmit')}
                  >
                    {t('sharing.resubmit')}
                  </button>
                )}
                {item.can_review && (
                  <>
                    <button
                      disabled={busy || !ready || !reason.trim()}
                      onClick={() => void act('return')}
                    >
                      {t('sharing.return')}
                    </button>
                    <button
                      className="primary"
                      disabled={busy || !ready || !!reason.trim()}
                      onClick={() => void act('approve')}
                    >
                      {t('sharing.approve')}
                    </button>
                  </>
                )}
              </>
            )}
          </>
        )
      }
    >
      {feedback}
      {item && !loading && (
        <>
          <div>
            <strong>{item.title}</strong>
            <p className="muted tnum">
              {item.library_name} · {item.submitter} · {t('sharing.' + item.status)} ·{' '}
              {t('sharing.version', { version: item.version })}
            </p>
            {item.reason && <p>{item.reason}</p>}
          </div>
          {item.author && <p>{item.author}</p>}
          {item.description && <p>{item.description}</p>}
          {item.source_url && (
            <a href={item.source_url} target="_blank" rel="noreferrer">
              {item.source_url}
            </a>
          )}
          {item.filename && <span className="muted">{item.filename}</span>}
          {item.preview_url ? (
            <>
              <Preview key={attempt} item={item} onState={setPreview} />
              {preview === 'loading' && <p role="status">{t('common.loading')}</p>}
              {preview === 'failed' && (
                <div className="sharing-line" role="alert">
                  {t('sharing.previewFailed')}
                  <button
                    onClick={() => {
                      setPreview('loading');
                      retry((value) => value + 1);
                    }}
                  >
                    {t('bookshelf.retry')}
                  </button>
                </div>
              )}
            </>
          ) : (
            item.can_review && <p role="alert">{t('sharing.noPreview')}</p>
          )}
          {(item.can_edit || item.can_resubmit || item.can_resolve) && (
            <label>
              {t('sharing.title')}
              <input
                disabled={busy}
                value={title ?? item.title}
                onChange={(event) => setTitle(event.target.value)}
              />
            </label>
          )}
          {item.can_review && (
            <>
              {item.can_edit && draftTitle !== item.title && (
                <p className="muted">{t('sharing.recuse')}</p>
              )}
              <label>
                {t('sharing.reason')}
                <textarea
                  disabled={busy}
                  value={reason}
                  onChange={(event) => setReason(event.target.value)}
                />
              </label>
            </>
          )}
        </>
      )}
    </SharingDialog>
  );
}

function Preview({
  item,
  onState,
}: {
  item: Detail;
  onState: (status: 'download' | 'ready' | 'failed') => void;
}) {
  const { t } = useTranslation();
  const [file, setFile] = useState('');
  const [text, setText] = useState('');
  const plain = item.preview_type.startsWith('text/plain');
  const pdf = item.preview_type === 'application/pdf';
  useEffect(() => {
    if (item.kind !== 'book') return;
    const request = new AbortController();
    let url = '';
    void (async () => {
      const response = await fetch(item.preview_url, {
        signal: request.signal,
        credentials: 'same-origin',
      });
      if (!response.ok) throw new Error();
      const blob = await response.blob();
      if (!blob.size) throw new Error();
      const contents = plain ? await blob.text() : '';
      if (request.signal.aborted) return;
      url = URL.createObjectURL(blob);
      setFile(url);
      setText(contents);
      onState(plain || pdf ? 'ready' : 'download');
    })().catch(() => {
      if (!request.signal.aborted) onState('failed');
    });
    return () => {
      request.abort();
      if (url) URL.revokeObjectURL(url);
    };
  }, [item, plain, pdf, onState]);
  if (item.kind !== 'book')
    return (
      <audio
        controls
        preload="metadata"
        src={item.preview_url}
        onLoadedMetadata={() => onState('ready')}
        onError={() => onState('failed')}
      />
    );
  return file ? (
    <>
      {plain && <pre className="sharing-text">{text}</pre>}
      {pdf && <iframe title={item.title} src={file} />}
      <a href={file} download={item.filename} onClick={() => onState('ready')}>
        {t('sharing.original')}
      </a>
    </>
  ) : null;
}
