import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { openModalDialog } from './modal-dialog';
import { errorFeedback } from './workspace-ui';

export interface ReaderFont {
  id: string;
  name: string;
  family: string;
  format: 'ttf' | 'otf';
  filename: string;
  sha256: string;
  file_size: number;
  created_at: number;
}

export interface ReaderFontList {
  items: ReaderFont[];
  can_manage: boolean;
}

const loadedFamilies = new Map<string, string>();
const loadingFamilies = new Map<string, Promise<string>>();

export function readerFontCssName(id: string) {
  return `ws-reader-font-${id}`;
}

export function fetchReaderFonts(signal?: AbortSignal) {
  return api<ReaderFontList>('/reader-fonts', { signal });
}

export function ensureWebFontLoaded(font: ReaderFont): Promise<string> {
  const cached = loadedFamilies.get(font.id);
  if (cached === font.sha256) return Promise.resolve(readerFontCssName(font.id));
  const key = `${font.id}:${font.sha256}`;
  const inflight = loadingFamilies.get(key);
  if (inflight) return inflight;
  const familyName = readerFontCssName(font.id);
  const url = `/api/v1/reader-fonts/${encodeURIComponent(font.id)}/file?v=${encodeURIComponent(font.sha256)}`;
  const promise = (async () => {
    const face = new FontFace(familyName, `url("${url}")`);
    const loaded = await face.load();
    document.fonts.add(loaded);
    loadedFamilies.set(font.id, font.sha256);
    return familyName;
  })().finally(() => {
    loadingFamilies.delete(key);
  });
  loadingFamilies.set(key, promise);
  return promise;
}

function formatBytes(bytes: number) {
  if (bytes < 1024 * 1024) return `${Math.max(1, Math.round(bytes / 1024))} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

export function ReaderFontsManager({
  onChanged,
  compact = false,
}: {
  onChanged?: (list: ReaderFontList) => void;
  compact?: boolean;
}) {
  const { t } = useTranslation();
  const [data, setData] = useState<ReaderFontList | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<React.ReactNode>('');
  const [notice, setNotice] = useState('');
  const [nameInput, setNameInput] = useState('');
  const fileRef = useRef<HTMLInputElement>(null);

  async function reload(signal?: AbortSignal) {
    setLoading(true);
    try {
      const next = await fetchReaderFonts(signal);
      if (signal?.aborted) return;
      setData(next);
      setError('');
      onChanged?.(next);
    } catch (reason) {
      if (!signal?.aborted) setError(errorFeedback(reason));
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }

  useEffect(() => {
    const controller = new AbortController();
    void reload(controller.signal);
    return () => controller.abort();
  }, []);

  async function upload(file: File) {
    if (busy) return;
    if (!/\.(ttf|otf)$/i.test(file.name)) {
      setError(t('errors.invalid_font_file'));
      if (fileRef.current) fileRef.current.value = '';
      return;
    }
    if (file.size > 30 * 1024 * 1024) {
      setError(t('errors.font_too_large'));
      if (fileRef.current) fileRef.current.value = '';
      return;
    }
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const form = new FormData();
      form.append('file', file);
      if (nameInput.trim()) form.append('name', nameInput.trim());
      await api<ReaderFont>('/reader-fonts', { method: 'POST', body: form });
      setNameInput('');
      setNotice(t('readerFonts.uploaded'));
      await reload();
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
      if (fileRef.current) fileRef.current.value = '';
    }
  }

  async function remove(font: ReaderFont) {
    if (busy) return;
    if (!confirm(t('readerFonts.deleteConfirm', { name: font.name }))) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await api(`/reader-fonts/${encodeURIComponent(font.id)}`, { method: 'DELETE' });
      loadedFamilies.delete(font.id);
      setNotice(t('readerFonts.deleted'));
      await reload();
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }

  const content = (
    <>
      {!compact && (
        <>
          <h2>{t('readerFonts.title')}</h2>
          <p className="muted">{t('readerFonts.description')}</p>
        </>
      )}
      {error && (
        <p role="alert" className="reader-font-error">
          {error}
        </p>
      )}
      {notice && (
        <p role="status" className="muted">
          {notice}
        </p>
      )}
      {data?.can_manage && (
        <div className="reader-font-upload">
          <input
            type="text"
            maxLength={80}
            value={nameInput}
            disabled={busy}
            placeholder={t('readerFonts.namePlaceholder')}
            aria-label={t('readerFonts.nameLabel')}
            onChange={(event) => setNameInput(event.target.value)}
          />
          <input
            ref={fileRef}
            type="file"
            accept=".ttf,.otf,font/ttf,font/otf"
            hidden
            onChange={(event) => {
              const file = event.target.files?.[0];
              if (file) void upload(file);
            }}
          />
          <button
            type="button"
            className="primary"
            disabled={busy}
            onClick={() => fileRef.current?.click()}
          >
            {busy ? t('readerFonts.uploading') : t('readerFonts.upload')}
          </button>
        </div>
      )}
      {loading && !data ? (
        <p role="status" className="muted">
          {t('common.loading')}
        </p>
      ) : data && !data.items.length ? (
        <p className="muted">{t('readerFonts.empty')}</p>
      ) : (
        <ul className="reader-font-list">
          {data?.items.map((font) => (
            <li key={font.id} className="reader-font-row">
              <div className="reader-font-meta">
                <strong>{font.name}</strong>
                <span className="muted tnum">
                  {font.format.toUpperCase()} · {formatBytes(font.file_size)}
                </span>
              </div>
              {data.can_manage && (
                <button
                  type="button"
                  className="text-button danger"
                  disabled={busy}
                  aria-label={t('readerFonts.deleteAria', { name: font.name })}
                  onClick={() => void remove(font)}
                >
                  {t('readerFonts.delete')}
                </button>
              )}
            </li>
          ))}
        </ul>
      )}
    </>
  );

  if (compact) return <div className="reader-fonts-compact">{content}</div>;
  return <section className="management-card reader-fonts-card">{content}</section>;
}

export function ReaderFontsDialog({
  onClose,
  onChanged,
}: {
  onClose: () => void;
  onChanged?: (list: ReaderFontList) => void;
}) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => openModalDialog(dialog.current), []);
  return (
    <dialog
      ref={dialog}
      className="playlist-editor reader-fonts-dialog"
      aria-label={t('readerFonts.title')}
      onCancel={(event) => {
        event.preventDefault();
        onClose();
      }}
    >
      <div className="reader-fonts-dialog-head">
        <h2>{t('readerFonts.title')}</h2>
        <button
          type="button"
          className="dialog-close"
          onClick={onClose}
          aria-label={t('common.close')}
        >
          ×
        </button>
      </div>
      <p className="muted">{t('readerFonts.description')}</p>
      <ReaderFontsManager compact onChanged={onChanged} />
    </dialog>
  );
}
