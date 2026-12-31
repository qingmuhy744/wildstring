import { useEffect, useLayoutEffect, useRef, useState, type ComponentProps } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from './controls';
import { ModalShell } from './overlays';

type Question = { message: string; resolve: (accepted: boolean) => void };
let present: (question: Question) => void;

export function confirmAction(message: string) {
  return new Promise<boolean>((resolve) => present({ message, resolve }));
}

export function ConfirmationDialog() {
  const { t } = useTranslation();
  const [question, setQuestion] = useState<Question>();
  useLayoutEffect(() => {
    present = setQuestion;
  }, []);
  if (!question) return null;
  function answer(accepted: boolean) {
    setQuestion(undefined);
    question?.resolve(accepted);
  }
  return (
    <ModalShell
      title={t('common.confirmTitle')}
      aria-describedby="confirmation-message"
      onClose={() => answer(false)}
      footer={
        <>
          <Button data-initial-focus onClick={() => answer(false)}>
            {t('common.cancel')}
          </Button>
          <Button variant="primary" onClick={() => answer(true)}>
            {t('common.confirmAction')}
          </Button>
        </>
      }
    >
      <p id="confirmation-message">{question.message}</p>
    </ModalShell>
  );
}

export function HoldButton({
  onConfirm,
  className = '',
  disabled,
  loading,
  ...props
}: Omit<ComponentProps<typeof Button>, 'onClick'> & { onConfirm: () => void }) {
  const { t } = useTranslation();
  const [holding, setHolding] = useState(false);
  const [armed, setArmed] = useState(false);
  const timer = useRef<number>(undefined);
  const armTimer = useRef<number>(undefined);
  const hint = t(armed ? 'common.pressAgain' : 'common.holdAction');

  function cancel() {
    clearTimeout(timer.current);
    setHolding(false);
  }
  function reset() {
    cancel();
    clearTimeout(armTimer.current);
    setArmed(false);
  }
  useEffect(() => {
    if (disabled || loading) reset();
    window.addEventListener('blur', reset);
    return () => {
      window.removeEventListener('blur', reset);
      clearTimeout(timer.current);
      clearTimeout(armTimer.current);
    };
  }, [disabled, loading]);

  function start() {
    setHolding(true);
    timer.current = window.setTimeout(() => {
      reset();
      onConfirm();
    }, 1200);
  }
  function activate() {
    if (armed) {
      reset();
      onConfirm();
    } else {
      setArmed(true);
      armTimer.current = window.setTimeout(reset, 3000);
    }
  }
  return (
    <Button
      variant="danger"
      {...props}
      className={`ws-hold ${className}`}
      disabled={disabled}
      loading={loading}
      title={hint}
      aria-description={hint}
      data-holding={holding || undefined}
      data-armed={armed || undefined}
      onPointerDown={(event) => {
        if (event.button !== 0 || !event.isPrimary) return;
        reset();
        start();
      }}
      onPointerUp={cancel}
      onPointerLeave={cancel}
      onPointerCancel={reset}
      onContextMenu={(event) => event.preventDefault()}
      onBlur={reset}
      onKeyDown={(event) => {
        if (event.key === 'Escape') reset();
        if (event.key !== 'Enter' && event.key !== ' ') return;
        event.preventDefault();
        if (!event.repeat) {
          if (event.key === 'Enter') activate();
          else start();
        }
      }}
      onKeyUp={(event) => {
        if (event.key === ' ') {
          event.preventDefault();
          cancel();
        }
      }}
      onClick={(event) => {
        if (event.detail === 0) activate();
      }}
    />
  );
}
