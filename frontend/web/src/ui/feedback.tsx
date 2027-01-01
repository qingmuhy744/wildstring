import { Tabs as BaseTabs } from '@base-ui/react/tabs';
import { motion, useReducedMotion } from 'motion/react';
import {
  useEffect,
  useId,
  useState,
  type ComponentProps,
  type HTMLAttributes,
  type ReactNode,
} from 'react';
import { Toaster } from 'sonner';
import { indicatorTransition } from './motion';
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
                transition={indicatorTransition}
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

// Reserve space and expose the loading status immediately. Delay only its paint.
export function LoadingPlaceholder({
  as: Tag = 'div',
  ...props
}: HTMLAttributes<HTMLElement> & { as?: 'div' | 'p' }) {
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    const timer = window.setTimeout(() => setVisible(true), 250);
    return () => window.clearTimeout(timer);
  }, []);
  return <Tag {...props} style={visible ? props.style : { ...props.style, opacity: 0 }} />;
}

export function Progress({
  value,
  max = 100,
  size,
  label,
  delayed = false,
  ...props
}: Pick<HTMLAttributes<HTMLSpanElement>, 'aria-hidden' | 'aria-valuetext' | 'style'> & {
  value?: number;
  max?: number;
  size?: 'sm' | 'md';
  label?: string;
  delayed?: boolean;
}) {
  const now = value === undefined || max <= 0 ? undefined : Math.min(max, Math.max(0, value));
  const Track = delayed && now === undefined ? LoadingPlaceholder : 'span';
  return (
    <Track
      {...props}
      className="ws-progress"
      data-size={size ?? (now === undefined ? 'sm' : 'md')}
      role="progressbar"
      aria-label={label}
      aria-valuemin={0}
      aria-valuemax={max > 0 ? max : undefined}
      aria-valuenow={now}
    >
      <span style={now === undefined ? undefined : { width: (now / max) * 100 + '%' }} />
    </Track>
  );
}

export function Spinner({ size = 16 }: { size?: number }) {
  return (
    <svg className="ws-spinner" width={size} height={size} viewBox="0 0 24 24" aria-hidden="true">
      <path
        d="M20 12a8 8 0 1 1-8-8"
        fill="none"
        stroke="currentColor"
        strokeWidth="2"
        vectorEffect="non-scaling-stroke"
        strokeLinecap="round"
      />
    </svg>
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
