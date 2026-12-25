import type { CSSProperties } from 'react';
import { useTranslation } from 'react-i18next';

export function DefaultArtwork({
  title = '',
  style,
  interactive = false,
}: {
  title?: string;
  style?: CSSProperties;
  interactive?: boolean;
}) {
  const { t } = useTranslation();
  const initial = title.match(/[\p{Letter}\p{Number}]/u)?.[0] || '♪';
  return (
    <span className="default-artwork-jacket" style={style} aria-hidden="true">
      <svg viewBox="0 0 100 100" fill="currentColor" className="default-artwork-svg">
        <text
          x="50"
          y="52"
          textAnchor="middle"
          dominantBaseline="central"
          fontSize="42"
          fontWeight="600"
        >
          {initial}
        </text>
      </svg>
      {interactive && (
        <span className="default-artwork-hint">{t('defaultArtwork.changeCover')}</span>
      )}
    </span>
  );
}
