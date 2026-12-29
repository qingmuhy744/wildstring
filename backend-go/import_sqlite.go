package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	_ "modernc.org/sqlite"
)

type sqliteImportOptions struct {
	sqlitePath string
	dataDir    string
	mediaDir   string
	dryRun     bool
	force      bool
	hardlink   bool
	reuseMedia bool
	out        io.Writer
}

type sqliteDomainReport struct {
	Domain  string
	Table   string
	Source  int
	Target  int
	Skipped int
	Note    string
}

type sqliteImporter struct {
	opts          sqliteImportOptions
	sdb           *sql.DB
	pdb           *pgxpool.Pool
	schemaVer     int
	secretsDir    string
	providerStore map[string]string
	reports       []sqliteDomainReport
	mediaStats    struct {
		copied     int
		hardlinked int
		reused     int
		missing    int
	}
	libRoots    map[string]string
	driveTracks map[string]sqliteDriveTrack
	bookLibs    map[string]string
	trackDirs   map[string]string
	userIDs     map[string]bool
	showIDs     map[string]bool
	epIDs       map[string]bool
	bookIDs     map[string]bool
	libIDs      map[string]bool
	blIDs       map[string]bool
	plIDs       map[string]bool
	convIDs     map[string]bool
	runIDs      map[string]bool
	pubIDs      map[string]bool
}

func parseSQLiteArgs(defaultMediaDir string, args []string) (sqliteImportOptions, error) {
	fs := flag.NewFlagSet("import-sqlite", flag.ContinueOnError)
	opts := sqliteImportOptions{
		mediaDir: defaultMediaDir,
		out:      os.Stdout,
	}
	fs.StringVar(&opts.sqlitePath, "sqlite", "", "path to Python WildString SQLite database")
	fs.StringVar(&opts.dataDir, "data-dir", "", "path to Python WildString data directory")
	fs.StringVar(&opts.mediaDir, "media-dir", defaultMediaDir, "path to target Go media directory")
	fs.BoolVar(&opts.dryRun, "dry-run", false, "validate and report counts without modifying PostgreSQL or media")
	fs.BoolVar(&opts.force, "force", false, "allow importing into a non-empty PostgreSQL target")
	fs.BoolVar(&opts.hardlink, "hardlink", false, "prefer hardlinks over copies when migrating media files")
	fs.BoolVar(&opts.reuseMedia, "reuse-staged-media", false, "reuse same-size files copied by a prior run from the exact same snapshot")
	if err := fs.Parse(args); err != nil {
		return opts, err
	}
	if fs.NArg() != 0 {
		return opts, fmt.Errorf("unexpected positional arguments: %v", fs.Args())
	}
	if opts.sqlitePath == "" || opts.dataDir == "" {
		return opts, errors.New("usage: wildstring-go import-sqlite --sqlite /path/wildstring.sqlite3 --data-dir /path/data [--media-dir DIR] [--dry-run] [--force] [--hardlink] [--reuse-staged-media]")
	}
	return opts, nil
}

func openSQLiteReadOnly(path string) (*sql.DB, error) {
	abs, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	if _, err := os.Stat(abs); err != nil {
		return nil, fmt.Errorf("open SQLite source: %w", err)
	}
	u := url.URL{Scheme: "file", Path: abs}
	q := u.Query()
	q.Set("mode", "ro")
	q.Set("_pragma", "query_only(1)")
	u.RawQuery = q.Encode()
	db, err := sql.Open("sqlite", u.String())
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if err := db.Ping(); err != nil {
		db.Close()
		return nil, fmt.Errorf("ping SQLite source: %w", err)
	}
	return db, nil
}

func importSQLite(ctx context.Context, pdb *pgxpool.Pool, opts sqliteImportOptions) ([]sqliteDomainReport, error) {
	if opts.out == nil {
		opts.out = io.Discard
	}
	absData, err := filepath.Abs(opts.dataDir)
	if err != nil {
		return nil, err
	}
	absMedia, err := filepath.Abs(opts.mediaDir)
	if err != nil {
		return nil, err
	}
	opts.dataDir = absData
	opts.mediaDir = absMedia

	sdb, err := openSQLiteReadOnly(opts.sqlitePath)
	if err != nil {
		return nil, err
	}
	defer sdb.Close()

	var version int
	if err := sdb.QueryRowContext(ctx, "PRAGMA user_version").Scan(&version); err != nil {
		return nil, fmt.Errorf("read SQLite schema version: %w", err)
	}
	if version < 86 || version > 89 {
		return nil, fmt.Errorf("unsupported SQLite schema version %d (expected 86–89)", version)
	}

	secretsDir := os.Getenv("WILDSTRING_GO_AGENT_SECRETS_DIR")
	if secretsDir == "" {
		secretsDir = filepath.Join(opts.mediaDir, ".agent-secrets")
	}

	imp := &sqliteImporter{
		opts:       opts,
		sdb:        sdb,
		pdb:        pdb,
		schemaVer:  version,
		secretsDir: secretsDir,
		libRoots:   map[string]string{},
		bookLibs:   map[string]string{},
		trackDirs:  map[string]string{},
		userIDs:    map[string]bool{},
		showIDs:    map[string]bool{},
		epIDs:      map[string]bool{},
		bookIDs:    map[string]bool{},
		libIDs:     map[string]bool{},
		blIDs:      map[string]bool{},
		plIDs:      map[string]bool{},
		convIDs:    map[string]bool{},
		runIDs:     map[string]bool{},
		pubIDs:     map[string]bool{},
	}

	if !opts.dryRun && !opts.force {
		if err := imp.ensureTargetEmpty(ctx); err != nil {
			return nil, err
		}
	}
	if !opts.dryRun {
		if err := os.MkdirAll(opts.mediaDir, 0700); err != nil {
			return nil, fmt.Errorf("create media dir: %w", err)
		}
	}

	fmt.Fprintf(opts.out, "Starting SQLite -> PostgreSQL migration (schema v%d, dry-run=%v, force=%v, hardlink=%v)\n",
		version, opts.dryRun, opts.force, opts.hardlink)

	steps := []struct {
		name string
		fn   func(context.Context, pgx.Tx) error
	}{
		{"users", imp.migrateUsers},
		{"libraries", imp.migrateLibraries},
		{"music_drive", imp.migrateMusicDrive},
		{"catalog", imp.migrateCatalog},
		{"user_state", imp.migrateUserState},
		{"playlists", imp.migratePlaylists},
		{"edit_history", imp.migrateEditHistory},
		{"podcasts", imp.migratePodcasts},
		{"books", imp.migrateBooks},
		// Draft restoration checks library access before it rebuilds previews.
		{"memberships", func(ctx context.Context, tx pgx.Tx) error {
			if tx == nil {
				return nil
			}
			_, err := tx.Exec(ctx, grantExistingOwners+`
INSERT INTO podcast_library_shows(library_id,show_id) SELECT 'family',id FROM podcast_shows ON CONFLICT DO NOTHING;
INSERT INTO podcast_library_members(library_id,user_id) SELECT DISTINCT 'family',user_id FROM podcast_follows ON CONFLICT DO NOTHING;`)
			return err
		}},
		{"book_history", imp.migrateBookHistory},
		{"assistant", imp.migrateAssistant},
		{"services", imp.migrateServices},
		{"book_transcript_reviews", imp.migrateBookTranscriptReviews},
		{"settings_and_plugins", imp.migrateSettingsAndPlugins},
		{"music_extras", imp.migrateMusicExtras},
		{"cover_drafts", imp.migrateCoverDrafts},
		{"music_drafts", imp.migrateMusicDrafts},
	}

	var tx pgx.Tx
	if !opts.dryRun {
		tx, err = pdb.Begin(ctx)
		if err != nil {
			return nil, err
		}
		defer tx.Rollback(context.Background())
	}
	for _, step := range steps {
		fmt.Fprintf(opts.out, "-> domain: %s\n", step.name)
		if err := step.fn(ctx, tx); err != nil {
			return imp.reports, fmt.Errorf("domain %s: %w", step.name, err)
		}
	}
	if tx != nil {
		if imp.mediaStats.missing > 0 {
			return imp.reports, fmt.Errorf("missing %d required media files; check source mounts", imp.mediaStats.missing)
		}
		if err := tx.Commit(ctx); err != nil {
			return imp.reports, fmt.Errorf("commit migration: %w", err)
		}
	}
	imp.printReport()
	return imp.reports, nil
}

func (imp *sqliteImporter) ensureTargetEmpty(ctx context.Context) error {
	checks := []string{
		"users", "libraries", "tracks", "playlists",
		"podcast_shows", "book_libraries", "books", "go_agent_conversations",
	}
	nonEmpty := []string{}
	for _, table := range checks {
		exists, err := pgHasTable(ctx, imp.pdb, table)
		if err != nil {
			return err
		}
		if !exists {
			continue
		}
		var n int64
		if err := imp.pdb.QueryRow(ctx, "SELECT count(*) FROM "+table).Scan(&n); err != nil {
			return err
		}
		if n > 0 {
			nonEmpty = append(nonEmpty, fmt.Sprintf("%s=%d", table, n))
		}
	}
	if len(nonEmpty) > 0 {
		return fmt.Errorf("target PostgreSQL database is not empty (%s); pass --force to overwrite/merge", strings.Join(nonEmpty, ", "))
	}
	return nil
}

func (imp *sqliteImporter) record(domain, table string, source, target, skipped int, note string) {
	imp.reports = append(imp.reports, sqliteDomainReport{
		Domain:  domain,
		Table:   table,
		Source:  source,
		Target:  target,
		Skipped: skipped,
		Note:    note,
	})
}

func (imp *sqliteImporter) printReport() {
	fmt.Fprintf(imp.opts.out, "\nMigration summary (SQLite v%d -> PostgreSQL):\n", imp.schemaVer)
	fmt.Fprintf(imp.opts.out, "%-20s %-30s %8s %8s %8s  %s\n", "DOMAIN", "TABLE", "SOURCE", "TARGET", "SKIPPED", "NOTE")
	for _, r := range imp.reports {
		fmt.Fprintf(imp.opts.out, "%-20s %-30s %8d %8d %8d  %s\n", r.Domain, r.Table, r.Source, r.Target, r.Skipped, r.Note)
	}
	fmt.Fprintf(imp.opts.out, "Media files: copied=%d hardlinked=%d reused=%d missing=%d\n",
		imp.mediaStats.copied, imp.mediaStats.hardlinked, imp.mediaStats.reused, imp.mediaStats.missing)
}

func (imp *sqliteImporter) sqliteHasTable(ctx context.Context, table string) (bool, error) {
	var n int
	err := imp.sdb.QueryRowContext(ctx, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?", table).Scan(&n)
	return n > 0, err
}

func (imp *sqliteImporter) sqliteHasColumn(ctx context.Context, table, column string) (bool, error) {
	rows, err := imp.sdb.QueryContext(ctx, fmt.Sprintf("PRAGMA table_info(%s)", table))
	if err != nil {
		return false, err
	}
	defer rows.Close()
	for rows.Next() {
		var cid int
		var name, typ string
		var notNull, pk int
		var dflt sql.NullString
		if err := rows.Scan(&cid, &name, &typ, &notNull, &dflt, &pk); err != nil {
			return false, err
		}
		if strings.EqualFold(name, column) {
			return true, nil
		}
	}
	return false, rows.Err()
}

func pgHasTable(ctx context.Context, db queryable, table string) (bool, error) {
	var exists bool
	err := db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM information_schema.tables WHERE table_schema=current_schema() AND table_name=$1)`, table).Scan(&exists)
	return exists, err
}

func pgHasColumn(ctx context.Context, db queryable, table, col string) (bool, error) {
	var exists bool
	err := db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=current_schema() AND table_name=$1 AND column_name=$2)`, table, col).Scan(&exists)
	return exists, err
}

func (imp *sqliteImporter) queryCount(ctx context.Context, table string) int {
	ok, err := imp.sqliteHasTable(ctx, table)
	if err != nil || !ok {
		return 0
	}
	var n int
	if err := imp.sdb.QueryRowContext(ctx, "SELECT count(*) FROM "+table).Scan(&n); err != nil {
		return 0
	}
	return n
}

// --- Media & Secret helpers ---

func (imp *sqliteImporter) resolveMediaCandidate(candidates ...string) string {
	for _, c := range candidates {
		if c == "" {
			continue
		}
		if filepath.IsAbs(c) {
			if st, err := os.Stat(c); err == nil && st.Mode().IsRegular() {
				return c
			}
			continue
		}
		clean := filepath.Clean(c)
		if strings.HasPrefix(clean, "..") {
			continue
		}
		joined := filepath.Join(imp.opts.dataDir, clean)
		if st, err := os.Stat(joined); err == nil && st.Mode().IsRegular() {
			return joined
		}
	}
	return ""
}

func (imp *sqliteImporter) missingMedia(kind, id string) {
	imp.mediaStats.missing++
	fmt.Fprintf(imp.opts.out, "Missing required %s: %q\n", kind, id)
}

func (imp *sqliteImporter) transferMedia(src, dstRel string) (string, error) {
	dstRel = filepath.ToSlash(filepath.Clean(dstRel))
	if !filepath.IsLocal(dstRel) {
		return "", errors.New("invalid target media path")
	}
	if src == "" {
		imp.missingMedia("media", dstRel)
		return "", nil
	}
	if imp.opts.dryRun {
		return dstRel, nil
	}
	dst := filepath.Join(imp.opts.mediaDir, filepath.FromSlash(dstRel))
	if err := os.MkdirAll(filepath.Dir(dst), 0700); err != nil {
		return "", err
	}
	if srcInfo, err := os.Stat(src); err == nil {
		if dstInfo, derr := os.Stat(dst); derr == nil && (os.SameFile(srcInfo, dstInfo) || imp.opts.reuseMedia && dstInfo.Mode().IsRegular() && dstInfo.Size() == srcInfo.Size()) {
			imp.mediaStats.reused++
			return dstRel, nil
		}
	}
	if imp.opts.hardlink {
		if err := os.Link(src, dst); err == nil {
			imp.mediaStats.hardlinked++
			return dstRel, nil
		}
	}
	in, err := os.Open(src)
	if err != nil {
		return "", err
	}
	defer in.Close()
	tmp, err := os.CreateTemp(filepath.Dir(dst), ".migrate-*")
	if err != nil {
		return "", err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if _, err := copyIndependent(tmp, in, nil); err != nil {
		tmp.Close()
		return "", err
	}
	if err := tmp.Chmod(0600); err != nil {
		tmp.Close()
		return "", err
	}
	if err := tmp.Close(); err != nil {
		return "", err
	}
	if err := os.Rename(tmpName, dst); err != nil {
		return "", err
	}
	imp.mediaStats.copied++
	return dstRel, nil
}

func validSecretRef(ref string) bool {
	if ref == "" || strings.ContainsAny(ref, "/\\") || ref == "." || ref == ".." || strings.ContainsRune(ref, 0) {
		return false
	}
	return true
}

func (imp *sqliteImporter) copySecretFile(ref string) (bool, error) {
	if !validSecretRef(ref) {
		return false, nil
	}
	src := filepath.Join(imp.opts.dataDir, "agent-secrets", ref)
	data, err := os.ReadFile(src)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return false, nil
		}
		return false, err
	}
	if imp.opts.dryRun {
		return true, nil
	}
	if err := os.MkdirAll(imp.secretsDir, 0700); err != nil {
		return false, err
	}
	dst := filepath.Join(imp.secretsDir, ref)
	return true, os.WriteFile(dst, data, 0600)
}

