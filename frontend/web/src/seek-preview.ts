import { useState, type FormEvent, type KeyboardEvent, type PointerEvent } from 'react';

// Keep pointer previews local. Only the final target belongs to the audio clock and sync.
export function useSeekPreview(
  position: number,
  target: string,
  seek: (value: number, released: boolean) => void,
  unitsPerSecond = 1,
) {
  const [drag, setDrag] = useState<{
    target: string;
    pointer: number;
    value: number | null;
  } | null>(null);

  const cancel = () => setDrag(null);
  return {
    previewing: drag?.target === target && drag.value !== null,
    position: drag?.target === target ? (drag.value ?? position) : position,
    input: {
      'aria-keyshortcuts': 'Shift+ArrowLeft Shift+ArrowRight',
      onKeyDown(event: KeyboardEvent<HTMLInputElement>) {
        if (!event.shiftKey || event.altKey || event.ctrlKey || event.metaKey || drag) return;
        if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
        event.preventDefault();
        const range = event.currentTarget;
        const delta = (event.key === 'ArrowLeft' ? -5 : 5) * unitsPerSecond;
        seek(Math.max(0, Math.min(Number(range.max), range.valueAsNumber + delta)), false);
      },
      onPointerDown(event: PointerEvent<HTMLInputElement>) {
        if (!event.isPrimary || event.button !== 0) return;
        // Let the native range thumb own capture. Capturing the input stops WebKit drags.
        setDrag({ target, pointer: event.pointerId, value: null });
      },
      // A remote seek is asynchronous. The later change event can contain the old device position.
      onInput(event: FormEvent<HTMLInputElement>) {
        const value = event.currentTarget.valueAsNumber;
        if (drag) setDrag({ ...drag, value });
        else seek(value, false);
      },
      onPointerUp(event: PointerEvent<HTMLInputElement>) {
        if (drag?.pointer !== event.pointerId) return;
        setDrag(null);
        if (drag.target === target && drag.value !== null) seek(drag.value, true);
      },
      onPointerCancel: cancel,
      onLostPointerCapture: cancel,
      onBlur: cancel,
    },
  };
}
