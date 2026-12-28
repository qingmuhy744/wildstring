import { ActionLabel } from './action-label';
import { HelpLabel } from './desktop-help';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { AgentConnection } from './agent-api';
import { ModelConnectionChoice } from './model-connection';
import {
  recommendationSourceName,
  type RecommendationPreferences,
  type SourceStatus,
  type RecommendationWarning,
} from './recommendation-types';

const localSources = ['personal', 'community', 'discovery', 'revisit'];
const lastfmSources = ['lastfm_similar', 'lastfm_charts', 'lastfm_tags'];
const externalDefaults = ['lastfm_charts', 'lastfm_tags', 'lastfm_artists'];
const externalLastfm = [...externalDefaults, 'lastfm_similar'];
// Go 0.10.0 supports local and Last.fm sources but does not advertise capabilities.
const legacyCapabilities = {
  sources: [...localSources, ...lastfmSources],
  external_sources: externalLastfm,
};

export function RecommendationPreferencesForm({
  value,
  saved,
  onChange,
  onSave,
  busy,
  connections,
  connectionsBusy,
  onConnections,
}: {
  value: RecommendationPreferences;
  saved: RecommendationPreferences | null;
  onChange: (value: RecommendationPreferences) => void;
  onSave: () => void;
  busy: boolean;
  connections: AgentConnection[];
  connectionsBusy: boolean;
  onConnections: () => void;
}) {
  const { t } = useTranslation();
  const [tagsInput, setTagsInput] = useState((value.lastfm_tags || []).join(', '));
  useEffect(() => {
    setTagsInput((value.lastfm_tags || []).join(', '));
  }, [value.version]);
  const capabilities = value.source_capabilities ?? legacyCapabilities;
  function sourceChoices(ids: string[], key: 'sources' | 'external_sources' = 'sources') {
    const selected = value[key] ?? (key === 'sources' ? localSources : externalDefaults);
    const available = capabilities[key];
    const visible = ids.filter((id) => available.includes(id) || saved?.[key]?.includes(id));
    if (!visible.length) return null;
    return (
      <div className="workspace-check-grid">
        {visible.map((id) => {
          const checked = selected.includes(id);
          const allowed = available.includes(id);
          const name = recommendationSourceName(t, id);
          return (
            <label className="workspace-check" key={id}>
              <input
                type="checkbox"
                checked={checked}
                disabled={!allowed && !checked}
                onChange={(event) => {
                  const next = event.target.checked
                    ? [...selected, id]
                    : selected.filter((item) => item !== id);
                  onChange({
                    ...value,
                    [key]: next,
                    ...(key === 'sources'
                      ? { use_lastfm: next.some((source) => source.startsWith('lastfm_')) }
                      : {}),
                  });
                }}
              />
              {allowed ? name : t('recommendations.preferences.unavailable', { name })}
            </label>
          );
        })}
      </div>
    );
  }
  const local = sourceChoices(localSources);
  const online = sourceChoices(['apple_music_charts', 'listenbrainz_artists']);
  const onlineHint = [
    capabilities.sources.includes('apple_music_charts') &&
      t('recommendations.preferences.appleHint'),
    capabilities.sources.includes('listenbrainz_artists') &&
      t('recommendations.preferences.listenbrainzHint'),
  ]
    .filter(Boolean)
    .join(' ');
  const lastfm = sourceChoices(lastfmSources);
  const showTags =
    capabilities.sources.includes('lastfm_tags') ||
    capabilities.external_sources.includes('lastfm_tags') ||
    !!saved?.lastfm_tags?.length;
  return (
    <form
      className="recommendation-preferences"
      aria-label={t('recommendations.preferences.summary')}
      onSubmit={(event) => {
        event.preventDefault();
        onSave();
      }}
    >
      <p className="muted">{t('recommendations.preferences.intro')}</p>
      {Array.isArray(value.sources) ? (
        <>
          <ModelConnectionChoice
            items={connections}
            value={value.connection_id || 'local'}
            onChange={(id) =>
              onChange({
                ...value,
                connection_id: id,
                use_ai: id !== 'local',
                ...(id === 'local' ? { external_use_ai: false } : {}),
              })
            }
            label={t('recommendations.preferences.connection')}
            disabled={busy || connectionsBusy}
            onManage={onConnections}
          />
          {local && (
            <fieldset className="recommendation-source-group">
              <legend>
                <HelpLabel text={t('recommendations.preferences.help')}>
                  {t('recommendations.preferences.sourcesLegend')}
                </HelpLabel>
              </legend>
              <p className="muted">{t('recommendations.preferences.sourcesHint')}</p>
              {local}
            </fieldset>
          )}
          <fieldset className="recommendation-source-group">
            <legend>{t('recommendations.preferences.dailyLegend')}</legend>
            <div className="recommendation-settings-grid">
              <label className="workspace-check">
                <input
                  type="checkbox"
                  checked={!!value.daily_enabled}
                  onChange={(event) => onChange({ ...value, daily_enabled: event.target.checked })}
                />
                {t('recommendations.preferences.dailyCheck')}
              </label>
              <label>
                {t('recommendations.preferences.timeLabel')}
                <input
                  aria-label={t('recommendations.preferences.timeAria')}
                  type="time"
                  value={value.daily_time || '00:00'}
                  onChange={(event) => onChange({ ...value, daily_time: event.target.value })}
                />
              </label>
            </div>
            <p className="muted">{t('recommendations.preferences.timeHint')}</p>
          </fieldset>
          {online && (
            <fieldset className="recommendation-source-group">
              <legend>{t('recommendations.preferences.onlineLegend')}</legend>
              {onlineHint && <p className="muted">{onlineHint}</p>}
              {online}
            </fieldset>
          )}
          {(lastfm || showTags) && (
            <fieldset className="recommendation-source-group">
              <legend>{t('recommendations.preferences.lastfmLegend')}</legend>
              {lastfm}
              {lastfm && <p className="muted">{t('recommendations.preferences.lastfmHint')}</p>}
              {showTags && (
                <label>
                  {t('recommendations.preferences.tagsLabel')}
                  <input
                    aria-label={t('recommendations.preferences.tagsAria')}
                    maxLength={200}
                    value={tagsInput}
                    onChange={(event) => {
                      setTagsInput(event.target.value);
                      onChange({
                        ...value,
                        lastfm_tags: event.target.value
                          .split(/[,，]/)
                          .map((tag) => tag.trim())
                          .filter(Boolean)
                          .slice(0, 3),
                      });
                    }}
                  />
                </label>
              )}
            </fieldset>
          )}
          <fieldset className="recommendation-source-group">
            <legend>{t('recommendations.preferences.externalLegend')}</legend>
            <label className="workspace-check">
              <input
                type="checkbox"
                checked={!!value.external_enabled}
                onChange={(event) => onChange({ ...value, external_enabled: event.target.checked })}
              />
              {t('recommendations.preferences.externalEnable')}
            </label>
            <p className="muted">{t('recommendations.preferences.externalHint')}</p>
            {value.external_enabled && (
              <>
                {!capabilities.external_sources.length && (
                  <p className="muted">{t('recommendations.preferences.externalUnavailable')}</p>
                )}
                {sourceChoices(['apple_music_charts', ...externalLastfm], 'external_sources')}
                <div className="recommendation-settings-grid">
                  <label>
                    {t('recommendations.preferences.refreshLabel')}
                    <select
                      aria-label={t('recommendations.preferences.refreshAria')}
                      value={value.external_refresh_days ?? 7}
                      onChange={(event) =>
                        onChange({ ...value, external_refresh_days: Number(event.target.value) })
                      }
                    >
                      {[
                        [0, t('recommendations.preferences.manual')],
                        [1, t('recommendations.preferences.daily')],
                        [3, t('recommendations.preferences.every3')],
                        [7, t('recommendations.preferences.every7')],
                        [14, t('recommendations.preferences.every14')],
                        [30, t('recommendations.preferences.every30')],
                      ].map(([days, label]) => (
                        <option value={days} key={days}>
                          {label}
                        </option>
                      ))}
                    </select>
                  </label>
                  <label className="workspace-check">
                    <input
                      type="checkbox"
                      checked={!!value.external_use_ai}
                      disabled={(value.connection_id || 'local') === 'local'}
                      onChange={(event) =>
                        onChange({ ...value, external_use_ai: event.target.checked })
                      }
                    />
                    {t('recommendations.preferences.useAi')}
                  </label>
                </div>
                <p className="muted">
                  {value.external_use_ai
                    ? t('recommendations.preferences.useAiHintOn')
                    : t('recommendations.preferences.useAiHintOff')}{' '}
                  {t('recommendations.preferences.autoHint')}
                </p>
              </>
            )}
          </fieldset>
        </>
      ) : (
        <p className="workspace-notice">{t('recommendations.preferences.legacy')}</p>
      )}
      <div className="recommendation-settings-grid">
        <label>
          {t('recommendations.preferences.count')}
          <input
            aria-label={t('recommendations.preferences.countAria')}
            type="number"
            required
            min={1}
            max={50}
            value={value.count}
            onChange={(event) => onChange({ ...value, count: Number(event.target.value) })}
          />
        </label>
        <div className="workspace-actions">
          <button
            disabled={busy || JSON.stringify(value) === JSON.stringify(saved)}
            className="primary"
          >
            <ActionLabel
              active={busy}
              label={t('recommendations.preferences.save')}
              alternate={t('recommendations.preferences.saving')}
            />
          </button>
        </div>
      </div>
    </form>
  );
}
export function RecommendationSources({
  items,
  warnings,
  degraded,
}: {
  items?: SourceStatus[];
  warnings?: RecommendationWarning[];
  degraded?: boolean;
}) {
  const { t } = useTranslation();
  if (!items?.length && !warnings?.length && !degraded) return null;
  const proRequired =
    items?.some((item) => item.error_code === 'lastfm_error_33') ||
    warnings?.some((warning) => warning.code === 'lastfm_error_33');
  return (
    <details className="recommendation-provenance">
      <summary>
        {degraded
          ? t('recommendations.provenance.degradedSummary')
          : t('recommendations.provenance.summary')}
      </summary>
      {proRequired ? (
        <p className="muted">{t('providerDiagnostics.reasonLastfmError33')}</p>
      ) : (
        degraded && <p className="muted">{t('recommendations.provenance.degradedNote')}</p>
      )}
      <ul>
        {items?.map((item) => (
          <li key={item.id}>
            <strong>{recommendationSourceName(t, item.id)}</strong>
            <span>
              {item.error_code === 'lastfm_error_33'
                ? t('recommendations.states.proRequired')
                : t(`recommendations.states.${item.status}`, { defaultValue: item.status })}
              {item.matched > 0
                ? t('recommendations.provenance.matched', { count: item.matched })
                : ''}
              {item.candidate_count != null
                ? t('recommendations.provenance.candidates', { count: item.candidate_count })
                : ''}
              {item.unmatched != null && item.unmatched > 0
                ? t('recommendations.provenance.unmatched', { count: item.unmatched })
                : ''}
              {item.cached ? t('recommendations.provenance.cached') : ''}
            </span>
          </li>
        ))}
      </ul>
      {warnings
        ?.filter((warning) => warning.code !== 'lastfm_error_33')
        .map((warning, index) => (
          <p className="muted" key={index}>
            {t('recommendations.provenance.warning', {
              source: recommendationSourceName(t, warning.source, warning.region),
              message: t(`recommendations.warnings.${recommendationWarningKey(warning.code)}`),
            })}
          </p>
        ))}
    </details>
  );
}
export function recommendationWarningKey(code: string) {
  if (code === 'provider_disabled') return 'providerDisabled';
  if (code === 'musicbrainz_disabled') return 'musicbrainzDisabled';
  if (code === 'musicbrainz_no_match') return 'artistUnknown';
  if (code === 'listenbrainz_empty_seed') return 'noArtist';
  if (code === 'source_call_budget_exhausted') return 'sourceBudget';
  if (code.includes('budget')) return 'budget';
  if (code.includes('disabled') || code.includes('not_configured')) return 'disabled';
  if (code.includes('no_match') || code.includes('empty')) return 'noMatch';
  if (code.includes('rate') || code.includes('429')) return 'rate';
  if (code.includes('connection') || code.includes('model') || code.startsWith('ai_'))
    return 'model';
  return 'other';
}