func (imp *sqliteImporter) writeSecretBytes(ref string, data []byte) error {
	if !validSecretRef(ref) || imp.opts.dryRun {
		return nil
	}
	if err := os.MkdirAll(imp.secretsDir, 0700); err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(imp.secretsDir, ref), data, 0600)
}

// --- Parsing helpers ---

func parseSQLiteTime(raw sql.NullString, fallback time.Time) time.Time {
	if !raw.Valid || strings.TrimSpace(raw.String) == "" {
		return fallback
	}
	s := strings.TrimSpace(raw.String)
	if f, err := strconv.ParseFloat(s, 64); err == nil {
		sec := int64(f)
		nsec := int64((f - float64(sec)) * 1e9)
		return time.Unix(sec, nsec).UTC()
	}
	for _, layout := range []string{
		time.RFC3339Nano,
		time.RFC3339,
		"2006-01-02 15:04:05.999999999-07:00",
		"2006-01-02 15:04:05.999999999",
		"2006-01-02 15:04:05",
		"2006-01-02T15:04:05",
		"2006-01-02",
	} {
		if t, err := time.Parse(layout, s); err == nil {
			return t.UTC()
		}
	}
	return fallback
}

func parseNullableTime(raw sql.NullString) *time.Time {
	if !raw.Valid || strings.TrimSpace(raw.String) == "" {
		return nil
	}
	t := parseSQLiteTime(raw, time.Time{})
	if t.IsZero() {
		return nil
	}
	return &t
}

func parseEpochFloat(raw sql.NullFloat64) *time.Time {
	if !raw.Valid {
		return nil
	}
	sec := int64(raw.Float64)
	nsec := int64((raw.Float64 - float64(sec)) * 1e9)
	t := time.Unix(sec, nsec).UTC()
	return &t
}

func jsonStringSlice(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return []string{}
	}
	var out []string
	if err := json.Unmarshal([]byte(raw), &out); err != nil || out == nil {
		return []string{}
	}
	return out
}

func jsonRawOr(raw, fallback string) json.RawMessage {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || !json.Valid([]byte(trimmed)) {
		return json.RawMessage(fallback)
	}
	return json.RawMessage(trimmed)
}

func nullStringPtr(s sql.NullString) *string {
	if !s.Valid || s.String == "" {
		return nil
	}
	v := s.String
	return &v
}

func deterministicUUID(id string) string {
	// If already a canonical UUID (8-4-4-4-12 hex), keep it verbatim.
	if len(id) == 36 && id[8] == '-' && id[13] == '-' && id[18] == '-' && id[23] == '-' {
		clean := strings.ReplaceAll(id, "-", "")
		if _, err := hex.DecodeString(clean); err == nil {
			return strings.ToLower(id)
		}
	}
	sum := sha256.Sum256([]byte("wildstring-sqlite-uuid:" + id))
	sum[6] = (sum[6] & 0x0f) | 0x40
	sum[8] = (sum[8] & 0x3f) | 0x80
	h := hex.EncodeToString(sum[:16])
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:32]
}

func normalizeProfile(p string) string {
	if p == "owner" {
		return p
	}
	return "user"
}

func normalizeLanguage(l string) string {
	switch l {
	case "auto", "zh", "en":
		return l
	default:
		return "auto"
	}
}

// --- Domain 1: Users & Sessions ---

func (imp *sqliteImporter) migrateUsers(ctx context.Context, tx pgx.Tx) error {
	srcUsers := imp.queryCount(ctx, "users")
	srcSessions := imp.queryCount(ctx, "sessions")
	rows, err := imp.sdb.QueryContext(ctx, `SELECT id, username, password_hash, enabled, version, profile, display_name, email, language FROM users ORDER BY id`)
	if err != nil {
		return err
	}
	defer rows.Close()

	migrated, skipped, avatars := 0, 0, 0
	for rows.Next() {
		var id, username, profile, displayName, email, language string
		var pwHash sql.NullString
		var enabled, version int
		if err := rows.Scan(&id, &username, &pwHash, &enabled, &version, &profile, &displayName, &email, &language); err != nil {
			return err
		}
		if !pwHash.Valid || pwHash.String == "" {
			skipped++
			continue
		}
		imp.userIDs[id] = true
		var dn, em *string
		if displayName != "" {
			v := displayName
			dn = &v
		}
		if email != "" {
			v := email
			em = &v
		}
		if !imp.opts.dryRun {
			_, err := tx.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile,display_name,email,language,enabled,version)
				VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)
				ON CONFLICT(id) DO UPDATE SET username=excluded.username,password_hash=excluded.password_hash,
				profile=excluded.profile,display_name=excluded.display_name,email=excluded.email,
				language=excluded.language,enabled=excluded.enabled,version=excluded.version`,
				id, username, pwHash.String, normalizeProfile(profile), dn, em, normalizeLanguage(language), enabled != 0, version)
			if err != nil {
				return err
			}
		}
		picture, err := os.ReadFile(filepath.Join(imp.opts.dataDir, "avatars", tokenHash(id)+".jpg"))
		if err == nil {
			if !imp.opts.dryRun {
				if _, err = tx.Exec(ctx, `INSERT INTO user_avatars(user_id,jpeg,version) VALUES($1,$2,$3)
                    ON CONFLICT(user_id) DO UPDATE SET jpeg=excluded.jpeg,version=excluded.version`,
					id, picture, tokenHash(string(picture))); err != nil {
					return err
				}
			}
			avatars++
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
		migrated++
	}
	if err := rows.Err(); err != nil {
		return err
	}
	imp.record("users", "users", srcUsers, migrated, skipped, "scrypt hashes preserved")
	imp.record("users", "user_avatars", avatars, avatars, 0, "")
	imp.record("users", "sessions", srcSessions, 0, srcSessions, "dropped intentionally")

	// library_access_versions
	if ok, _ := imp.sqliteHasTable(ctx, "library_access_versions"); ok {
		src := imp.queryCount(ctx, "library_access_versions")
		r2, err := imp.sdb.QueryContext(ctx, `SELECT user_id, version FROM library_access_versions`)
		if err != nil {
			return err
		}
		defer r2.Close()
		n, sk := 0, 0
		for r2.Next() {
			var uid string
			var ver int
			if err := r2.Scan(&uid, &ver); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO library_access_versions(user_id,version) VALUES($1,$2)
					ON CONFLICT(user_id) DO UPDATE SET version=excluded.version`, uid, ver); err != nil {
					return err
				}
			}
			n++
		}
		if err := r2.Err(); err != nil {
			return err
		}
		imp.record("users", "library_access_versions", src, n, sk, "")
	}
	return nil
}

// --- Domain 2: Libraries & Grants ---

func (imp *sqliteImporter) migrateLibraries(ctx context.Context, tx pgx.Tx) error {
	src := imp.queryCount(ctx, "libraries")
	rows, err := imp.sdb.QueryContext(ctx, `SELECT id, root, name, enabled, version, storage_mode FROM libraries ORDER BY id`)
	if err != nil {
		return err
	}
	defer rows.Close()

	n := 0
	for rows.Next() {
		var id, root, name, storageMode string
		var enabled, version int
		if err := rows.Scan(&id, &root, &name, &enabled, &version, &storageMode); err != nil {
			return err
		}
		imp.libRoots[id] = root
		imp.libIDs[id] = true
		if storageMode != "hardlink" {
			storageMode = "copy"
		}
		if !imp.opts.dryRun {
			if _, err := tx.Exec(ctx, `INSERT INTO libraries(id,name,enabled,version)
				VALUES($1,$2,$3,$4)
				ON CONFLICT(id) DO UPDATE SET name=excluded.name,enabled=excluded.enabled,
				version=excluded.version`,
				id, name, enabled != 0, version); err != nil {
				return err
			}
			if _, err := tx.Exec(ctx, `INSERT INTO music_library_storage(library_id,managed_root,mode)
				VALUES($1,$2,$3)
				ON CONFLICT(library_id) DO UPDATE SET managed_root=excluded.managed_root,mode=excluded.mode`,
				id, "", storageMode); err != nil {
				return err
			}
		}
		n++
	}
	if err := rows.Err(); err != nil {
		return err
	}
	imp.record("libraries", "libraries", src, n, 0, "")

	if ok, _ := imp.sqliteHasTable(ctx, "user_library_access"); ok {
		srcA := imp.queryCount(ctx, "user_library_access")
		ra, err := imp.sdb.QueryContext(ctx, `SELECT user_id, library_id FROM user_library_access`)
		if err != nil {
			return err
		}
		defer ra.Close()
		na, ska := 0, 0
		for ra.Next() {
			var uid, lid string
			if err := ra.Scan(&uid, &lid); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.libIDs[lid] {
				ska++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO user_library_access(user_id,library_id) VALUES($1,$2) ON CONFLICT DO NOTHING`, uid, lid); err != nil {
					return err
				}
			}
			na++
		}
		if err := ra.Err(); err != nil {
			return err
		}
		imp.record("libraries", "user_library_access", srcA, na, ska, "")
	}

	if ok, _ := imp.sqliteHasTable(ctx, "library_sources"); ok {
		srcS := imp.queryCount(ctx, "library_sources")
		rs, err := imp.sdb.QueryContext(ctx, `SELECT library_id, id, root, watch_enabled FROM library_sources`)
		if err != nil {
			return err
		}
		defer rs.Close()
		ns, sks := 0, 0
		for rs.Next() {
			var lid, sid, root string
			var watch int
			if err := rs.Scan(&lid, &sid, &root, &watch); err != nil {
				return err
			}
			if !imp.libIDs[lid] {
				sks++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO music_sources(id,library_id,root,watch_enabled)
					VALUES($1,$2,$3,$4) ON CONFLICT(id) DO UPDATE SET root=excluded.root,watch_enabled=excluded.watch_enabled`,
					sid, lid, root, watch != 0); err != nil {
					return fmt.Errorf("import music source: %w", err)
				}
			}
			ns++
		}
		if err := rs.Err(); err != nil {
			return err
		}
		imp.record("libraries", "music_sources", srcS, ns, sks, "")
	}
	return nil
}

// --- Domain 3: Tracks, Albums, Artists, Lyrics, Release Locks ---

