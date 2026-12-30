import { useMemo } from 'react';
import { useReducedMotion, type Transition, type MotionProps } from 'motion/react';

// Critical damping for unit mass. Motion retains the current velocity on interruption.
export const indicatorSpring = { type: 'spring', stiffness: 576, damping: 48, mass: 1 } as const;

const instant = { duration: 0 } as const;
export function useSurfaceMotion() {
  const reduced = useReducedMotion();
  return useMemo(() => {
    if (reduced) return { enter: instant, exit: instant, drawer: instant };
    const theme = getComputedStyle(document.documentElement);
    function transition(name: string, curve = 'out', factor = 1): Transition {
      const duration = parseFloat(theme.getPropertyValue('--dur-' + name)) / 1000;
      const curveValues = theme
        .getPropertyValue('--ease-' + curve)
        .match(/[\d.]+/g)!
        .map(Number);
      return { duration: duration * factor, ease: curveValues as [number, number, number, number] };
    }
    return {
      enter: transition('pop'),
      exit: transition('pop', 'out', 0.8),
      drawer: transition('drawer', 'drawer'),
    };
  }, [reduced]);
}

export function useOverlayMotion(offset: { y: number } | { x: '100%' }): MotionProps {
  const reduced = useReducedMotion();
  const { enter, exit, drawer } = useSurfaceMotion();
  const horizontal = 'x' in offset;
  const hidden = horizontal ? offset : { ...offset, opacity: 0 };
  return {
    initial: reduced ? false : hidden,
    animate: horizontal ? { x: 0 } : { y: 0, opacity: 1 },
    exit: { ...hidden, transition: horizontal ? drawer : exit },
    transition: horizontal ? drawer : enter,
  };
}
