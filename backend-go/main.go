package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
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

var applicationSchema = schema + serverSettingsSchema + rssSchema + booksSchema + musicSchema +
	agentSchema + agentMCPSchema + agentOAuthSchema + agentModelSchema + agentDraftSchema + agentRunSchema +
	agentNotificationSchema + agentTaskSchema + agentDeliverySchema + agentResearchSchema + agentMemorySchema +
	pluginSchema + pluginPacingSchema + pluginLyricsSchema + driveSchema + providerSchema + providerTaskSchema +
	providerReleaseSchema + agentReviewSchema + agentCoverDraftSchema + lastfmSchema + diagnosticSchema + lyricScanSchema +
	mainParitySchema

type server struct {
	db                *pgxpool.Pool
	media             *os.Root
	secureCookie      bool
	dummyHash         string
	podcastHTTP       *http.Client
	providerTransport http.RoundTripper
	diagnostics       *diagnosticState
	transcoding       *transcodeCache
}

type object map[string]any

func environment(name, fallback string) string {
	if value := os.Getenv(name); value != "" {
		return value
	}
	return fallback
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

func run() error {
	if len(os.Args) >= 2 && os.Args[1] == "healthcheck" {
		return runHealthcheck(os.Args[2:])
	}
	dataDir := os.Getenv("WILDSTRING_DATA_DIR")
	if dataDir != "" {
		tmpDir := filepath.Join(dataDir, "tmp")
		if err := os.MkdirAll(tmpDir, 0700); err == nil {
			_ = os.Setenv("TMPDIR", tmpDir)
		}
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	dsn := os.Getenv("WILDSTRING_POSTGRES_DSN")
	if dsn == "" && os.Getenv("PGHOST") == "" {
		return errors.New("configure PostgreSQL with WILDSTRING_POSTGRES_DSN or PGHOST")
	}
	poolCfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		return errors.New("invalid PostgreSQL connection configuration")
	}
	poolCfg.MaxConns = 24
	poolCfg.MinConns = 4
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
	defaultMedia := "media"
	if dataDir != "" {
		defaultMedia = filepath.Join(dataDir, "media")
	}
	mediaDir := environment("WILDSTRING_GO_MEDIA_DIR", defaultMedia)
	if len(os.Args) == 2 && os.Args[1] == "seed-preview" {
		return seedPreview(setup, db, mediaDir)
	}
	if len(os.Args) == 4 && os.Args[1] == "import-music" {
		return importMusic(ctx, db, mediaDir, os.Args[2], os.Args[3])
	}
	if len(os.Args) != 1 {
		return errors.New("usage: wildstring-go [healthcheck --url URL | seed-preview | import-music LIBRARY SOURCE]")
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
	s := &server{db: db, media: media, podcastHTTP: podcastHTTP(), secureCookie: os.Getenv("WILDSTRING_COOKIE_SECURE") == "true"}
	if err := s.recoverBookMigrations(setup); err != nil {
		return fmt.Errorf("recover bookshelf migrations: %w", err)
	}
	if err := s.recoverMusicMigrations(setup); err != nil {
		return fmt.Errorf("recover music library migrations: %w", err)
	}
	if err := s.startDiagnostics(ctx, setup); err != nil {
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
	s.transcoding = newTranscodeCache(ctx, db, filepath.Join(mediaDir, "cache", "transcoding"))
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
	go func() {
		<-ctx.Done()
		shutdown, done := context.WithTimeout(context.Background(), 10*time.Second)
		defer done()
		_ = httpServer.Shutdown(shutdown)
	}()
	var wg sync.WaitGroup
	startWorker := func(fn func(context.Context)) {
		wg.Add(1)
		go func() {
			defer wg.Done()
			fn(ctx)
		}()
	}
	startWorker(s.runPodcastJobs)
	startWorker(s.runPodcastRefresh)
	startWorker(s.processPodcastCleanup)
	startWorker(s.runPodcastBackfill)
	startWorker(s.runPluginLyricJobs)
	startWorker(s.runMusicJobs)
	startWorker(s.runBookWatches)
	startWorker(s.runProviders)
	startWorker(s.runLyricScans)
	startWorker(s.runAgentScheduler)
	startWorker(s.runAgentDeliveries)
	startWorker(s.runAssistantRetention)
	log.Printf("WildString Go server listening on %s", httpServer.Addr)
	if err := httpServer.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		stop()
		wg.Wait()
		return err
	}
	stop()
	wg.Wait()
	return nil
}

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

type actorHandler func(http.ResponseWriter, *http.Request, user) error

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
		if err := handler(w, r, u); err != nil {
			writeError(w, err)
		}
	}
}

func (s *server) handler(webDir string) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, 200, object{"status": "ok"})
	})
	mux.HandleFunc("GET /health/ready", func(w http.ResponseWriter, r *http.Request) {
		if err := s.db.Ping(r.Context()); err != nil {
			writeError(w, failure(503, "database_unavailable"))
			return
		}
		writeJSON(w, 200, object{"status": "ok", "checks": object{"database": "ok"}})
	})
	mux.HandleFunc("GET /api/v1/auth/status", s.authStatus)
	mux.HandleFunc("POST /api/v1/auth/login", s.login)
	mux.HandleFunc("POST /api/v1/auth/logout", s.logout)
	mux.HandleFunc("GET /api/v1/libraries", s.protected(s.libraries))
	mux.HandleFunc("POST /api/v1/libraries", s.protected(s.createLibrary))
	mux.HandleFunc("GET /api/v1/tracks", s.protected(s.tracks))
	mux.HandleFunc("GET /api/v1/tracks/{track}", s.protected(s.track))
	mux.HandleFunc("GET /api/v1/tracks/{track}/stream", s.protected(s.stream))
	mux.HandleFunc("HEAD /api/v1/tracks/{track}/stream", s.protected(s.stream))
	mux.HandleFunc("GET /api/v1/tracks/{track}/playback", s.protected(s.playback))
	mux.HandleFunc("GET /api/v1/tracks/{track}/lyrics", s.protected(s.lyrics))
	mux.HandleFunc("GET /api/v1/tracks/{track}/cover", s.protected(s.cover))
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
		http.ServeFile(w, r, webDir+"/index.html")
	})
	mux.Handle("/", http.FileServer(http.Dir(webDir)))
	return withServerTiming(s.diagnosticHandler(s.requestSecurity(mux)))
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
