import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { AssistantContext } from './agent-api';
import { Icon } from './icons';
import { openModalDialog } from './modal-dialog';
import { useWorkspaceResource } from './workspace-ui';

type Annotation = {
  id: string;
  spine_index: number;
  note?: string | null;
  selected_text: string;
};
type Selection = {
  chapterTitles?: AssistantContext['chapterTitles'];
  selected: AssistantContext['notes'];
  onChange: (notes: NonNullable<AssistantContext['notes']>) => void;
};

export function BookNotes({
  bookId,
  disabled,
  ...selection
}: Selection & { bookId: string; disabled: boolean }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const { value, error, loading, reload } = useWorkspaceResource<{ items: Annotation[] }>(
    '/books/' + encodeURIComponent(bookId) + '/annotations',
  );
  if (error)
    return (
      <button
        type="button"
        className="prompt-pill"
        disabled={disabled}
        onClick={() => void reload()}
      >
        {t('companion.retryNotes')}
      </button>
    );
  if (!value?.items.length)
    return loading ? (
      <span role="status" className="sr-only">
        {t('common.loading')}
      </span>
    ) : null;
  return (
    <>
      <button
        className="prompt-pill"
        type="button"
        disabled={disabled}
        aria-haspopup="dialog"
        onClick={() => setOpen(true)}
      >
        {t('companion.choose')}
      </button>
      {open && <NotePicker {...selection} items={value.items} onClose={() => setOpen(false)} />}
    </>
  );
}

function NotePicker({
  items,
  selected,
  chapterTitles,
  onChange,
  onClose,
}: Selection & { items: Annotation[]; onClose: () => void }) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  const [query, setQuery] = useState('');
  const [chapter, setChapter] = useState('');
  const [selectedOnly, setSelectedOnly] = useState(false);
  const [draft, setDraft] = useState(() => new Set(selected?.map((note) => note.id)));
  useEffect(() => openModalDialog(dialog.current), []);

  const chapters = [...new Set(items.map((item) => item.spine_index))].sort((a, b) => a - b);
  const title = (index: number) =>
    chapterTitles?.[index] || t('bookshelf.chapterAt', { number: index + 1 });
  const search = query.trim().toLowerCase();
  const chosen = items.filter((item) => draft.has(item.id));
  const visible = selectedOnly
    ? chosen
    : items.filter(
        (item) =>
          (!chapter || String(item.spine_index) === chapter) &&
          (!search ||
            item.note?.toLowerCase().includes(search) ||
            item.selected_text.toLowerCase().includes(search)),
      );
  return (
    <dialog
      className="playlist-editor scroll-dialog book-note-picker"
      data-many={items.length > 4}
      ref={dialog}
      aria-label={t('companion.choose')}
      onCancel={onClose}
    >
      <header className="scroll-dialog-header">
        <div className="editor-heading">
          <h2>{t('companion.choose')}</h2>
          <button
            type="button"
            className="dialog-close"
            aria-label={t('common.close')}
            onClick={onClose}
          >
            <Icon name="close" />
          </button>
        </div>
        <div className="book-note-filters">
          <input
            type="search"
            data-initial-focus
            placeholder={t('companion.searchNotes')}
            aria-label={t('companion.searchNotes')}
            value={selectedOnly ? '' : query}
            disabled={selectedOnly}
            onChange={(event) => setQuery(event.target.value)}
          />
          {chapters.length > 1 && (
            <select
              aria-label={t('companion.chapterFilter')}
              value={selectedOnly ? '' : chapter}
              disabled={selectedOnly}
              onChange={(event) => setChapter(event.target.value)}
            >
              <option value="">{t('companion.allChapters')}</option>
              {chapters.map((index) => (
                <option key={index} value={index}>
                  {title(index)}
                </option>
              ))}
            </select>
          )}
          <button
            type="button"
            aria-pressed={selectedOnly}
            onClick={() => setSelectedOnly(!selectedOnly)}
          >
            {t('companion.selectedOnly')}
          </button>
        </div>
      </header>
      <div className="scroll-dialog-body" key={JSON.stringify([query, chapter, selectedOnly])}>
        {!visible.length && (
          <p role="status" className="muted">
            {t(selectedOnly ? 'companion.noneSelected' : 'companion.noMatches')}
          </p>
        )}
        {visible.map((item) => (
          <label key={item.id}>
            <input
              type="checkbox"
              checked={draft.has(item.id)}
              aria-label={item.note || item.selected_text}
              onChange={(event) => {
                const next = new Set(draft);
                if (event.target.checked) next.add(item.id);
                else next.delete(item.id);
                setDraft(next);
              }}
            />
            <span>
              <small>{title(item.spine_index)}</small>
              <span className={selectedOnly ? undefined : 'book-note-preview'}>
                {item.note || item.selected_text}
              </span>
              {item.note && <small className="book-note-excerpt">{item.selected_text}</small>}
            </span>
          </label>
        ))}
      </div>
      <footer className="scroll-dialog-footer">
        <span role="status">{t('companion.notes', { n: chosen.length })}</span>
        <button
          type="button"
          className="text-button"
          disabled={!chosen.length}
          onClick={() => setDraft(new Set())}
        >
          {t('bookshelf.batch.clear')}
        </button>
        <button type="button" onClick={onClose}>
          {t('common.cancel')}
        </button>
        <button
          type="button"
          className="primary"
          onClick={() => {
            onChange(
              chosen.map((item) => ({ id: item.id, text: item.note || item.selected_text })),
            );
            onClose();
          }}
        >
          {t('companion.done')}
        </button>
      </footer>
    </dialog>
  );
}
