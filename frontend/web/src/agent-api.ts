export interface ReaderPosition {
  spine_index: number;
  block_index: number;
  char_offset: number;
}
export type ReaderMode = 'safe' | 'full';
export interface ReaderScope {
  card?: boolean;
  book_id: string;
  sha256: string;
  revision: string;
  mode: ReaderMode;
  end: ReaderPosition;
  start?: ReaderPosition;
  subject?: string;
}
export interface ReaderQuote {
  start: ReaderPosition;
  end: ReaderPosition;
  chapter: string;
  text: string;
}
export interface ReaderChat {
  book_id: string;
  open?: boolean;
  edition?: { sha256: string; revision: string };
  spine: number;
  visibleEnd?: ReaderPosition;
  currentEnd: () => ReaderPosition | undefined;
  chapterNumber: (spine: number) => number;
  jump: (point: ReaderPosition) => void;
  pinned: boolean;
  togglePin: () => void;
  quote?: ReaderQuote;
  clearQuote: () => void;
  close: () => void;
}
export interface DraftReviewScope {
  draftIds?: string[];
  title?: string;
  summary?: string;
  traceId?: string;
}
export type OpenDrafts = (scope?: DraftReviewScope) => void;
export interface AssistantContext {
  kind: 'track' | 'album' | 'playlist' | 'book';
  title: string;
  by?: string;
  id?: string;
  ebookId?: string;
  chapterTitles?: Record<number, string>;
  notes?: { id: string; text: string }[];
}
export interface AgentPage<T> {
  items: T[];
  total: number;
  limit: number;
  offset: number;
}
export interface Evidence {
  source: string;
  summary: string;
  url?: string;
}
export interface AgentDraft {
  can_apply: boolean;
  id: string;
  kind:
    | 'playlist'
    | 'metadata'
    | 'intake'
    | 'lyrics'
    | 'lyrics_batch'
    | 'lyrics_revision'
    | 'book_transcript_review'
    | 'podcast_transcript_review'
    | 'cover'
    | 'album_metadata'
    | 'metadata_batch'
    | 'book_curation'
    | 'book_curation_batch'
    | 'book_rule';
  title: string;
  payload: Record<string, unknown>;
  evidence: Evidence[];
  before?: Record<string, unknown>;
  status: 'pending' | 'approved' | 'applied' | 'rejected' | 'reverted';
  version: number;
  approved_version: number | null;
  preview_digest?: string;
  created_at: string;
  updated_at: string;
  result: Record<string, unknown> | null;
  trace_id?: string;
  revertible?: boolean;
  reverted_at?: string | null;
}
export interface BookCurationJob {
  job_id: string | null;
  library_id?: string;
  mode?: 'scan' | 'selection';
  status: 'skipped_clean' | 'running' | 'completed' | 'failed';
  candidate_count: number;
  draft_ids: string[];
  summary: string;
  error_code?: string | null;
  tool_calls?: number;
  trace_id?: string | null;
}
export interface BookCurationRun {
  draft: AgentDraft | null;
  summary: string;
  tool_calls: number;
  trace_id: string;
}
export interface AgentTask {
  id: string;
  status: string;
  stage: string;
  checkpoint: number | Record<string, unknown>;
  counts: Record<string, number>;
  parameters: Record<string, unknown>;
  error_code: string | null;
  created_at: string;
  updated_at: string;
  trace_id?: string;
  version: number;
  result_total?: number;
  results?: InspectionResult[];
  issue_groups?: { code: string; count: number }[];
  analyses?: InspectionResult[];
}
export interface InspectionResult {
  track_id?: string;
  title?: string;
  album_id?: string | null;
  album?: string | null;
  artists?: string[];
  issues?: string[];
  findings?: { code: string; summary: string; severity: string }[];
  metadata_version?: number;
  error_code?: string;
  analysis?: string;
  ai_skipped?: boolean;
  draft_ids?: string[];
}
export interface AgentSchedule {
  id: string;
  name: string;
  enabled: boolean;
  interval_hours: number;
  timezone: string;
  parameters: Record<string, unknown>;
  next_run_at: string | null;
  version: number;
}
export interface AgentNotification {
  id: string;
  event_id: string;
  event_type: string;
  title: string;
  summary: string;
  severity: string;
  task_id: string | null;
  draft_id: string | null;
  draft_status?: 'pending' | 'approved' | 'applied' | 'rejected' | 'reverted' | null;
  draft_version?: number | null;
  draft_kind?: AgentDraft['kind'] | null;
  draft_revertible?: boolean;
  trace_id: string | null;
  created_at: string;
  read_at: string | null;
  version: number;
  detail_route: string | null;
  actions: NotificationAction[];
}
export interface NotificationAction {
  id: string;
  target:
    | 'sharing'
    | 'draft'
    | 'task'
    | 'metadata-center'
    | 'metadata-review'
    | 'lyric-scan'
    | 'diagnostics';
  label: string;
  params?: Record<string, string>;
  count?: number;
}
export interface NotificationPage extends AgentPage<AgentNotification> {
  next_cursor: string | null;
  unread_count: number;
  high_watermark: number;
}
export interface AiAccess {
  enabled: boolean;
  daily_limit: number | null;
  used_today: number;
  timezone: string;
  remaining: number | null;
  background_allowed: boolean;
  search_available: boolean;
  search_enabled: boolean;
}
export interface AgentConnection {
  id: string;
  name: string;
  model: string;
  enabled: boolean;
  background_allowed: boolean;
}
export interface ManagedConnection extends AgentConnection {
  read_only?: false;
  protocol?: string;
  provider?: string;
  reasoning_effort?: string;
  max_output_tokens?: number;
  native_search?: boolean;
  direct_connection: boolean;
  stream_output?: boolean;
  base_url: string;
  timeout: number;
  shared: boolean;
  daily_call_budget: number;
  daily_calls_used: number;
  daily_calls_remaining: number;
  has_api_key: boolean;
  version: number;
  capabilities: Record<string, unknown> | null;
  created_at: string;
}
export type ArchiveHit = { snippet: string } & (
  | {
      kind: 'podcast';
      podcast_id: string;
      podcast_title: string;
      episode_id: string;
      episode_title: string;
      start_sec?: number;
      speaker?: string;
    }
  | {
      kind: 'lyrics';
      track_id: string;
      title: string;
      artist: string;
      album_id: string;
      start_ms?: number;
    }
  | ({ book_id: string; book_title: string } & (
      | (({ kind: 'audiobook' } | { kind: 'note'; format: 'audiobook' }) & {
          chapter_index: number;
          chapter_title?: string;
          start_sec: number;
        })
      | ({ kind: 'ebook' | 'note' } & (
          ({ format: 'ebook' } & ReaderPosition) | { format: 'pdf'; page: number }
        ))
    ))
);

