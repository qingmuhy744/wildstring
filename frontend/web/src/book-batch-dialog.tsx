import { useLayoutEffect, useId, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { DialogTitleBar } from './dialog-title-bar';
import { openModalDialog } from './modal-dialog';

export type BatchResult = {
  succeeded: string[];
  skipped: { reason: string }[];
  failed: { reason: string }[];
  requeued_skipped_count?: number;
};

export const batchCounts = (result: BatchResult) => ({
  succeeded: result.succeeded.length,
  skipped: result.skipped.length,
  failed: result.failed.length,
  requeued: result.requeued_skipped_count ?? 0,
});

const fields = ['authors', 'narrators', 'series_name', 'publisher', 'language', 'tags'] as const;
type Field = (typeof fields)[number];
type TagsMode = 'replace' | 'add' | 'remove';

export type BatchMetadata = Partial<Record<Field, string | string[] | null>> & {
  tags_mode?: TagsMode;
};

export function BookBatchDialog({
  count,
  busy,
  error,
  onClose,
  onSave,
}: {
  count: number;
  busy: boolean;
  error: string;
  onClose: () => void;
  onSave: (metadata: BatchMetadata) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const dialog = useRef<HTMLDialogElement>(null);
  const [enabled, setEnabled] = useState<Field[]>([]);
  const [draft, setDraft] = useState<Partial<Record<Field, string>>>({});
  const [tagsMode, setTagsMode] = useState<TagsMode>('replace');

  useLayoutEffect(() => openModalDialog(dialog.current), []);

  return (
    <dialog
      ref={dialog}
      className="book-batch-dialog scroll-dialog"
      aria-labelledby={id}
      onCancel={(event) => {
        event.preventDefault();
        if (!busy) onClose();
      }}
    >
      <DialogTitleBar
        title={t('bookshelf.batch.metadata')}
        titleId={id}
        onClose={onClose}
        disabled={busy}
      />
      <form
        className="scroll-dialog-frame"
        onSubmit={(event) => {
          event.preventDefault();
          const metadata: BatchMetadata = {};
          for (const field of enabled) {
            const value = draft[field]?.trim() ?? '';
            metadata[field] =
              field === 'authors' || field === 'narrators' || field === 'tags'
                ? value
                    .split(/[,，、]/)
                    .map((item) => item.trim())
                    .filter(Boolean)
                : value || null;
          }
          if (enabled.includes('tags')) metadata.tags_mode = tagsMode;
          onSave(metadata);
        }}
      >
        <div className="scroll-dialog-body">
          <p className="muted tnum">{t('bookshelf.batch.selected', { count })}</p>
          <fieldset className="book-batch-fields" disabled={busy}>
            {fields.map((field) => {
              const selected = enabled.includes(field);
              const name = t(`bookshelf.field.${field}`);
              const multiple = field === 'authors' || field === 'narrators' || field === 'tags';
              return (
                <div className="book-batch-field" key={field}>
                  <label>
                    <input
                      type="checkbox"
                      checked={selected}
                      onChange={() =>
                        setEnabled((previous) =>
                          selected
                            ? previous.filter((value) => value !== field)
                            : [...previous, field],
                        )
                      }
                    />
                    {name}
                  </label>
                  <input
                    aria-label={name}
                    disabled={!selected}
                    maxLength={4096}
                    placeholder={multiple ? t('bookshelf.batch.commaSeparated') : undefined}
                    value={draft[field] ?? ''}
                    onChange={(event) => setDraft({ ...draft, [field]: event.target.value })}
                  />
                  {field === 'tags' && selected && (
                    <select
                      aria-label={t('bookshelf.batch.tagsMode')}
                      value={tagsMode}
                      onChange={(event) => setTagsMode(event.target.value as TagsMode)}
                    >
                      {(['replace', 'add', 'remove'] as const).map((mode) => (
                        <option key={mode} value={mode}>
                          {t(`bookshelf.batch.tags.${mode}`)}
                        </option>
                      ))}
                    </select>
                  )}
                </div>
              );
            })}
          </fieldset>
          {error && (
            <p className="error" role="alert">
              {error}
            </p>
          )}
        </div>
        <footer className="book-batch-controls scroll-dialog-footer">
          <button type="button" disabled={busy} onClick={onClose}>
            {t('bookshelf.cancel')}
          </button>
          <button type="submit" className="primary" disabled={busy || !enabled.length}>
            {t('bookshelf.save')}
          </button>
        </footer>
      </form>
    </dialog>
  );
}
