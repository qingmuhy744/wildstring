import type { Ref } from 'react';
import { useTranslation } from 'react-i18next';

interface Props {
  title: string;
  titleId?: string;
  titleRef?: Ref<HTMLHeadingElement>;
  closeLabel?: string;
  onClose: () => void;
  disabled?: boolean;
}

export function DialogTitleBar({ title, titleId, titleRef, closeLabel, onClose, disabled }: Props) {
  const { t } = useTranslation();
  return (
    <header className="dialog-title-bar">
      <button
        className="dialog-close"
        type="button"
        aria-label={closeLabel ?? t('common.close')}
        title={`${t('common.close')} (Esc)`}
        onClick={onClose}
        disabled={disabled}
      >
        <svg
          viewBox="0 0 28 28"
          fill="none"
          stroke="currentColor"
          strokeLinecap="round"
          strokeWidth="4"
          aria-hidden="true"
        >
          <path d="M9 9 19 19M19 9 9 19" />
        </svg>
      </button>
      <h2 id={titleId} ref={titleRef} tabIndex={titleRef ? -1 : undefined} title={title}>
        {title}
      </h2>
    </header>
  );
}
