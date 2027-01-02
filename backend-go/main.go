package main

import (
	"context"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/sync/singleflight"
)

//go:embed schema.sql
var schema string

//go:embed rss_schema.sql
var rssSchema string

//go:embed books.sql
var booksSchema string

//go:embed music_schema.sql
var musicSchema string

//go:embed drive.sql
var driveSchema string

//go:embed book_embeddings.sql
var bookEmbeddingSchema string

//go:embed podcast_embeddings.sql
var podcastEmbeddingSchema string

//go:embed worker_ebook.sql
var ebookWorkerSchema string

//go:embed archive_search.sql
var archiveSearchSchema string

var applicationSchema = schema + serverSettingsSchema + rssSchema + booksSchema + musicSchema +
	agentSchema + agentMCPSchema + agentOAuthSchema + agentModelSchema + agentDraftSchema + agentRunSchema +
	agentNotificationSchema + agentTaskSchema + agentDeliverySchema + agentResearchSchema + agentMemorySchema +
	pluginSchema + pluginPacingSchema + pluginLyricsSchema + driveSchema + providerSchema + providerTaskSchema +
	providerReleaseSchema + agentReviewSchema + agentCoverDraftSchema + lastfmSchema + diagnosticSchema + lyricScanSchema +
	mainParitySchema + readerSchema + sqliteMusicExtrasSchema + performanceSchema + bookEmbeddingSchema + podcastEmbeddingSchema + ebookWorkerSchema + archiveSearchSchema

type server struct {
	baseCtx             context.Context
	bgWG                sync.WaitGroup
	workerQueue         workerQueueSignal
	modelMirror         modelMirror
	ebookDone           workerQueueSignal
	ebookTTSCacheLimit  int64
	ebookQueuedTTL      time.Duration
	ebookFailureWindow  time.Duration
	ebookTTSMu          sync.Mutex
	ebookPrefetchMu     sync.Mutex
	ebookPrefetchActive map[string]struct{}
	driveTransport      http.RoundTripper
	outbound            outboundTransport
	db                  *pgxpool.Pool
	qr                  qrLogins
	pluginQR            pluginQRLogins
	media               *os.Root
	dataDir             string
	secureCookie        bool
	dummyHash           string
	podcastHTTP         *http.Client
	podcastRoutes       podcastTransport
	artworkJobs         chan string
	artworkDownloads    singleflight.Group
	providerWake        workerQueueSignal
	providerTransport   http.RoundTripper
	providerPreviews    providerPreviewCache
	agentTransport      http.RoundTripper
	diagnostics         *diagnosticState
	transcoding         *transcodeCache
	catalogCache        *catalogCache
	split               splitLimiter
}

type object map[string]any

func environment(name, fallback string) string {
	if value := os.Getenv(name); value != "" {
		return value
	}
	return fallback
}

const defaultAppVersion = "0.14.3"

func appVersion() string {
	return environment("WILDSTRING_APP_VERSION", defaultAppVersion)
}

// The HTTP server starts only after all application migrations succeed.
var schemaVersion = schemaMigrations[len(schemaMigrations)-1].version

func buildInfo() object {
	dirty, _ := strconv.ParseBool(os.Getenv("WILDSTRING_DIRTY"))
	build := object{"build_number": nil, "commit_sha": nil, "commit_time": nil, "dirty": dirty}
	if n, err := strconv.Atoi(os.Getenv("WILDSTRING_BUILD_NUMBER")); err == nil && n > 0 {
		build["build_number"] = n
	}
	if sha := os.Getenv("WILDSTRING_COMMIT_SHA"); len(sha) == 40 {
		if _, err := hex.DecodeString(sha); err == nil {
			build["commit_sha"] = strings.ToLower(sha)
		}
	}
	if stamp, err := time.Parse(time.RFC3339, os.Getenv("WILDSTRING_COMMIT_TIME")); err == nil {
		build["commit_time"] = stamp.UTC().Format(time.RFC3339)
	}
	return build
}

