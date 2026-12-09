import { useTranslation } from 'react-i18next';
import type { AgentDraft } from './agent-api';
import { DraftEvidence } from './curation-drafts';
import './book-curation.css';

type Chapter = {
  chapter_index: number;
  title: string;
  section_title?: string | null;
  hidden?: boolean;
};
type Resolution = {
  item_id: string;
  action: 'absorb_description' | 'ignore';
  description?: string;
  add_pattern?: string;
};
type SkippedFile = { id: string; relative_path: string };

function text(value: unknown, empty: string) {
  return Array.isArray(value)
    ? value.join(' / ') || empty
    : value == null
      ? empty
      : String(value) || empty;
}

export function BookCurationDraftPreview({ draft }: { draft: AgentDraft }) {
  return (
    <BookCurationChanges
      payload={draft.payload}
      before={draft.before}
      title={draft.title}
      evidence={draft.evidence}
    />
  );
}

export function BookCurationBatchDraftPreview({ draft }: { draft: AgentDraft }) {
  const { t } = useTranslation();
  const items = draft.payload.items as (AgentDraft['payload'] & { book_id: string })[];
  const before = new Map(
    ((draft.before?.items as (Record<string, unknown> & { book_id: string })[]) ?? []).map(
      (book) => [book.book_id, book],
    ),
  );
  return (
    <div className="book-curation-preview tnum">
      <p className="muted">{t('bookCurationBatch.bookCount', { count: items.length })}</p>
      {items.map((book) => (
        <section className="book-curation-batch-book" key={book.book_id}>
          <BookCurationChanges
            payload={book}
            before={before.get(book.book_id)}
            title={book.book_id}
          />
        </section>
      ))}
      <DraftEvidence evidence={draft.evidence} />
    </div>
  );
}

function BookCurationChanges({
  payload,
  before,
  title,
  evidence,
}: Pick<AgentDraft, 'payload' | 'before' | 'title'> & { evidence?: AgentDraft['evidence'] }) {
  const { t } = useTranslation();
  const metadata = (payload.metadata ?? {}) as Record<string, unknown>;
  const chapters = (payload.chapters ?? []) as Chapter[];
  const resolutions = (payload.skipped_files ?? []) as Resolution[];
  const beforeChapters = new Map(
    ((before?.chapters ?? []) as Chapter[]).map((chapter) => [chapter.chapter_index, chapter]),
  );
  const beforeFiles = new Map(
    ((before?.skipped_files ?? []) as SkippedFile[]).map((file) => [file.id, file.relative_path]),
  );
  const beforeMetadata = (before?.metadata ?? {}) as Record<string, unknown>;
  const absorb = resolutions.find((resolution) => resolution.action === 'absorb_description');
  const fields = Object.entries(
    absorb ? { ...metadata, description: absorb.description } : metadata,
  );
  const empty = t('curationDrafts.emptyValue');

  function chapterValue(chapter: Chapter | undefined) {
    if (!chapter) return empty;
    return (
      <>
        <span>{chapter.title}</span>
        <small className="muted">
          {chapter.section_title || t('bookshelf.ungrouped')} ·{' '}
          {t(chapter.hidden ? 'bookshelf.hiddenChapter' : 'bookCuration.visibleChapter')}
        </small>
      </>
    );
  }

  const chapterTable = (
    <table className="book-curation-table book-curation-chapters">
      <thead>
        <tr>
          <th scope="col">{t('bookCuration.chapterNumber')}</th>
          <th scope="col">{t('curationDrafts.currentInfo')}</th>
          <th scope="col">{t('curationDrafts.suggestedValue')}</th>
        </tr>
      </thead>
      <tbody>
        {chapters.map((change) => {
          const before = beforeChapters.get(change.chapter_index);
          return (
            <tr key={change.chapter_index}>
              <th scope="row">{change.chapter_index + 1}</th>
              <td>{chapterValue(before)}</td>
              <td>{chapterValue({ ...before, ...change })}</td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );

  return (
    <div className="book-curation-preview tnum">
      <div>
        <h3>{String(before?.book_title ?? title)}</h3>
        <ul className="book-curation-counts muted tnum" aria-label={t('bookCuration.changeCounts')}>
          <li>{t('bookCuration.metadataCount', { count: fields.length })}</li>
          <li>{t('bookCuration.chapterCount', { count: chapters.length })}</li>
          <li>{t('bookCuration.fileCount', { count: resolutions.length })}</li>
        </ul>
      </div>
      {fields.length > 0 && (
        <section aria-label={t('bookCuration.metadata')}>
          <h4>{t('bookCuration.metadata')}</h4>
          <table className="book-curation-table">
            <thead>
              <tr>
                <th scope="col">{t('curationDrafts.field')}</th>
                <th scope="col">{t('curationDrafts.currentInfo')}</th>
                <th scope="col">{t('curationDrafts.suggestedValue')}</th>
              </tr>
            </thead>
            <tbody>
              {fields.map(([field, value]) => (
                <tr key={field}>
                  <th scope="row">{t(`bookshelf.field.${field}`, { defaultValue: field })}</th>
                  <td>{text(beforeMetadata[field], empty)}</td>
                  <td>{text(value, empty)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </section>
      )}
      {chapters.length > 20 ? (
        <details>
          <summary className="tnum">
            {t('bookCuration.chapterCount', { count: chapters.length })}
          </summary>
          {chapterTable}
        </details>
      ) : (
        chapters.length > 0 && (
          <section aria-label={t('bookshelf.chapters')}>
            <h4>{t('bookshelf.chapters')}</h4>
            {chapterTable}
          </section>
        )
      )}
      {resolutions.length > 0 && (
        <section aria-label={t('bookshelf.intake.heading')}>
          <h4>{t('bookshelf.intake.heading')}</h4>
          <ul className="book-curation-files">
            {resolutions.map((resolution) => (
              <li key={resolution.item_id}>
                <span>{beforeFiles.get(resolution.item_id) ?? resolution.item_id}</span>
                <span className="muted">
                  {t(
                    resolution.action === 'ignore'
                      ? 'bookshelf.intake.ignore'
                      : 'bookshelf.intake.absorb',
                  )}
                  {resolution.add_pattern && (
                    <small>
                      {t('bookCuration.ignorePattern', { pattern: resolution.add_pattern })}
                    </small>
                  )}
                </span>
              </li>
            ))}
          </ul>
        </section>
      )}
      {evidence && <DraftEvidence evidence={evidence} />}
    </div>
  );
}
