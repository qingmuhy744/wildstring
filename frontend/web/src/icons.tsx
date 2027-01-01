import type { CSSProperties } from 'react';

const paths = {
  stop: <rect x="5" y="5" width="14" height="14" rx="2" fill="currentColor" stroke="none" />,
  split: (
    <>
      <circle cx="5.5" cy="5.5" r="3" />
      <circle cx="5.5" cy="18.5" r="3" />
      <path d="m8 8 13 13M8 16 21 3" />
    </>
  ),
  check: <path d="m4 12 5 5L20 6" />,
  warning: <path d="M12 3 2 21h20L12 3Zm0 6v5m0 3v.1" />,
  minus: <path d="M5 12h14" />,
  back: <path d="M20 12H4l6-6m-6 6 6 6" />,
  forward: <path d="M4 12h16l-6-6m6 6-6 6" />,
  grip: <path d="M4 6h16M4 12h16M4 18h16" />,
  home: <path d="M3 10 12 3l9 7v10a1 1 0 0 1-1 1h-5v-7H9v7H4a1 1 0 0 1-1-1Z" />,
  search: (
    <>
      <circle cx="10" cy="10" r="7" />
      <path d="m15 15 6 6" />
    </>
  ),
  compact: <path d="M4 6h16M4 12h16M4 18h10" />,
  compare: <path d="M3 5h18v14H3zM12 5v14" />,
  undo: <path d="M9 5 3 11l6 6M4 11h10a6 6 0 0 1 6 6v2" />,
  microphone: (
    <path d="M12 3a4 4 0 0 0-4 4v4a4 4 0 0 0 8 0V7a4 4 0 0 0-4-4M5 11a7 7 0 0 0 14 0M12 18v3m-3 0h6" />
  ),
  tag: <path d="M3 4v8l9 9 9-9-9-9H4a1 1 0 0 0-1 1ZM8 7a1 1 0 1 0 .01 0" />,
  light: (
    <>
      <circle cx="12" cy="12" r="4" />
      <path d="M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5" />
    </>
  ),
  dark: <path d="M20.7 14.4a9 9 0 0 1-11.1-11.1 9 9 0 1 0 11.1 11.1Z" />,
  system: (
    <>
      <rect x="2.5" y="4" width="19" height="13" rx="2" />
      <path d="M12 17v3m-4 0h8" />
    </>
  ),
  sliders: (
    <>
      <path d="M3 7h4m5 0h9M3 17h9m5 0h4" />
      <circle cx="9.5" cy="7" r="2.5" />
      <circle cx="14.5" cy="17" r="2.5" />
    </>
  ),
  pin: (
    <>
      <path d="M15 3l6 6-3 1-4 5v3l-8-8h3l5-4z" />
      <path d="m10 14-7 7" />
    </>
  ),
  compute: (
    <>
      <rect x="5" y="5" width="14" height="14" rx="2" />
      <rect x="9" y="9" width="6" height="6" rx="1" />
      <path d="M9 2v3m6-3v3M9 19v3m6-3v3M2 9h3m-3 6h3M19 9h3m-3 6h3" />
    </>
  ),
  music: (
    <>
      <path d="M9 18V5l12-2v13" />
      <circle cx="6" cy="18" r="3" />
      <circle cx="18" cy="16" r="3" />
    </>
  ),
  podcast: (
    <>
      <circle cx="12" cy="11" r="1.5" />
      <path d="M16.8 7.2a6.8 6.8 0 0 0-9.6 0" />
      <path d="M19.6 4.4a10.8 10.8 0 0 0-15.2 0" />
      <path d="M12 14v7" />
      <path d="M10 21h4" />
    </>
  ),
  book: (
    <>
      <path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20" />
      <path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2Z" />
    </>
  ),
  history: (
    <>
      <circle cx="12" cy="12" r="9" />
      <polyline points="12 7 12 12 15 15" />
    </>
  ),
  heart: (
    <path d="M20.8 4.6a5.5 5.5 0 0 0-7.8 0L12 5.7l-1.1-1.1a5.5 5.5 0 0 0-7.8 7.8L12 21l8.8-8.6a5.5 5.5 0 0 0 0-7.8Z" />
  ),
  artist: (
    <>
      <circle cx="12" cy="8" r="4" />
      <path d="M4 21v-2a8 8 0 0 1 16 0v2" />
    </>
  ),
  bell: (
    <>
      <path d="M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4" />
    </>
  ),
  assistant: (
    <>
      <path d="m12 3 2.6 6.4L21 12l-6.4 2.6L12 21l-2.6-6.4L3 12l6.4-2.6Z" />
    </>
  ),
  select: (
    <>
      <rect x="4" y="4" width="16" height="16" rx="4" />
      <path d="m8.5 12 2.5 2.5 4.5-5" />
    </>
  ),
  draft: (
    <>
      <path d="M14 3H5v18h14V8Zm0 0v5h5M8 12h8M8 16h6" />
    </>
  ),
  task: (
    <>
      <path d="M9 5h11M9 12h11M9 19h11M3 5l1 1 2-2M3 12l1 1 2-2M3 19l1 1 2-2" />
    </>
  ),
  settings: (
    <>
      <path d="M4 7h16M4 17h16" />
      <circle cx="9" cy="7" r="3" />
      <circle cx="15" cy="17" r="3" />
    </>
  ),
  shuffle: (
    <>
      <path d="M3 6h3c4 0 7 12 11 12h4m-4-4 4 4-4 4M3 18h3c1.8 0 3.4-2.4 5-5m2-3c1.3-2.2 2.6-4 4-4h4m-4-4 4 4-4 4" />
    </>
  ),
  repeat: (
    <>
      <path d="M4 9V6h16l-3-3m3 3-3 3M20 15v3H4l3 3m-3-3 3-3" />
    </>
  ),
  repeatOne: (
    <>
      <path d="M4 9V6h16l-3-3m3 3-3 3M20 15v3H4l3 3m-3-3 3-3M11 10l1-1v6m-1 0h2" />
    </>
  ),
  sequential: (
    <>
      <path d="M3 12h18m-6-6 6 6-6 6" />
    </>
  ),
  play: <polygon points="6 4 20 12 6 20 6 4" fill="currentColor" stroke="none" />,
  pause: (
    <>
      <rect x="6" y="4" width="4" height="16" rx="1" fill="currentColor" stroke="none" />
      <rect x="14" y="4" width="4" height="16" rx="1" fill="currentColor" stroke="none" />
    </>
  ),
  headphones: (
    <>
      <path d="M4 13v-1a8 8 0 0 1 16 0v1" />
      <rect x="3" y="13" width="4" height="7" rx="1.5" />
      <rect x="17" y="13" width="4" height="7" rx="1.5" />
    </>
  ),
  translate: (
    <>
      <path d="M4 6h10M9 4v2m-3 0c0 4 2.5 7 6 8.5M12 6c-.5 3.5-3 6.5-6.5 8.5" />
      <path d="M14 20l3.5-9 3.5 9M15.2 17h4.6" />
    </>
  ),
  album: (
    <>
      <circle cx="12" cy="12" r="8.5" />
      <circle cx="12" cy="12" r="2.5" />
      <path d="m6 8 2-2m8 12 2-2" />
    </>
  ),
  more: (
    <>
      <circle cx="5" cy="12" r="1" />
      <circle cx="12" cy="12" r="1" />
      <circle cx="19" cy="12" r="1" />
    </>
  ),
  chevron: <path d="m9 5 7 7-7 7" />,
  edit: (
    <>
      <path d="m14 5 5 5M5 14l10-10a2.1 2.1 0 0 1 3 0l2 2a2.1 2.1 0 0 1 0 3L10 19l-6 1Z" />
      <path d="M13 20h7" />
    </>
  ),
  refresh: (
    <>
      <path d="M20 11a8 8 0 1 0-2.2 6.5M20 4v7h-7" />
    </>
  ),
  next: (
    <>
      <path d="m9 11 5 4-5 4ZM18 11v8M4 5h16M4 8h8" />
    </>
  ),
  transcript: (
    <path d="M6 3h12a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2ZM8 8h8M8 12h8M8 16h4" />
  ),
  saved: <path d="M5 10l4 4L19 4M4 16v4h16v-4" />,
  queued: <path d="M4 5h16M4 10h11M4 15h5M12 17l3 3 6-7" />,
  queue: (
    <>
      <path d="M4 5h16M4 10h11M4 15h7M18 12v8m-4-4h8" />
    </>
  ),
  playlist: (
    <>
      <path d="M4 5h12M4 10h10M4 15h7M18 9v10" />
      <ellipse cx="15.5" cy="19" rx="2.5" ry="2" />
    </>
  ),
  add: (
    <>
      <path d="M12 5v14M5 12h14" />
    </>
  ),
  download: (
    <>
      <path d="M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4" />
    </>
  ),
  upload: (
    <>
      <path d="M12 15V3m-5 5 5-5 5 5M4 16v4h16v-4" />
    </>
  ),
  up: <path d="m5 14 7-7 7 7" />,
  down: <path d="m5 10 7 7 7-7" />,
  remove: (
    <>
      <path d="M5 7h14M9 7V4h6v3M7 7l1 13h8l1-13M10 11v5m4-5v5" />
    </>
  ),
  info: (
    <>
      <circle cx="12" cy="12" r="9" />
      <path d="M12 8h.01M11 12h1v4h1" />
    </>
  ),
  cast: (
    <>
      <path d="M2 8.5V6a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-6" />
      <path d="M2 12a8 8 0 0 1 8 8" />
      <path d="M2 16a4 4 0 0 1 4 4" />
      <path d="M2 20h.01" />
    </>
  ),
  folder: <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2Z" />,
  qr: (
    <>
      <rect x="3" y="3" width="7" height="7" rx="1" />
      <rect x="14" y="3" width="7" height="7" rx="1" />
      <rect x="3" y="14" width="7" height="7" rx="1" />
      <path d="M14 14h3v3h4v4m-7-2v2h2m5-7h.01M6.5 6.5h.01m11 0h.01m-11 11h.01" />
    </>
  ),
  keyboard: (
    <>
      <rect x="2" y="5" width="20" height="14" rx="2.5" />
      <path d="M6.5 9.5h.01M12 9.5h.01M17.5 9.5h.01M6.5 12.5h.01M12 12.5h.01M17.5 12.5h.01M8 15.5h8" />
    </>
  ),
  close: (
    <>
      <path d="M18 6 6 18M6 6l12 12" />
    </>
  ),
};

export function Icon({
  name,
  className,
  style,
}: {
  name: keyof typeof paths;
  className?: string;
  style?: CSSProperties;
}) {
  return (
    <svg
      className={`ui-icon ${className || ''}`}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.7"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      focusable="false"
      style={style}
    >
      {paths[name]}
    </svg>
  );
}
