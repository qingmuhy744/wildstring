package main

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"mime"
	"net/http"
	"net/url"
	"path"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/jackc/pgx/v5"
	"golang.org/x/net/websocket"
)

const (
	castNodeTokenPrefix = "wsc_"
	castHeartbeatPeriod = 15 * time.Second
	castEventQueueSize  = 64
)

type sseEvent struct {
	Name string
	Data any
}

type sseSubscriber struct {
	ch     chan sseEvent
	resync chan struct{}
}

type castNodeConn struct {
	nodeID       string
	ownerUserID  string
	nodeName     string
	ws           *websocket.Conn
	mu           sync.Mutex
	lanIP        string
	version      string
	protocols    []string
	capabilities []string
	devices      []object
	states       map[string]object
	pendingAcks  map[int64]chan castAck
	order        map[string]*castOrder
}

type castAck struct {
	ok    bool
	error string
}

type castHub struct {
	commandID   atomic.Int64
	mu          sync.RWMutex
	subscribers map[string]map[*sseSubscriber]struct{}
	nodes       map[string]*castNodeConn
}

func newCastHub() *castHub {
	h := &castHub{
		subscribers: make(map[string]map[*sseSubscriber]struct{}),
		nodes:       make(map[string]*castNodeConn),
	}
	var seed [4]byte
	rand.Read(seed[:])
	h.commandID.Store(int64(binary.BigEndian.Uint32(seed[:])))
	return h
}

var (
	globalCastHubMu sync.Mutex
	globalCastHubs  = map[*server]*castHub{}
)

func (s *server) getCastHub() *castHub {
	globalCastHubMu.Lock()
	defer globalCastHubMu.Unlock()
	if h, ok := globalCastHubs[s]; ok {
		return h
	}
	h := newCastHub()
	globalCastHubs[s] = h
	return h
}

func (h *castHub) subscribe(userID string) (*sseSubscriber, func()) {
	sub := &sseSubscriber{ch: make(chan sseEvent, castEventQueueSize), resync: make(chan struct{}, 1)}
	h.mu.Lock()
	set := h.subscribers[userID]
	if set == nil {
		set = make(map[*sseSubscriber]struct{})
		h.subscribers[userID] = set
	}
	set[sub] = struct{}{}
	h.mu.Unlock()
	return sub, func() {
		h.mu.Lock()
		if s, ok := h.subscribers[userID]; ok {
			delete(s, sub)
			if len(s) == 0 {
				delete(h.subscribers, userID)
			}
		}
		h.mu.Unlock()
	}
}

func (h *castHub) accountStreams(userID string) []*sseSubscriber {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return slices.Collect(maps.Keys(h.subscribers[userID]))
}

func (sub *sseSubscriber) requestResync() {
	select {
	case sub.resync <- struct{}{}:
	default:
	}
}

func (h *castHub) publish(userID, eventName string, data any) {
	ev := sseEvent{Name: eventName, Data: data}
	for _, sub := range h.accountStreams(userID) {
		select {
		case sub.ch <- ev:
		default:
			// A dropped invalidation can leave the client stale indefinitely.
			// Close the slow stream so reconnect fetches fresh snapshots.
			sub.requestResync()
		}
	}
}

func formatSSEEvent(eventName string, data any) ([]byte, error) {
	encoded, err := json.Marshal(data)
	if err != nil {
		return nil, err
	}
	return []byte(fmt.Sprintf("event: %s\ndata: %s\n\n", eventName, encoded)), nil
}

