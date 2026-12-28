import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from 'react';
import { useTranslation } from 'react-i18next';
import { Icon } from './icons';
import { api } from './api';
import { DialogCloseButton } from './dialog-close';
import { openModalDialog } from './modal-dialog';
import './sharing.css';

export const roles = ['viewer', 'contributor', 'editor', 'manager'] as const;
export type Role = (typeof roles)[number];
export function hasRole(role: Role | '' | undefined, minimum: Role) {
  return !!role && roles.indexOf(role) >= roles.indexOf(minimum);
}
export type UploadResult =
  { id: string } | { status: 'pending' | 'conflict'; submission_id: string };
export type Space = {
  kind: 'music' | 'book' | 'podcast';
  id: string;
  name: string;
  role: Role;
  displayed: boolean;
  require_confirmation: boolean;
  cover_url?: string;
  storage_mode?: 'hardlink' | 'copy';
  storage_backend?: 'local' | 'gdrive';
};
export const Spaces = createContext<Space[]>([]);
export function useSpaces() {
  return useContext(Spaces);
}
export function spacePath(space: Pick<Space, 'kind' | 'id'>) {
  return '/sharing/' + space.kind + '/' + encodeURIComponent(space.id);
}

export function SpaceArtwork({ space }: { space: Space }) {
  const [failed, setFailed] = useState('');
  return (
    <span className="space-artwork" aria-hidden="true">
      {space.cover_url && failed !== space.cover_url ? (
        <img alt="" src={space.cover_url} onError={() => setFailed(space.cover_url!)} />
      ) : (
        <Icon name={space.kind} />
      )}
    </span>
  );
}

export type Submission = {
  id: string;
  kind: Space['kind'];
  library_id: string;
  library_name: string;
  title: string;
  submitter: string;
  version: number;
  status: 'pending' | 'conflict' | 'published' | 'returned' | 'withdrawn';
  reason: string;
  mine: boolean;
  can_review: boolean;
  can_edit: boolean;
  can_resolve: boolean;
  can_withdraw: boolean;
  can_resubmit: boolean;
};
export type Sharing = {
  spaces: Space[];
  submissions: Submission[];
  podcasts: { id: string; title: string; author: string; cover_url: string; followed: boolean }[];
};

export function useSharingResource<T>(path: string, update = 0) {
  const [revision, reload] = useState(0);
  const [data, setData] = useState<T>();
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  useEffect(() => {
    const request = new AbortController();
    setLoading(true);
    setError('');
    void api<T>(path, { signal: request.signal })
      .then((result) => {
        if (!request.signal.aborted) setData(result);
      })
      .catch((cause: Error) => {
        if (!request.signal.aborted) {
          setData(undefined);
          setError(cause.message);
        }
      })
      .finally(() => {
        if (!request.signal.aborted) setLoading(false);
      });
    return () => request.abort();
  }, [path, revision, update]);
  const { t } = useTranslation();
  const refresh = useCallback(() => reload((value) => value + 1), []);
  return {
    data,
    refresh,
    loading,
    error,
    feedback: error ? (
      <div className="sharing-line" role="alert">
        {error}
        <button onClick={refresh}>{t('bookshelf.retry')}</button>
      </div>
    ) : loading && !data ? (
      <p role="status">{t('common.loading')}</p>
    ) : null,
  };
}

export function SharingDialog({
  title,
  children,
  footer,
  busy,
  onClose,
}: {
  title: string;
  children: ReactNode;
  footer?: ReactNode;
  busy?: boolean;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => openModalDialog(dialog.current), []);
  return (
    <dialog
      ref={dialog}
      className="playlist-editor sharing-dialog scroll-dialog"
      aria-label={title}
      onCancel={(event) => {
        event.preventDefault();
        if (!busy) onClose();
      }}
    >
      <header className="scroll-dialog-header editor-heading">
        <h2>{title}</h2>
        <DialogCloseButton aria-label={t('common.close')} disabled={busy} onClick={onClose} />
      </header>
      <div className="scroll-dialog-body sharing-stack">{children}</div>
      {footer && <footer className="scroll-dialog-footer sharing-line">{footer}</footer>}
    </dialog>
  );
}
