import React, { useEffect, useState } from 'react';
import { LoadingPlaceholder } from './ui/feedback';
import { useTranslation } from 'react-i18next';
import { readPodcastEpisode } from './podcast-remote';
import i18n from './i18n';

export function useEpisodeDescription(id: string | null, initial: string | undefined) {
  const { t } = useTranslation();
  const [result, setResult] = useState<{ id: string; text?: string } | null>(null);
  const loaded = result?.id === id ? result : null;
  useEffect(() => {
    if (!id || initial !== undefined || loaded) return;
    const controller = new AbortController();
    void readPodcastEpisode(id, controller.signal)
      .then(({ description }) => {
        if (!controller.signal.aborted) setResult({ id, text: description ?? '' });
      })
      .catch(() => {
        if (!controller.signal.aborted) setResult({ id });
      });
    return () => controller.abort();
  }, [id, initial, loaded]);

  const description = initial ?? loaded?.text;
  const status =
    description !== undefined ? null : loaded ? (
      <div role="alert">
        <p>{t('podcasts.loadDescriptionFailed')}</p>
        <button type="button" onClick={() => setResult(null)}>
          {t('podcasts.retry')}
        </button>
      </div>
    ) : (
      <LoadingPlaceholder as="p" role="status">
        {t('common.loading')}
      </LoadingPlaceholder>
    );
  return { description, status };
}

const ALLOWED_TAGS = new Set([
  'P',
  'BR',
  'STRONG',
  'B',
  'EM',
  'I',
  'U',
  'UL',
  'OL',
  'LI',
  'BLOCKQUOTE',
  'H3',
  'H4',
]);

type DescriptionOptions = {
  duration?: number;
  timeline?: Map<number, string>;
  onTimecode?: (seconds: number) => void;
};

export function cleanPodcastDescription(text: string): string {
  if (!text) return '';
  if (typeof DOMParser !== 'undefined') {
    try {
      const doc = new DOMParser().parseFromString(text, 'text/html');
      return (doc.body.textContent || '').replace(/\s+/g, ' ').trim();
    } catch {
      // Fall through to the bounded text-only fallback.
    }
  }
  return text
    .replace(/<[^>]*>/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

export function renderPodcastDescription(
  text: string,
  options: DescriptionOptions = {},
): React.ReactNode {
  if (!text) return null;
  if (typeof DOMParser === 'undefined') return cleanPodcastDescription(text);
  try {
    const doc = new DOMParser().parseFromString(text, 'text/html');
    // In show notes a linked time and its heading often live in separate inline nodes.
    if (options.timeline) {
      for (const node of doc.body.querySelectorAll('br,p,li,div,blockquote,h1,h2,h3,h4')) {
        node.after('\n');
      }
    }
    const renderText = (value: string, key: string): React.ReactNode => {
      if (options.duration === undefined) return value;
      const pattern = /(?<![\d:])\[?(?:(\d{1,3}):)?(\d{1,3}):([0-5]\d)\]?(?![\d:])/g;
      const codes = Array.from(value.matchAll(pattern)).flatMap((match) => {
        const [label, hours, minutes, seconds] = match;
        if (hours && Number(minutes) > 59) return [];
        const start = Number(hours ?? 0) * 3600 + Number(minutes) * 60 + Number(seconds);
        if (options.duration && start >= options.duration) return [];
        return [{ label, start, index: match.index }];
      });
      if (!codes.length) return value;
      const nodes: React.ReactNode[] = [value.slice(0, codes[0].index)];
      codes.forEach(({ label, start, index }, i) => {
        const detail = value.slice(index + label.length, codes[i + 1]?.index);
        if (options.timeline) {
          const heading = detail
            .split('\n')[0]
            .replace(/^[\s:：|｜·—–-]+/, '')
            .trim();
          if (!options.timeline.get(start)) options.timeline.set(start, heading);
          return;
        }
        const code = options.onTimecode ? (
          <button
            type="button"
            className="podcast-timecode"
            title={i18n.t('podcastDescription.jumpTo', { time: label })}
            onClick={() => options.onTimecode?.(start)}
          >
            {label}
          </button>
        ) : (
          label
        );
        const section = (
          <span key={`${key}-time-${index}`} data-timecode={start}>
            {code}
            {detail}
          </span>
        );
        nodes.push(section);
      });
      return nodes;
    };
    if (options.timeline) {
      renderText(doc.body.textContent || '', 'timeline');
      return null;
    }
    const renderNode = (node: ChildNode, key: string): React.ReactNode => {
      if (node.nodeType === Node.TEXT_NODE)
        return node.parentElement?.closest('a')
          ? node.textContent
          : renderText(node.textContent || '', key);
      if (!(node instanceof HTMLElement)) return null;
      const tag = node.tagName.toUpperCase();
      // A linked chapter label seeks within the episode. Leave other links intact.
      if (tag === 'A' && options.duration !== undefined) {
        const label = node.textContent?.trim() ?? '';
        if (/^\[?\d{1,3}(:\d{2}){1,2}\]?$/.test(label)) return renderText(label, key);
      }
      const children = Array.from(node.childNodes).map((child, index) =>
        renderNode(child, `${key}-${index}`),
      );
      if (tag === 'A') {
        const href = node.getAttribute('href') || '';
        if (/^https?:\/\//i.test(href)) {
          return React.createElement(
            'a',
            { key, href, target: '_blank', rel: 'noreferrer' },
            children,
          );
        }
        return children;
      }
      if (!ALLOWED_TAGS.has(tag)) return children;
      if (tag === 'BR') return React.createElement('br', { key });
      return React.createElement(tag.toLowerCase(), { key }, children);
    };
    return Array.from(doc.body.childNodes).map((node, index) =>
      renderNode(node, `description-${index}`),
    );
  } catch {
    return cleanPodcastDescription(text);
  }
}
