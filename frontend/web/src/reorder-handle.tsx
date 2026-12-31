import { Icon } from './icons';
import { useRef, useEffect } from 'react';

// A drop names a gap in the original list. The caller removes the moving
// entries, then inserts them at that gap, keeping their relative order.
export function ReorderHandle({
  index,
  label,
  drop,
  step,
  disabled = false,
}: {
  index: number;
  label: string;
  drop: (gap: number) => void;
  step: (direction: -1 | 1) => void;
  disabled?: boolean;
}) {
  const drag = useRef<{ move: (y: number) => void; finish: () => number } | null>(null);
  useEffect(
    () => () => {
      drag.current?.finish();
    },
    [],
  );
  function cancel() {
    drag.current?.finish();
    drag.current = null;
  }
  return (
    <button
      type="button"
      className="icon-button reorder-grip"
      aria-label={label}
      disabled={disabled}
      aria-keyshortcuts="ArrowUp ArrowDown"
      onKeyDown={(e) => {
        if (e.key === 'Escape' && drag.current) {
          e.stopPropagation();
          e.preventDefault();
          cancel();
        }
        if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
          e.preventDefault();
          step(e.key === 'ArrowUp' ? -1 : 1);
        }
      }}
      onPointerDown={(e) => {
        if (!e.isPrimary || e.button !== 0) return;
        const handle = e.currentTarget;
        const row = handle.closest('li')!;
        const list = row.parentElement!;
        const scroll = list.closest<HTMLElement>('[data-reorder-scroll]')!;
        handle.focus({ preventScroll: true });
        handle.setPointerCapture(e.pointerId);
        let y = e.clientY;
        let frame = 0;
        let gap = index;
        let marker: Element | undefined;
        function measure() {
          // Binary search bounds layout reads even for a full 5,000-song playlist.
          const rows = list.children;
          let low = 0,
            high = rows.length;
          while (low < high) {
            const mid = (low + high) >>> 1;
            const rect = rows[mid].getBoundingClientRect();
            if (y < rect.top + rect.height / 2) high = mid;
            else low = mid + 1;
          }
          if (gap !== low || !marker) {
            gap = low;
            marker?.removeAttribute('data-insert');
            marker = rows[Math.min(gap, rows.length - 1)];
            marker.setAttribute('data-insert', gap === rows.length ? 'after' : 'before');
          }
        }
        function tick() {
          const rect = scroll.getBoundingClientRect();
          const delta = y < rect.top + 40 ? -10 : y > rect.bottom - 40 ? 10 : 0;
          if (delta) scroll.scrollTop += delta;
          measure();
          frame = requestAnimationFrame(tick);
        }
        const startY = e.clientY;
        drag.current = {
          move(value) {
            y = value;
            if (!frame && Math.abs(y - startY) > 3) {
              row.classList.add('reordering');
              tick();
            }
          },
          finish() {
            if (frame) {
              cancelAnimationFrame(frame);
              measure();
            }
            marker?.removeAttribute('data-insert');
            row.classList.remove('reordering');
            return frame ? gap : -1;
          },
        };
      }}
      onPointerMove={(e) => {
        if (e.isPrimary) drag.current?.move(e.clientY);
      }}
      onPointerUp={(e) => {
        if (!drag.current || !e.isPrimary) return;
        drag.current.move(e.clientY);
        const gap = drag.current.finish();
        drag.current = null;
        if (gap >= 0) drop(gap);
      }}
      onLostPointerCapture={cancel}
      onPointerCancel={cancel}
    >
      <Icon name="grip" />
    </button>
  );
}