func (s *server) sseEvents(w http.ResponseWriter, r *http.Request, u user) error {
	flusher, ok := w.(http.Flusher)
	if !ok {
		return failure(500, "streaming_unsupported")
	}
	w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
	w.Header().Set("Cache-Control", "no-cache, no-store")
	w.Header().Set("Connection", "keep-alive")
	w.Header().Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)

	hub := s.getCastHub()
	sub, unsubscribe := hub.subscribe(u.ID)
	defer unsubscribe()

	readyPayload, _ := formatSSEEvent("ready", object{"user_id": u.ID, "ts": time.Now().UTC().Format(time.RFC3339)})
	_, _ = w.Write(readyPayload)
	flusher.Flush()

	ticker := time.NewTicker(castHeartbeatPeriod)
	defer ticker.Stop()

	for {
		var ev sseEvent
		select {
		case <-r.Context().Done():
			return nil
		case <-sub.resync:
			return nil
		case ev = <-sub.ch:
		case <-ticker.C:
		}
		// Revocations enqueue an empty event to wake the affected account.
		// Also recheck on each heartbeat for expiry or out-of-process changes.
		frame := []byte(": ping\n\n")
		if ev.Name == "" {
			if current, err := s.session(r); err != nil || current.ID != u.ID {
				return nil
			}
		} else {
			encoded, err := formatSSEEvent(ev.Name, ev.Data)
			if err != nil {
				continue
			}
			frame = encoded
		}
		if _, err := w.Write(frame); err != nil {
			return nil
		}
		flusher.Flush()
	}
}

func generatePrefixedToken(prefix string) (plain, shortPrefix, hash string, err error) {
	buf := make([]byte, 32)
	if _, err = rand.Read(buf); err != nil {
		return "", "", "", err
	}
	plain = prefix + hex.EncodeToString(buf)
	if len(plain) > 12 {
		shortPrefix = plain[:12]
	} else {
		shortPrefix = plain
	}
	hash = tokenHash(plain)
	return plain, shortPrefix, hash, nil
}

func newID(prefix string) string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return prefix + hex.EncodeToString(b)
}

func (s *server) castNodesForUser(ctx context.Context, userID string) ([]object, error) {
	hub := s.getCastHub()
	rows, err := s.db.Query(ctx, `SELECT id, name, token_prefix, lan_ip, version,
		protocols_json, capabilities_json, created_at, last_seen_at
		FROM cast_nodes WHERE owner_user_id=$1 AND revoked_at IS NULL
		ORDER BY created_at DESC`, userID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	nodes := []object{}
	for rows.Next() {
		var id, name, tokenPrefix, lanIP, version string
		var protocolsRaw, capsRaw []byte
		var createdAt time.Time
		var lastSeenAt *time.Time
		if err := rows.Scan(&id, &name, &tokenPrefix, &lanIP, &version, &protocolsRaw, &capsRaw, &createdAt, &lastSeenAt); err != nil {
			return nil, err
		}
		var protocols, caps []string
		_ = json.Unmarshal(protocolsRaw, &protocols)
		_ = json.Unmarshal(capsRaw, &caps)
		if protocols == nil {
			protocols = []string{}
		}
		if caps == nil {
			caps = []string{}
		}
		hub.mu.RLock()
		conn, online := hub.nodes[id]
		var devCount int
		if online {
			conn.mu.Lock()
			devCount = len(conn.devices)
			conn.mu.Unlock()
		}
		hub.mu.RUnlock()

		var lastSeen any
		if lastSeenAt != nil {
			lastSeen = lastSeenAt.UTC().Format(time.RFC3339)
		}
		nodes = append(nodes, object{
			"id":           id,
			"name":         name,
			"token_prefix": tokenPrefix,
			"lan_ip":       lanIP,
			"version":      version,
			"protocols":    protocols,
			"capabilities": caps,
			"online":       online,
			"device_count": devCount,
			"created_at":   createdAt.UTC().Format(time.RFC3339),
			"last_seen_at": lastSeen,
		})
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return nodes, nil
}

func (s *server) castListNodes(w http.ResponseWriter, r *http.Request, u user) error {
	nodes, err := s.castNodesForUser(r.Context(), u.ID)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"items": nodes})
	return nil
}

