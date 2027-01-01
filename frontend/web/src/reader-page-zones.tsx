import { useEffect, useLayoutEffect, useRef, useState, type RefObject } from 'react';
import { useTranslation } from 'react-i18next';
import { Icon } from './icons';
import { Button, ControlRow, Switch } from './ui/controls';
import { ModalShell } from './ui/overlays';
import { readPreference, writePreference } from './user-preferences';
import './reader-page-zones.css';

const presets = {
  balanced: { left: 28, right: 28 },
  rightHand: { left: 18, right: 36 },
  narrowEdges: { left: 14, right: 14 },
  largeEdges: { left: 34, right: 34 },
};
const defaults = { ...presets.balanced, linked: false };
type Zones = typeof defaults;

function loadZones(key: string): Zones {
  const raw = readPreference(key);
  if (!raw) return defaults;
  try {
    const { left, right, linked } = JSON.parse(raw);
    if (
      [left, right].every((width) => Number.isInteger(width) && width >= 5 && width <= 45) &&
      left + right <= 80
    )
      return { left, right, linked: linked === true && left === right };
  } catch {
    // A malformed local preference should not prevent the book from opening.
  }
  return defaults;
}

export function usePageZones(
  viewport: RefObject<HTMLDivElement | null>,
  enabled: boolean,
  turn: (direction: number) => void,
) {
  const [media] = useState(() => matchMedia('(width < 768px)'));
  const [narrow, setNarrow] = useState(media.matches);
  const key = narrow ? 'reader-page-zones-narrow' : 'reader-page-zones-wide';
  const [editing, setEditing] = useState(false);
  const timer = useRef(0);
  const start = useRef<{ x: number; y: number } | null>(null);
  useEffect(() => {
    const resize = () => setNarrow(media.matches);
    media.addEventListener('change', resize);
    return () => media.removeEventListener('change', resize);
  }, [media]);
  useEffect(() => () => window.clearTimeout(timer.current), [enabled, editing, key]);

  function checkMovement(event: React.PointerEvent) {
    const from = start.current;
    if (from && Math.hypot(event.clientX - from.x, event.clientY - from.y) > 4)
      start.current = null;
  }

  function click(event: React.MouseEvent<HTMLDivElement>) {
    if (
      !enabled ||
      editing ||
      !start.current ||
      event.defaultPrevented ||
      event.detail > 1 ||
      window.getSelection()?.isCollapsed === false
    )
      return;
    const rect = event.currentTarget.getBoundingClientRect();
    const x = ((event.clientX - rect.left) * 100) / rect.width;
    const { left, right } = loadZones(key);
    const direction = x < left ? -1 : x > 100 - right ? 1 : 0;
    // Let a second press or native text selection claim the first click.
    if (direction)
      timer.current = window.setTimeout(() => {
        if (window.getSelection()?.isCollapsed !== false) turn(direction);
      }, 220);
  }

  function keyDown(event: React.KeyboardEvent<HTMLElement>) {
    if (
      !enabled ||
      editing ||
      event.defaultPrevented ||
      event.nativeEvent.isComposing ||
      event.altKey ||
      event.ctrlKey ||
      event.metaKey ||
      event.shiftKey ||
      (event.target as Element).closest(
        'input, textarea, select, [contenteditable], [role="textbox"], [role="slider"], [role="combobox"], [role="listbox"]',
      )
    )
      return;
    const previous = event.key === 'ArrowLeft' || event.key === 'PageUp';
    const next =
      event.key === 'ArrowRight' ||
      event.key === 'PageDown' ||
      (event.key === ' ' &&
        (event.target === event.currentTarget || event.target === viewport.current));
    if (!previous && !next) return;
    event.preventDefault();
    window.clearTimeout(timer.current);
    turn(previous ? -1 : 1);
  }

  return {
    pointerHandlers: {
      onPointerDown(event: React.PointerEvent) {
        window.clearTimeout(timer.current);
        // A tap dismissing a selection can collapse it before click fires.
        start.current =
          enabled &&
          !editing &&
          event.isPrimary &&
          event.button === 0 &&
          window.getSelection()?.isCollapsed !== false
            ? { x: event.clientX, y: event.clientY }
            : null;
      },
      onPointerMove: checkMovement,
      onPointerUp: checkMovement,
      onPointerCancel: () => {
        start.current = null;
      },
    },
    click,
    keyDown,
    open: () => setEditing(true),
    editor: editing && (
      <PageZoneEditor
        key={key}
        storageKey={key}
        viewport={viewport}
        close={() => setEditing(false)}
      />
    ),
  };
}

