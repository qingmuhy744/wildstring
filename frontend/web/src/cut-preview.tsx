import { useLayoutEffect, useRef } from 'react';
import { streamUrl, type Track } from './api';

// Shared with the player so a system play command cannot resume the queue mid-preview.
export let previewingCut = false;

export function CutPreview({
  track,
  cut,
  duration,
  stop,
}: {
  track: Track;
  cut: number;
  duration: number;
  stop: (failed?: boolean) => void;
}) {
  const audio = useRef<HTMLAudioElement>(null);
  const head = useRef<HTMLSpanElement>(null);
  useLayoutEffect(() => {
    const sample = audio.current!;
    const line = head.current!;
    const end = Math.min(duration, cut + 3000);
    let timer: number;
    let frame: number;
    function draw() {
      line.style.transform = `translateX(${(sample.currentTime * 100000) / duration}%)`;
      frame = requestAnimationFrame(draw);
    }
    function suspend() {
      clearTimeout(timer);
      cancelAnimationFrame(frame);
    }
    previewingCut = true;
    sample.src = streamUrl(track);
    sample.currentTime = Math.max(0, cut - 3000) / 1000;
    sample.onplaying = () => {
      suspend();
      draw();
      timer = window.setTimeout(() => stop(), end - sample.currentTime * 1000);
    };
    sample.onwaiting = suspend;
    sample.onpause = sample.onended = () => stop();
    sample.onerror = () => stop(true);
    void sample.play().catch((error) => {
      // Releasing a preview also aborts its pending play() request.
      if (error.name !== 'AbortError') stop(true);
    });
    return () => {
      previewingCut = false;
      suspend();
      sample.onplaying = sample.onwaiting = sample.onpause = sample.onended = sample.onerror = null;
      sample.pause();
      sample.removeAttribute('src');
      sample.load();
    };
  }, [cut, duration, track, stop]);
  return (
    <>
      <audio ref={audio} />
      <span ref={head} aria-hidden className="split-playhead" />
    </>
  );
}
