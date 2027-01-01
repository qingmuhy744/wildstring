import { readPreference, writePreference } from './user-preferences';
import { LoadingPlaceholder } from './ui/feedback';
import { ContentDisplay } from './sharing-access';
import { lazy, Suspense, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, type User } from './api';
import { AccountSettings, LanguageControl } from './accounts';
import { LoginDevices } from './login-devices';
import { DesktopInstall } from './desktop-install';
import { ThemeControl } from './theme';
import { TrackListSizeControl } from './track-list-size';
import { LyricPreferenceControls } from './lyric-preferences';
import { OfflineSettings } from './offline-panel';
import { Devices } from './discover';
import { SyncModeControl } from './playback-sync';
import type { AssistantSettingsTab } from './assistant-settings';
import { SettingsLayout, type SettingsCategory } from './settings-layout';
import type { Player } from './player';
import { CastNodesSettings } from './cast-settings';
import type { CastController } from './cast';
import { version } from '../package.json';
import { copyTextToClipboard } from './clipboard';

type BuildInfo = {
  build_number: string | number | null;
  commit_sha: string | null;
  commit_time: string | null;
  dirty: boolean;
};
declare const __WILDSTRING_BUILD__: BuildInfo;

const SharingSubmissions = lazy(() =>
  import('./sharing-submissions').then((module) => ({ default: module.SharingSubmissions })),
);

const AssistantSettings = lazy(() =>
  import('./assistant-settings').then((module) => ({ default: module.AssistantSettings })),
);

const personalSections = [
  { id: 'account', icon: 'artist' },
  { id: 'loginDevices', icon: 'system' },
  { id: 'appearance', icon: 'album' },
  { id: 'playback', icon: 'music' },
  { id: 'downloads', icon: 'download' },
  { id: 'assistant', icon: 'assistant' },
  { id: 'display', icon: 'book' },
  { id: 'about', icon: 'info' },
] as const;

export type PersonalSection = (typeof personalSections)[number]['id'];
export function lastPersonalSection(
  saved = readPreference('wildstring:personal-section'),
): PersonalSection {
  return personalSections.find((item) => item.id === saved)?.id ?? 'account';
}

