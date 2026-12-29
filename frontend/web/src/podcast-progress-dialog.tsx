import { useEffect, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { DialogTitleBar } from './dialog-title-bar';
import { openModalDialog } from './modal-dialog';
import { time } from './api';
import type { Player } from './player';
export interface PodcastProgressPrompt {
  title: string;
  remote: number;
  local: number;
  conflict: boolean;
}
export function PodcastProgressDialog({ player }: { player: Player }) {
  const { t } = useTranslation();
  const prompt = player.podcastProgressPrompt;
  if (!prompt)
    return player.podcastProgressMessage && player.current?.podcast_id ? (
      <aside className="device-resume-notice" role="status">
        <p>{player.podcastProgressMessage}</p>
        {player.podcastProgressConflict && (
          <button onClick={player.takeOverPodcastProgress}>
            {t('podcastProgressDialog.useLocalProgress')}
          </button>
        )}
      </aside>
    ) : null;
  return <ProgressPrompt player={player} prompt={prompt} />;
}
function ProgressPrompt({ player, prompt }: { player: Player; prompt: PodcastProgressPrompt }) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => openModalDialog(dialog.current), []);
  return (
    <dialog
      ref={dialog}
      className="podcast-progress-dialog scroll-dialog"
      aria-label={t('podcastProgressDialog.dialogAriaLabel')}
      onCancel={() => player.answerPodcastProgress(null)}
    >
      <DialogTitleBar
        title={t(
          prompt.conflict
            ? 'podcastProgressDialog.choosePositionTitle'
            : 'podcastProgressDialog.resumePromptTitle',
        )}
        closeLabel={t('podcastProgressDialog.cancelResume')}
        onClose={() => player.answerPodcastProgress(null)}
      />

      <div className="scroll-dialog-body">
        <p>{prompt.title}</p>
        <p>
          {t('podcastProgressDialog.syncedTo', { time: time(prompt.remote) })}
          {prompt.conflict
            ? t('podcastProgressDialog.localPosition', { time: time(prompt.local) })
            : ''}
        </p>
        {prompt.conflict && <p className="muted">{t('podcastProgressDialog.conflictHelp')}</p>}
      </div>
      <footer className="scroll-dialog-footer">
        <button onClick={() => player.answerPodcastProgress('local')}>
          {prompt.conflict
            ? t('podcastProgressDialog.resumeLocal', { time: time(prompt.local) })
            : t('podcastProgressDialog.playFromStart')}
        </button>
        <button className="primary" onClick={() => player.answerPodcastProgress('remote')}>
          {t('podcastProgressDialog.resumeRemote', { time: time(prompt.remote) })}
        </button>
      </footer>
    </dialog>
  );
}