func runHealthcheck(args []string) error {
	target := "http://127.0.0.1:8000/health/ready"
	for i := 0; i < len(args); i++ {
		if args[i] == "--url" && i+1 < len(args) {
			target = args[i+1]
			i++
		} else if strings.HasPrefix(args[i], "--url=") {
			target = strings.TrimPrefix(args[i], "--url=")
		} else {
			return fmt.Errorf("unknown healthcheck argument: %s", args[i])
		}
	}
	client := &http.Client{Timeout: 5 * time.Second}
	resp, err := client.Get(target)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("healthcheck returned status %d", resp.StatusCode)
	}
	return nil
}

func resolveListenAddr() string {
	if addr := os.Getenv("WILDSTRING_GO_ADDR"); addr != "" {
		return addr
	}
	host := os.Getenv("WILDSTRING_HOST")
	port := os.Getenv("WILDSTRING_PORT")
	if host != "" || port != "" {
		if host == "" {
			host = "127.0.0.1"
		}
		if port == "" {
			port = "8000"
		}
		return host + ":" + port
	}
	return "127.0.0.1:18791"
}

func goMediaDir(dataDir string) string {
	return environment("WILDSTRING_GO_MEDIA_DIR", filepath.Join(dataDir, "media"))
}

func run() error {
	if filepath.Base(os.Args[0]) == "ws" {
		return runWS(os.Args[1:], os.Stdout, os.Stderr)
	}
	if len(os.Args) > 1 && os.Args[1] == "ws" {
		return runWS(os.Args[2:], os.Stdout, os.Stderr)
	}
	if len(os.Args) == 2 && os.Args[1] == "mcp-stdio" {
		return mcpStdio(os.Stdin, os.Stdout)
	}
	if len(os.Args) >= 2 && os.Args[1] == "healthcheck" {
		return runHealthcheck(os.Args[2:])
	}
	dataDir := os.Getenv("WILDSTRING_DATA_DIR")
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	mediaDir := goMediaDir(dataDir)
	var migration *sqliteImportOptions
	if len(os.Args) >= 2 && os.Args[1] == "import-sqlite" {
		opts, err := parseSQLiteArgs(mediaDir, os.Args[2:])
		if err != nil {
			return err
		}
		if opts.dryRun {
			_, err = importSQLite(ctx, nil, opts)
			return err
		}
		migration = &opts
	}
	if dataDir != "" {
		tmpDir := filepath.Join(dataDir, "tmp")
		if err := os.MkdirAll(tmpDir, 0700); err == nil {
			_ = os.Setenv("TMPDIR", tmpDir)
		}
	}
	dsn := os.Getenv("WILDSTRING_POSTGRES_DSN")
	if dsn == "" && os.Getenv("PGHOST") == "" {
		return errors.New("configure PostgreSQL with WILDSTRING_POSTGRES_DSN or PGHOST")
	}
	poolCfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		return errors.New("invalid PostgreSQL connection configuration")
	}
	poolCfg.MaxConns = 16
	poolCfg.MinConns = 4
	if raw := os.Getenv("WILDSTRING_PG_MAX_CONNS"); raw != "" {
		if n, parseErr := strconv.Atoi(raw); parseErr == nil && n > 0 && n <= 200 {
			poolCfg.MaxConns = int32(n)
		}
	}
	poolCfg.MinConns = min(poolCfg.MinConns, poolCfg.MaxConns)
	if raw := os.Getenv("WILDSTRING_PG_MIN_CONNS"); raw != "" {
		if n, parseErr := strconv.ParseInt(raw, 10, 32); parseErr == nil && n >= 0 && n <= int64(poolCfg.MaxConns) {
			poolCfg.MinConns = int32(n)
		}
	}
	poolCfg.MaxConnIdleTime = 5 * time.Minute
	poolCfg.MaxConnLifetime = 30 * time.Minute
	if serverTimingEnabled() {
		poolCfg.ConnConfig.Tracer = timingQueryTracer{}
	}
	db, err := pgxpool.NewWithConfig(ctx, poolCfg)
	if err != nil {
		return errors.New("invalid PostgreSQL connection configuration")
	}
	defer db.Close()
	setup, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	if _, err := db.Exec(setup, applicationSchema); err != nil {
		return fmt.Errorf("initialize PostgreSQL: %w", err)
	}
	if err := runMigrations(setup, db); err != nil {
		return fmt.Errorf("run schema migrations: %w", err)
	}
	if len(os.Args) == 2 && os.Args[1] == "seed-preview" {
		return seedPreview(setup, db, mediaDir)
	}
	if len(os.Args) == 4 && os.Args[1] == "import-music" {
		return importMusic(ctx, db, mediaDir, os.Args[2], os.Args[3])
	}
	if migration != nil {
		_, err := importSQLite(ctx, db, *migration)
		return err
	}
	if len(os.Args) != 1 {
		return errors.New("usage: wildstring-go [ws COMMAND | mcp-stdio | healthcheck --url URL | seed-preview | import-music LIBRARY SOURCE | import-sqlite --sqlite PATH --data-dir DIR]")
	}
	if err := os.MkdirAll(mediaDir, 0700); err != nil {
		return err
	}
	media, err := os.OpenRoot(mediaDir)
	if err != nil {
		return err
	}
	defer media.Close()
	webDir := environment("WILDSTRING_WEB_DIR", "../frontend/web/dist")
	if _, err := os.Stat(webDir + "/index.html"); err != nil {
		return fmt.Errorf("locate built Web client: %w", err)
	}
	s := &server{db: db, media: media, dataDir: dataDir, catalogCache: newCatalogCache()}
	if raw := os.Getenv("WILDSTRING_EBOOK_TTS_CACHE_MAX_MB"); raw != "" {
		if mb, parseErr := strconv.ParseInt(raw, 10, 64); parseErr == nil && mb > 0 && mb <= 1<<20 {
			s.ebookTTSCacheLimit = mb << 20
		}
	}
	defer closeWasmResources()
	stopBackground := s.startBackground()
	defer stopBackground()
	s.initOutboundHTTP(setup)
	switch strings.ToLower(os.Getenv("WILDSTRING_COOKIE_SECURE")) {
	case "1", "true", "t", "yes", "y", "on":
		s.secureCookie = true
	case "", "0", "false", "f", "no", "n", "off":
	default:
		return errors.New("invalid WILDSTRING_COOKIE_SECURE")
	}
	if err := s.recoverBookMigrations(setup); err != nil {
		return fmt.Errorf("recover bookshelf migrations: %w", err)
	}
	if err := s.recoverMusicMigrations(setup); err != nil {
		return fmt.Errorf("recover music library migrations: %w", err)
	}
	if err := s.startDiagnostics(setup); err != nil {
		return fmt.Errorf("initialize diagnostics: %w", err)
	}
	if err := s.recoverAgentRuns(setup); err != nil {
		return fmt.Errorf("recover assistant runs: %w", err)
	}
	if err := s.recoverAgentTasks(setup); err != nil {
		return fmt.Errorf("recover assistant tasks: %w", err)
	}
	if err := s.recoverAgentDeliveries(setup); err != nil {
		return fmt.Errorf("recover assistant deliveries: %w", err)
	}
	if err := s.recoverAgentBookJobs(setup); err != nil {
		return fmt.Errorf("recover bookshelf curation: %w", err)
	}
	s.transcoding = newTranscodeCache(s.baseCtx, db, filepath.Join(mediaDir, "cache", "transcoding"))
	s.dummyHash, err = hashPassword("wildstring-unused-dummy-password")
	if err != nil {
		return err
	}
	if password := os.Getenv("WILDSTRING_ADMIN_PASSWORD"); password != "" {
		if err := bootstrapOwner(setup, db, password); err != nil {
			return err
		}
	}
	httpServer := &http.Server{
		Addr:    resolveListenAddr(),
		Handler: s.handler(webDir), ReadHeaderTimeout: 5 * time.Second, IdleTimeout: 75 * time.Second,
	}
	listener, err := net.Listen("tcp", httpServer.Addr)
	if err != nil {
		return err
	}
	s.spawn(s.backfillMediaSizes)
	s.spawn(s.verifyModelMirror)
	s.spawn(s.backfillArchiveSearch)
	s.spawn(s.runPodcastJobs)
	s.artworkJobs = make(chan string, 64)
	s.spawn(s.runPodcastArtwork)
	s.spawn(s.runPodcastRefresh)
	s.spawn(s.processPodcastCleanup)
	s.spawn(s.runPodcastBackfill)
	s.spawn(s.runPluginLyricJobs)
	s.spawn(s.runMusicJobs)
	s.spawn(s.runMusicLoudness)
	s.spawn(s.runMusicWatches)
	s.spawn(s.runScheduledRecommendations)
	s.spawn(s.runCoverCleanup)
	s.bgWG.Go(s.transcoding.housekeep)
	s.spawn(s.runBookWatches)
	s.spawn(s.runProviders)
	s.spawn(s.runLyricScans)
	s.spawn(s.runAgentScheduler)
	s.spawn(s.runAgentDeliveries)
	s.spawn(s.runAssistantRetention)
	log.Printf("WildString Go server listening on %s", listener.Addr())
	return serveHTTP(ctx, httpServer, listener)
}

