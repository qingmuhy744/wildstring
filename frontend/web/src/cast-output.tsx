import { ControlRow } from './ui/controls';
import { useCallback, useEffect, useEffectEvent, useId, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import type { CastController, CastDevice, CastNode } from './cast';
import { Icon } from './icons';
import { toast } from './ui/feedback';

export function castHint(control: Element, message: string) {
  toast(<span role="status">{message}</span>, {
    id: 'cast-hint',
    style: { width: 'fit-content', maxWidth: '100%' },
    toasterId: control.closest('.book-reader-layout') ? 'book-reader' : undefined,
  });
}

// Keep the range reachable by keyboard, while preventing native changes and remote commands.
export function restrictedRange(
  reason: string | false,
): React.InputHTMLAttributes<HTMLInputElement> {
  if (!reason) return {};
  return {
    'aria-disabled': true,
    onPointerDown(event) {
      event.preventDefault();
      castHint(event.currentTarget, reason);
    },
    onKeyDown(event) {
      if (
        ![
          'ArrowUp',
          'ArrowDown',
          'ArrowLeft',
          'ArrowRight',
          'Home',
          'End',
          'PageUp',
          'PageDown',
          'Enter',
          ' ',
        ].includes(event.key)
      )
        return;
      event.preventDefault();
      if (!event.repeat) castHint(event.currentTarget, reason);
    },
  };
}

/** Keep wheel gestures for scrolling until the listener focuses this particular slider. */
export function VolumeRange({
  onAdjust,
  onPointerDown,
  onClick,
  onKeyDown,
  min = 0,
  max = 1,
  step = 0.01,
  ...props
}: React.InputHTMLAttributes<HTMLInputElement> & { onAdjust: (value: number) => void }) {
  const ref = useRef<HTMLInputElement>(null);
  const minNum = Number(min);
  const maxNum = Number(max);
  const stepNum = Number(step) || 0.01;
  const totalSteps = Math.max(1, Math.round((maxNum - minNum) / stepNum));

  const currentIndex = () => {
    const input = ref.current;
    const raw =
      props.value !== undefined ? Number(props.value) : input ? input.valueAsNumber : minNum;
    const current = Number.isFinite(raw) ? raw : minNum;
    return Math.max(0, Math.min(totalSteps, Math.round((current - minNum) / stepNum)));
  };

  const emitStep = (nextIndex: number) => {
    const input = ref.current;
    const current =
      props.value !== undefined ? Number(props.value) : input ? input.valueAsNumber : minNum;
    const clamped = Math.max(0, Math.min(totalSteps, nextIndex));
    const nextValue = Number((minNum + clamped * stepNum).toFixed(4));
    if (!Number.isFinite(current) || nextValue !== Number(current.toFixed(4))) {
      onAdjust(nextValue);
    }
  };

  const adjust = useEffectEvent((event: WheelEvent) => {
    const input = ref.current!;
    if (
      document.activeElement !== input ||
      props['aria-disabled'] ||
      event.ctrlKey ||
      event.metaKey ||
      event.altKey ||
      event.shiftKey ||
      Math.abs(event.deltaY) <= Math.abs(event.deltaX)
    )
      return;
    event.preventDefault();
    emitStep(currentIndex() + (event.deltaY < 0 ? 1 : -1));
  });
  useEffect(() => {
    const input = ref.current!;
    input.addEventListener('wheel', adjust, { passive: false });
    return () => input.removeEventListener('wheel', adjust);
  }, []);
  return (
    <input
      ref={ref}
      type="range"
      min={min}
      max={max}
      step={step}
      {...props}
      onPointerDown={(event) => {
        onPointerDown?.(event);
        if (!event.defaultPrevented && !props['aria-disabled'] && event.pointerType !== 'touch') {
          event.currentTarget.focus({ preventScroll: true });
        }
      }}
      onClick={(event) => {
        onClick?.(event);
        if (
          !event.defaultPrevented &&
          !props['aria-disabled'] &&
          document.activeElement !== event.currentTarget
        ) {
          event.currentTarget.focus({ preventScroll: true });
        }
      }}
      onKeyDown={(event) => {
        onKeyDown?.(event);
        if (event.defaultPrevented || props['aria-disabled'] || event.ctrlKey || event.metaKey)
          return;
        const idx = currentIndex();
        let nextIndex: number | null = null;
        if (event.key === 'ArrowRight' || event.key === 'ArrowUp') {
          nextIndex = idx + (event.shiftKey && !event.altKey ? 5 : 1);
        } else if (event.key === 'ArrowLeft' || event.key === 'ArrowDown') {
          nextIndex = idx - (event.shiftKey && !event.altKey ? 5 : 1);
        } else if (event.key === 'PageUp' && !event.shiftKey && !event.altKey) {
          nextIndex = idx + 10;
        } else if (event.key === 'PageDown' && !event.shiftKey && !event.altKey) {
          nextIndex = idx - 10;
        } else if (event.key === 'Home' && !event.shiftKey && !event.altKey) {
          nextIndex = 0;
        } else if (event.key === 'End' && !event.shiftKey && !event.altKey) {
          nextIndex = totalSteps;
        }
        if (nextIndex === null) return;
        event.preventDefault();
        emitStep(nextIndex);
      }}
      onChange={(event) => onAdjust(event.target.valueAsNumber)}
    />
  );
}

export function CastFixedRate({ label }: { label: string }) {
  const { t } = useTranslation();
  return (
    <button
      type="button"
      className="cast-fixed-rate tnum"
      aria-label={`${label} 1×`}
      onClick={(event) => castHint(event.currentTarget, t('cast.fixedSpeed'))}
    >
      1×
    </button>
  );
}

function protocolLabel(protocol: CastDevice['protocol'], t: (k: string) => string): string {
  return protocol === 'airplay2' ? t('cast.protocolAirPlay2') : t('cast.protocolDlna');
}

export function CastOutputControl({
  cast,
  fullscreen = false,
}: {
  cast?: CastController;
  fullscreen?: boolean;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const titleId = useId();
  const wrapRef = useRef<HTMLDivElement>(null);
  const popoverRef = useRef<HTMLDivElement>(null);

  const visible = !!cast && (cast.hasOnlineNodes || cast.activeTargetId !== null);

  useEffect(() => {
    if (!visible) setOpen(false);
  }, [visible]);

  const close = useCallback(() => {
    setOpen(false);
    wrapRef.current?.querySelector('button')?.focus({ preventScroll: true });
  }, []);

  useEffect(() => {
    if (!open) return;
    popoverRef.current?.querySelector('button')?.focus({ preventScroll: true });
    const onPointerDown = (event: MouseEvent) => {
      const target = event.target as Node;
      if (wrapRef.current?.contains(target) || popoverRef.current?.contains(target)) {
        return;
      }
      close();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        close();
      }
    };
    document.addEventListener('mousedown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('mousedown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [open, close]);

  const groupedNodes = useMemo(() => {
    if (!cast) return [] as Array<{ node: CastNode; devices: CastDevice[] }>;
    const byNode = new Map<string, CastDevice[]>();
    for (const dev of cast.devices) {
      const list = byNode.get(dev.node_id);
      if (list) list.push(dev);
      else byNode.set(dev.node_id, [dev]);
    }
    return cast.nodes
      .filter((node) => node.online)
      .map((node) => ({
        node,
        devices: byNode.get(node.id) ?? [],
      }));
  }, [cast]);

  if (!cast || !visible) return null;

  const isRemote = cast.activeTargetId !== null;
  const activeVolume = cast.activeState?.volume;
  const volumeUnavailable = !cast.activeDevice?.capabilities.can_set_volume;
  const activeMuted = !!cast.activeState?.muted;

  return (
    <div className="cast-output-wrap" ref={wrapRef}>
      <button
        type="button"
        className={`icon-button cast-output-trigger ${isRemote ? 'active' : ''}`}
        onClick={() => setOpen((prev) => !prev)}
        aria-haspopup="dialog"
        aria-expanded={open}
        aria-pressed={isRemote}
        aria-label={
          fullscreen && isRemote
            ? t('cast.castingTo', { name: cast.activeDevice?.name ?? t('cast.deviceOfflineShort') })
            : t('cast.outputAria')
        }
        title={
          cast.activeDevice
            ? t('cast.castingTo', { name: cast.activeDevice.name })
            : t('cast.outputTitle')
        }
        data-testid={fullscreen ? 'fullscreen-cast-output' : 'cast-output-trigger'}
      >
        <Icon name="cast" />
        {fullscreen && (
          <>
            <span>
              {isRemote
                ? (cast.activeDevice?.name ?? t('cast.deviceOfflineShort'))
                : t('cast.thisBrowser')}
            </span>
            <Icon name="down" />
          </>
        )}
      </button>

      {open &&
        typeof document !== 'undefined' &&
        createPortal(
          <div
            ref={popoverRef}
            className="cast-output-popover"
            role="dialog"
            aria-labelledby={titleId}
            data-testid="cast-output-popover"
          >
            <header className="cast-popover-header">
              <h2 id={titleId}>{t('cast.outputTitle')}</h2>
              <button
                type="button"
                className="cast-popover-close"
                onClick={close}
                aria-label={t('cast.close')}
              >
                <Icon name="close" />
              </button>
            </header>

            {cast.connectionStatus === 'reconnecting' && (
              <div className="cast-status-banner" role="status">
                <span>{t('cast.reconnecting')}</span>
                <button type="button" className="text-button" onClick={() => void cast.refresh()}>
                  {t('cast.retry')}
                </button>
              </div>
            )}

            {cast.error && (
              <div className="cast-error-banner" role="alert">
                <span>{cast.error}</span>
                {isRemote && (
                  <button
                    type="button"
                    className="text-button"
                    onClick={() => void cast.selectLocal()}
                  >
                    {t('cast.backToLocal')}
                  </button>
                )}
              </div>
            )}

            <div className="cast-output-section">
              <button
                type="button"
                className={`cast-output-option ${!isRemote ? 'selected' : ''}`}
                aria-pressed={!isRemote}
                onClick={() => {
                  void cast.selectLocal();
                }}
              >
                <span className="cast-output-option-main">
                  <strong>{t('cast.thisBrowser')}</strong>
                  <small>{t('cast.localOutputHint')}</small>
                </span>
                {!isRemote && (
                  <span className="cast-output-check" aria-hidden="true">
                    <Icon name="check" />
                  </span>
                )}
              </button>
            </div>

            {groupedNodes.length > 0 && (
              <div className="cast-output-nodes">
                <div className="cast-section-kicker">{t('cast.myNodesSection')}</div>
                {groupedNodes.map(({ node, devices }) => (
                  <section key={node.id} className="cast-node-group" aria-label={node.name}>
                    <header className="cast-node-header">
                      <span className="cast-node-title">
                        <span className="cast-node-dot online" aria-hidden="true" />
                        <strong>{node.name}</strong>
                      </span>
                      <button
                        type="button"
                        className="cast-refresh-button"
                        disabled={cast.busy}
                        onClick={() => void cast.refreshNodeDevices(node.id)}
                      >
                        {t('cast.refreshDevices')}
                      </button>
                    </header>

                    {devices.length === 0 ? (
                      <p className="cast-node-empty">{t('cast.noSpeakers')}</p>
                    ) : (
                      <div className="cast-device-list">
                        {devices.map((dev) => {
                          const selected = cast.activeTargetId === dev.target_id;
                          return (
                            <button
                              key={dev.target_id}
                              type="button"
                              className={`cast-output-option ${selected ? 'selected' : ''}`}
                              aria-pressed={selected}
                              onClick={() => {
                                void cast.selectDevice(dev);
                              }}
                            >
                              <span className="cast-output-option-main">
                                <strong>{dev.name}</strong>
                                <small>
                                  <span className="cast-protocol-badge">
                                    {protocolLabel(dev.protocol, t)}
                                  </span>
                                  {dev.model ? ` · ${dev.model}` : ''}
                                </small>
                              </span>
                              {selected && (
                                <span className="cast-output-check" aria-hidden="true">
                                  <Icon name="check" />
                                </span>
                              )}
                            </button>
                          );
                        })}
                      </div>
                    )}
                  </section>
                ))}
              </div>
            )}

            {cast.activeDevice && (
              <div className="cast-remote-volume">
                <div className="cast-remote-volume-row">
                  <label htmlFor="cast-volume-range">{t('cast.remoteVolume')}</label>
                  <span className="cast-volume-readout">
                    {activeMuted
                      ? t('cast.muted')
                      : activeVolume == null
                        ? '—'
                        : `${activeVolume}%`}
                  </span>
                </div>
                <ControlRow size="sm" className="cast-remote-volume-controls">
                  <button
                    type="button"
                    className={`cast-mute-button ${activeMuted ? 'active' : ''}`}
                    aria-pressed={activeMuted}
                    aria-disabled={!cast.activeDevice.capabilities.can_mute}
                    onClick={(event) => {
                      if (cast.activeDevice?.capabilities.can_mute)
                        void cast.setRemoteMute(!activeMuted);
                      else castHint(event.currentTarget, t('cast.noMute'));
                    }}
                  >
                    {activeMuted ? t('cast.unmute') : t('cast.mute')}
                  </button>
                  <VolumeRange
                    id="cast-volume-range"
                    max={100}
                    step={1}
                    value={activeVolume ?? (volumeUnavailable ? 0 : 25)}
                    aria-label={t('cast.remoteVolume')}
                    {...restrictedRange(volumeUnavailable && t('cast.noVolume'))}
                    onAdjust={(value) => void cast.setRemoteVolume(value)}
                  />
                </ControlRow>
              </div>
            )}
          </div>,
          wrapRef.current?.closest('dialog[open]') ||
            (fullscreen && wrapRef.current?.closest('.fullscreen-player')) ||
            document.body,
        )}
    </div>
  );
}
