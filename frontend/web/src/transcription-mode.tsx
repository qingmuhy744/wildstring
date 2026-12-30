import { Select } from './ui/controls';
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
    <Select
      className="transcription-mode"
      aria-label={t('podcastStage.modeLabel')}
      title={t('podcastStage.modeLabel')}
      disabled={disabled}
      value={value}
      onValueChange={(selectedValue) => change(selectedValue as ContentMode)}
      items={(['podcast', 'audiobook', 'pingshu'] as const).map((key) => ({
        value: key,
        label: t('podcastStage.' + key),
      }))}
    />
  );
}