// Request cancellation must not interrupt accepted work. Stop producers first,
// then cancel and join the workers before closing the media root or database.
func (s *server) startBackground() func() {
	ctx, cancel := context.WithCancel(context.Background())
	s.baseCtx = ctx
	return func() {
		cancel()
		s.bgWG.Wait()
	}
}

func (s *server) spawn(fn func(context.Context)) {
	s.bgWG.Go(func() { fn(s.baseCtx) })
}

func serveHTTP(ctx context.Context, srv *http.Server, listener net.Listener) error {
	done := make(chan error, 1)
	go func() { done <- srv.Serve(listener) }()
	select {
	case err := <-done:
		return err
	case <-ctx.Done():
		shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := srv.Shutdown(shutdown); err != nil {
			_ = srv.Close()
			return err
		}
		if err := <-done; !errors.Is(err, http.ErrServerClosed) {
			return err
		}
		return nil
	}
}

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

type actorHandler func(http.ResponseWriter, *http.Request, user) error

func (s *server) mediaUpload(handler actorHandler) http.HandlerFunc {
	return s.agentOrSession("media:upload", handler)
}

// Explicitly scoped routes also accept credentials. An invalid bearer never
// falls back to a browser session.
func (s *server) agentOrSession(scope string, handler actorHandler) http.HandlerFunc {
	session := s.protected(handler)
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") == "" {
			session(w, r)
			return
		}
		w.Header().Set("Cache-Control", "private, no-store")
		u, err := s.agentIdentity(r)
		if err == nil {
			err = s.agentRequireScope(r, u, scope)
		}
		if err == nil && selectedLibrary(r) == "all" {
			err = failure(422, "invalid_library_id")
		}
		if err == nil {
			err = handler(w, r, u)
		}
		if err != nil {
			writeError(w, err)
			return
		}
		if r.Method == http.MethodPost && isCatalogMutationPath(r.URL.Path) {
			s.invalidateCatalogCache()
		}
	}
}

