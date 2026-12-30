import { Tabs as BaseTabs } from '@base-ui/react/tabs';
import { motion, useReducedMotion } from 'motion/react';
import { useId, type ComponentProps, type ReactNode } from 'react';
import { Toaster } from 'sonner';
import { indicatorSpring } from './motion';
import './feedback.css';

export function Tabs<T extends string>({
  label,
  items,
  value,
  onValueChange,
  className,
}: {
  label: string;
  items: readonly {
    value: T;
    label: ReactNode;
    disabled?: boolean;
    controls?: string;
    panel?: ReactNode;
  }[];
  value: T;
  onValueChange: (value: T) => void;
  className?: string;
}) {
  const id = useId();
  const reduced = useReducedMotion();
  return (
    <BaseTabs.Root
      className={className}
      value={value}
      onValueChange={(next) => {
        if (next !== null) onValueChange(next as T);
      }}
    >
      <BaseTabs.List className="ws-tabs" aria-label={label} activateOnFocus>
        {items.map((item) => (
          <BaseTabs.Tab
            key={item.value}
            value={item.value}
            className="ws-tab"
            aria-controls={item.controls}
            disabled={item.disabled}
          >
            {value === item.value && (
              <motion.span
                className="ws-indicator"
                aria-hidden="true"
                initial={false}
                layoutId={reduced ? undefined : id}
                transition={indicatorSpring}
              />
            )}
            {item.label}
          </BaseTabs.Tab>
        ))}
      </BaseTabs.List>
      {items.map(
        (item) =>
          item.panel !== undefined && (
            <BaseTabs.Panel key={item.value} value={item.value}>
              {item.panel}
            </BaseTabs.Panel>
          ),
      )}
    </BaseTabs.Root>
  );
}

export function EmptyState({
  title,
  detail,
  action,
  state = 'empty',
}: {
  title: ReactNode;
  detail?: ReactNode;
  action?: ReactNode;
  state?: 'empty' | 'loading' | 'error' | 'denied';
}) {
  return (
    <div
      className="ws-state"
      role={state === 'error' ? 'alert' : 'status'}
      aria-busy={state === 'loading'}
      data-state={state}
    >
      <strong>{title}</strong>
      {detail && <span>{detail}</span>}
      {action}
    </div>
  );
}

export function Feedback({ toastOptions, ...props }: ComponentProps<typeof Toaster>) {
  return (
    <Toaster
      duration={2600}
      visibleToasts={1}
      {...props}
      toastOptions={{
        className: 'feedback-toast',
        style: {
          background: 'var(--surface)',
          color: 'var(--text)',
          borderColor: 'var(--border)',
          borderRadius: 'var(--radius-md)',
        },
        ...toastOptions,
      }}
    />
  );
}
export { toast } from 'sonner';
