import { Button as BaseButton } from '@base-ui/react/button';
import { Input as BaseInput } from '@base-ui/react/input';
import { Select as BaseSelect } from '@base-ui/react/select';
import { Switch as BaseSwitch } from '@base-ui/react/switch';
import {
  createContext,
  useContext,
  useRef,
  type AriaAttributes,
  type ComponentProps,
  type CSSProperties,
} from 'react';
import { Icon } from '../icons';
import { Spinner } from './feedback';
import './controls.css';

export type ControlSize = 'sm' | 'md' | 'lg';
const RowSize = createContext<ControlSize | undefined>(undefined);

type ControlProps = {
  size?: ControlSize;
  className?: string;
};

function useControl(kind: string, size?: ControlSize, className = '') {
  return {
    'data-control': kind,
    'data-size': useContext(RowSize) ?? size ?? 'md',
    className: `ws-control ws-${kind} ${className}`.trim(),
  };
}

export function ControlRow({
  size = 'md',
  className = '',
  ...element
}: ControlProps &
  (
    | (ComponentProps<'div'> & { as?: 'div' | 'span' | 'footer' | 'nav' })
    | (ComponentProps<'form'> & { as: 'form' })
  )) {
  const row = {
    'data-size': size,
    'data-control-row': '',
    className: `ws-control-row ${className}`.trim(),
  };
  if (element.as === 'form') {
    const { as, ...props } = element;
    return (
      <RowSize value={size}>
        <form {...props} {...row} />
      </RowSize>
    );
  }
  const { as: Element = 'div', ...props } = element;
  return (
    <RowSize value={size}>
      <Element {...props} {...row} />
    </RowSize>
  );
}

type ButtonProps = ComponentProps<'button'> &
  ControlProps & {
    variant?: 'primary' | 'secondary' | 'tonal' | 'ghost' | 'danger';
    loading?: boolean;
    iconOnly?: boolean;
  };

export function Button({
  size,
  className,
  variant = 'secondary',
  loading,
  iconOnly,
  type = 'button',
  disabled,
  children,
  ...props
}: ButtonProps) {
  const busy = loading || props['aria-busy'];
  return (
    <BaseButton
      {...props}
      {...useControl('button', size, className)}
      type={type}
      data-variant={variant}
      data-icon-only={iconOnly || undefined}
      disabled={disabled || loading}
      aria-busy={busy}
    >
      <span className="ws-button-label">{children}</span>
      {(busy === true || busy === 'true') && <Spinner />}
    </BaseButton>
  );
}

type InputProps = Omit<ComponentProps<'input'>, 'size'> & ControlProps;

export function Input({ size, className, ...props }: InputProps) {
  return <BaseInput {...props} {...useControl('input', size, className)} />;
}

type SliderProps = Omit<InputProps, 'type' | 'defaultValue' | 'min' | 'max' | 'value'> & {
  min: number;
  max: number;
  value: number;
};

export function Slider({ size, className, min, max, value, style, ...props }: SliderProps) {
  const fraction = max > min ? Math.max(0, Math.min(1, (value - min) / (max - min))) : 0;
  return (
    <input
      {...props}
      {...useControl('slider', size, className)}
      type="range"
      min={min}
      max={max}
      value={value}
      style={{ ...style, '--slider-fill': fraction * 100 + '%' } as CSSProperties}
    />
  );
}

type SwitchProps = ControlProps &
  AriaAttributes &
  Pick<
    BaseSwitch.Root.Props,
    'id' | 'name' | 'form' | 'value' | 'disabled' | 'required' | 'readOnly'
  > & {
    checked: boolean;
    onCheckedChange: (checked: boolean) => void;
  };

export function Switch({ size, className, ...props }: SwitchProps) {
  return (
    <BaseSwitch.Root
      {...props}
      {...useControl('switch', size, className)}
      nativeButton
      render={<button type="button" />}
    >
      <span className="ws-switch-track">
        <BaseSwitch.Thumb className="ws-switch-thumb" />
      </span>
    </BaseSwitch.Root>
  );
}