func (s *server) castCreateNode(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Name string `json:"name"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	name := strings.TrimSpace(body.Name)
	if name == "" || len([]rune(name)) > 64 {
		return failure(http.StatusUnprocessableEntity, "invalid_cast_node_name")
	}
	plain, prefix, hash, err := generatePrefixedToken(castNodeTokenPrefix)
	if err != nil {
		return err
	}
	id := newID("cn_")
	now := time.Now().UTC()
	_, err = s.db.Exec(r.Context(), `INSERT INTO cast_nodes
		(id, owner_user_id, name, token_prefix, token_hash, created_at)
		VALUES ($1, $2, $3, $4, $5, $6)`,
		id, u.ID, name, prefix, hash, now)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusCreated, object{
		"node": object{
			"id":           id,
			"name":         name,
			"token_prefix": prefix,
			"online":       false,
			"created_at":   now.Format(time.RFC3339),
		},
		"token": plain,
	})
	return nil
}

func (s *server) castDeleteNode(w http.ResponseWriter, r *http.Request, u user) error {
	nodeID := strings.TrimSpace(r.PathValue("node_id"))
	if nodeID == "" {
		return failure(http.StatusNotFound, "cast_node_not_found")
	}
	tag, err := s.db.Exec(r.Context(), `UPDATE cast_nodes SET revoked_at=now()
		WHERE id=$1 AND owner_user_id=$2 AND revoked_at IS NULL`, nodeID, u.ID)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(http.StatusNotFound, "cast_node_not_found")
	}
	hub := s.getCastHub()
	hub.mu.Lock()
	conn := hub.nodes[nodeID]
	delete(hub.nodes, nodeID)
	hub.mu.Unlock()
	if conn != nil {
		_ = conn.ws.Close()
	}
	s.publishCastDevices(r.Context(), u.ID)
	writeJSON(w, http.StatusOK, object{"deleted": true, "id": nodeID})
	return nil
}

func (s *server) castDevices(w http.ResponseWriter, r *http.Request, u user) error {
	snap, err := s.castSnapshot(r.Context(), u.ID)
	if err != nil {
		return err
	}
	writeJSON(w, 200, snap)
	return nil
}

func (s *server) publishCastDevices(ctx context.Context, userID string) {
	if snapshot, err := s.castSnapshot(ctx, userID); err == nil {
		s.getCastHub().publish(userID, "cast.devices", snapshot)
	}
}

func (s *server) castSnapshot(ctx context.Context, userID string) (object, error) {
	nodes, err := s.castNodesForUser(ctx, userID)
	if err != nil {
		return nil, err
	}
	hub := s.getCastHub()
	hub.mu.RLock()
	devices := []object{}
	states := object{}
	for _, conn := range hub.nodes {
		if conn.ownerUserID != userID {
			continue
		}
		conn.mu.Lock()
		for _, dev := range conn.devices {
			entry := make(object, len(dev)+4)
			for k, v := range dev {
				entry[k] = v
			}
			entry["node_id"] = conn.nodeID
			entry["node_name"] = conn.nodeName
			if id, ok := dev["id"].(string); ok {
				entry["target_id"] = conn.nodeID + ":" + id
				if st, ok := conn.states[id]; ok {
					entry["state"] = st
				}
			}
			devices = append(devices, entry)
		}
		for devID, st := range conn.states {
			states[conn.nodeID+":"+devID] = st
		}
		conn.mu.Unlock()
	}
	hub.mu.RUnlock()
	return object{"nodes": nodes, "devices": devices, "states": states}, nil
}

var validCastActions = map[string]bool{
	"play_queue":      true,
	"seek":            true,
	"pause":           true,
	"resume":          true,
	"next":            true,
	"previous":        true,
	"set_volume":      true,
	"set_mute":        true,
	"stop":            true,
	"refresh_devices": true,
}

// Serialize preparation and sending per renderer, never the wait for its ack.
// Stop bypasses a slow queue lookup and invalidates unsent playback commands.
type castOrder struct {
	last    chan struct{}
	stopped int64
}

func (c *castNodeConn) reserveSend(device, action string, seq int64) (func(), func() bool) {
	if c.order == nil {
		c.order = make(map[string]*castOrder)
	}
	order := c.order[device]
	if order == nil {
		order = &castOrder{}
		c.order[device] = order
	}
	prev := order.last
	done := make(chan struct{})
	order.last = done
	if action == "stop" {
		order.stopped = seq
		prev = nil
	}
	wait := func() {
		if prev != nil {
			<-prev
		}
	}
	finish := func() bool {
		close(done)
		if order.last == done {
			delete(c.order, device)
		}
		return seq < order.stopped && action != "set_mute" && action != "set_volume" && action != "stop"
	}
	return wait, finish
}

func (s *server) castCommand(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		NodeID     string   `json:"node_id"`
		DeviceID   string   `json:"device_id"`
		Action     string   `json:"action"`
		TrackIDs   []string `json:"track_ids"`
		StartIndex int      `json:"start_index"`
		PositionMS *int64   `json:"position_ms"`
		Volume     *int     `json:"volume"`
		Muted      *bool    `json:"muted"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if !validCastActions[body.Action] {
		return failure(http.StatusUnprocessableEntity, "invalid_cast_action")
	}
	if body.NodeID == "" || body.DeviceID == "" {
		return failure(http.StatusUnprocessableEntity, "cast_target_required")
	}
	if body.Action == "play_queue" && (body.StartIndex >= len(body.TrackIDs) || body.StartIndex < 0) ||
		body.Action == "seek" && body.PositionMS == nil || body.PositionMS != nil && *body.PositionMS < 0 ||
		body.Action == "set_volume" && (body.Volume == nil || *body.Volume < 0 || *body.Volume > 100) ||
		body.Action == "set_mute" && body.Muted == nil {
		return failure(http.StatusUnprocessableEntity, "invalid_cast_command")
	}
	hub := s.getCastHub()
	hub.mu.RLock()
	conn, ok := hub.nodes[body.NodeID]
	hub.mu.RUnlock()
	if !ok || conn.ownerUserID != u.ID {
		var paired bool
		if err := s.db.QueryRow(r.Context(), "SELECT EXISTS(SELECT 1 FROM cast_nodes WHERE id=$1 AND owner_user_id=$2 AND revoked_at IS NULL)", body.NodeID, u.ID).Scan(&paired); err != nil {
			return err
		}
		if paired {
			return failure(409, "cast_node_offline")
		}
		return failure(404, "cast_node_not_found")
	}

	conn.mu.Lock()
	known := slices.ContainsFunc(conn.devices, func(d object) bool { return d["id"] == body.DeviceID })
	if !known && body.Action != "refresh_devices" {
		conn.mu.Unlock()
		return failure(404, "cast_device_not_found")
	}
	seq := hub.commandID.Add(1)
	wait, finish := conn.reserveSend(body.DeviceID, body.Action, seq)
	conn.mu.Unlock()
	wait()
	var tracks []object
	var prepErr error
	if body.Action == "play_queue" {
		for _, id := range body.TrackIDs {
			var track object
			track, prepErr = s.castTrack(r, u, id)
			if prepErr != nil {
				break
			}
			tracks = append(tracks, track)
		}
	}
	conn.mu.Lock()
	if finish() {
		conn.mu.Unlock()
		writeJSON(w, 200, object{"ok": false, "command_id": seq, "error": "superseded"})
		return nil
	}
	if prepErr != nil || r.Context().Err() != nil {
		conn.mu.Unlock()
		if prepErr != nil {
			return prepErr
		}
		return r.Context().Err()
	}
	if body.Action != "refresh_devices" && !slices.ContainsFunc(conn.devices, func(d object) bool { return d["id"] == body.DeviceID }) {
		conn.mu.Unlock()
		return failure(404, "cast_device_not_found")
	}
	ackCh := make(chan castAck, 1)
	if conn.pendingAcks == nil {
		conn.pendingAcks = make(map[int64]chan castAck)
	}
	conn.pendingAcks[seq] = ackCh
	payload := object{
		"type":        "command",
		"command_id":  seq,
		"device_id":   body.DeviceID,
		"action":      body.Action,
		"tracks":      tracks,
		"start_index": body.StartIndex,
	}
	if body.PositionMS != nil {
		payload["position_ms"] = *body.PositionMS
	}
	if body.Volume != nil {
		payload["volume"] = *body.Volume
	}
	if body.Muted != nil {
		payload["muted"] = *body.Muted
	}
	err := websocket.JSON.Send(conn.ws, payload)
	conn.mu.Unlock()
	if err != nil {
		conn.mu.Lock()
		delete(conn.pendingAcks, seq)
		conn.mu.Unlock()
		return failure(http.StatusBadGateway, "cast_node_send_failed")
	}

	timer := time.NewTimer(10 * time.Second)
	defer timer.Stop()
	select {
	case ack := <-ackCh:
		if !ack.ok {
			code := ack.error
			if code == "" {
				code = "cast_command_failed"
			}
			return failure(http.StatusBadGateway, code)
		}
		writeJSON(w, http.StatusOK, object{"ok": true, "command_id": seq})
		return nil
	case <-timer.C:
		conn.mu.Lock()
		delete(conn.pendingAcks, seq)
		conn.mu.Unlock()
		return failure(http.StatusGatewayTimeout, "cast_command_timeout")
	case <-r.Context().Done():
		conn.mu.Lock()
		delete(conn.pendingAcks, seq)
		conn.mu.Unlock()
		return r.Context().Err()
	}
}