export interface ConversationMessage {
  archive_hits?: ArchiveHit[];
  reader?: ReaderScope;
  passages?: ReaderPosition[];
  card?: Partial<
    Record<'identity' | 'relationships' | 'events', { text: string; source: number }[]>
  >;
  partial?: boolean;
  sources?: {
    id: string;
    title: string;
    url: string;
    retrieved_at?: string;
    published_at?: string;
  }[];
  id: string;
  role: 'user' | 'assistant';
  content: string;
  created_at: string;
  run_id?: string;
}
export interface AgentStep {
  id: string;
  kind: 'model' | 'tool' | 'retry' | 'draft' | 'thought';
  status: 'running' | 'done' | 'error';
  round?: number;
  max_rounds?: number;
  tool_name?: string;
  summary?: string;
  count?: number;
  draft_id?: string;
  error_code?: string;
  elapsed_ms?: number;
  started_at: string;
}
export interface AgentRun {
  steps?: AgentStep[];
  created_at?: string;
  updated_at?: string;
  stage?: string | null;
  id: string;
  status: string;
  connection_id: string | null;
  error_code: string | null;
  tool_calls: unknown[];
  draft_ids: string[];
  trace_id?: string;
}
export interface ReaderAskResponse {
  connection_id: string;
  content: string;
  passages?: ReaderPosition[];
  card?: ConversationMessage['card'];
}
export type ModelRole = 'chat' | 'deep' | 'vision';
export type ModelRoles = Record<ModelRole, string | null> & { version: number };
export interface Conversation {
  model_role?: ModelRole | 'auto' | null;
  scope?: 'assistant' | 'book';
  book_id?: string | null;
  context_summary?: { summary: string; updated_at: string } | null;
  id: string;
  title: string;
  created_at: string;
  updated_at?: string;
  connection_id?: string | null;
  messages?: ConversationMessage[];
  runs?: AgentRun[];
}
export type NotificationKind = 'zhi' | 'webhook' | 'telegram';
export interface NotificationTarget {
  id: string;
  kind: NotificationKind;
  name: string;
  summary: string;
  proxy_mode: 'inherit' | 'direct';
  verified: boolean;
  enabled: boolean;
  version: number;
  created_at: string;
}
export interface Delivery {
  id: string;
  event_id: string;
  target_id: string;
  target_name: string;
  target_kind: NotificationKind;
  status: string;
  attempt: number;
  next_attempt_at: string | null;
  error_code: string | null;
  message_id: string | null;
  trace_id?: string;
}
export interface NotificationPreferences {
  outbound_enabled?: boolean;
  telegram_enabled?: boolean;
  event_types: string[];
  min_severity: string;
  quiet_start: string | null;
  quiet_end: string | null;
  timezone: string;
}
export interface ToolCredential {
  id: string;
  name: string;
  scopes: string[];
  created_at: string;
  expires_at: string;
  revoked_at: string | null;
  token?: string;
}
export interface OAuthGrant {
  id: string;
  client_id: string;
  client_name: string;
  registration_source: 'dynamic' | 'manual';
  scopes: string[];
  created_at: string;
  last_used_at: string | null;
  access_expires_at: string | null;
  revoked_at: string | null;
}
export interface OAuthClient {
  client_id: string;
  client_secret?: string;
  name: string;
  redirect_uris: string[];
  token_endpoint_auth_method: 'none' | 'client_secret_post' | 'client_secret_basic';
  created_at: string;
  last_used_at: string | null;
}
export interface OAuthAuthorizeContext {
  client: {
    client_id: string;
    name: string;
    registration_source: 'dynamic' | 'manual';
  };
  redirect_uri: string;
  redirect_host: string;
  state: string | null;
  resource: string | null;
  requested_scopes: string[];
  allowed_scopes: string[];
  default_scopes: string[];
  user: {
    id: string;
    username: string;
    profile: string;
  };
}

export interface BookRules {
  series_aliases?: Record<string, string>;
  noise_words?: string[];
}
export interface SeriesValues {
  series_name: string | null;
  series_index: number | null;
}
export interface BookRuleChange {
  book_id: string;
  title: string;
  before: SeriesValues;
  after: SeriesValues & { series_origin: 'rule' | 'scan' };
}
export interface BookRulePreviewResponse {
  scope: 'series_only';
  excludes: string[];
  valid: boolean;
  rules: BookRules;
  changes: BookRuleChange[];
  skipped: { locked_protected: number; sidecar_protected: number };
  preview_digest: string;
}
export interface BookRuleState {
  rules: BookRules;
  version: number;
  updated_at: number;
}
export interface BookRuleSaveResponse extends BookRuleState {
  applied_count: number;
  skipped: BookRulePreviewResponse['skipped'];
}
export type GenerateBookRuleResponse =
  { status: 'skipped_clean' } | { status: 'pending'; draft: AgentDraft };
