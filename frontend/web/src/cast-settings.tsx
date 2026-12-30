import { ControlRow, Button, Input } from './ui/controls';
import { LoadingPlaceholder } from './ui/feedback';
import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import {
  createCastNode,
  listCastNodes,
  revokeCastNode,
  type CastController,
  type CastNode,
} from './cast';
import { copyTextToClipboard } from './clipboard';

interface RevealedToken {
  node: CastNode;
  token: string;
}

export function CastNodesSettings({ cast }: { cast?: CastController }) {
  const { t } = useTranslation();
  const [nodes, setNodes] = useState<CastNode[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [name, setName] = useState('');
  const [creating, setCreating] = useState(false);
  const [revealed, setRevealed] = useState<RevealedToken | null>(null);
  const [confirmRevokeId, setConfirmRevokeId] = useState<string | null>(null);
  const [revokingId, setRevokingId] = useState<string | null>(null);
  const [copyStatus, setCopyStatus] = useState('');

  const loadNodes = useCallback(async () => {
    setLoading(true);
    setError('');
    try {
      const items = await listCastNodes();
      setNodes(items);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('cast.loadNodesFailed'));
    } finally {
      setLoading(false);
    }
  }, [t]);

  useEffect(() => {
    void loadNodes();
  }, [loadNodes]);

  // Keep live online/IP metadata synced from SSE snapshot when available.
  const displayedNodes = cast?.loaded ? cast.nodes : nodes;

  async function handleCreate(event: FormEvent) {
    event.preventDefault();
    setCreating(true);
    setError('');
    setCopyStatus('');
    try {
      const created = await createCastNode(name.trim());
      setRevealed(created);
      setName('');
      await loadNodes();
      await cast?.refresh(true);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('cast.createNodeFailed'));
    } finally {
      setCreating(false);
    }
  }

  async function handleRevoke(nodeId: string) {
    setRevokingId(nodeId);
    setError('');
    try {
      await revokeCastNode(nodeId);
      setConfirmRevokeId(null);
      if (revealed?.node.id === nodeId) setRevealed(null);
      await loadNodes();
      await cast?.refresh(true);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('cast.revokeNodeFailed'));
    } finally {
      setRevokingId(null);
    }
  }

  async function copyValue(value: string, labelKey: string) {
    const ok = await copyTextToClipboard(value);
    setCopyStatus(t(ok ? labelKey : 'settings.buildCopyFailed'));
  }

  const origin = typeof window !== 'undefined' ? window.location.origin : 'https://your-server';
  const quote = (value: string) => "'" + value.replaceAll("'", "'\\''") + "'";
  const pairCommand = revealed
    ? `wildstring-cast pair --server ${quote(origin)} --token ${quote(revealed.token)} --name ${quote(revealed.node.name)} --interface br-lan --config /etc/wildstring-cast/config.toml`
    : '';

  return (
    <section
      className="management-card cast-settings-card"
      aria-label={t('cast.settingsHeading')}
      data-testid="cast-nodes-settings"
    >
      <h2>{t('cast.settingsHeading')}</h2>

      <ControlRow
        as="form"
        size="lg"
        className="cast-settings-form"
        aria-label={t('cast.createNode')}
        onSubmit={handleCreate}
      >
        <Input
          type="text"
          value={name}
          required
          pattern=".*\S.*"
          maxLength={64}
          onChange={(event) => setName(event.target.value)}
          placeholder={t('cast.nodeNamePlaceholder')}
          aria-label={t('cast.nodeNameLabel')}
        />
        <Button type="submit" variant="primary" className="primary" disabled={creating}>
          {creating ? t('cast.creatingNode') : t('cast.createNode')}
        </Button>
        {!loading && !error && !revealed && displayedNodes.length === 0 && (
          <p className="muted">{t('cast.noNodes')}</p>
        )}
      </ControlRow>

      {revealed && (
        <div className="cast-token-reveal" data-testid="cast-token-reveal">
          <header>
            <strong>{t('cast.tokenRevealTitle', { name: revealed.node.name })}</strong>
            <button
              type="button"
              className="text-button"
              onClick={() => {
                setRevealed(null);
                setCopyStatus('');
              }}
            >
              {t('cast.acknowledgeToken')}
            </button>
          </header>
          <code data-testid="cast-created-token">{revealed.token}</code>
          <code data-testid="cast-pair-command">{pairCommand}</code>
          <ControlRow className="cast-token-actions">
            <button
              type="button"
              onClick={() => void copyValue(revealed.token, 'cast.copiedToken')}
            >
              {t('cast.copyToken')}
            </button>
            <button
              type="button"
              onClick={() => void copyValue(pairCommand, 'cast.copiedPairCommand')}
            >
              {t('cast.copyPairCommand')}
            </button>
          </ControlRow>
          {copyStatus && <p className="about-status">{copyStatus}</p>}
        </div>
      )}

      {error && (
        <div className="cast-error-banner" role="alert">
          <span>{error}</span>
          <button type="button" className="text-button" onClick={() => void loadNodes()}>
            {t('cast.retry')}
          </button>
        </div>
      )}

      {loading && displayedNodes.length === 0 && (
        <LoadingPlaceholder role="status" className="cast-node-row cast-node-skeleton">
          <span className="sr-only">{t('cast.loadingNodes')}</span>
          <span className="cast-node-meta" aria-hidden="true">
            <span className="cast-status-pill" />
            <span className="cast-node-details" />
          </span>
          <span className="cast-node-actions" aria-hidden="true" />
        </LoadingPlaceholder>
      )}
      {displayedNodes.length > 0 && (
        <div className="cast-node-list">
          {displayedNodes.map((node) => (
            <div key={node.id} className="cast-node-row" data-testid={`cast-node-row-${node.name}`}>
              <div className="cast-node-meta">
                <div className="cast-node-meta-top">
                  <strong>{node.name}</strong>
                  <span className={`cast-status-pill ${node.online ? 'online' : ''}`}>
                    {node.online ? t('cast.nodeOnline') : t('cast.nodeOffline')}
                  </span>
                </div>
                <span className="cast-node-details">
                  {node.token_prefix}…{node.lan_ip ? ` · ${node.lan_ip}` : ''}
                  {node.protocols.length ? ` · ${node.protocols.join('/')}` : ''}
                </span>
              </div>
              <ControlRow size="sm" className="cast-node-actions">
                {confirmRevokeId === node.id ? (
                  <>
                    <button
                      type="button"
                      className="cast-danger-button"
                      disabled={revokingId === node.id}
                      onClick={() => void handleRevoke(node.id)}
                    >
                      {t('cast.confirmRevoke')}
                    </button>
                    <button
                      type="button"
                      onClick={() => setConfirmRevokeId(null)}
                      disabled={revokingId === node.id}
                    >
                      {t('cast.cancel')}
                    </button>
                  </>
                ) : (
                  <button
                    type="button"
                    className="cast-danger-button"
                    onClick={() => setConfirmRevokeId(node.id)}
                  >
                    {t('cast.revokeNode')}
                  </button>
                )}
              </ControlRow>
            </div>
          ))}
        </div>
      )}
    </section>
  );
}