func (s *server) castWS(w http.ResponseWriter, r *http.Request) {
	token := castBearer(r)
	if token == "" {
		writeError(w, failure(http.StatusUnauthorized, "cast_node_unauthorized"))
		return
	}
	var nodeID, ownerUserID, nodeName string
	err := s.db.QueryRow(r.Context(), `SELECT id, owner_user_id, name
		FROM cast_nodes WHERE token_hash=$1 AND revoked_at IS NULL AND EXISTS(SELECT 1 FROM users u WHERE u.id=owner_user_id AND u.enabled)`, tokenHash(token)).
		Scan(&nodeID, &ownerUserID, &nodeName)
	if errors.Is(err, pgx.ErrNoRows) {
		writeError(w, failure(http.StatusUnauthorized, "cast_node_unauthorized"))
		return
	}
	if err != nil {
		writeError(w, err)
		return
	}

	wsHandler := websocket.Server{
		Handler: func(ws *websocket.Conn) {
			defer ws.Close()
			conn := &castNodeConn{
				nodeID:      nodeID,
				ownerUserID: ownerUserID,
				nodeName:    nodeName,
				ws:          ws,
				devices:     []object{},
				states:      map[string]object{},
				pendingAcks: map[int64]chan castAck{},
			}
			hub := s.getCastHub()
			hub.mu.Lock()
			if old := hub.nodes[nodeID]; old != nil {
				_ = old.ws.Close()
			}
			hub.nodes[nodeID] = conn
			hub.mu.Unlock()
			_, _ = s.db.Exec(context.Background(), `UPDATE cast_nodes SET last_seen_at=now() WHERE id=$1`, nodeID)
			hub.publish(ownerUserID, "cast_node_status", object{"node_id": nodeID, "online": true})

			defer func() {
				hub.mu.Lock()
				if hub.nodes[nodeID] == conn {
					delete(hub.nodes, nodeID)
				}
				hub.mu.Unlock()
				conn.mu.Lock()
				for seq, ch := range conn.pendingAcks {
					select {
					case ch <- castAck{ok: false, error: "cast_node_disconnected"}:
					default:
					}
					delete(conn.pendingAcks, seq)
				}
				conn.mu.Unlock()
				s.publishCastDevices(context.Background(), ownerUserID)
			}()

			for {
				var msg object
				if err := websocket.JSON.Receive(ws, &msg); err != nil {
					return
				}
				msgType, _ := msg["type"].(string)
				switch msgType {
				case "node_hello":
					lanIP, _ := msg["lan_ip"].(string)
					version, _ := msg["version"].(string)
					conn.mu.Lock()
					conn.lanIP = lanIP
					conn.version = version
					conn.mu.Unlock()
					_, _ = s.db.Exec(context.Background(), `UPDATE cast_nodes SET lan_ip=$2, version=$3,protocols_json=$4,capabilities_json=$5, last_seen_at=now() WHERE id=$1`,
						nodeID, lanIP, version, msg["protocols"], msg["capabilities"])
				case "device_snapshot":
					rawList, _ := msg["devices"].([]any)
					devs := make([]object, 0, len(rawList))
					for _, item := range rawList {
						if m, ok := item.(map[string]any); ok {
							devs = append(devs, object(m))
						}
					}
					conn.mu.Lock()
					conn.devices = devs
					conn.mu.Unlock()
					s.publishCastDevices(r.Context(), ownerUserID)
				case "playback_state_update":
					devID, _ := msg["device_id"].(string)
					if devID == "" {
						continue
					}
					delete(msg, "type")
					msg["target_id"] = nodeID + ":" + devID
					msg["node_id"] = nodeID
					if msg["state"] != "stopped" || msg["stop_reason"] != "ended" {
						msg["stop_reason"] = nil
					}
					msg["updated_at"] = time.Now().UTC()
					conn.mu.Lock()
					conn.states[devID] = msg
					conn.mu.Unlock()
					hub.publish(ownerUserID, "cast.state", msg)
				case "command_ack":
					var seq int64
					if f, ok := msg["command_id"].(float64); ok {
						seq = int64(f)
					}
					okVal, _ := msg["ok"].(bool)
					errStr, _ := msg["error"].(string)
					conn.mu.Lock()
					ch := conn.pendingAcks[seq]
					delete(conn.pendingAcks, seq)
					conn.mu.Unlock()
					if ch != nil {
						select {
						case ch <- castAck{ok: okVal, error: errStr}:
						default:
						}
					}
				case "ping":
					_, _ = s.db.Exec(context.Background(), `UPDATE cast_nodes SET last_seen_at=now() WHERE id=$1`, nodeID)
					conn.mu.Lock()
					_ = websocket.JSON.Send(ws, object{"type": "pong"})
					conn.mu.Unlock()
				}
			}
		},
	}
	// x/net/websocket needs the original Hijacker underneath diagnostic writers.
	for {
		wrapper, ok := w.(interface{ Unwrap() http.ResponseWriter })
		if !ok {
			break
		}
		w = wrapper.Unwrap()
	}
	wsHandler.ServeHTTP(w, r)
}