func (imp *sqliteImporter) migrateCatalog(ctx context.Context, tx pgx.Tx) error {
	trash, err := imp.importTrashIndex(ctx)
	if err != nil {
		return err
	}
	srcTracks := imp.queryCount(ctx, "tracks")
	rows, err := imp.sdb.QueryContext(ctx, `SELECT
		t.id, t.library_id, t.path, t.title, t.title_source, t.artists, t.album, t.album_artists,
		t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
		t.size_bytes, t.mtime_ns, t.status, t.search_text, t.album_id,
		t.added_at, t.extra, t.sha256,
		tm.observed, tm.overrides, tm.version,
		tl.text, tl.version, tl.remote_text, tl.selected_candidate, tl.portable_bundle,
        lc.normalized, lc.source_id, lc.source_url
		FROM tracks t
		LEFT JOIN track_metadata tm ON tm.track_id = t.id
		LEFT JOIN track_lyrics tl ON tl.track_id = t.id
        LEFT JOIN lyric_candidates lc ON lc.track_id=t.id AND lc.id=CASE WHEN json_valid(tl.selected_candidate) THEN json_extract(tl.selected_candidate,'$.id') END
		ORDER BY t.id`)
	if err != nil {
		return err
	}
	defer rows.Close()

	nTracks, skTracks := 0, 0
	artistSeen := map[string]bool{}
	trackArtistCount := 0
	lyricsCount := 0

	for rows.Next() {
		var id, libID, relOrAbsPath, title, titleSource, artistsJSON, albumArtistsJSON string
		var format, status, searchText, albumID, addedAt, extraJSON string
		var album, sha256Str, observed, overrides sql.NullString
		var lyrics sqliteLyrics
		var trackNum, discNum, sampleRate, channels, tmVersion, tlVersion sql.NullInt64
		var durationMS, sizeBytes, mtimeNS int64
		if err := rows.Scan(
			&id, &libID, &relOrAbsPath, &title, &titleSource, &artistsJSON, &album, &albumArtistsJSON,
			&trackNum, &discNum, &durationMS, &format, &sampleRate, &channels,
			&sizeBytes, &mtimeNS, &status, &searchText, &albumID,
			&addedAt, &extraJSON, &sha256Str,
			&observed, &overrides, &tmVersion,
			&lyrics.Text, &tlVersion, &lyrics.Remote, &lyrics.Selection, &lyrics.Bundle,
			&lyrics.Candidate, &lyrics.SourceID, &lyrics.SourceURL,
		); err != nil {
			return err
		}
		if !imp.libIDs[libID] {
			skTracks++
			continue
		}
		libRoot := imp.libRoots[libID]
		remote, isRemote := imp.driveTracks[id]
		bin := trash[id]
		var srcPath string
		switch {
		case isRemote:
			if remote.Path != "" {
				relOrAbsPath = remote.Path
			}
			if !remote.Available {
				status = "missing"
			}
		case bin != nil:
			if !filepath.IsLocal(relOrAbsPath) || bin.library != libID || bin.paths[id] != relOrAbsPath || !validSecretRef(id) {
				return fmt.Errorf("invalid trash entry for track %s", id)
			}
			srcPath = imp.resolveMediaCandidate(filepath.Join(imp.opts.dataDir, "trash", bin.id, relOrAbsPath))
			status = "available"
		default:
			srcPath = imp.resolveMediaCandidate(filepath.Join(libRoot, relOrAbsPath), relOrAbsPath, filepath.Join(imp.opts.dataDir, "music", relOrAbsPath), filepath.Join(imp.opts.dataDir, "libraries", libID, relOrAbsPath))
		}
		ext := strings.TrimPrefix(strings.ToLower(format), ".")
		if ext == "" {
			ext = strings.TrimPrefix(strings.ToLower(filepath.Ext(relOrAbsPath)), ".")
		}
		fileName := id + "." + ext
		if sha256Str.Valid && len(sha256Str.String) == 64 {
			fileName = id + "-" + sha256Str.String + "." + ext
		}
		dstRel := filepath.ToSlash(filepath.Join("imported", importID(libID), fileName))
		remapped := dstRel
		var coverPath *string
		var coverSource string
		var fileLyrics *lyricsValue
		if isRemote {
			remapped = "gdrive/" + remote.FileID
		} else {
			destination := dstRel
			if bin != nil {
				destination = filepath.Join("trash", "music", bin.id, id, fileName)
			}
			if _, err := imp.transferMedia(srcPath, destination); err != nil {
				return fmt.Errorf("copy track %s: %w", id, err)
			}
			if srcPath != "" && !imp.opts.dryRun {
				target := filepath.Join(imp.opts.mediaDir, destination)
				info, err := os.Stat(target)
				if err != nil {
					return err
				}
				sizeBytes, mtimeNS = info.Size(), info.ModTime().UnixNano()
				sidecarPath := srcPath
				if bin != nil {
					sidecarPath = filepath.Join(libRoot, relOrAbsPath)
				}
				assets, err := imp.importTrackAssets(ctx, srcPath, sidecarPath, target, ext, sizeBytes)
				if err != nil {
					return fmt.Errorf("track assets for %s: %w", id, err)
				}
				if assets.cover != "" {
					coverPath = &assets.cover
					coverSource = assets.origin
				}
				fileLyrics = assets.lyrics
				if bin != nil {
					if err = bin.appendTrack(imp.opts.mediaDir, id, dstRel, destination); err != nil {
						return err
					}
				}
			}
		}

		artists := jsonStringSlice(artistsJSON)
		albumArtists := jsonStringSlice(albumArtistsJSON)
		albumVal := ""
		if album.Valid {
			albumVal = album.String
		}
		if albumID == "" && albumVal != "" {
			albumID = importID(libID, normalize(albumVal), normalize(strings.Join(albumArtists, " ")))
		}

		var extra map[string]any
		if strings.TrimSpace(extraJSON) != "" {
			_ = json.Unmarshal([]byte(extraJSON), &extra)
		}
		if extra == nil {
			extra = map[string]any{}
		}
		addedTime := parseSQLiteTime(sql.NullString{String: addedAt, Valid: addedAt != ""}, time.Now().UTC())
		meta := object{
			"title":               title,
			"title_source":        titleSource,
			"album":               albumVal,
			"album_id":            albumID,
			"album_sort_key":      browseSortKey(albumVal),
			"artists":             artists,
			"album_artists":       albumArtists,
			"artist_credit":       strings.Join(artists, ", "),
			"album_artist_credit": strings.Join(albumArtists, ", "),
			"track_number":        nullableInt64(trackNum),
			"disc_number":         nullableInt64(discNum),
			"track_total":         extra["track_total"],
			"disc_total":          extra["disc_total"],
			"duration_ms":         durationMS,
			"format":              ext,
			"codec":               stringOr(extra["codec"], ext),
			"sample_rate":         nullableInt64(sampleRate),
			"channels":            nullableInt64(channels),
			"bitrate_kbps":        extra["bitrate_kbps"],
			"size_bytes":          sizeBytes,
			"relative_path":       relOrAbsPath,
			"status":              stringOr(status, "available"),
			"has_cover":           coverPath != nil,
			"added_at":            addedTime,
			"composers":           stringList(extra["composers"]),
			"lyricists":           stringList(extra["lyricists"]),
			"arrangers":           stringList(extra["arrangers"]),
			"vocalists":           stringList(extra["vocalists"]),
			"genres":              stringList(extra["genres"]),
			"tags":                stringList(extra["tags"]),
			"release_date":        extra["release_date"],
			"original_date":       extra["original_date"],
			"external_ids":        mapOrEmpty(extra["external_ids"]),
			"description":         stringOr(extra["description"], ""),
		}
		if coverPath != nil {
			meta["cover_source"] = coverSource
		}
		for k, v := range extra {
			if _, exists := meta[k]; !exists {
				meta[k] = v
			}
		}

		var lyricsDoc *lyricsValue
		var originalLyrics lyricsValue
		lyricsVer := 1
		if tlVersion.Valid {
			lyricsVer = max(1, int(tlVersion.Int64))
			lyricsDoc, originalLyrics, err = lyrics.resolve()
			if err != nil {
				return fmt.Errorf("import lyrics for track %s: %w", id, err)
			}
			lyricsCount++
		}
		if fileLyrics != nil {
			originalLyrics = *fileLyrics
			if lyrics.Text == nil {
				lyricsDoc = fileLyrics
			}
		}

		sortKey := browseSortKey(title)
		normSearch := normalize(searchText)
		if normSearch == "" {
			parts := append([]string{title, albumVal}, artists...)
			parts = append(parts, albumArtists...)
			normSearch = normalize(strings.Join(parts, " "))
		}

		folder := ""
		if libRoot != "" && filepath.IsLocal(relOrAbsPath) && !isRemote {
			folder = filepath.Join(libRoot, musicAlbumFolder(relOrAbsPath))
		}
		imp.trackDirs[id] = folder
		if !imp.opts.dryRun {
			metaRaw, err := json.Marshal(meta)
			if err != nil {
				return err
			}
			_, err = tx.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics,cover_path,source_sha256,lyrics_version,trashed)
				VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13)
				ON CONFLICT(id) DO UPDATE SET trashed=excluded.trashed,library_id=excluded.library_id,relative_path=excluded.relative_path,
				size_bytes=excluded.size_bytes,mtime_ns=excluded.mtime_ns,sort_key=excluded.sort_key,
				search_text=excluded.search_text,metadata=excluded.metadata,lyrics=excluded.lyrics,
				cover_path=excluded.cover_path,source_sha256=excluded.source_sha256,lyrics_version=excluded.lyrics_version`,
				id, libID, remapped, sizeBytes, mtimeNS, sortKey, normSearch, metaRaw, lyricsDoc, coverPath, nullStringPtr(sha256Str), lyricsVer, bin != nil)
			if err != nil {
				return err
			}
			if isRemote {
				if _, err := tx.Exec(ctx, `INSERT INTO drive_music_files(track_id,library_id,remote_file_id,remote_version) VALUES($1,$2,$3,$4)
			ON CONFLICT(track_id) DO UPDATE SET remote_file_id=excluded.remote_file_id,remote_version=excluded.remote_version`, id, libID, remote.FileID, remote.Version); err != nil {
					return err
				}
			}
			if observed.Valid {
				ver := 1
				if tmVersion.Valid && tmVersion.Int64 > 0 {
					ver = int(tmVersion.Int64)
				}
				if _, err := tx.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides)
					VALUES($1,$2,$3,$4)
					ON CONFLICT(track_id) DO UPDATE SET version=excluded.version,observed=excluded.observed,overrides=excluded.overrides`,
					id, ver, jsonRawOr(observed.String, "{}"), jsonRawOr(overrides.String, "{}")); err != nil {
					return err
				}
			}
			if lyrics.Text != nil {
				if _, err := tx.Exec(ctx, `INSERT INTO music_lyric_overrides(track_id,observed,text,lyrics_version,selected_candidate,portable_bundle)
                    VALUES($1,$2,$3,$4,$5,$6)
                    ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed,text=excluded.text,lyrics_version=excluded.lyrics_version,
                    selected_candidate=excluded.selected_candidate,portable_bundle=excluded.portable_bundle`,
					id, originalLyrics, *lyrics.Text, lyricsVer, lyrics.Selection, lyrics.Bundle); err != nil {
					return err
				}
			}
		}

		for field, role := range metadataArrays {
			if role == "" {
				continue
			}
			for _, name := range stringList(meta[field]) {
				name = strings.TrimSpace(name)
				if name == "" {
					continue
				}
				aid := importID("artist", normalize(name))
				if !artistSeen[aid] {
					artistSeen[aid] = true
					if !imp.opts.dryRun {
						if _, err := tx.Exec(ctx, `INSERT INTO artists(id,name,sort_key,search_text) VALUES($1,$2,$3,$4)
							ON CONFLICT(id) DO UPDATE SET name=excluded.name,sort_key=excluded.sort_key,search_text=excluded.search_text`,
							aid, name, browseSortKey(name), normalize(name)); err != nil {
							return err
						}
					}
				}
				if !imp.opts.dryRun {
					if _, err := tx.Exec(ctx, `INSERT INTO track_artists(track_id,artist_id,role) VALUES($1,$2,$3) ON CONFLICT DO NOTHING`,
						id, aid, role); err != nil {
						return err
					}
				}
				trackArtistCount++
			}
		}
		nTracks++
	}
	if err := rows.Err(); err != nil {
		return err
	}
	if err := imp.finishCatalogImport(ctx, tx, trash); err != nil {
		return err
	}
	imp.record("catalog", "tracks", srcTracks, nTracks, skTracks, "track IDs preserved")
	imp.record("catalog", "artists", len(artistSeen), len(artistSeen), 0, "derived from tracks")
	imp.record("catalog", "track_artists", trackArtistCount, trackArtistCount, 0, "derived from tracks")
	imp.record("catalog", "track_lyrics", imp.queryCount(ctx, "track_lyrics"), lyricsCount, 0, "")

	// Track credits (composers, lyricists, arrangers, vocalists)
	if ok, _ := imp.sqliteHasTable(ctx, "track_credits"); ok {
		if okP, _ := imp.sqliteHasTable(ctx, "people"); okP {
			srcC := imp.queryCount(ctx, "track_credits")
			rc, err := imp.sdb.QueryContext(ctx, `SELECT tc.track_id, tc.role, p.name FROM track_credits tc JOIN people p ON p.id=tc.person_id`)
			if err != nil {
				return err
			}
			defer rc.Close()
			nc, skc := 0, 0
			for rc.Next() {
				var tid, role, name string
				if err := rc.Scan(&tid, &role, &name); err != nil {
					return err
				}
				if _, ok := imp.trackDirs[tid]; !ok || strings.TrimSpace(name) == "" {
					skc++
					continue
				}
				aid := importID("artist", normalize(name))
				if !imp.opts.dryRun {
					if _, err := tx.Exec(ctx, `INSERT INTO artists(id,name,sort_key,search_text) VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`,
						aid, name, browseSortKey(name), normalize(name)); err != nil {
						return err
					}
					if _, err := tx.Exec(ctx, `INSERT INTO track_artists(track_id,artist_id,role) VALUES($1,$2,$3) ON CONFLICT DO NOTHING`,
						tid, aid, role); err != nil {
						return err
					}
				}
				nc++
			}
			if err := rc.Err(); err != nil {
				return err
			}
			imp.record("catalog", "track_credits", srcC, nc, skc, "")
		}
	}

	// Album release locks
	if ok, _ := imp.sqliteHasTable(ctx, "album_release_locks"); ok {
		srcL := imp.queryCount(ctx, "album_release_locks")
		rl, err := imp.sdb.QueryContext(ctx, `SELECT album_id, library_id, provider, release_id, source_url, snapshot, version, created_at, updated_at FROM album_release_locks`)
		if err != nil {
			return err
		}
		defer rl.Close()
		nl, skl := 0, 0
		for rl.Next() {
			var aid, lid, prov, relID, srcURL, snap, cat, uat string
			var ver int
			if err := rl.Scan(&aid, &lid, &prov, &relID, &srcURL, &snap, &ver, &cat, &uat); err != nil {
				return err
			}
			if !imp.libIDs[lid] {
				skl++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO music_album_release_locks(library_id,album_id,provider,release_id,source_url,snapshot,version,created_at,updated_at)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)
					ON CONFLICT(library_id,album_id) DO UPDATE SET provider=excluded.provider,release_id=excluded.release_id,
					source_url=excluded.source_url,snapshot=excluded.snapshot,version=excluded.version,updated_at=excluded.updated_at`,
					lid, aid, prov, relID, srcURL, jsonRawOr(snap, "{}"), ver,
					parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC()),
					parseSQLiteTime(sql.NullString{String: uat, Valid: true}, time.Now().UTC())); err != nil {
					return err
				}
			}
			nl++
		}
		if err := rl.Err(); err != nil {
			return err
		}
		imp.record("catalog", "music_album_release_locks", srcL, nl, skl, "")
	}

	// Lyric locks
	if ok, _ := imp.sqliteHasTable(ctx, "lyric_locks"); ok {
		srcLL := imp.queryCount(ctx, "lyric_locks")
		rll, err := imp.sdb.QueryContext(ctx, `SELECT track_id, locked, version FROM lyric_locks`)
		if err != nil {
			return err
		}
		defer rll.Close()
		nll, skll := 0, 0
		for rll.Next() {
			var tid string
			var locked, ver int
			if err := rll.Scan(&tid, &locked, &ver); err != nil {
				return err
			}
			if _, ok := imp.trackDirs[tid]; !ok {
				skll++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_lyric_locks(track_id,locked,version) VALUES($1,$2,$3)
					ON CONFLICT(track_id) DO UPDATE SET locked=excluded.locked,version=excluded.version`, tid, locked != 0, ver); err != nil {
					return err
				}
			}
			nll++
		}
		if err := rll.Err(); err != nil {
			return err
		}
		imp.record("catalog", "go_lyric_locks", srcLL, nll, skll, "")
	}
	return nil
}

// --- Domain 4: User State & Listening History ---

