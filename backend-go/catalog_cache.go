package main

import (
	"context"
	"encoding/json"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
)

const browseCacheMaxEntries = 512

var globalCatalogEpoch atomic.Uint64

func init() {
	globalCatalogEpoch.Store(1)
}

func invalidateGlobalCatalogCache() {
	globalCatalogEpoch.Add(1)
}

type browseCacheEntry struct {
	payload     []byte
	epoch       uint64
	globalEpoch uint64
}

type catalogCache struct {
	mu      sync.RWMutex
	epoch   atomic.Uint64
	entries map[string]browseCacheEntry
}

func newCatalogCache() *catalogCache {
	c := &catalogCache{
		entries: make(map[string]browseCacheEntry, 64),
	}
	c.epoch.Store(1)
	return c
}

// Invalidate drops all cached browse index entries atomically.
func (c *catalogCache) invalidate() {
	if c == nil {
		return
	}
	c.epoch.Add(1)
	c.mu.Lock()
	clear(c.entries)
	c.mu.Unlock()
}

func (c *catalogCache) get(key string) ([]byte, bool) {
	if c == nil {
		return nil, false
	}
	cur := c.epoch.Load()
	gCur := globalCatalogEpoch.Load()
	c.mu.RLock()
	entry, ok := c.entries[key]
	c.mu.RUnlock()
	if !ok || entry.epoch != cur || entry.globalEpoch != gCur {
		return nil, false
	}
	return entry.payload, true
}

func (c *catalogCache) set(key string, payload []byte) {
	if c == nil {
		return
	}
	cur := c.epoch.Load()
	gCur := globalCatalogEpoch.Load()
	c.mu.Lock()
	if len(c.entries) >= browseCacheMaxEntries {
		clear(c.entries)
	}
	c.entries[key] = browseCacheEntry{
		payload:     payload,
		epoch:       cur,
		globalEpoch: gCur,
	}
	c.mu.Unlock()
}

// server helpers

func (s *server) invalidateCatalogCache() {
	if s != nil && s.catalogCache != nil {
		s.catalogCache.invalidate()
	}
}

// browseCacheKey builds a deterministic cache key scoped by user visibility,
// request filter parameters, kind, and library/access versions from PostgreSQL.
func (s *server) browseCacheKey(ctx context.Context, u user, lib, kind, query, artistID, role string, includeUnavailable, playedOnly bool) (string, bool) {
	if s == nil || s.catalogCache == nil {
		return "", false
	}
	// Query visible libraries' ids+versions and user's library_access_versions in one tiny PK/index lookup.
	var libVersionKey string
	var accessVersion int
	err := s.db.QueryRow(ctx, `
		SELECT
			coalesce((SELECT string_agg(l.id || ':' || l.version::text, ',' ORDER BY l.id)
			          FROM libraries l
			          WHERE `+allowedLibrary+` AND ($3='' OR l.id=$3)), ''),
			coalesce((SELECT v.version FROM library_access_versions v WHERE v.user_id=$1), 0)
	`, u.ID, u.Profile, lib).Scan(&libVersionKey, &accessVersion)
	if err != nil {
		return "", false
	}
	// For played_only queries or personalized state, include user.ID so results never leak across users.
	scopeUser := ""
	if playedOnly || u.Profile != "owner" {
		scopeUser = u.ID
	}
	var b strings.Builder
	b.Grow(96 + len(libVersionKey) + len(query))
	b.WriteString(kind)
	b.WriteByte('|')
	b.WriteString(u.Profile)
	b.WriteByte('|')
	b.WriteString(scopeUser)
	b.WriteByte('|')
	b.WriteString(strconv.Itoa(accessVersion))
	b.WriteByte('|')
	b.WriteString(lib)
	b.WriteByte('|')
	b.WriteString(libVersionKey)
	b.WriteByte('|')
	b.WriteString(query)
	b.WriteByte('|')
	b.WriteString(artistID)
	b.WriteByte('|')
	b.WriteString(role)
	b.WriteByte('|')
	if includeUnavailable {
		b.WriteByte('1')
	} else {
		b.WriteByte('0')
	}
	if playedOnly {
		b.WriteByte('1')
	} else {
		b.WriteByte('0')
	}
	return b.String(), true
}

func marshalBrowseIndexJSON(v any) ([]byte, error) {
	return json.Marshal(v)
}

func isCatalogMutationPath(path string) bool {
	return strings.HasPrefix(path, "/api/v1/manage/") ||
		strings.HasPrefix(path, "/api/v1/libraries") ||
		strings.HasPrefix(path, "/api/v1/tracks") ||
		strings.HasPrefix(path, "/api/v1/agent/drafts/")
}
