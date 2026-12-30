import { ControlRow } from './ui/controls';
import { Tabs } from './ui/feedback';
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, time } from './api';
import { ModalShell } from './ui/overlays';
import type { AudioChapter, AudioManifest } from './book-session';
import './book-chapters-editor.css';

type ChapterFields = Pick<AudioChapter, 'title' | 'section_title' | 'hidden'>;

export function BookChaptersEditor({
  bookId,
  manifest,
  canManage,
  local,
  onClose,
  onPreview,
  onSave,
}: {
  bookId: string;
  manifest: AudioManifest;
  canManage: boolean;
  local: boolean;
  onClose: () => void;
  onPreview: (index: number) => void;
  onSave: (manifest: AudioManifest, structural: boolean) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const [tab, setTab] = useState<'chapters' | 'tracks'>('chapters');
  const [drafts, setDrafts] = useState(new Map<number, Partial<ChapterFields>>());
  const [order, setOrder] = useState<number[]>([]);
  const [selected, setSelected] = useState(new Set<number>());
  const [search, setSearch] = useState('');
  const [tool, setTool] = useState<'replace' | 'section' | null>(null);
  const [confirmReset, setConfirmReset] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const prefix = `/books/${bookId}/audiobook`;

  const query = search.trim().toLocaleLowerCase();
  const chapters = manifest.chapters.map((chapter) => ({
    ...chapter,
    ...drafts.get(chapter.chapter_index),
  }));
  const visible = chapters.filter(
    (chapter) => !query || chapter.title.toLocaleLowerCase().includes(query),
  );
  const allSelected =
    visible.length > 0 && visible.every((chapter) => selected.has(chapter.chapter_index));
  const orderedFiles = order.length ? order.map((index) => manifest.files[index]) : manifest.files;
  const firstInvalid = [...drafts.values()].some(
    (draft) => draft.title !== undefined && !draft.title.trim(),
  );

  function edit(
    indices: Iterable<number>,
    changes: (chapter: AudioChapter) => Partial<ChapterFields>,
  ) {
    const next = new Map(drafts);
    for (const index of indices) {
      const original = manifest.chapters[index];
      const fields = { ...next.get(index), ...changes(chapters[index]) };
      if (fields.title === original.title) delete fields.title;
      if (fields.section_title === original.section_title) delete fields.section_title;
      if (fields.hidden === original.hidden) delete fields.hidden;
      if (Object.keys(fields).length) next.set(index, fields);
      else next.delete(index);
    }
    setDrafts(next);
  }

  async function save(path: string, method: string, body?: object, structural = false) {
    setPending(true);
    setError('');
    try {
      const result = await api<AudioManifest>(prefix + path, {
        method,
        body: body ? JSON.stringify(body) : undefined,
      });
      onSave(result, structural);
      if (structural) {
        setOrder([]);
        setSelected(new Set());
        setConfirmReset(false);
      } else setDrafts(new Map());
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setPending(false);
    }
  }

  function move(position: number, offset: number) {
    const next = orderedFiles.map((file) => file.file_index);
    const target = position + offset;
    [next[position], next[target]] = [next[target], next[position]];
    setOrder(next.every((index, position) => index === position) ? [] : next);
  }

  return (
    <ModalShell
      layout="custom"
      aria-label={t('bookshelf.manageChapters')}
      className="book-chapter-dialog book-chapter-editor"
      title={t('bookshelf.manageChapters')}
      closeLabel={t('bookshelf.close')}
      onClose={onClose}
      closeDisabled={pending}
    >
      {error && (
        <p className="book-editor-error" role="alert">
          {t('bookshelf.chapterSaveFailed', { error })}
        </p>
      )}
      <Tabs
        className="book-editor-tabs"
        label={t('bookshelf.manageChapters')}
        value={tab}
        onValueChange={setTab}
        items={(['chapters', 'tracks'] as const).map((value) => ({
          value,
          label: t(`bookshelf.${value}`),
          controls: id + '-' + value,
        }))}
      />
      <div className="book-editor-columns">
        <section
          id={`${id}-chapters`}
          className="book-editor-column"
          data-tab-active={tab === 'chapters'}
          aria-label={t('bookshelf.chapters')}
        >
          <h3>{t('bookshelf.chapters')}</h3>
          <ControlRow size="lg" className="book-chapter-tools">
            <input
              type="search"
              aria-label={t('bookshelf.searchChapters')}
              placeholder={t('bookshelf.searchChapters')}
              value={search}
              onChange={(event) => setSearch(event.target.value)}
            />
            <button
              type="button"
              disabled={!visible.length || allSelected || pending}
              onClick={() =>
                setSelected(
                  new Set([...selected, ...visible.map((chapter) => chapter.chapter_index)]),
                )
              }
            >
              {t('bookshelf.selectResults')}
            </button>
            {selected.size > 0 && (
              <button
                type="button"
                className="tnum"
                disabled={pending}
                onClick={() => {
                  setSelected(new Set());
                  setTool(null);
                }}
              >
                {t('bookshelf.clearChapterSelection', { count: selected.size })}
              </button>
            )}
          </ControlRow>
          {selected.size > 0 && (
            <>
              <ControlRow
                size="lg"
                className="book-chapter-tools"
                aria-label={t('bookshelf.batchActions')}
              >
                <button
                  type="button"
                  disabled={pending}
                  onClick={() => setTool(tool === 'replace' ? null : 'replace')}
                >
                  {t('bookshelf.findReplace')}
                </button>
                <button
                  type="button"
                  disabled={pending}
                  onClick={() => setTool(tool === 'section' ? null : 'section')}
                >
                  {t('bookshelf.setSection')}
                </button>
                <button
                  type="button"
                  disabled={pending}
                  onClick={() => edit(selected, () => ({ hidden: true }))}
                >
                  {t('bookshelf.hideSelected')}
                </button>
                <button
                  type="button"
                  disabled={pending}
                  onClick={() => edit(selected, () => ({ hidden: false }))}
                >
                  {t('bookshelf.showSelected')}
                </button>
              </ControlRow>
              {tool && (
                <form
                  className="book-chapter-tools"
                  key={tool}
                  onSubmit={(event) => {
                    event.preventDefault();
                    const values = new FormData(event.currentTarget);
                    if (tool === 'section')
                      edit(selected, () => ({
                        section_title: String(values.get('section')).trim() || null,
                      }));
                    else
                      edit(selected, (chapter) => ({
                        title: chapter.title
                          .replaceAll(String(values.get('find')), () =>
                            String(values.get('replace')),
                          )
                          .slice(0, 4096),
                      }));
                    setTool(null);
                  }}
                >
                  {tool === 'section' ? (
                    <input
                      name="section"
                      aria-label={t('bookshelf.sectionTitle')}
                      placeholder={t('bookshelf.sectionTitle')}
                      maxLength={4096}
                    />
                  ) : (
                    <>
                      <input
                        name="find"
                        aria-label={t('bookshelf.findText')}
                        placeholder={t('bookshelf.findText')}
                        required
                        maxLength={4096}
                      />
                      <input
                        name="replace"
                        aria-label={t('bookshelf.replaceText')}
                        placeholder={t('bookshelf.replaceText')}
                        maxLength={4096}
                      />
                    </>
                  )}
                  <button type="submit" disabled={pending}>
                    {t('bookshelf.previewChanges')}
                  </button>
                </form>
              )}
            </>
          )}
          <ol className="book-editor-rows">
            {visible.map((chapter) => {
              const index = chapter.chapter_index;
              const number = index + 1;
              return (
                <li key={index} className="book-editor-row" data-dirty={drafts.has(index)}>
                  <div className="book-editor-row-main">
                    <label className="book-editor-check tnum">
                      <input
                        type="checkbox"
                        checked={selected.has(index)}
                        aria-label={t('bookshelf.selectChapter', { number })}
                        disabled={pending}
                        onChange={(event) => {
                          const next = new Set(selected);
                          if (event.target.checked) next.add(index);
                          else next.delete(index);
                          setSelected(next);
                        }}
                      />
                      {number}
                    </label>
                    <input
                      aria-label={t('bookshelf.chapterTitle')}
                      value={chapter.title}
                      maxLength={4096}
                      disabled={pending}
                      onChange={(event) => edit([index], () => ({ title: event.target.value }))}
                    />
                    <button type="button" disabled={pending} onClick={() => onPreview(index)}>
                      {t('bookshelf.previewChapter')}
                    </button>
                  </div>
                  <div className="book-editor-row-secondary">
                    <input
                      aria-label={t('bookshelf.sectionTitle')}
                      placeholder={t('bookshelf.sectionTitle')}
                      value={chapter.section_title ?? ''}
                      maxLength={4096}
                      disabled={pending}
                      onChange={(event) =>
                        edit([index], () => ({ section_title: event.target.value || null }))
                      }
                    />
                    <label className="book-editor-check">
                      <input
                        type="checkbox"
                        checked={chapter.hidden}
                        disabled={pending}
                        onChange={(event) =>
                          edit([index], () => ({ hidden: event.target.checked }))
                        }
                      />
                      {t('bookshelf.hiddenChapter')}
                    </label>
                    <time className="muted tnum">{time(chapter.duration_ms / 1000)}</time>
                  </div>
                </li>
              );
            })}
          </ol>
          {!visible.length && (
            <p role="status" className="muted">
              {t('bookshelf.noChaptersMatch')}
            </p>
          )}
          <ControlRow as="footer" size="lg" className="book-chapter-tools">
            {drafts.size > 5000 && <p role="status">{t('bookshelf.chapterBatchLimit')}</p>}
            <button
              type="button"
              className="primary tnum"
              disabled={pending || !drafts.size || firstInvalid || drafts.size > 5000}
              onClick={() =>
                void save('/chapters/batch', 'PATCH', {
                  items: [...drafts].map(([chapter_index, changes]) => ({
                    chapter_index,
                    ...changes,
                  })),
                })
              }
            >
              {t('bookshelf.saveChapterChanges', { count: drafts.size })}
            </button>
          </ControlRow>
        </section>
        <section
          id={`${id}-tracks`}
          className="book-editor-column"
          data-tab-active={tab === 'tracks'}
          aria-label={t('bookshelf.tracks')}
        >
          <h3>{t('bookshelf.tracks')}</h3>
          <ol className="book-editor-rows">
            {orderedFiles.map((file, index) => (
              <li className="book-editor-track" key={file.file_index}>
                <span className="book-editor-filename" title={file.relative_name}>
                  {file.relative_name}
                </span>
                <ControlRow size="lg" className="book-chapter-tools">
                  <time className="muted tnum">{time(file.duration_ms / 1000)}</time>
                  {file.codec && <span className="muted">{file.codec.toUpperCase()}</span>}
                  {canManage && local && orderedFiles.length > 1 && (
                    <>
                      <button
                        type="button"
                        disabled={pending || confirmReset || index === 0}
                        onClick={() => move(index, -1)}
                      >
                        {t('bookshelf.moveTrackUp')}
                      </button>
                      <button
                        type="button"
                        disabled={pending || confirmReset || index === orderedFiles.length - 1}
                        onClick={() => move(index, 1)}
                      >
                        {t('bookshelf.moveTrackDown')}
                      </button>
                    </>
                  )}
                </ControlRow>
              </li>
            ))}
          </ol>
          {!orderedFiles.length && (
            <p role="status" className="muted">
              {t('bookshelf.empty')}
            </p>
          )}
          {canManage && orderedFiles.length > 0 && (
            <ControlRow as="footer" size="lg" className="book-chapter-tools">
              {local && orderedFiles.length > 1 && (
                <button
                  type="button"
                  disabled={pending || !order.length || drafts.size > 0}
                  onClick={() => void save('/files/reorder', 'POST', { file_indices: order }, true)}
                >
                  {t('bookshelf.saveTrackOrder')}
                </button>
              )}
              {confirmReset ? (
                <>
                  <p role="status">{t('bookshelf.resetChaptersConfirm')}</p>
                  <button
                    type="button"
                    className="danger"
                    disabled={pending || drafts.size > 0}
                    onClick={() =>
                      void save('/chapters/reset-from-tracks', 'POST', undefined, true)
                    }
                  >
                    {t('bookshelf.confirmResetChapters')}
                  </button>
                  <button type="button" disabled={pending} onClick={() => setConfirmReset(false)}>
                    {t('bookshelf.cancel')}
                  </button>
                </>
              ) : (
                <button
                  type="button"
                  disabled={pending || drafts.size > 0 || order.length > 0}
                  onClick={() => setConfirmReset(true)}
                >
                  {t('bookshelf.resetChapters')}
                </button>
              )}
              {drafts.size > 0 && <p className="muted">{t('bookshelf.saveBeforeTrackChanges')}</p>}
            </ControlRow>
          )}
        </section>
      </div>
    </ModalShell>
  );
}