func castBearer(r *http.Request) string {
	scheme, token, ok := strings.Cut(r.Header.Get("Authorization"), " ")
	if !ok || !strings.EqualFold(scheme, "Bearer") || len(token) > 128 {
		return ""
	}
	return strings.TrimSpace(token)
}

// Resolve the whole queue with the caller's grants before sending the first command.
// The bridge receives only API-relative media references.
func (s *server) castTrack(r *http.Request, u user, id string) (object, error) {
	ctx := r.Context()
	track := object{"track_id": id, "mime_type": "audio/mpeg", "cover_url": nil}
	switch {
	case strings.HasPrefix(id, "podcast_ep_"):
		ep := strings.TrimPrefix(id, "podcast_ep_")
		if err := requireEpisode(r, s.db, u, ep); err != nil {
			return nil, failure(404, "track_not_found")
		}
		var title, author, album, file, upstream, show string
		var duration int64
		var art bool
		err := s.db.QueryRow(ctx, `SELECT e.metadata->>'title',coalesce(nullif(p.metadata->>'author',''),p.title),p.title,e.relative_path,e.upstream_audio,p.id,
   coalesce((e.metadata->>'duration_seconds')::numeric*1000,0)::bigint,coalesce(p.metadata->>'upstream_cover','')<>'' FROM podcast_episodes e JOIN podcast_shows p ON p.id=e.show_id WHERE e.id=$1`, ep).Scan(&title, &author, &album, &file, &upstream, &show, &duration, &art)
		if err != nil {
			return nil, err
		}
		if file == "" {
			if upstream == "" {
				return nil, failure(404, "track_not_found")
			}
			if uri, err := url.Parse(upstream); err == nil {
				file = uri.Path
			}
		}
		track["title"], track["album"], track["artist"], track["duration_ms"] = title, album, author, duration
		track["mime_type"] = podcastMediaType(mime.TypeByExtension(path.Ext(file)))
		if art {
			track["cover_url"] = "/api/v1/podcasts/" + show + "/cover"
		}
	case strings.HasPrefix(id, "book_ch_"):
		book := strings.TrimPrefix(id, "book_ch_")
		sep := strings.LastIndexByte(book, '_')
		if sep < 1 {
			return nil, failure(404, "track_not_found")
		}
		index, err := strconv.Atoi(book[sep+1:])
		book = book[:sep]
		if err != nil || index < 0 {
			return nil, failure(404, "track_not_found")
		}
		var library, title string
		var authors []string
		if err = s.db.QueryRow(ctx, "SELECT library_id,title,authors FROM books WHERE id=$1 AND trashed_at IS NULL", book).Scan(&library, &title, &authors); err != nil || s.allowedBookLibrary(r, u, library) != nil {
			return nil, failure(404, "track_not_found")
		}
		files, err := s.bookAudioFiles(r, book)
		if err != nil {
			return nil, err
		}
		chapters := bookAudioChapters(files)
		if index >= len(chapters) {
			return nil, failure(404, "track_not_found")
		}
		ch := chapters[index]
		file := files[ch.FileIndex]
		track["title"], track["album"], track["artist"], track["duration_ms"] = ch.Title, title, strings.Join(authors, ", "), ch.Duration
		track["stream_path"] = fmt.Sprintf("/api/v1/books/%s/audiobook/files/%d/stream", book, ch.FileIndex)
		track["mime_type"] = podcastMediaType(mime.TypeByExtension(path.Ext(file.Name)))
		if ch.StartFile > 0 || ch.EndFile < file.Duration || len(file.Parts) > 1 {
			track["clip_start_ms"], track["clip_end_ms"] = ch.StartFile, ch.EndFile
		}
	default:
		item, err := findTrack(ctx, s.db, []any{u.ID, u.Profile, ""}, id)
		if err != nil {
			return nil, err
		}
		if item.Status != "available" {
			return nil, failure(409, "track_unavailable")
		}
		var meta struct {
			Title, Album string
			Artists      []string
			Credit       string `json:"artist_credit"`
			Cover        bool   `json:"has_cover"`
		}
		if err := json.Unmarshal(item.Metadata, &meta); err != nil {
			return nil, err
		}
		if meta.Credit == "" {
			meta.Credit = strings.Join(meta.Artists, ", ")
		}
		track["title"], track["album"], track["artist"], track["duration_ms"] = meta.Title, meta.Album, meta.Credit, item.Duration
		if kind := mediaTypes[item.Format]; kind.media != "" {
			track["mime_type"] = kind.media
		}
		if meta.Cover {
			track["cover_url"] = "/api/v1/tracks/" + id + "/cover"
		}
	}
	return track, nil
}