func (imp *sqliteImporter) migrateUserState(ctx context.Context, tx pgx.Tx) error {
	if ok, _ := imp.sqliteHasTable(ctx, "user_track_state"); ok {
		src := imp.queryCount(ctx, "user_track_state")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, track_id, loved, loved_at, play_count, listened_ms, last_played_at FROM user_track_state`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, tid string
			var loved int
			var playCount, listenedMS int64
			var lovedAt, lastPlayed sql.NullString
			if err := rows.Scan(&uid, &tid, &loved, &lovedAt, &playCount, &listenedMS, &lastPlayed); err != nil {
				return err
			}
			if _, ok := imp.trackDirs[tid]; !ok || !imp.userIDs[uid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO user_track_state(user_id,track_id,loved,play_count,listened_ms,last_played_at,loved_at)
					VALUES($1,$2,$3,$4,$5,$6,$7)
					ON CONFLICT(user_id,track_id) DO UPDATE SET loved=excluded.loved,play_count=excluded.play_count,
					listened_ms=excluded.listened_ms,last_played_at=excluded.last_played_at,loved_at=excluded.loved_at`,
					uid, tid, loved != 0, playCount, listenedMS, parseNullableTime(lastPlayed), parseNullableTime(lovedAt)); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("user_state", "user_track_state", src, n, sk, "")
	}

	if ok, _ := imp.sqliteHasTable(ctx, "listening_sessions"); ok {
		src := imp.queryCount(ctx, "listening_sessions")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, track_id, user_id, started_at, reported_ms, counted, playback_state, client_started_at FROM listening_sessions`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, tid, uid, pbState string
			var startedAt float64
			var clientStarted sql.NullFloat64
			var reportedMS int64
			var counted int
			if err := rows.Scan(&id, &tid, &uid, &startedAt, &reportedMS, &counted, &pbState, &clientStarted); err != nil {
				return err
			}
			if _, ok := imp.trackDirs[tid]; !ok || !imp.userIDs[uid] {
				sk++
				continue
			}
			uidVal := deterministicUUID(id)
			st := time.Unix(int64(startedAt), int64((startedAt-float64(int64(startedAt)))*1e9)).UTC()
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO listening_sessions(id,track_id,user_id,started_at,reported_ms,counted,playback_state,client_started_at)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8)
					ON CONFLICT(id) DO UPDATE SET reported_ms=excluded.reported_ms,counted=excluded.counted,playback_state=excluded.playback_state`,
					uidVal, tid, uid, st, reportedMS, counted != 0, stringOr(pbState, "paused"), parseEpochFloat(clientStarted)); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("user_state", "listening_sessions", src, n, sk, "")
	}

	if ok, _ := imp.sqliteHasTable(ctx, "playback_states"); ok {
		src := imp.queryCount(ctx, "playback_states")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, version, device_id, track_ids, position_index, position_ms, mode, updated_at, playback_state, paused_at FROM playback_states`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, devID, trackIDsRaw, mode, updatedAt, pbState string
			var pausedAt sql.NullString
			var version, posIdx, posMS int
			if err := rows.Scan(&uid, &version, &devID, &trackIDsRaw, &posIdx, &posMS, &mode, &updatedAt, &pbState, &pausedAt); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			snap := object{
				"device_id":      devID,
				"track_ids":      jsonStringSlice(trackIDsRaw),
				"position_index": posIdx,
				"position_ms":    posMS,
				"mode":           mode,
				"updated_at":     updatedAt,
				"playback_state": pbState,
				"paused_at":      nullStringPtr(pausedAt),
			}
			if !imp.opts.dryRun {
				raw, _ := json.Marshal(snap)
				if _, err := tx.Exec(ctx, `INSERT INTO playback_states(user_id,version,snapshot) VALUES($1,$2,$3)
					ON CONFLICT(user_id) DO UPDATE SET version=excluded.version,snapshot=excluded.snapshot`, uid, version, raw); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("user_state", "playback_states", src, n, sk, "")
	}
	return nil
}

// --- Domain 5: Playlists ---

func (imp *sqliteImporter) migratePlaylists(ctx context.Context, tx pgx.Tx) error {
	if ok, _ := imp.sqliteHasTable(ctx, "playlists"); !ok {
		return nil
	}
	src := imp.queryCount(ctx, "playlists")
	rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, name, kind, definition, version, updated_at FROM playlists ORDER BY id`)
	if err != nil {
		return err
	}
	defer rows.Close()
	n, sk := 0, 0
	for rows.Next() {
		var id, uid, name, kind, updatedAt string
		var def sql.NullString
		var version int
		if err := rows.Scan(&id, &uid, &name, &kind, &def, &version, &updatedAt); err != nil {
			return err
		}
		if !imp.userIDs[uid] || kind == "favorites" {
			sk++
			continue
		}
		imp.plIDs[id] = true
		var defRaw any
		if def.Valid && strings.TrimSpace(def.String) != "" && json.Valid([]byte(def.String)) {
			defRaw = json.RawMessage(def.String)
		}
		if !imp.opts.dryRun {
			if _, err := tx.Exec(ctx, `INSERT INTO playlists(id,user_id,name,version,updated_at,kind,definition)
				VALUES($1,$2,$3,$4,$5,$6,$7)
				ON CONFLICT(id) DO UPDATE SET name=excluded.name,version=excluded.version,
				updated_at=excluded.updated_at,kind=excluded.kind,definition=excluded.definition`,
				id, uid, name, version, parseSQLiteTime(sql.NullString{String: updatedAt, Valid: true}, time.Now().UTC()), kind, defRaw); err != nil {
				return err
			}
		}
		n++
	}
	if err := rows.Err(); err != nil {
		return err
	}
	imp.record("playlists", "playlists", src, n, sk, "favorites virtual playlist excluded")

	if ok, _ := imp.sqliteHasTable(ctx, "playlist_tracks"); ok {
		srcT := imp.queryCount(ctx, "playlist_tracks")
		rt, err := imp.sdb.QueryContext(ctx, `SELECT playlist_id, track_id, position FROM playlist_tracks ORDER BY playlist_id, position`)
		if err != nil {
			return err
		}
		defer rt.Close()
		nt, skt := 0, 0
		for rt.Next() {
			var pid, tid string
			var pos int
			if err := rt.Scan(&pid, &tid, &pos); err != nil {
				return err
			}
			if _, ok := imp.trackDirs[tid]; !ok || !imp.plIDs[pid] {
				skt++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES($1,$2,$3)
					ON CONFLICT(playlist_id,track_id) DO UPDATE SET position=excluded.position`, pid, tid, pos); err != nil {
					return err
				}
			}
			nt++
		}
		if err := rt.Err(); err != nil {
			return err
		}
		imp.record("playlists", "playlist_tracks", srcT, nt, skt, "")
	}
	return nil
}

// --- Domain 6: Edit History ---

func (imp *sqliteImporter) migrateEditHistory(ctx context.Context, tx pgx.Tx) error {
	if ok, err := imp.sqliteHasTable(ctx, "edit_history"); err != nil || !ok {
		return err
	}
	src := imp.queryCount(ctx, "edit_history")
	rows, err := imp.sdb.QueryContext(ctx, `SELECT h.id,h.library_id,h.object_kind,h.object_id,h.user_id,h.before_snapshot,h.after_snapshot,
        json_object('source',h.source,'source_ref',h.source_ref,'before_version',h.before_version,'after_version',h.after_version,'summary',json(h.summary)),
        h.created_at,prev.normalized,prev.source_id,prev.source_url,next.normalized,next.source_id,next.source_url
        FROM edit_history h
        LEFT JOIN lyric_candidates prev ON prev.track_id=h.object_id AND prev.id=CASE WHEN h.object_kind='track_lyrics' AND json_valid(h.before_snapshot->>'selected_candidate') THEN json_extract(h.before_snapshot->>'selected_candidate','$.id') END
        LEFT JOIN lyric_candidates next ON next.track_id=h.object_id AND next.id=CASE WHEN h.object_kind='track_lyrics' AND json_valid(h.after_snapshot->>'selected_candidate') THEN json_extract(h.after_snapshot->>'selected_candidate','$.id') END
        ORDER BY h.created_at`)
	if err != nil {
		return err
	}
	defer rows.Close()
	nTrack, nAlbum, sk := 0, 0, 0
	copied := map[string]bool{}
	for rows.Next() {
		var id, lid, kind, oid, uid, beforeSnap, afterSnap, note, createdAt string
		var prev, next sqliteLyrics
		if err := rows.Scan(&id, &lid, &kind, &oid, &uid, &beforeSnap, &afterSnap, &note, &createdAt,
			&prev.Candidate, &prev.SourceID, &prev.SourceURL, &next.Candidate, &next.SourceID, &next.SourceURL); err != nil {
			return err
		}
		ts := parseSQLiteTime(sql.NullString{String: createdAt, Valid: true}, time.Now().UTC())
		switch kind {
		case "track_metadata", "track_lyrics":
			if kind == "track_lyrics" {
				if beforeSnap, err = prev.historyState(beforeSnap); err != nil {
					return err
				}
				if afterSnap, err = next.historyState(afterSnap); err != nil {
					return err
				}
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO track_edit_history(id,track_id,library_id,actor_id,action,before_state,after_state,note,created_at)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT(id) DO NOTHING`,
					id, oid, lid, uid, kind, json.RawMessage(beforeSnap), json.RawMessage(afterSnap), note, ts); err != nil {
					return err
				}
			}
			nTrack++
		case "album_metadata", "cover":
			if kind == "cover" {
				for _, raw := range []*string{&beforeSnap, &afterSnap} {
					var snap struct {
						Tracks []albumCoverChoice `json:"tracks"`
					}
					if err = json.Unmarshal([]byte(*raw), &snap); err != nil {
						return err
					}
					for _, item := range snap.Tracks {
						if item.Filename == nil {
							continue
						}
						key := *item.Filename
						if !portableDigest.MatchString(key) {
							return errors.New("invalid artwork digest in edit history")
						}
						name := filepath.Join("provider-covers", key+".jpg")
						if !copied[key] {
							path, err := imp.copyMusicArtwork(key, item.TrackID)
							if err != nil {
								return err
							}
							if path == "" {
								imp.missingMedia("history artwork", key)
							}
							copied[key] = true
						}
						*item.Filename = name
					}
					data, err := json.Marshal(snap)
					if err != nil {
						return err
					}
					*raw = string(data)
				}
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO album_edit_history(id,album_id,library_id,actor_id,action,before_state,after_state,note,created_at)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT(id) DO NOTHING`,
					id, oid, lid, uid, kind, json.RawMessage(beforeSnap), json.RawMessage(afterSnap), note, ts); err != nil {
					return err
				}
			}
			nAlbum++
		default:
			sk++
		}
	}
	if err := rows.Err(); err != nil {
		return err
	}
	imp.record("edit_history", "track_edit_history", nTrack, nTrack, 0, "from edit_history")
	imp.record("edit_history", "album_edit_history", nAlbum, nAlbum, sk, fmt.Sprintf("total source=%d", src))
	return nil
}

// --- Domain 7: Podcasts ---

var legacyShowChars = regexp.MustCompile(`[^A-Za-z0-9_-]`)

func (imp *sqliteImporter) legacyPodcastCover(id string) []byte {
	key := strings.Trim(legacyShowChars.ReplaceAllString(id, "_"), "._-")
	name := filepath.Join("podcast-"+key[:min(len(key), 96)], "cover.jpg")
	for _, dir := range []string{imp.opts.dataDir, filepath.Dir(imp.opts.dataDir)} {
		f, err := os.OpenInRoot(filepath.Join(dir, "podcasts"), name)
		if err != nil {
			continue
		}
		data, err := io.ReadAll(io.LimitReader(f, (8<<20)+1))
		f.Close()
		if err == nil && len(data) <= 8<<20 {
			if picture, err := normalizedPicture(data, 768, false); err == nil {
				return picture
			}
		}
	}
	return nil
}

func (imp *sqliteImporter) migratePodcasts(ctx context.Context, tx pgx.Tx) error {
	if ok, _ := imp.sqliteHasTable(ctx, "podcast_publishers"); ok {
		src := imp.queryCount(ctx, "podcast_publishers")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, name, name_key, created_at FROM podcast_publishers`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n := 0
		for rows.Next() {
			var id, name, nameKey, cat string
			if err := rows.Scan(&id, &name, &nameKey, &cat); err != nil {
				return err
			}
			imp.pubIDs[id] = true
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_publishers(id,name,normalized,created_at) VALUES($1,$2,$3,$4)
					ON CONFLICT(id) DO UPDATE SET name=excluded.name,normalized=excluded.normalized`,
					id, name, nameKey, parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC())); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_publishers", src, n, 0, "")
	}

	if ok, _ := imp.sqliteHasTable(ctx, "podcasts"); ok {
		src := imp.queryCount(ctx, "podcasts")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, title, author, description, feed_url, cover_url,
			auto_update, update_interval_minutes, download_policy, retention_policy, slow_download,
			max_retries, retry_backoff_base, last_updated_at, created_at, publisher_id, publisher_version,
			itunes_id, itunes_checked_at, itunes_check_status, show_type FROM podcasts ORDER BY id`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n := 0
		for rows.Next() {
			var id, title, author, desc, feedURL, coverURL, dlPolicy, retPolicy, createdAt, showType string
			var autoUpdate, intervalMins, slowDL, maxRetries, backoff, pubVer int
			var lastUpd, pubID, itunesID, itunesChecked, itunesStatus sql.NullString
			if err := rows.Scan(&id, &title, &author, &desc, &feedURL, &coverURL,
				&autoUpdate, &intervalMins, &dlPolicy, &retPolicy, &slowDL,
				&maxRetries, &backoff, &lastUpd, &createdAt, &pubID, &pubVer,
				&itunesID, &itunesChecked, &itunesStatus, &showType); err != nil {
				return err
			}
			imp.showIDs[id] = true
			var pid *string
			if pubID.Valid && imp.pubIDs[pubID.String] {
				v := pubID.String
				pid = &v
			}
			meta := object{
				"author":                  author,
				"description":             desc,
				"upstream_cover":          coverURL,
				"cover_url":               "",
				"feed_url":                feedURL,
				"auto_update":             autoUpdate != 0,
				"update_interval_minutes": intervalMins,
				"download_policy":         dlPolicy,
				"retention_policy":        retPolicy,
				"slow_download":           slowDL != 0,
				"max_retries":             maxRetries,
				"retry_backoff_base":      backoff,
				"last_updated_at":         nullStringPtr(lastUpd),
				"created_at":              createdAt,
				"serial":                  showType == "serial",
				"storage_path":            "",
			}
			if !imp.opts.dryRun {
				metaRaw, _ := json.Marshal(meta)
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_shows(id,title,metadata,feed_url,itunes_id,publisher_id,publisher_version,itunes_checked_at,itunes_check_status)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)
					ON CONFLICT(id) DO UPDATE SET title=excluded.title,metadata=excluded.metadata,feed_url=excluded.feed_url,
					itunes_id=excluded.itunes_id,publisher_id=excluded.publisher_id,publisher_version=excluded.publisher_version`,
					id, title, metaRaw, feedURL, nullStringPtr(itunesID), pid, pubVer,
					parseNullableTime(itunesChecked), nullStringPtr(itunesStatus)); err != nil {
					return err
				}
				if picture := imp.legacyPodcastCover(id); len(picture) > 0 {
					if _, err := tx.Exec(ctx, "INSERT INTO podcast_show_artwork(show_id,source_url,image) VALUES ($1,$2,$3) ON CONFLICT DO NOTHING", id, coverURL, picture); err != nil {
						return err
					}
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_shows", src, n, 0, "")
	}

	if ok, _ := imp.sqliteHasTable(ctx, "podcast_episodes"); ok {
		src := imp.queryCount(ctx, "podcast_episodes")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, podcast_id, guid, title, description, audio_url, duration_seconds, pub_date, episode_number, season_number, created_at, local_path, download_status FROM podcast_episodes ORDER BY id`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, showID, guid, title, desc, audioURL, pubDate, createdAt, dlStatus string
			var localPath sql.NullString
			var durSec int64
			var epNum, seasonNum sql.NullInt64
			if err := rows.Scan(&id, &showID, &guid, &title, &desc, &audioURL, &durSec, &pubDate, &epNum, &seasonNum, &createdAt, &localPath, &dlStatus); err != nil {
				return err
			}
			if !imp.showIDs[showID] {
				sk++
				continue
			}
			imp.epIDs[id] = true
			relPath := ""
			if localPath.Valid && localPath.String != "" {
				cand := imp.resolveMediaCandidate(localPath.String, filepath.Join(imp.opts.dataDir, "podcasts", localPath.String))
				if cand == "" {
					imp.missingMedia("podcast episode", id)
				} else {
					ext := filepath.Ext(cand)
					if ext == "" {
						ext = ".mp3"
					}
					if rel, cerr := imp.transferMedia(cand, filepath.ToSlash(filepath.Join("podcasts", showID, id+ext))); cerr != nil {
						return cerr
					} else {
						relPath = rel
					}
				}
			}
			pubTime := parseSQLiteTime(sql.NullString{String: pubDate, Valid: pubDate != ""}, parseSQLiteTime(sql.NullString{String: createdAt, Valid: createdAt != ""}, time.Unix(0, 0).UTC()))
			meta := object{
				"guid":             guid,
				"title":            title,
				"description":      desc,
				"duration_seconds": durSec,
				"pub_date":         pubDate,
				"episode_number":   nullableInt64(epNum),
				"season_number":    nullableInt64(seasonNum),
				"download_status":  dlStatus,
				"created_at":       createdAt,
			}
			if !imp.opts.dryRun {
				metaRaw, _ := json.Marshal(meta)
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata,upstream_audio)
					VALUES($1,$2,$3,$4,$5,$6)
					ON CONFLICT(id) DO UPDATE SET relative_path=excluded.relative_path,published_at=excluded.published_at,
					metadata=excluded.metadata,upstream_audio=excluded.upstream_audio`,
					id, showID, relPath, pubTime, metaRaw, audioURL); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_episodes", src, n, sk, "")
	}

	// Personal follows. The memberships step mounts the imported shows.
	if ok, _ := imp.sqliteHasTable(ctx, "podcast_follows"); ok {
		src := imp.queryCount(ctx, "podcast_follows")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, podcast_id FROM podcast_follows`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, sid string
			if err := rows.Scan(&uid, &sid); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.showIDs[sid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_follows(user_id,show_id) VALUES($1,$2) ON CONFLICT DO NOTHING`, uid, sid); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_follows", src, n, sk, "")
	}

	// Favorites
	if ok, _ := imp.sqliteHasTable(ctx, "podcast_episode_favorites"); ok {
		src := imp.queryCount(ctx, "podcast_episode_favorites")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, episode_id, created_at FROM podcast_episode_favorites`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, eid, cat string
			if err := rows.Scan(&uid, &eid, &cat); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.epIDs[eid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_favorites(user_id,episode_id,created_at) VALUES($1,$2,$3) ON CONFLICT DO NOTHING`,
					uid, eid, parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC())); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_favorites", src, n, sk, "")
	}

	// Progress
	if ok, _ := imp.sqliteHasTable(ctx, "podcast_progress"); ok {
		src := imp.queryCount(ctx, "podcast_progress")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, episode_id, position_seconds, duration_seconds, completed, last_listened_at, version, session_id, device_id, sequence FROM podcast_progress`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, eid, lastAt, sessID, devID string
			var posSec, durSec, ver, seq int64
			var completed int
			if err := rows.Scan(&uid, &eid, &posSec, &durSec, &completed, &lastAt, &ver, &sessID, &devID, &seq); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.epIDs[eid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_progress(user_id,episode_id,version,session_id,device_id,sequence,position_seconds,duration_seconds,completed,updated_at)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)
					ON CONFLICT(user_id,episode_id) DO UPDATE SET version=excluded.version,position_seconds=excluded.position_seconds,
					duration_seconds=excluded.duration_seconds,completed=excluded.completed,updated_at=excluded.updated_at`,
					uid, eid, ver, sessID, devID, seq, posSec, durSec, completed != 0,
					parseSQLiteTime(sql.NullString{String: lastAt, Valid: true}, time.Now().UTC())); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_progress", src, n, sk, "")
	}

	// Queue state
	if ok, _ := imp.sqliteHasTable(ctx, "podcast_queue_state"); ok {
		src := imp.queryCount(ctx, "podcast_queue_state")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, version, items_json, device_id, updated_at, notice FROM podcast_queue_state`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, items, devID, uat, notice string
			var ver int64
			if err := rows.Scan(&uid, &ver, &items, &devID, &uat, &notice); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_queues(user_id,version,items,device_id,updated_at,notice)
					VALUES($1,$2,$3,$4,$5,$6)
					ON CONFLICT(user_id) DO UPDATE SET version=excluded.version,items=excluded.items,device_id=excluded.device_id,updated_at=excluded.updated_at,notice=excluded.notice`,
					uid, ver, jsonRawOr(items, "[]"), devID,
					parseSQLiteTime(sql.NullString{String: uat, Valid: true}, time.Now().UTC()), notice); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_queues", src, n, sk, "")
	}

	// Resume prefs
	if ok, _ := imp.sqliteHasTable(ctx, "podcast_resume_prefs"); ok {
		src := imp.queryCount(ctx, "podcast_resume_prefs")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, resume_mode FROM podcast_resume_prefs`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, mode string
			if err := rows.Scan(&uid, &mode); err != nil {
				return err
			}
			if !imp.userIDs[uid] || (mode != "auto" && mode != "ask" && mode != "restart") {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_resume_prefs(user_id,resume_mode) VALUES($1,$2)
					ON CONFLICT(user_id) DO UPDATE SET resume_mode=excluded.resume_mode`, uid, mode); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_resume_prefs", src, n, sk, "")
	}

	// Stage the original keys for normalizeImportedPodcasts below.
	if ok, _ := imp.sqliteHasTable(ctx, "podcast_queue_prefs"); ok {
		src := imp.queryCount(ctx, "podcast_queue_prefs")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, podcast_id, action, auto_limit, episode_order, skip_completed, auto_continue FROM podcast_queue_prefs`)
		if err != nil {
			return err
		}
		defer rows.Close()
		grouped := map[string]object{}
		sk := 0
		for rows.Next() {
			var uid, pid, action, order string
			var autoLimit, skipDone, autoCont int
			if err := rows.Scan(&uid, &pid, &action, &autoLimit, &order, &skipDone, &autoCont); err != nil {
				return err
			}
			if !imp.userIDs[uid] || (pid != "" && !imp.showIDs[pid]) {
				sk++
				continue
			}
			if grouped[uid] == nil {
				grouped[uid] = object{}
			}
			grouped[uid][pid] = object{
				"action":         action,
				"auto_limit":     autoLimit,
				"episode_order":  order,
				"skip_completed": skipDone != 0,
				"auto_continue":  autoCont != 0,
			}
		}
		if err := rows.Err(); err != nil {
			return err
		}
		for uid, prefs := range grouped {
			if !imp.opts.dryRun {
				raw, _ := json.Marshal(prefs)
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_queue_prefs(user_id,preferences) VALUES($1,$2)
					ON CONFLICT(user_id) DO UPDATE SET preferences=excluded.preferences`, uid, raw); err != nil {
					return err
				}
			}
		}
		imp.record("podcasts", "podcast_queue_prefs", src, len(grouped), sk, "grouped per user JSONB")
	}

	if ok, err := imp.sqliteHasTable(ctx, "podcast_search_settings"); err != nil {
		return err
	} else if ok {
		var raw sql.NullString
		var filter bool
		var version int
		err := imp.sdb.QueryRowContext(ctx, "SELECT regions,filter_explicit,version FROM podcast_search_settings WHERE id=1").Scan(&raw, &filter, &version)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		if err == nil {
			regions, err := normalizeDirectoryRegions(strings.Split(raw.String, ","))
			if err != nil {
				return fmt.Errorf("podcast_search_settings: %w", err)
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, "UPDATE podcast_search_settings SET regions=$1,filter_explicit=$2,version=$3", regions, filter, version); err != nil {
					return err
				}
			}
			imp.record("podcasts", "podcast_search_settings", 1, 1, 0, "")
		}
	}

	// Playback settings
	if ok, _ := imp.sqliteHasTable(ctx, "podcast_playback_settings"); ok {
		src := imp.queryCount(ctx, "podcast_playback_settings")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, auto_cache_current, prefetch_next, network_policy, version FROM podcast_playback_settings`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, netPol string
			var autoCache, prefetch, ver int
			if err := rows.Scan(&uid, &autoCache, &prefetch, &netPol, &ver); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO podcast_playback_settings(user_id,auto_cache_current,prefetch_next,network_policy,version)
					VALUES($1,$2,$3,$4,$5)
					ON CONFLICT(user_id) DO UPDATE SET auto_cache_current=excluded.auto_cache_current,
					prefetch_next=excluded.prefetch_next,network_policy=excluded.network_policy,version=excluded.version`,
					uid, autoCache != 0, prefetch != 0, netPol, ver); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("podcasts", "podcast_playback_settings", src, n, sk, "")
	}
	if !imp.opts.dryRun {
		_, err := tx.Exec(ctx, normalizeImportedPodcasts)
		return err
	}
	return nil
}

// --- Domain 8: Books, Progress, Bookmarks, Annotations, PDF Ink & Notes ---

func (imp *sqliteImporter) migrateBooks(ctx context.Context, tx pgx.Tx) error {
	if ok, _ := imp.sqliteHasTable(ctx, "book_libraries"); ok {
		src := imp.queryCount(ctx, "book_libraries")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, name, managed_root, storage_mode, default_access, book_rules_json, auto_pair, version, external_metadata_mode, ignore_patterns_json FROM book_libraries ORDER BY id`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n := 0
		for rows.Next() {
			var id, name, managedRoot, storageMode, defAccess, rulesJSON, extMode, ignoreJSON string
			var autoPair, ver int
			if err := rows.Scan(&id, &name, &managedRoot, &storageMode, &defAccess, &rulesJSON, &autoPair, &ver, &extMode, &ignoreJSON); err != nil {
				return err
			}
			imp.bookLibs[id] = managedRoot
			imp.blIDs[id] = true
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO book_libraries(id,name,auto_pair,version,external_metadata_mode,ignore_patterns,book_rules,storage_mode,managed_root)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)
					ON CONFLICT(id) DO UPDATE SET name=excluded.name,
					auto_pair=excluded.auto_pair,version=excluded.version,external_metadata_mode=excluded.external_metadata_mode,
					ignore_patterns=excluded.ignore_patterns,book_rules=excluded.book_rules,storage_mode=excluded.storage_mode,managed_root=excluded.managed_root`,
					id, name, autoPair != 0, ver, extMode, jsonRawOr(ignoreJSON, "[]"),
					jsonRawOr(rulesJSON, "{}"), storageMode, ""); err != nil {
					return err
				}
				if _, err := tx.Exec(ctx, `INSERT INTO book_library_grants(library_id,user_id)
				 SELECT $1,id FROM users WHERE profile='user' AND $2 IN ('all','public') ON CONFLICT DO NOTHING`, id, defAccess); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "book_libraries", src, n, 0, "")
	}

	if ok, _ := imp.sqliteHasTable(ctx, "book_library_access"); ok {
		src := imp.queryCount(ctx, "book_library_access")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT library_id, user_id FROM book_library_access`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var lid, uid string
			if err := rows.Scan(&lid, &uid); err != nil {
				return err
			}
			if !imp.blIDs[lid] || !imp.userIDs[uid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO book_library_grants(library_id,user_id) VALUES($1,$2) ON CONFLICT DO NOTHING`, lid, uid); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "book_library_grants", src, n, sk, "")
	}

	// Keep Python's exact block boundaries: annotations use offsets into them.
	type ebRow struct {
		format, managedPath, sha256, revision, cacheKey string
		totalChars                                      int
		chapters                                        []bookChapter
	}
	ebooks := map[string]*ebRow{}
	rows, err := imp.sdb.QueryContext(ctx, `SELECT e.book_id,e.format,e.managed_path,e.sha256,e.total_chars,coalesce(e.cache_key,''),c.spine_index,c.title,c.level,c.block_count
		FROM book_ebooks e LEFT JOIN book_ebook_chapters c ON c.book_id=e.book_id ORDER BY e.book_id,c.spine_index`)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var id, key string
		var spine, level, blocks sql.NullInt64
		var title sql.NullString
		var ebook ebRow
		if err := rows.Scan(&id, &ebook.format, &ebook.managedPath, &ebook.sha256, &ebook.totalChars, &key, &spine, &title, &level, &blocks); err != nil {
			return err
		}
		if ebooks[id] == nil {
			ebook.cacheKey = key
			ebook.revision = key[strings.LastIndex(key, "-")+1:]
			ebooks[id] = &ebook
		}
		if !spine.Valid {
			continue
		}
		chapter := bookChapter{Title: title.String, Level: int(level.Int64), Blocks: []bookBlock{}}
		if ebook.format != "pdf" && blocks.Int64 > 0 {
			if !filepath.IsLocal(key) || filepath.Base(key) != key {
				return errors.New("invalid book cache key")
			}
			raw, err := os.ReadFile(filepath.Join(imp.opts.dataDir, "book_cache", key, fmt.Sprintf("%d.json", spine.Int64)))
			if err != nil {
				return fmt.Errorf("read cached chapter %d: %w", spine.Int64, err)
			}
			if err = json.Unmarshal(raw, &chapter); err != nil {
				return err
			}
			if int64(len(chapter.Blocks)) != blocks.Int64 {
				return fmt.Errorf("incomplete chapter %d", spine.Int64)
			}
		}
		entry := ebooks[id]
		entry.chapters = append(entry.chapters, chapter)
	}
	if err := rows.Err(); err != nil {
		return err
	}

	if ok, _ := imp.sqliteHasTable(ctx, "books"); ok {
		src := imp.queryCount(ctx, "books")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, library_id, managed_dir, title, subtitle, authors_json, narrators_json,
			series_name, series_index, publisher, published_year, language, isbn10, isbn13, description, tags_json,
			cover_path, metadata_version FROM books ORDER BY id`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, lid, managedDir, title, authorsJSON, narratorsJSON, tagsJSON string
			var subtitle, seriesName, publisher, lang, isbn10, isbn13, desc, coverPath sql.NullString
			var seriesIdx sql.NullFloat64
			var pubYear sql.NullInt64
			var metaVer int
			if err := rows.Scan(&id, &lid, &managedDir, &title, &subtitle, &authorsJSON, &narratorsJSON,
				&seriesName, &seriesIdx, &publisher, &pubYear, &lang, &isbn10, &isbn13, &desc, &tagsJSON,
				&coverPath, &metaVer); err != nil {
				return err
			}
			if !imp.blIDs[lid] {
				sk++
				continue
			}
			imp.bookIDs[id] = true
			libRoot := imp.bookLibs[lid]
			eb, hasEB := ebooks[id]
			remappedPath, sha := "", ""
			totalChars := 0
			if hasEB {
				sha = eb.sha256
				totalChars = eb.totalChars
				cand := imp.resolveMediaCandidate(
					eb.managedPath,
					filepath.Join(libRoot, eb.managedPath),
					filepath.Join(libRoot, managedDir, eb.managedPath),
				)
				ext := "." + eb.format
				if eb.format == "" {
					ext = filepath.Ext(eb.managedPath)
				}
				dstRel := filepath.ToSlash(filepath.Join("books", lid, id, "ebook"+ext))
				if rel, cerr := imp.transferMedia(cand, dstRel); cerr != nil {
					return cerr
				} else if rel != "" {
					remappedPath = rel
				} else {
					remappedPath = dstRel
				}
			}
			var covDst *string
			if coverPath.Valid && coverPath.String != "" {
				covCand := imp.resolveMediaCandidate(
					coverPath.String,
					filepath.Join(libRoot, coverPath.String),
					filepath.Join(libRoot, managedDir, coverPath.String),
				)
				if covCand != "" {
					ext := filepath.Ext(covCand)
					if ext == "" {
						ext = ".jpg"
					}
					if rel, cerr := imp.transferMedia(covCand, filepath.ToSlash(filepath.Join("books", lid, id, "cover"+ext))); cerr != nil {
						return cerr
					} else if rel != "" {
						covDst = &rel
					}
				}
			}
			chapters := []bookChapter{}
			revision := "go1"
			if hasEB {
				chapters = append(chapters, eb.chapters...)
				revision = stringOr(eb.revision, revision)
			}
			extra := object{
				"subtitle":       nullStringPtr(subtitle),
				"narrators":      jsonStringSlice(narratorsJSON),
				"series_name":    nullStringPtr(seriesName),
				"publisher":      nullStringPtr(publisher),
				"published_year": nullableInt64(pubYear),
				"language":       nullStringPtr(lang),
				"isbn10":         nullStringPtr(isbn10),
				"isbn13":         nullStringPtr(isbn13),
				"description":    nullStringPtr(desc),
				"tags":           jsonStringSlice(tagsJSON),
			}
			if seriesIdx.Valid {
				extra["series_index"] = seriesIdx.Float64
			}
			if !imp.opts.dryRun {
				chRaw, _ := json.Marshal(chapters)
				exRaw, _ := json.Marshal(extra)
				if _, err := tx.Exec(ctx, `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars,extra_metadata,metadata_version,cover_path,reader_revision)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12)
					ON CONFLICT(id) DO UPDATE SET reader_revision=excluded.reader_revision,title=excluded.title,authors=excluded.authors,path=excluded.path,
					sha256=excluded.sha256,chapters=excluded.chapters,total_chars=excluded.total_chars,
					extra_metadata=excluded.extra_metadata,metadata_version=excluded.metadata_version,cover_path=excluded.cover_path`,
					id, lid, title, jsonRawOr(authorsJSON, "[]"), remappedPath, sha, chRaw, totalChars, exRaw, metaVer, covDst, revision); err != nil {
					return err
				}
			}
			if hasEB && eb.format == "epub" {
				for _, chapter := range chapters {
					for _, block := range chapter.Blocks {
						if block.ImageKey == nil || *block.ImageKey == "" {
							continue
						}
						key := *block.ImageKey
						if filepath.Base(key) != key || !strings.HasSuffix(key, ".jpg") {
							return errors.New("invalid ebook asset key")
						}
						data, err := os.ReadFile(filepath.Join(imp.opts.dataDir, "book_cache", eb.cacheKey, key))
						if err != nil {
							return err
						}
						if tx != nil {
							if _, err = tx.Exec(ctx, `INSERT INTO book_ebook_assets(book_id,asset_key,data) VALUES ($1,$2,$3)
								ON CONFLICT(book_id,asset_key) DO UPDATE SET data=excluded.data`, id, key, data); err != nil {
								return err
							}
						}
					}
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "books", src, n, sk, "")
	}

	// Audiobook files
	if ok, _ := imp.sqliteHasTable(ctx, "book_audiobook_files"); ok {
		src := imp.queryCount(ctx, "book_audiobook_files")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT f.book_id,f.file_index,f.managed_path,f.relative_name,f.duration_ms,f.codec,f.file_size,f.start_book_ms,f.sha256,b.library_id,
			(SELECT json_group_array(json_object('title',title,'section_title',section_title,'hidden',json(iif(hidden,'true','false')),
			  'start_file_ms',start_file_ms,'end_file_ms',end_file_ms) ORDER BY chapter_index)
			 FROM book_audiobook_chapters c WHERE c.book_id=f.book_id AND c.file_index=f.file_index)
			FROM book_audiobook_files f JOIN books b ON b.id=f.book_id ORDER BY f.book_id,f.file_index`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var bid, mp, relName, sha, lid, chapterJSON string
			var codec sql.NullString
			var fileIdx int
			var durMS, fileSize, startMS int64
			if err := rows.Scan(&bid, &fileIdx, &mp, &relName, &durMS, &codec, &fileSize, &startMS, &sha, &lid, &chapterJSON); err != nil {
				return err
			}
			if !imp.bookIDs[bid] {
				sk++
				continue
			}
			libRoot := imp.bookLibs[lid]
			cand := imp.resolveMediaCandidate(mp, filepath.Join(libRoot, mp))
			ext := filepath.Ext(relName)
			if ext == "" {
				ext = filepath.Ext(mp)
			}
			dstRel := filepath.ToSlash(filepath.Join("books", lid, bid, fmt.Sprintf("audio-%03d%s", fileIdx, ext)))
			remapped, err := imp.transferMedia(cand, dstRel)
			if err != nil {
				return err
			}
			if remapped == "" {
				remapped = dstRel
			}
			var parts []bookAudioPart
			if err = json.Unmarshal([]byte(chapterJSON), &parts); err != nil {
				return err
			}
			c := bookAudioPart{Title: strings.TrimSuffix(relName, ext)}
			if len(parts) == 1 && parts[0].Start == 0 && parts[0].End == durMS {
				c = parts[0]
				parts = parts[:0]
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,section_title,hidden,source_sha256,embedded_chapters)
					VALUES($1,$2,$3,$4,0,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15)
					ON CONFLICT(book_id,file_index) DO UPDATE SET managed_path=excluded.managed_path,duration_ms=excluded.duration_ms,chapter_title=excluded.chapter_title,section_title=excluded.section_title,hidden=excluded.hidden,source_sha256=excluded.source_sha256,embedded_chapters=excluded.embedded_chapters`,
					bid, fileIdx, fmt.Sprintf("import:%d:%s", fileIdx, sha), fileSize, remapped, relName, durMS, stringOr(codec.String, "audio"), fileSize, startMS, c.Title, c.Section, c.Hidden, sha, parts); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "book_audiobook_files", src, n, sk, "")
	}

	// Reading progress
	if ok, _ := imp.sqliteHasTable(ctx, "book_reading_progress"); ok {
		src := imp.queryCount(ctx, "book_reading_progress")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, book_id, spine_index, block_index, char_offset, chapter_title, overall_ratio, reading_mode, completed, version, session_id, device_id, sequence, updated_at FROM book_reading_progress`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, bid, mode, sessID, devID string
			var chTitle sql.NullString
			var spine, block, offset, completed, ver, seq int
			var ratio, updatedAt float64
			if err := rows.Scan(&uid, &bid, &spine, &block, &offset, &chTitle, &ratio, &mode, &completed, &ver, &sessID, &devID, &seq, &updatedAt); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.bookIDs[bid] {
				sk++
				continue
			}
			state := object{
				"book_id":       bid,
				"spine_index":   spine,
				"block_index":   block,
				"char_offset":   offset,
				"chapter_title": nullStringPtr(chTitle),
				"overall_ratio": ratio,
				"reading_mode":  mode,
				"completed":     completed != 0,
				"version":       ver,
				"session_id":    sessID,
				"device_id":     devID,
				"sequence":      seq,
				"updated_at":    updatedAt,
			}
			if !imp.opts.dryRun {
				raw, _ := json.Marshal(state)
				if _, err := tx.Exec(ctx, `INSERT INTO book_reading_progress(book_id,user_id,state,version,session_id,device_id,sequence)
					VALUES($1,$2,$3,$4,$5,$6,$7)
					ON CONFLICT(book_id,user_id) DO UPDATE SET state=excluded.state,version=excluded.version,
					session_id=excluded.session_id,device_id=excluded.device_id,sequence=excluded.sequence`,
					bid, uid, raw, ver, sessID, devID, seq); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "book_reading_progress", src, n, sk, "")
	}

	// Listening progress
	if ok, _ := imp.sqliteHasTable(ctx, "book_listening_progress"); ok {
		src := imp.queryCount(ctx, "book_listening_progress")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, book_id, chapter_index, chapter_position_ms, book_position_ms, playback_rate, completed, version, session_id, device_id, sequence, updated_at FROM book_listening_progress`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var uid, bid, sessID, devID string
			var chIdx, completed, ver, seq int
			var chPos, bookPos int64
			var rate, updatedAt float64
			if err := rows.Scan(&uid, &bid, &chIdx, &chPos, &bookPos, &rate, &completed, &ver, &sessID, &devID, &seq, &updatedAt); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.bookIDs[bid] {
				sk++
				continue
			}
			state := object{
				"book_id":             bid,
				"chapter_index":       chIdx,
				"chapter_position_ms": chPos,
				"book_position_ms":    bookPos,
				"playback_rate":       rate,
				"completed":           completed != 0,
				"version":             ver,
				"session_id":          sessID,
				"device_id":           devID,
				"sequence":            seq,
				"updated_at":          updatedAt,
			}
			if !imp.opts.dryRun {
				raw, _ := json.Marshal(state)
				if _, err := tx.Exec(ctx, `INSERT INTO book_listening_progress(book_id,user_id,state,version,session_id,device_id,sequence)
					VALUES($1,$2,$3,$4,$5,$6,$7)
					ON CONFLICT(book_id,user_id) DO UPDATE SET state=excluded.state,version=excluded.version,
					session_id=excluded.session_id,device_id=excluded.device_id,sequence=excluded.sequence`,
					bid, uid, raw, ver, sessID, devID, seq); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "book_listening_progress", src, n, sk, "")
	}

	// Bookmarks -> book_personal_items (kind='bookmarks')
	if ok, _ := imp.sqliteHasTable(ctx, "book_bookmarks"); ok {
		src := imp.queryCount(ctx, "book_bookmarks")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, book_id, kind, spine_index, block_index, char_offset, chapter_index, position_ms, excerpt, note, created_at, updated_at FROM book_bookmarks`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, uid, bid, kind string
			var spine, block, offset, chIdx, posMS sql.NullInt64
			var excerpt, note sql.NullString
			var cat, uat float64
			if err := rows.Scan(&id, &uid, &bid, &kind, &spine, &block, &offset, &chIdx, &posMS, &excerpt, &note, &cat, &uat); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.bookIDs[bid] {
				sk++
				continue
			}
			state := object{
				"id":            id,
				"book_id":       bid,
				"kind":          kind,
				"spine_index":   nullableInt64(spine),
				"block_index":   nullableInt64(block),
				"char_offset":   nullableInt64(offset),
				"chapter_index": nullableInt64(chIdx),
				"position_ms":   nullableInt64(posMS),
				"excerpt":       nullStringPtr(excerpt),
				"note":          nullStringPtr(note),
				"created_at":    cat,
				"updated_at":    uat,
			}
			if !imp.opts.dryRun {
				raw, _ := json.Marshal(state)
				if _, err := tx.Exec(ctx, `INSERT INTO book_personal_items(id,user_id,book_id,kind,state,created_at)
					VALUES($1,$2,$3,'bookmarks',$4,$5)
					ON CONFLICT(id) DO UPDATE SET state=excluded.state`,
					id, uid, bid, raw, time.Unix(int64(cat), 0).UTC()); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "book_bookmarks", src, n, sk, "-> book_personal_items(bookmarks)")
	}

	// Annotations -> book_personal_items (kind='annotations')
	if ok, _ := imp.sqliteHasTable(ctx, "book_annotations"); ok {
		src := imp.queryCount(ctx, "book_annotations")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, book_id, spine_index, start_block_index, start_char_offset, end_block_index, end_char_offset, selected_text, note, color, created_at, updated_at FROM book_annotations`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, uid, bid, selected, color string
			var spine, sb, so, eb, eo int
			var note sql.NullString
			var cat, uat float64
			if err := rows.Scan(&id, &uid, &bid, &spine, &sb, &so, &eb, &eo, &selected, &note, &color, &cat, &uat); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.bookIDs[bid] {
				sk++
				continue
			}
			state := object{
				"id":                id,
				"book_id":           bid,
				"spine_index":       spine,
				"start_block_index": sb,
				"start_char_offset": so,
				"end_block_index":   eb,
				"end_char_offset":   eo,
				"selected_text":     selected,
				"note":              nullStringPtr(note),
				"color":             color,
				"created_at":        cat,
				"updated_at":        uat,
			}
			if !imp.opts.dryRun {
				raw, _ := json.Marshal(state)
				if _, err := tx.Exec(ctx, `INSERT INTO book_personal_items(id,user_id,book_id,kind,state,created_at)
					VALUES($1,$2,$3,'annotations',$4,$5)
					ON CONFLICT(id) DO UPDATE SET state=excluded.state`,
					id, uid, bid, raw, time.Unix(int64(cat), 0).UTC()); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "book_annotations", src, n, sk, "-> book_personal_items(annotations)")
	}

	// PDF ink (schema 86 & 87)
	if ok, _ := imp.sqliteHasTable(ctx, "book_pdf_ink"); ok {
		src := imp.queryCount(ctx, "book_pdf_ink")
		hasSrcFmt, _ := imp.sqliteHasColumn(ctx, "book_pdf_ink", "format")
		pgHasFmt := false
		if !imp.opts.dryRun {
			pgHasFmt, _ = pgHasColumn(ctx, tx, "book_pdf_ink", "format")
		}
		query := `SELECT book_id, user_id, sha256, page, strokes_json, version, 'google_ink_v1' FROM book_pdf_ink`
		if hasSrcFmt {
			query = `SELECT book_id, user_id, sha256, page, strokes_json, version, format FROM book_pdf_ink`
		}
		rows, err := imp.sdb.QueryContext(ctx, query)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var bid, uid, sha, strokes, format string
			var page, ver int
			if err := rows.Scan(&bid, &uid, &sha, &page, &strokes, &ver, &format); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !imp.bookIDs[bid] {
				sk++
				continue
			}
			if format == "" {
				format = "google_ink_v1"
			}
			if !imp.opts.dryRun {
				if pgHasFmt {
					if _, err := tx.Exec(ctx, `INSERT INTO book_pdf_ink(book_id,user_id,sha256,page,strokes_json,version,format)
						VALUES($1,$2,$3,$4,$5,$6,$7)
						ON CONFLICT(book_id,user_id,sha256,page) DO UPDATE SET strokes_json=excluded.strokes_json,version=excluded.version,format=excluded.format`,
						bid, uid, sha, page, jsonRawOr(strokes, "[]"), ver, format); err != nil {
						return err
					}
				} else {
					if _, err := tx.Exec(ctx, `INSERT INTO book_pdf_ink(book_id,user_id,sha256,page,strokes_json,version)
						VALUES($1,$2,$3,$4,$5,$6)
						ON CONFLICT(book_id,user_id,sha256,page) DO UPDATE SET strokes_json=excluded.strokes_json,version=excluded.version`,
						bid, uid, sha, page, jsonRawOr(strokes, "[]"), ver); err != nil {
						return err
					}
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("books", "book_pdf_ink", src, n, sk, "")
	}

	// PDF ink notes (schema 87)
	if ok, _ := imp.sqliteHasTable(ctx, "book_pdf_ink_notes"); ok {
		src := imp.queryCount(ctx, "book_pdf_ink_notes")
		pgExists := imp.opts.dryRun
		if !imp.opts.dryRun {
			pgExists, _ = pgHasTable(ctx, tx, "book_pdf_ink_notes")
		}
		if !pgExists {
			imp.record("books", "book_pdf_ink_notes", src, 0, src, "target PG table missing")
		} else {
			rows, err := imp.sdb.QueryContext(ctx, `SELECT book_id, user_id, sha256, page, language, ink_version, recognized_text, manual_text, bboxes_json, updated_at FROM book_pdf_ink_notes`)
			if err != nil {
				return err
			}
			defer rows.Close()
			n, sk := 0, 0
			for rows.Next() {
				var bid, uid, sha, lang, recognized string
				var manual, bboxes sql.NullString
				var page, inkVer int
				var updatedAt float64
				if err := rows.Scan(&bid, &uid, &sha, &page, &lang, &inkVer, &recognized, &manual, &bboxes, &updatedAt); err != nil {
					return err
				}
				if !imp.userIDs[uid] || !imp.bookIDs[bid] {
					sk++
					continue
				}
				if !imp.opts.dryRun {
					var bb any
					if bboxes.Valid && json.Valid([]byte(bboxes.String)) {
						bb = json.RawMessage(bboxes.String)
					}
					if _, err := tx.Exec(ctx, `INSERT INTO book_pdf_ink_notes(book_id,user_id,sha256,page,language,ink_version,recognized_text,manual_text,bboxes_json,updated_at)
						VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)
						ON CONFLICT(book_id,user_id,sha256,page) DO UPDATE SET language=excluded.language,ink_version=excluded.ink_version,
						recognized_text=excluded.recognized_text,manual_text=excluded.manual_text,bboxes_json=excluded.bboxes_json,updated_at=excluded.updated_at`,
						bid, uid, sha, page, lang, inkVer, recognized, nullStringPtr(manual), bb, updatedAt); err != nil {
						return err
					}
				}
				n++
			}
			if err := rows.Err(); err != nil {
				return err
			}
			imp.record("books", "book_pdf_ink_notes", src, n, sk, "")
		}
	}

	// User note settings (schema 87)
	if ok, _ := imp.sqliteHasTable(ctx, "user_note_settings"); ok {
		src := imp.queryCount(ctx, "user_note_settings")
		pgExists := imp.opts.dryRun
		if !imp.opts.dryRun {
			pgExists, _ = pgHasTable(ctx, tx, "user_note_settings")
		}
		if !pgExists {
			imp.record("books", "user_note_settings", src, 0, src, "target PG table missing")
		} else {
			rows, err := imp.sdb.QueryContext(ctx, `SELECT user_id, sync_recognized_notes, allow_worker_note_processing, updated_at FROM user_note_settings`)
			if err != nil {
				return err
			}
			defer rows.Close()
			n, sk := 0, 0
			for rows.Next() {
				var uid string
				var syncNotes, allowWorker int
				var updatedAt float64
				if err := rows.Scan(&uid, &syncNotes, &allowWorker, &updatedAt); err != nil {
					return err
				}
				if !imp.userIDs[uid] {
					sk++
					continue
				}
				if !imp.opts.dryRun {
					if _, err := tx.Exec(ctx, `INSERT INTO user_note_settings(user_id,sync_recognized_notes,allow_worker_note_processing,updated_at)
						VALUES($1,$2,$3,$4)
						ON CONFLICT(user_id) DO UPDATE SET sync_recognized_notes=excluded.sync_recognized_notes,
						allow_worker_note_processing=excluded.allow_worker_note_processing,updated_at=excluded.updated_at`,
						uid, syncNotes != 0, allowWorker != 0, updatedAt); err != nil {
						return err
					}
				}
				n++
			}
			if err := rows.Err(); err != nil {
				return err
			}
			imp.record("books", "user_note_settings", src, n, sk, "")
		}
	}

	if ok, _ := imp.sqliteHasTable(ctx, "book_metadata_settings"); ok {
		var itunes, ol, gb int
		if err := imp.sdb.QueryRowContext(ctx, `SELECT itunes, openlibrary, google_books FROM book_metadata_settings WHERE id=1`).Scan(&itunes, &ol, &gb); err == nil {
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO book_metadata_settings(id,itunes,openlibrary,google_books) VALUES(1,$1,$2,$3)
					ON CONFLICT(id) DO UPDATE SET itunes=excluded.itunes,openlibrary=excluded.openlibrary,google_books=excluded.google_books`,
					itunes != 0, ol != 0, gb != 0); err != nil {
					return err
				}
			}
			imp.record("books", "book_metadata_settings", 1, 1, 0, "")
		}
	}
	return nil
}

// --- Domain 9: Assistant Data ---

func (imp *sqliteImporter) migrateAssistant(ctx context.Context, tx pgx.Tx) error {
	// Connections + secrets
	if ok, _ := imp.sqliteHasTable(ctx, "agent_connections"); ok {
		src := imp.queryCount(ctx, "agent_connections")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, name, scope, base_url, model, timeout, secret_ref, shared, background_allowed, daily_call_budget, enabled, version, created_at, options FROM agent_connections`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk, secretsCopied := 0, 0, 0
		for rows.Next() {
			var id, uid, name, scope, baseURL, model, createdAt, options string
			var secretRef sql.NullString
			var timeout, shared, bgAllowed, budget, enabled, version int
			if err := rows.Scan(&id, &uid, &name, &scope, &baseURL, &model, &timeout, &secretRef, &shared, &bgAllowed, &budget, &enabled, &version, &createdAt, &options); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			var refPtr *string
			if secretRef.Valid && secretRef.String != "" {
				copied, cerr := imp.copySecretFile(secretRef.String)
				if cerr != nil {
					return fmt.Errorf("copy agent secret %s: %w", secretRef.String, cerr)
				}
				if copied {
					v := secretRef.String
					refPtr = &v
					secretsCopied++
				}
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_connections(id,user_id,name,base_url,model,secret_ref,timeout,daily_call_budget,enabled,options,version,created_at,scope,shared,background_allowed)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15)
					ON CONFLICT(id) DO UPDATE SET name=excluded.name,base_url=excluded.base_url,model=excluded.model,
					secret_ref=excluded.secret_ref,timeout=excluded.timeout,daily_call_budget=excluded.daily_call_budget,
					enabled=excluded.enabled,options=excluded.options,version=excluded.version,scope=excluded.scope,
					shared=excluded.shared,background_allowed=excluded.background_allowed`,
					id, uid, name, baseURL, model, refPtr, timeout, budget, enabled != 0, jsonRawOr(options, "{}"), version,
					parseSQLiteTime(sql.NullString{String: createdAt, Valid: true}, time.Now().UTC()), scope, shared != 0, bgAllowed != 0); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_connections", src, n, sk, fmt.Sprintf("secrets copied=%d", secretsCopied))
	}

	// Conversations
	if ok, _ := imp.sqliteHasTable(ctx, "agent_conversations"); ok {
		src := imp.queryCount(ctx, "agent_conversations")
		scopeColumns := "'assistant', NULL"
		if imp.schemaVer >= 88 {
			scopeColumns = "scope, book_id"
		}
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, title, connection_id, created_at, updated_at, `+scopeColumns+` FROM agent_conversations ORDER BY id`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, uid, title, cat, uat, scope string
			var connID, bookID sql.NullString
			if err := rows.Scan(&id, &uid, &title, &connID, &cat, &uat, &scope, &bookID); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			imp.convIDs[id] = true
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_conversations(id,user_id,title,connection_id,created_at,updated_at,scope,book_id)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8)
					ON CONFLICT(id) DO UPDATE SET title=excluded.title,connection_id=excluded.connection_id,updated_at=excluded.updated_at,scope=excluded.scope,book_id=excluded.book_id`,
					id, uid, title, nullStringPtr(connID),
					parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC()),
					parseSQLiteTime(sql.NullString{String: uat, Valid: true}, time.Now().UTC()), scope, nullStringPtr(bookID)); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_conversations", src, n, sk, "")
	}

	// Runs
	if ok, _ := imp.sqliteHasTable(ctx, "agent_runs"); ok {
		src := imp.queryCount(ctx, "agent_runs")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, conversation_id, status, connection_id, error_code, draft_ids, created_at FROM agent_runs ORDER BY id`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, cid, status, draftIDs, cat string
			var connID, errCode sql.NullString
			if err := rows.Scan(&id, &cid, &status, &connID, &errCode, &draftIDs, &cat); err != nil {
				return err
			}
			if !imp.convIDs[cid] {
				sk++
				continue
			}
			imp.runIDs[id] = true
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_runs(id,conversation_id,created_at,status,connection_id,error_code,draft_ids)
					VALUES($1,$2,$3,$4,$5,$6,$7)
					ON CONFLICT(id) DO UPDATE SET status=excluded.status,error_code=excluded.error_code,draft_ids=excluded.draft_ids`,
					id, cid, parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC()),
					status, nullStringPtr(connID), nullStringPtr(errCode), jsonRawOr(draftIDs, "[]")); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_runs", src, n, sk, "")
	}

	// Messages (ensure synthetic run exists if message.run_id is NULL)
	if ok, _ := imp.sqliteHasTable(ctx, "agent_messages"); ok {
		src := imp.queryCount(ctx, "agent_messages")
		sources := "'[]'"
		if ok, _ := imp.sqliteHasTable(ctx, "agent_message_sources"); ok {
			sources = "COALESCE((SELECT sources FROM agent_message_sources WHERE message_id=agent_messages.id),'[]')"
		}
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, conversation_id, role, content, created_at, run_id, `+sources+` FROM agent_messages ORDER BY conversation_id, created_at, id`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		posByConv := map[string]int{}
		for rows.Next() {
			var id, cid, role, content, cat, refs string
			var runID sql.NullString
			if err := rows.Scan(&id, &cid, &role, &content, &cat, &runID, &refs); err != nil {
				return err
			}
			if !imp.convIDs[cid] || (role != "user" && role != "assistant") {
				sk++
				continue
			}
			rid := ""
			if runID.Valid && imp.runIDs[runID.String] {
				rid = runID.String
			} else {
				rid = "imported-run-" + cid
				if !imp.runIDs[rid] {
					imp.runIDs[rid] = true
					if !imp.opts.dryRun {
						if _, err := tx.Exec(ctx, `INSERT INTO go_agent_runs(id,conversation_id,status) VALUES($1,$2,'imported') ON CONFLICT DO NOTHING`, rid, cid); err != nil {
							return err
						}
					}
				}
			}
			pos := posByConv[cid]
			posByConv[cid] = pos + 1
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_messages(id,conversation_id,run_id,role,content,created_at,position,sources)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8::jsonb)
					ON CONFLICT(id) DO UPDATE SET content=excluded.content,position=excluded.position,sources=excluded.sources`,
					id, cid, rid, role, content, parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC()), pos, refs); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_messages", src, n, sk, "")
	}

	// Drafts
	if ok, _ := imp.sqliteHasTable(ctx, "agent_drafts"); ok {
		src := imp.queryCount(ctx, "agent_drafts")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, kind, title, payload, evidence, before_values, status, version, approved_version, result, idempotency_key, created_at, updated_at, revert_values, reverted_at, creation_key, creation_fingerprint, library_id FROM agent_drafts`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, uid, kind, title, payload, evidence, beforeVals, status, cat, uat string
			var version int
			var appVer sql.NullInt64
			var result, idemKey, revertVals, revertedAt, creationKey, creationFingerprint, library sql.NullString
			if err := rows.Scan(&id, &uid, &kind, &title, &payload, &evidence, &beforeVals, &status, &version, &appVer, &result, &idemKey, &cat, &uat, &revertVals, &revertedAt, &creationKey, &creationFingerprint, &library); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				var resJSON, revJSON any
				if creationKey.Valid && !creationFingerprint.Valid && version == 1 && json.Valid([]byte(payload)) {
					scope := library.String
					if kind == reviewKindBookTranscript {
						scope = ""
					}
					creationFingerprint = sql.NullString{String: agentCreationFingerprint(kind, scope, title, json.RawMessage(payload)), Valid: true}
				}
				if status == "approved" && (kind == "metadata_batch" || kind == albumDraftKind || kind == reviewKindBookTranscript) {
					// The migrated preview is a new document. Reopen it for review.
					status, appVer = "pending", sql.NullInt64{}
				}

				if result.Valid && json.Valid([]byte(result.String)) {
					resJSON = json.RawMessage(result.String)
				}
				if revertVals.Valid && json.Valid([]byte(revertVals.String)) {
					revJSON = json.RawMessage(revertVals.String)
				}
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,before_values,status,version,approved_version,result,idempotency_key,created_at,updated_at,revert_values,reverted_at,creation_key,creation_fingerprint)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16,$17,$18)
					ON CONFLICT(id) DO UPDATE SET status=excluded.status,version=excluded.version,result=excluded.result,updated_at=excluded.updated_at`,
					id, uid, kind, title, jsonRawOr(payload, "{}"), jsonRawOr(evidence, "[]"), jsonRawOr(beforeVals, "{}"),
					status, version, nullableInt64(appVer), resJSON, nullStringPtr(idemKey),
					parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC()),
					parseSQLiteTime(sql.NullString{String: uat, Valid: true}, time.Now().UTC()),
					revJSON, parseNullableTime(revertedAt), nullStringPtr(creationKey), nullStringPtr(creationFingerprint)); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_drafts", src, n, sk, "")
	}

	// Memories
	if ok, _ := imp.sqliteHasTable(ctx, "agent_memories"); ok {
		src := imp.queryCount(ctx, "agent_memories")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, content, version, created_at, updated_at FROM agent_memories`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, uid, content, cat, uat string
			var ver int
			if err := rows.Scan(&id, &uid, &content, &ver, &cat, &uat); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_memories(id,user_id,content,version,created_at,updated_at)
					VALUES($1,$2,$3,$4,$5,$6)
					ON CONFLICT(id) DO UPDATE SET content=excluded.content,version=excluded.version,updated_at=excluded.updated_at`,
					id, uid, content, ver,
					parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC()),
					parseSQLiteTime(sql.NullString{String: uat, Valid: true}, time.Now().UTC())); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_memories", src, n, sk, "")
	}

	// Tasks
	if ok, _ := imp.sqliteHasTable(ctx, "agent_tasks"); ok {
		src := imp.queryCount(ctx, "agent_tasks")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, library_id, status, stage, parameters, checkpoint, counts, results, error_code, version, created_at, updated_at,
			credential_id IS NULL AND schedule_key IS NULL, connection_version, schedule_key FROM agent_tasks`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, uid, status, stage, params, counts, results, cat, uat string
			var lid, errCode sql.NullString
			var checkpoint, ver int
			var interactive bool
			var connectionVersion sql.NullInt64
			var scheduleKey sql.NullString
			if err := rows.Scan(&id, &uid, &lid, &status, &stage, &params, &checkpoint, &counts, &results, &errCode, &ver, &cat, &uat,
				&interactive, &connectionVersion, &scheduleKey); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			var snapshot struct {
				IDs      []string `json:"track_ids"`
				ManualAI bool     `json:"_manual_ai_authorized"`
			}
			if json.Unmarshal([]byte(params), &snapshot) != nil || snapshot.IDs == nil || checkpoint < 0 || checkpoint > len(snapshot.IDs) {
				return fmt.Errorf("agent_tasks %s: invalid track snapshot or checkpoint", id)
			}
			if status == "running" || status == "queued" || status == "cancel_requested" || status == "retry_wait" {
				status = "interrupted"
			}
			scheduleID, _, _ := strings.Cut(scheduleKey.String, ":")
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_tasks(id,user_id,library_id,status,stage,parameters,track_ids,checkpoint,counts,results,error_code,version,created_at,updated_at,schedule_id)
					VALUES($1,$2,$3,$4,$5,$6::jsonb || jsonb_build_object('_manual_ai_authorized',$14::boolean,'_connection_version',$15::integer),
						'{}'::text[],$7,$8,$9,$10,$11,$12,$13,nullif($16,''))
					ON CONFLICT(id) DO NOTHING`,
					id, uid, lid.String, status, stage, params, checkpoint,
					counts, results, nullStringPtr(errCode), ver,
					parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC()),
					parseSQLiteTime(sql.NullString{String: uat, Valid: true}, time.Now().UTC()), interactive && snapshot.ManualAI, connectionVersion, scheduleID); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_tasks", src, n, sk, "")
		if !imp.opts.dryRun {
			if _, err := tx.Exec(ctx, normalizeImportedInspections); err != nil {
				return err
			}
		}
	}

	// Schedules
	if ok, _ := imp.sqliteHasTable(ctx, "agent_schedules"); ok {
		src := imp.queryCount(ctx, "agent_schedules")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, library_id, name, enabled, interval_hours, timezone, parameters, next_run_at, version, created_at FROM agent_schedules`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, uid, name, tz, params, nextRun, cat string
			var lid sql.NullString
			var enabled, intervalH, ver int
			if err := rows.Scan(&id, &uid, &lid, &name, &enabled, &intervalH, &tz, &params, &nextRun, &ver, &cat); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_schedules(id,user_id,library_id,name,enabled,interval_hours,timezone,parameters,next_run_at,version,created_at,updated_at)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$11)
					ON CONFLICT(id) DO UPDATE SET name=excluded.name,enabled=excluded.enabled,interval_hours=excluded.interval_hours,parameters=excluded.parameters`,
					id, uid, lid.String, name, enabled != 0, intervalH, tz, jsonRawOr(params, "{}"),
					parseNullableTime(sql.NullString{String: nextRun, Valid: nextRun != ""}), ver,
					parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC())); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_schedules", src, n, sk, "")
	}

	// Telegram targets (repack Python plaintext bot_token + chat_id/topic_id into Go JSON secret format)
	if ok, _ := imp.sqliteHasTable(ctx, "agent_telegram_targets"); ok {
		src := imp.queryCount(ctx, "agent_telegram_targets")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT id, user_id, name, chat_id, topic_id, secret_ref, proxy_mode, enabled, verified, version, created_at, deleted_at FROM agent_telegram_targets`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var id, uid, name, chatID, secretRef, proxyMode, cat string
			var topicID sql.NullInt64
			var deletedAt sql.NullString
			var enabled, verified, ver int
			if err := rows.Scan(&id, &uid, &name, &chatID, &topicID, &secretRef, &proxyMode, &enabled, &verified, &ver, &cat, &deletedAt); err != nil {
				return err
			}
			if !imp.userIDs[uid] || !validSecretRef(secretRef) {
				sk++
				continue
			}
			rawToken, err := os.ReadFile(filepath.Join(imp.opts.dataDir, "agent-secrets", secretRef))
			if err != nil {
				sk++
				continue
			}
			secretPayload := object{"bot_token": strings.TrimSpace(string(rawToken)), "chat_id": chatID}
			if topicID.Valid {
				secretPayload["topic_id"] = topicID.Int64
			}
			encoded, _ := json.Marshal(secretPayload)
			if err := imp.writeSecretBytes(secretRef, encoded); err != nil {
				return err
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_telegram_targets(id,user_id,name,secret_ref,proxy_mode,group_chat,enabled,verified,version,created_at,deleted_at)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)
					ON CONFLICT(id) DO UPDATE SET name=excluded.name,secret_ref=excluded.secret_ref,proxy_mode=excluded.proxy_mode,enabled=excluded.enabled,verified=excluded.verified`,
					id, uid, name, secretRef, proxyMode, strings.HasPrefix(chatID, "-"),
					enabled != 0, verified != 0, ver,
					parseSQLiteTime(sql.NullString{String: cat, Valid: true}, time.Now().UTC()),
					parseNullableTime(deletedAt)); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_telegram_targets", src, n, sk, "secrets repacked to Go JSON")
	}

	// Endpoint policy
	if ok, _ := imp.sqliteHasTable(ctx, "agent_policy"); ok {
		var hostsJSON string
		var allowPriv int
		if err := imp.sdb.QueryRowContext(ctx, `SELECT allowed_hosts, allow_private FROM agent_policy WHERE id=1`).Scan(&hostsJSON, &allowPriv); err == nil {
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_endpoint_policy(singleton,allowed_hosts,allow_private)
					VALUES(true,$1,$2)
					ON CONFLICT(singleton) DO UPDATE SET allowed_hosts=excluded.allowed_hosts,allow_private=excluded.allow_private`,
					jsonStringSlice(hostsJSON), allowPriv != 0); err != nil {
					return err
				}
			}
			imp.record("assistant", "go_agent_endpoint_policy", 1, 1, 0, "")
		}
	}

	// Assistant preferences
	if ok, _ := imp.sqliteHasTable(ctx, "agent_preferences"); ok {
		src := imp.queryCount(ctx, "agent_preferences")
		rows, err := imp.sdb.QueryContext(ctx, `SELECT p.user_id,p.value,u.profile FROM agent_preferences p JOIN users u ON u.id=p.user_id`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk, policies := 0, 0, 0
		for rows.Next() {
			var uid, val, profile string
			if err := rows.Scan(&uid, &val, &profile); err != nil {
				return err
			}
			if !imp.userIDs[uid] {
				sk++
				continue
			}
			prefs, err := sqliteAssistantPreferences(val, profile)
			if err != nil {
				return fmt.Errorf("agent_preferences %s: %w", uid, err)
			}
			if prefs.Policy != nil {
				policies++
			}
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_assistant_preferences(user_id,retention_days,context_summary,long_term_memory,chat_max_calls)
					VALUES($1,$2,$3,$4,$5)
					ON CONFLICT(user_id) DO UPDATE SET retention_days=excluded.retention_days,context_summary=excluded.context_summary,
					long_term_memory=excluded.long_term_memory,chat_max_calls=excluded.chat_max_calls`, uid, prefs.Retention, prefs.Summary, prefs.Memory, prefs.MaxCalls); err != nil {
					return err
				}
				if _, err := tx.Exec(ctx, `INSERT INTO go_agent_notification_preferences(user_id,settings)
					VALUES($1,$2) ON CONFLICT DO NOTHING`, uid, prefs.agentNotificationSettings); err != nil {
					return err
				}
				if p := prefs.Policy; p != nil {
					if _, err := tx.Exec(ctx, `INSERT INTO go_agent_application_policies(user_id,mode,kinds,version)
						VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, uid, p.Mode, p.Kinds, p.Version); err != nil {
						return err
					}
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("assistant", "go_agent_assistant_preferences", src, n, sk, "")
		imp.record("assistant", "go_agent_notification_preferences", src, n, sk, "")
		imp.record("assistant", "go_agent_application_policies", policies, policies, 0, "")
	}
	return nil
}

// --- Domain 10: Provider Settings, Plugin Settings & Instance Settings ---

// Python stores provider credentials, per-plugin settings and Last.fm sessions
// together. Only pass the keys owned by each component to its Go store.
func (imp *sqliteImporter) providerSecrets() (map[string]string, error) {
	if imp.providerStore == nil {
		raw, err := os.ReadFile(filepath.Join(imp.opts.dataDir, "providers", ".env"))
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			return nil, errors.New("cannot read provider credential store")
		}
		imp.providerStore = make(map[string]string)
		if err == nil && json.Unmarshal(raw, &imp.providerStore) != nil {
			return nil, errors.New("invalid provider credential store")
		}
	}
	return imp.providerStore, nil
}

func (imp *sqliteImporter) storeCredentials(rel string, value any) (*string, error) {
	data, err := json.Marshal(value)
	if err != nil {
		return nil, err
	}
	dst := filepath.Join(imp.opts.mediaDir, rel)
	if err := os.MkdirAll(filepath.Dir(dst), 0700); err != nil {
		return nil, err
	}
	return &rel, os.WriteFile(dst, data, 0600)
}

func (imp *sqliteImporter) migrateSettingsAndPlugins(ctx context.Context, tx pgx.Tx) error {
	if ok, _ := imp.sqliteHasTable(ctx, "server_settings"); ok {
		var instID string
		var name, policy sql.NullString
		if err := imp.sdb.QueryRowContext(ctx, `SELECT instance_id, name, connection_policy FROM server_settings WHERE id=1`).Scan(&instID, &name, &policy); err == nil {
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `UPDATE instance_settings SET instance_id=$1::uuid,name=$2,connection_policy=$3 WHERE singleton=true`,
					deterministicUUID(instID), nullStringPtr(name), nullStringPtr(policy)); err != nil {
					return err
				}
			}
			imp.record("settings", "instance_settings", 1, 1, 0, "")
		}
	}

	if ok, _ := imp.sqliteHasTable(ctx, "site_access"); ok {
		var enabled, ver int
		var hosts string
		if err := imp.sdb.QueryRowContext(ctx, `SELECT enabled, hosts, version FROM site_access WHERE id=1`).Scan(&enabled, &hosts, &ver); err == nil {
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO site_access_settings(singleton,enabled,hosts,version) VALUES(true,$1,$2,$3)
					ON CONFLICT(singleton) DO UPDATE SET enabled=excluded.enabled,hosts=excluded.hosts,version=excluded.version`,
					enabled != 0, jsonStringSlice(hosts), ver); err != nil {
					return err
				}
			}
			imp.record("settings", "site_access_settings", 1, 1, 0, "")
		}
	}

	if ok, _ := imp.sqliteHasTable(ctx, "transcoding_settings"); ok {
		var retDays, maxMB, maxConc, ver int
		if err := imp.sdb.QueryRowContext(ctx, `SELECT retention_days, max_size_mb, max_concurrent, version FROM transcoding_settings WHERE id=1`).Scan(&retDays, &maxMB, &maxConc, &ver); err == nil {
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO transcoding_settings(id,version,retention_days,max_size_mb,max_concurrent) VALUES(1,$1,$2,$3,$4)
					ON CONFLICT(id) DO UPDATE SET version=excluded.version,retention_days=excluded.retention_days,
					max_size_mb=excluded.max_size_mb,max_concurrent=excluded.max_concurrent`, ver, retDays, maxMB, maxConc); err != nil {
					return err
				}
			}
			imp.record("settings", "transcoding_settings", 1, 1, 0, "")
		}
	}

	if ok, _ := imp.sqliteHasTable(ctx, "lyric_scan_settings"); ok {
		var prof string
		var low, med, high, ver int
		if err := imp.sdb.QueryRowContext(ctx, `SELECT default_profile, low_seconds, medium_seconds, high_seconds, version FROM lyric_scan_settings WHERE id=1`).Scan(&prof, &low, &med, &high, &ver); err == nil {
			if !imp.opts.dryRun {
				if _, err := tx.Exec(ctx, `INSERT INTO go_lyric_scan_settings(singleton,default_profile,low_seconds,medium_seconds,high_seconds,version)
					VALUES(true,$1,$2,$3,$4,$5)
					ON CONFLICT(singleton) DO UPDATE SET default_profile=excluded.default_profile,low_seconds=excluded.low_seconds,
					medium_seconds=excluded.medium_seconds,high_seconds=excluded.high_seconds,version=excluded.version`,
					prof, low, med, high, ver); err != nil {
					return err
				}
			}
			imp.record("settings", "go_lyric_scan_settings", 1, 1, 0, "")
		}
	}

	secrets, err := imp.providerSecrets()
	if err != nil {
		return err
	}

	// Provider settings
	if ok, _ := imp.sqliteHasTable(ctx, "provider_settings"); ok {
		var enabled, autoNew, mb, lfm, caa, acoustid, ver int
		var pubURL, proxyMode, priority string
		if err := imp.sdb.QueryRowContext(ctx, `SELECT enabled, auto_new, musicbrainz, lastfm, caa, acoustid, priority, public_url, proxy_mode, version FROM provider_settings WHERE id=1`).
			Scan(&enabled, &autoNew, &mb, &lfm, &caa, &acoustid, &priority, &pubURL, &proxyMode, &ver); err == nil {
			doc := object{
				"enabled":     enabled != 0,
				"auto_new":    autoNew != 0,
				"musicbrainz": mb != 0,
				"lastfm":      lfm != 0,
				"caa":         caa != 0,
				"acoustid":    acoustid != 0,
				"priority":    jsonStringSlice(priority),
				"public_url":  pubURL,
				"proxy_mode":  proxyMode,
			}
			var credRef *string
			credentials := providerCredentials{
				APIKey: secrets["api_key"], APISecret: secrets["api_secret"],
				AcoustID: secrets["acoustid_api_key"], ProxyURL: secrets["proxy_url"],
			}
			if !imp.opts.dryRun && credentials != (providerCredentials{}) {
				credRef, err = imp.storeCredentials(".provider-secrets/migrated-sqlite.json", credentials)
				if err != nil {
					return err
				}
			}
			if !imp.opts.dryRun {
				raw, _ := json.Marshal(doc)
				if _, err := tx.Exec(ctx, `INSERT INTO music_provider_settings(id,version,settings,credentials) VALUES(1,$1,$2,$3)
					ON CONFLICT(id) DO UPDATE SET version=excluded.version,settings=excluded.settings,credentials=coalesce(excluded.credentials,music_provider_settings.credentials)`,
					ver, raw, credRef); err != nil {
					return err
				}
			}
			imp.record("settings", "music_provider_settings", 1, 1, 0, "")
		}
	}

	// Plugin settings + package bytes if available
	if ok, _ := imp.sqliteHasTable(ctx, "source_plugin_settings"); ok {
		src := imp.queryCount(ctx, "source_plugin_settings")
		pkgMap := map[string]struct {
			sha256, manifest string
		}{}
		if hasPkg, _ := imp.sqliteHasTable(ctx, "source_plugin_packages"); hasPkg {
			rp, err := imp.sdb.QueryContext(ctx, `SELECT plugin_id, sha256, manifest FROM source_plugin_packages`)
			if err == nil {
				for rp.Next() {
					var pid, sha, man string
					if rp.Scan(&pid, &sha, &man) == nil {
						pkgMap[pid] = struct{ sha256, manifest string }{sha, man}
					}
				}
				rp.Close()
			}
		}
		rows, err := imp.sdb.QueryContext(ctx, `SELECT plugin_id, enabled, metadata_enabled, lyrics_enabled, priority, config, version FROM source_plugin_settings`)
		if err != nil {
			return err
		}
		defer rows.Close()
		n, sk := 0, 0
		for rows.Next() {
			var pid, cfg string
			var enabled, metaEn, lyrEn, prio, ver int
			if err := rows.Scan(&pid, &enabled, &metaEn, &lyrEn, &prio, &cfg, &ver); err != nil {
				return err
			}
			pkg := pkgMap[pid]
			if pkg.manifest == "" {
				sk++
				continue
			}
			var manifest pluginManifest
			if json.Unmarshal([]byte(pkg.manifest), &manifest) != nil || !pluginIDPattern.MatchString(pid) || manifest.ID != pid {
				return errors.New("invalid source plugin manifest")
			}
			pluginSecrets := map[string]string{}
			for _, field := range manifest.Settings {
				if value := secrets["source:"+pid+":"+field.Key]; field.Type == "secret" && value != "" {
					pluginSecrets[field.Key] = value
				}
			}
			var pkgBytes []byte
			if pkg.sha256 != "" {
				for _, cand := range []string{
					filepath.Join(imp.opts.dataDir, "providers", "source-plugins", pkg.sha256+".zip"),
					filepath.Join(imp.opts.dataDir, "providers", "source-plugins", pkg.sha256),
				} {
					if data, rerr := os.ReadFile(cand); rerr == nil {
						pkgBytes = data
						break
					}
				}
			}
			if pkgBytes == nil {
				pkgBytes = []byte{}
			}
			if !imp.opts.dryRun {
				var credRef *string
				if len(pluginSecrets) > 0 {
					credRef, err = imp.storeCredentials("plugin-secrets/"+pid+"-migrated.json", pluginSecrets)
					if err != nil {
						return err
					}
				}
				if _, err := tx.Exec(ctx, `INSERT INTO source_plugins(id,manifest,package,version,enabled,metadata_enabled,lyrics_enabled,priority,config,credential_file)
					VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)
					ON CONFLICT(id) DO UPDATE SET manifest=excluded.manifest,version=excluded.version,enabled=excluded.enabled,
					metadata_enabled=excluded.metadata_enabled,lyrics_enabled=excluded.lyrics_enabled,priority=excluded.priority,config=excluded.config,credential_file=excluded.credential_file`,
					pid, json.RawMessage(pkg.manifest), pkgBytes, ver, false, metaEn != 0, lyrEn != 0, prio, jsonRawOr(cfg, "{}"), credRef); err != nil {
					return err
				}
			}
			n++
		}
		if err := rows.Err(); err != nil {
			return err
		}
		imp.record("plugins", "source_plugins", src, n, sk, "legacy packages disabled, reinstall WASM packages before enabling")
	}

	return nil
}

func nullableInt64(v sql.NullInt64) any {
	if !v.Valid {
		return nil
	}
	return v.Int64
}

func stringOr(v any, fallback string) string {
	if s, ok := v.(string); ok && s != "" {
		return s
	}
	return fallback
}

func mapOrEmpty(v any) object {
	if m, ok := v.(map[string]any); ok {
		return object(m)
	}
	return object{}
}