func (s *server) protected(handler actorHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "private, no-store")
		u, err := s.session(r)
		if err != nil {
			writeError(w, err)
			return
		}
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			if err := requireClient(r); err != nil {
				writeError(w, err)
				return
			}
		}
		if selectedLibrary(r) == "all" {
			writeError(w, failure(422, "invalid_library_id"))
			return
		}
		if err := handler(w, r, u); err != nil {
			writeError(w, err)
			return
		}
		if r.Method != http.MethodGet && r.Method != http.MethodHead && isCatalogMutationPath(r.URL.Path) {
			s.invalidateCatalogCache()
		}
	}
}

func (s *server) handler(webDir string) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, 200, object{"status": "ok", "version": appVersion()})
	})
	mux.HandleFunc("GET /health/ready", func(w http.ResponseWriter, r *http.Request) {
		checks := object{}
		dataDir := s.dataDir
		if dataDir == "" && s.media != nil {
			dataDir = s.media.Name()
		}
		if dataDir == "" {
			dataDir = os.TempDir()
		}
		if probe, err := os.CreateTemp(dataDir, ".ws-ready-*"); err == nil {
			name := probe.Name()
			_, writeErr := probe.WriteString("wildstring-readiness")
			_ = probe.Close()
			_ = os.Remove(name)
			if writeErr == nil {
				checks["data_directory"] = "ok"
			} else {
				checks["data_directory"] = "unavailable"
			}
		} else {
			checks["data_directory"] = "unavailable"
		}
		if s.media != nil {
			if f, err := s.media.Open("."); err == nil {
				_, _ = f.Readdirnames(1)
				_ = f.Close()
				checks["music_directory"] = "ok"
			} else {
				checks["music_directory"] = "unavailable"
			}
		} else if s.db != nil {
			var hasRoots bool
			if err := s.db.QueryRow(r.Context(), "SELECT EXISTS(SELECT 1 FROM libraries WHERE enabled)").Scan(&hasRoots); err == nil && !hasRoots {
				checks["music_directory"] = "ok"
			} else if err == nil {
				checks["music_directory"] = "ok"
			} else {
				checks["music_directory"] = "unavailable"
			}
		} else {
			checks["music_directory"] = "unavailable"
		}
		if s.db != nil && s.db.Ping(r.Context()) == nil {
			checks["database"] = "ok"
		} else {
			checks["database"] = "unavailable"
		}
		available := checks["data_directory"] == "ok" && checks["music_directory"] == "ok" && checks["database"] == "ok"
		statusText, code := "ok", 200
		if !available {
			statusText, code = "unavailable", 503
		}
		writeJSON(w, code, object{"status": statusText, "checks": checks})
	})
	mux.HandleFunc("GET /api/v1/auth/status", s.authStatus)
	mux.HandleFunc("POST /api/v1/auth/login", loginPost(s.loginRequest))
	mux.HandleFunc("POST /api/v1/auth/qr/start", loginPost(s.startQR))
	mux.HandleFunc("POST /api/v1/auth/qr/poll", loginPost(s.pollQR))
	mux.HandleFunc("POST /api/v1/auth/qr/cancel", loginPost(s.cancelQR))
	mux.HandleFunc("POST /api/v1/auth/qr/inspect", s.protected(s.inspectQR))
	mux.HandleFunc("POST /api/v1/auth/qr/confirm", s.protected(s.confirmQR))
	mux.HandleFunc("GET /api/v1/auth/devices", s.protected(s.loginDevices))
	mux.HandleFunc("DELETE /api/v1/auth/devices/{device}", s.protected(s.revokeLoginDevices))
	mux.HandleFunc("DELETE /api/v1/auth/devices", s.protected(s.revokeLoginDevices))
	mux.HandleFunc("POST /api/v1/auth/logout", s.logout)
	mux.HandleFunc("GET /api/v1/libraries", s.protected(s.libraries))
	mux.HandleFunc("POST /api/v1/libraries", s.protected(s.createLibrary))
	mux.HandleFunc("GET /api/v1/tracks", s.protected(s.tracks))
	mux.HandleFunc("GET /api/v1/tracks/{track}", s.protected(s.track))
	mux.HandleFunc("GET /api/v1/tracks/{track}/stream", s.protected(s.stream))
	mux.HandleFunc("HEAD /api/v1/tracks/{track}/stream", s.protected(s.stream))
	mux.HandleFunc("GET /api/v1/tracks/{track}/playback", s.protected(s.playback))
	mux.HandleFunc("GET /api/v1/tracks/{track}/lyrics", s.protected(s.lyrics))
	mux.HandleFunc("GET /api/v1/tracks/{track}/cover", s.mediaUpload(s.cover))
	mux.HandleFunc("GET /api/v1/covers/{cover}", s.protected(s.cover))
	mux.HandleFunc("GET /api/v1/albums", s.protected(s.albums))
	mux.HandleFunc("GET /api/v1/albums/{album}", s.protected(s.album))
	mux.HandleFunc("GET /api/v1/albums/{album}/tracks", s.protected(s.tracks))
	mux.HandleFunc("GET /api/v1/artists", s.protected(s.artists))
	mux.HandleFunc("GET /api/v1/artists/{artist}", s.protected(s.artist))
	mux.HandleFunc("GET /api/v1/artists/{artist}/tracks", s.protected(s.tracks))
	mux.HandleFunc("GET /api/v1/artists/{artist}/albums", s.protected(s.albums))
	mux.HandleFunc("GET /api/v1/browse-index", s.protected(s.browseIndex))
	s.registerPersonal(mux)
	s.registerMusicUpload(mux)
	s.registerMusicManagement(mux)
	s.registerMusicHistory(mux)
	s.registerMusicGain(mux)
	s.registerMusicEdits(mux)
	s.registerMusicFiles(mux)
	s.registerMusicBatch(mux)
	s.registerMusicTrash(mux)
	s.registerMusicIntake(mux)
	s.registerMusicMigrations(mux)
	s.registerMusicRebind(mux)
	mux.HandleFunc("POST /api/v1/manage/export-sidecars", s.protected(s.exportMusicPortable))
	s.registerTranscoding(mux)
	s.registerAccounts(mux)
	s.registerServerSettings(mux)
	s.registerAvatars(mux)
	mux.HandleFunc("POST /api/v1/auth/password", s.protected(s.changePassword))
	s.registerPodcasts(mux)
	s.registerBooks(mux)
	s.registerModelMirror(mux)
	s.registerSharing(mux)
	s.registerAgent(mux)
	s.registerAgentMCP(mux)
	s.registerAgentOAuth(mux, webDir)
	s.registerAgentModels(mux)
	s.registerAgentDrafts(mux)
	s.registerAgentNotifications(mux)
	s.registerAgentTasks(mux)
	s.registerAgentDeliveries(mux)
	s.registerAgentResearch(mux)
	s.registerAgentMemory(mux)
	s.registerAgentBook(mux)
	s.registerPlugins(mux)
	s.registerPluginLyrics(mux)
	s.registerDrive(mux)
	s.registerDiagnostics(mux)
	s.registerRecommendations(mux)
	mux.HandleFunc("POST /api/v1/ai/catalog-gaps", s.protected(s.catalogGaps))
	s.registerLastfm(mux)
	s.registerProviders(mux)
	s.registerReleaseLocks(mux)
	s.registerAgentReview(mux)
	s.registerAgentCoverDrafts(mux)
	s.registerLyricScans(mux)
	s.registerEditHistory(mux)
	s.registerLyricsAlignment(mux)
	s.registerMainParity(mux)
	mux.HandleFunc("/api/", func(w http.ResponseWriter, _ *http.Request) {
		writeError(w, failure(404, "route_not_found"))
	})
	mux.HandleFunc("GET /books/{book}/read", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-cache")
		http.ServeFile(w, r, webDir+"/index.html")
	})
	web := http.FileServer(http.Dir(webDir))
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/manifest.webmanifest":
			w.Header().Set("Content-Type", "application/manifest+json")
			w.Header().Set("Cache-Control", "no-cache")
		case "/", "/sw.js", "/index.html":
			w.Header().Set("Cache-Control", "no-cache")
		default:
			if strings.HasPrefix(r.URL.Path, "/assets/") {
				w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
			}
		}
		web.ServeHTTP(w, r)
	})
	return compressResponses(withServerTiming(s.diagnosticHandler(s.requestSecurity(mux))))
}

type apiError struct {
	status int
	code   string
}

func (e apiError) Error() string            { return e.code }
func failure(status int, code string) error { return apiError{status, code} }

func writeError(w http.ResponseWriter, err error) {
	var problem apiError
	if errors.As(err, &problem) {
		writeJSON(w, problem.status, object{"detail": problem.code})
		return
	}
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, 404, object{"detail": "not_found"})
		return
	}
	log.Printf("request failed: %v", err)
	writeJSON(w, 500, object{"detail": "internal_error"})
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func readJSON(w http.ResponseWriter, r *http.Request, dst any) error {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20))
	d.DisallowUnknownFields()
	if err := d.Decode(dst); err != nil || d.Decode(new(any)) != io.EOF {
		return failure(422, "invalid_request")
	}
	return nil
}

func requireClient(r *http.Request) error {
	switch r.Header.Get("X-Wildstring-Client") {
	case "web", "android", "ios", "macos":
		if origin := r.Header.Get("Origin"); origin == "" || strings.EqualFold(origin, "http://"+r.Host) ||
			strings.EqualFold(origin, "https://"+r.Host) {
			return nil
		}
		return failure(403, "origin_not_allowed")
	default:
		return failure(403, "client_header_required")
	}
}
