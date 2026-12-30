import { Button as BaseButton } from '@base-ui/react/button';
import { Input as BaseInput } from '@base-ui/react/input';
import { Select as BaseSelect } from '@base-ui/react/select';
import { Switch as BaseSwitch } from '@base-ui/react/switch';
import { createContext, useContext, useRef, type AriaAttributes, type ComponentProps } from 'react';
import { Icon } from '../icons';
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
  ...props
}: ComponentProps<'div'> & ControlProps) {
  return (
    <RowSize value={size}>
      <div
        {...props}
        className={`ws-control-row ${className}`.trim()}
        data-control-row=""
        data-size={size}
      />
    </RowSize>
  );
}

type ButtonProps = ComponentProps<'button'> &
  ControlProps & {
    variant?: 'primary' | 'secondary' | 'ghost' | 'danger';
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
  return (
    <BaseButton
      {...props}
      {...useControl('button', size, className)}
      type={type}
      data-variant={variant}
      data-icon-only={iconOnly || undefined}
      disabled={disabled || loading}
      aria-busy={loading || props['aria-busy']}
    >
      <span className="ws-button-label">{children}</span>
    </BaseButton>
  );
}

type InputProps = Omit<ComponentProps<'input'>, 'size'> & ControlProps;

export function Input({ size, className, ...props }: InputProps) {
  return <BaseInput {...props} {...useControl('input', size, className)} />;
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

export type SelectItem = { value: string; label: string; disabled?: boolean };

type SelectProps = ControlProps &
  AriaAttributes &
  Pick<
    BaseSelect.Root.Props<string>,
    'id' | 'name' | 'form' | 'disabled' | 'required' | 'readOnly'
  > & {
    items: readonly SelectItem[];
    value: string | null;
    onValueChange: (value: string) => void;
    placeholder?: string;
  };

export function Select({
  size,
  className,
  items,
  value,
  onValueChange,
  placeholder,
  id,
  name,
  form,
  disabled,
  required,
  readOnly,
  ...aria
}: SelectProps) {
  // A portal outside a modal <dialog> is inert, regardless of its stacking order.
  const container = useRef<HTMLElement | null>(null);
  return (
    <BaseSelect.Root<string>
      id={id}
      name={name}
      form={form}
      disabled={disabled || items.length === 0}
      required={required}
      readOnly={readOnly}
      items={items}
      value={value}
      onValueChange={(next) => {
        if (next !== null) onValueChange(next);
      }}
      modal={false}
    >
      <BaseSelect.Trigger
        {...aria}
        {...useControl('select', size, className)}
        ref={(trigger) => {
          container.current = trigger?.closest('dialog') ?? trigger?.ownerDocument.body ?? null;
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
            {items.map(({ value, label, disabled }) => (
              <BaseSelect.Item
                key={value}
                value={value}
                disabled={disabled}
                className="ws-select-item"
              >
                <BaseSelect.ItemText>{label}</BaseSelect.ItemText>
                <BaseSelect.ItemIndicator aria-hidden="true">✓</BaseSelect.ItemIndicator>
              </BaseSelect.Item>
            ))}
          </BaseSelect.Popup>
        </BaseSelect.Positioner>
      </BaseSelect.Portal>
    </BaseSelect.Root>
  );
}
