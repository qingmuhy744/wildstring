import { useTranslation } from 'react-i18next';
import type { ContentMode } from './podcast-transcription';

export function TranscriptionMode({
  value,
  change,
  disabled,
}: {
  value: ContentMode;
  change: (mode: ContentMode) => void;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <select
      className="transcription-mode"
      aria-label={t('podcastStage.modeLabel')}
      title={t('podcastStage.modeLabel')}
      disabled={disabled}
      value={value}
      onChange={(e) => change(e.target.value as ContentMode)}
    >
      {(['podcast', 'audiobook', 'pingshu'] as const).map((key) => (
        <option key={key} value={key}>
          {t('podcastStage.' + key)}
        </option>
      ))}
    </select>
  );
}