function PageZoneEditor({
  storageKey,
  viewport,
  close,
}: {
  storageKey: string;
  viewport: RefObject<HTMLDivElement | null>;
  close: () => void;
}) {
  const { t } = useTranslation();
  const [zones, setZones] = useState(() => loadZones(storageKey));
  const { left, right, linked } = zones;
  const dialog = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const target = viewport.current!;
    const layer = dialog.current!;
    const align = () => {
      const rect = target.getBoundingClientRect();
      Object.assign(layer.style, {
        left: rect.left + 'px',
        top: rect.top + 'px',
        width: rect.width + 'px',
        height: rect.height + 'px',
      });
    };
    align();
    const observer = new ResizeObserver(align);
    observer.observe(target);
    return () => observer.disconnect();
  }, [viewport]);

  function divider(side: 'left' | 'right') {
    const isLeft = side === 'left';
    const max = linked ? 40 : Math.min(45, 80 - (isLeft ? right : left));
    const position = isLeft ? left : 100 - right;
    function move(x: number) {
      const width = Math.max(5, Math.min(max, Math.round(isLeft ? x : 100 - x)));
      setZones(linked ? { left: width, right: width, linked } : { ...zones, [side]: width });
    }
    return (
      <div
        className="reader-zone-divider"
        role="slider"
        tabIndex={0}
        data-initial-focus={isLeft || undefined}
        aria-label={t(isLeft ? 'pageZones.left' : 'pageZones.right')}
        aria-valuemin={isLeft ? 5 : 100 - max}
        aria-valuemax={isLeft ? max : 95}
        aria-valuenow={position}
        aria-valuetext={zones[side] + '%'}
        style={{ left: position + '%' }}
        onPointerDown={(event) => {
          if (event.button === 0) event.currentTarget.setPointerCapture(event.pointerId);
        }}
        onPointerMove={(event) => {
          if (!event.currentTarget.hasPointerCapture(event.pointerId)) return;
          const rect = dialog.current!.getBoundingClientRect();
          move(((event.clientX - rect.left) * 100) / rect.width);
        }}
        onKeyDown={(event) => {
          if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
          event.preventDefault();
          move(position + (event.key === 'ArrowLeft' ? -1 : 1));
        }}
      >
        <span>
          <Icon name="grip" />
        </span>
      </div>
    );
  }

  return (
    <ModalShell
      ref={dialog}
      layout="custom"
      className="reader-zone-editor"
      aria-label={t('pageZones.adjust')}
      onClose={close}
    >
      <div
        className="reader-zone-map"
        style={{ gridTemplateColumns: left + '% 1fr ' + right + '%' }}
      >
        {[t('bookshelf.previous'), t('pageZones.center'), t('bookshelf.next')].map(
          (label, index) => (
            <div className="reader-zone" key={label}>
              <span className="reader-zone-badge">{[left, 100 - left - right, right][index]}%</span>
              <strong>{label}</strong>
            </div>
          ),
        )}
        {divider('left')}
        {divider('right')}
      </div>
      <div className="reader-zone-card">
        <ControlRow
          size="sm"
          className="reader-zone-presets"
          role="group"
          aria-label={t('pageZones.presets')}
        >
          {Object.entries(presets).map(([name, widths]) => (
            <Button
              key={name}
              aria-pressed={left === widths.left && right === widths.right}
              onClick={() =>
                setZones({ ...widths, linked: linked && widths.left === widths.right })
              }
            >
              {t('pageZones.' + name)}
            </Button>
          ))}
        </ControlRow>
        <ControlRow size="sm" className="reader-zone-options">
          <label>
            <Switch
              checked={linked}
              onCheckedChange={(checked) => {
                const width = Math.round((left + right) / 2);
                setZones(
                  checked
                    ? { left: width, right: width, linked: true }
                    : { ...zones, linked: false },
                );
              }}
            />
            {t('pageZones.link')}
          </label>
          <Button
            variant="ghost"
            disabled={left === right}
            onClick={() => setZones({ left: right, right: left, linked })}
          >
            {t('pageZones.swap')}
          </Button>
          <Button variant="ghost" onClick={() => setZones(defaults)}>
            {t('pageZones.reset')}
          </Button>
          <Button
            variant="primary"
            onClick={() => {
              writePreference(storageKey, JSON.stringify(zones));
              close();
            }}
          >
            {t('pageZones.done')}
          </Button>
        </ControlRow>
      </div>
    </ModalShell>
  );
}
