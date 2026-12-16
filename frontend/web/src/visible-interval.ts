// Poll only the visible UI. Audio checkpoints and retries must keep their own clocks.
export function visibleInterval(refresh: () => void, delay: number) {
  let timer: number | undefined;
  const schedule = () => {
    window.clearInterval(timer);
    if (!document.hidden) timer = window.setInterval(refresh, delay);
  };
  const resume = () => {
    schedule();
    if (!document.hidden) refresh();
  };
  schedule();
  document.addEventListener('visibilitychange', resume);
  return () => {
    window.clearInterval(timer);
    document.removeEventListener('visibilitychange', resume);
  };
}
