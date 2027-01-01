import { useMemo } from 'react';
import { useReducedMotion, type Transition, type MotionProps } from 'motion/react';

export const indicatorTransition = {
  type: 'tween',
  duration: 0.18,
  ease: [0.23, 1, 0.32, 1],
} as const;

const instant = { duration: 0 } as const;
export function useSurfaceMotion() {
  const reduced = useReducedMotion();
  return useMemo(() => {
    if (reduced)
      return {
        enter: instant,
        exit: instant,
        drawer: instant,
        playerEnter: instant,
        playerExit: instant,
        lyricsEnter: instant,
        lyricsExit: instant,
        reorder: instant,
      };
    const theme = getComputedStyle(document.documentElement);
    function transition(name: string, curve = 'out', factor = 1): Transition {
      // CSS minification can rewrite 280ms as .28s. Motion takes seconds.
      const value = theme.getPropertyValue('--dur-' + name).trim();
      const duration = parseFloat(value) / (value.endsWith('ms') ? 1000 : 1);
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
      playerEnter: transition('player-enter', 'drawer'),
      playerExit: transition('player-exit', 'drawer'),
      lyricsEnter: { ...transition('shift'), delay: 0.05 },
      lyricsExit: transition('press'),
      reorder: transition('reorder'),
    };
  }, [reduced]);
}

export function useOverlayMotion(offset: { y: number | '100%' } | { x: '100%' }): MotionProps {
  const reduced = useReducedMotion();
  const { enter, exit, drawer } = useSurfaceMotion();
  const slide = 'x' in offset || offset.y === '100%';
  const hidden = slide ? offset : { ...offset, opacity: 0 };
  return {
    initial: reduced ? false : hidden,
    animate: 'x' in offset ? { x: 0 } : { y: 0, opacity: 1 },
    exit: { ...hidden, transition: slide ? drawer : exit },
    transition: slide ? drawer : enter,
  };
}