function AboutSettings({
  onOpenShortcuts,
  playing,
}: {
  onOpenShortcuts?: () => void;
  playing: boolean;
}) {
  const { t } = useTranslation();
  const [server, setServer] = useState<{ version: string; build?: BuildInfo | null } | null>(null);
  const [failed, setFailed] = useState(false);
  const [copyNotice, setCopyNotice] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    api<{ version: string; build?: BuildInfo | null }>('/auth/status', {
      signal: controller.signal,
    })
      .then(setServer)
      .catch(() => {
        if (!controller.signal.aborted) setFailed(true);
      });
    return () => controller.abort();
  }, []);
  const details = (label: string, release: string, build?: BuildInfo | null) => {
    const displayVersion = `${release}${build?.build_number ? `+${build.build_number}` : ''}${build?.dirty ? ' dirty' : ''}`;
    return (
      <section className="about-build" aria-label={label}>
        <h3>{label}</h3>
        <dl>
          <div>
            <dt>{t('settings.buildVersion')}</dt>
            <dd>v{displayVersion}</dd>
          </div>
          <div>
            <dt>{t('settings.commitTime')}</dt>
            <dd>{build?.commit_time || t('settings.buildUnknown')}</dd>
          </div>
          <div>
            <dt>{t('settings.commitHash')}</dt>
            <dd className="about-hash">
              <span>{build?.commit_sha || t('settings.buildUnknown')}</span>
              {build?.commit_sha && (
                <button
                  type="button"
                  onClick={async () => {
                    const copied = await copyTextToClipboard(build.commit_sha!);
                    setCopyNotice(t(copied ? 'settings.buildCopied' : 'settings.buildCopyFailed'));
                  }}
                >
                  {t('settings.copyCommit')}
                </button>
              )}
            </dd>
          </div>
        </dl>
      </section>
    );
  };
  return (
    <>
      <div className="management-card">
        <DesktopInstall playing={playing} />
        {details(t('settings.buildWeb'), version, __WILDSTRING_BUILD__)}
        {server && details(t('settings.buildServer'), server.version, server.build)}
        {!server && !failed && (
          <LoadingPlaceholder as="p" role="status" className="about-status">
            {t('settings.buildLoading')}
          </LoadingPlaceholder>
        )}
        {failed && (
          <p role="status" className="about-status">
            {t('settings.serverVersionFailed')}
          </p>
        )}
        {copyNotice && (
          <p role="status" className="about-status">
            {copyNotice}
          </p>
        )}
      </div>
      {onOpenShortcuts && (
        <section
          className="management-card about-shortcuts"
          aria-label={t('settings.shortcutsHeading')}
        >
          <div>
            <h3>{t('settings.shortcutsHeading')}</h3>
            <p>{t('settings.shortcutsDescription')}</p>
          </div>
          <button type="button" onClick={onOpenShortcuts}>
            {t('settings.shortcutsOpen')}
          </button>
        </section>
      )}
    </>
  );
}
export function PersonalSettings({
  user,
  player,
  playing,
  cast,
  section,
  onSection,
  initialAssistantTab,
  initialSubmission,
  sharingFeedback,
  onUserChange,
  onBack,
  onPodcasts,
  onOpenShortcuts,
}: {
  user: User;
  player: Player;
  playing: boolean;
  cast?: CastController;
  section: PersonalSection;
  onSection: (section: PersonalSection) => void;
  initialAssistantTab?: AssistantSettingsTab;
  initialSubmission?: string;
  sharingFeedback: React.ReactNode;
  onUserChange: (user: User) => void;
  onBack: () => void;
  onPodcasts: () => void;
  onOpenShortcuts?: () => void;
}) {
  const { t } = useTranslation();
  const categories: SettingsCategory[] = personalSections.map((item) => ({
    ...item,
    label: t(`settings.${item.id}`),
    description: t(`settings.${item.id}Description`),
  }));
  useEffect(() => {
    writePreference('wildstring:personal-section', section);
  }, [section]);
  return (
    <main className="library personal-settings">
      <SettingsLayout
        title={t('settings.personal')}
        categories={categories}
        selected={section}
        onSelect={(id) => {
          if (id !== section) onSection(id as PersonalSection);
        }}
        onBack={onBack}
      >
        {section === 'account' && <AccountSettings user={user} onUserChange={onUserChange} />}
        {section === 'loginDevices' && <LoginDevices />}
        {section === 'appearance' && (
          <>
            <p className="settings-scope">{t('settings.languageScope')}</p>
            <section className="management-card settings-control-card">
              <ThemeControl preview />
              <LanguageControl user={user} onUserChange={onUserChange} />
              <TrackListSizeControl />
            </section>
          </>
        )}
        {section === 'playback' && (
          <>
            <p className="settings-scope">{t('settings.localScope')}</p>
            <section className="management-card settings-control-card">
              <LyricPreferenceControls />
            </section>
            <CastNodesSettings cast={cast} />
          </>
        )}
        {section === 'downloads' && (
          <>
            <p className="settings-scope">{t('settings.localScope')}</p>
            <OfflineSettings userId={user.id} />
            <section className="management-card">
              <h2>{t('settings.podcastDownloads')}</h2>
              <p className="muted">{t('settings.podcastDownloadsDescription')}</p>
              <button onClick={onPodcasts}>{t('settings.openPodcasts')}</button>
            </section>
            <Devices player={player} user={user} />
            <section className="management-card settings-control-card">
              <SyncModeControl userId={user.id} />
            </section>
          </>
        )}
        {section === 'assistant' && (
          <Suspense
            fallback={
              <LoadingPlaceholder as="p" role="status">
                {t('settings.loadingAssistant')}
              </LoadingPlaceholder>
            }
          >
            <AssistantSettings user={user} initialTab={initialAssistantTab} embedded />
          </Suspense>
        )}
        {section === 'display' && (
          <>
            {sharingFeedback ?? <ContentDisplay />}
            <Suspense
              fallback={
                <LoadingPlaceholder as="p" role="status">
                  {t('common.loading')}
                </LoadingPlaceholder>
              }
            >
              <SharingSubmissions initialId={initialSubmission} />
            </Suspense>
          </>
        )}
        {section === 'about' && (
          <AboutSettings onOpenShortcuts={onOpenShortcuts} playing={playing} />
        )}
      </SettingsLayout>
    </main>
  );
}