export type SelectItem = {
  value: string;
  label: string;
  description?: string;
  disabled?: boolean;
  lang?: string;
};
export type SelectGroup = { label: string; items: readonly SelectItem[] };

type SelectProps = ControlProps &
  AriaAttributes &
  Pick<
    BaseSelect.Root.Props<string>,
    'id' | 'name' | 'form' | 'disabled' | 'required' | 'readOnly'
  > & {
    items: readonly SelectItem[] | readonly SelectGroup[];
    title?: string;
    tabIndex?: number;
    value?: string | null;
    defaultValue?: string;
    onValueChange?: (value: string) => void;
    onReselect?: (value: string) => void;
    placeholder?: string;
  };

export function Select({
  size,
  className,
  items,
  value,
  onValueChange,
  onReselect,
  defaultValue,
  placeholder,
  id,
  name,
  form,
  disabled,
  required,
  readOnly,
  ...aria
}: SelectProps) {
  const selected = value;
  // A portal outside a native modal is inert, regardless of its stacking order.
  const container = useRef<HTMLElement | null>(null);

  function renderItem({ value, label, description, disabled, lang }: SelectItem) {
    return (
      <BaseSelect.Item
        key={value}
        data-value={value}
        lang={lang}
        value={value}
        label={label}
        disabled={disabled}
        onClick={
          onReselect && value === selected && !disabled ? () => onReselect(value) : undefined
        }
        className="ws-select-item"
      >
        <BaseSelect.ItemText>
          {label}
          {description && <span className="ws-select-description">{description}</span>}
        </BaseSelect.ItemText>
        <BaseSelect.ItemIndicator aria-hidden="true">
          <svg
            width="16"
            height="16"
            viewBox="0 0 16 16"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.6"
            strokeLinecap="round"
            strokeLinejoin="round"
          >
            <path d="M3 8.5 6.5 12 13 4" />
          </svg>
        </BaseSelect.ItemIndicator>
      </BaseSelect.Item>
    );
  }

  return (
    <BaseSelect.Root<string>
      id={id}
      name={name}
      form={form}
      disabled={disabled || items.every((item) => 'items' in item && item.items.length === 0)}
      required={required}
      readOnly={readOnly}
      items={items}
      value={value}
      defaultValue={defaultValue}
      onValueChange={(next) => {
        if (next !== null) onValueChange?.(next);
      }}
      modal={false}
    >
      <BaseSelect.Trigger
        {...aria}
        data-value={value}
        {...useControl('select', size, className)}
        ref={(trigger) => {
          container.current =
            trigger?.closest<HTMLElement>('dialog,[popover]') ??
            trigger?.ownerDocument.body ??
            null;
        }}
      >
        <BaseSelect.Value className="ws-select-value" placeholder={placeholder} />
        <BaseSelect.Icon className="ws-select-icon">
          <Icon name="down" />
        </BaseSelect.Icon>
      </BaseSelect.Trigger>
      <BaseSelect.Portal container={container}>
        <BaseSelect.Positioner
          className="ws-select-positioner"
          positionMethod="fixed"
          alignItemWithTrigger={false}
          align="start"
          sideOffset={4}
          collisionPadding={8}
        >
          <BaseSelect.Popup
            className="ws-select-popup"
            aria-label={aria['aria-label']}
            aria-labelledby={aria['aria-labelledby']}
          >
            {items.map((item) =>
              'items' in item ? (
                <BaseSelect.Group key={item.label}>
                  <BaseSelect.GroupLabel className="ws-select-group-label">
                    {item.label}
                  </BaseSelect.GroupLabel>
                  {item.items.map(renderItem)}
                </BaseSelect.Group>
              ) : (
                renderItem(item)
              ),
            )}
          </BaseSelect.Popup>
        </BaseSelect.Positioner>
      </BaseSelect.Portal>
    </BaseSelect.Root>
  );
}
