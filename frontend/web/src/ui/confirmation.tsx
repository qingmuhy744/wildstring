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

const holdDuration = 1200;

export function HoldButton({
  onConfirm,
  children,
  className = '',
  disabled,
  loading,
  ...props
}: Omit<ComponentProps<typeof Button>, 'onClick'> & { onConfirm: () => void }) {
  const { t } = useTranslation();
  const [remaining, setRemaining] = useState(0);
  const holding = remaining > 0;
  const countdown = useRef<number>(undefined);
  const [armed, setArmed] = useState(false);
  const timer = useRef<number>(undefined);
  const armTimer = useRef<number>(undefined);
  const hint = t(armed ? 'common.pressAgain' : 'common.holdAction');

  function cancel() {
    clearTimeout(timer.current);
    clearInterval(countdown.current);
    setRemaining(0);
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
      clearInterval(countdown.current);
      clearTimeout(armTimer.current);
    };
  }, [disabled, loading]);

  function start() {
    reset();
    setRemaining(holdDuration);
    if (matchMedia('(prefers-reduced-motion: reduce)').matches) {
      const deadline = performance.now() + holdDuration;
      countdown.current = window.setInterval(() => {
        setRemaining(Math.max(1, deadline - performance.now()));
      }, 100);
    }
    timer.current = window.setTimeout(() => {
      reset();
      onConfirm();
    }, holdDuration);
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
    <>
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
      >
        {children}
        {holding && (
          <span className="ws-hold-countdown" aria-hidden="true">
            {t('common.holdCountdown', { seconds: (Math.ceil(remaining / 100) / 10).toFixed(1) })}
          </span>
        )}
      </Button>
      <span className="sr-only" aria-live="polite">
        {holding ? t('common.releaseToCancel') : armed ? hint : ''}
      </span>
    </>
  );
}
