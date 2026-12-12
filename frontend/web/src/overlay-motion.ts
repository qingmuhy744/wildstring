import { useReducedMotion, type MotionProps } from 'motion/react';

export function useOverlayMotion(offset: { x: number } | { y: number }): MotionProps {
  const reduced = useReducedMotion();
  const hidden = { ...offset, opacity: 0 };
  return {
    initial: reduced ? false : hidden,
    animate: { ...('x' in offset ? { x: 0 } : { y: 0 }), opacity: 1 },
    exit: {
      ...hidden,
      transition: reduced
        ? { duration: 0 }
        : {
            type: 'spring',
            stiffness: 980,
            damping: 60,
            opacity: { duration: 0.16, ease: 'easeOut' },
          },
    },
    transition: reduced
      ? { duration: 0 }
      : {
          type: 'spring',
          stiffness: 650,
          damping: 48,
          opacity: { duration: 0.2, ease: 'easeOut' },
        },
  };
}
