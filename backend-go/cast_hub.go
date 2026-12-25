package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	"golang.org/x/net/websocket"
)

const (
	castNodeTokenPrefix = "wscn_"
	castHeartbeatPeriod = 15 * time.Second
	castEventQueueSize  = 64
)

type sseEvent struct {
	Name string
	Data any
}

type sseSubscriber struct {
	ch chan sseEvent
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
	nextSeq      int64
}

type castAck struct {
	ok    bool
	error string
}

type castHub struct {
	mu          sync.RWMutex
	subscribers map[string]map[*sseSubscriber]struct{}
	nodes       map[string]*castNodeConn
}

func newCastHub() *castHub {
	return &castHub{
		subscribers: make(map[string]map[*sseSubscriber]struct{}),
		nodes:       make(map[string]*castNodeConn),
	}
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
	sub := &sseSubscriber{ch: make(chan sseEvent, castEventQueueSize)}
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

func (h *castHub) publish(userID, eventName string, data any) {
	h.mu.RLock()
	set := h.subscribers[userID]
	targets := make([]*sseSubscriber, 0, len(set))
	for sub := range set {
		targets = append(targets, sub)
	}
	h.mu.RUnlock()
	ev := sseEvent{Name: eventName, Data: data}
	for _, sub := range targets {
		select {
		case sub.ch <- ev:
		default:
			select {
			case <-sub.ch:
			default:
			}
			select {
			case sub.ch <- ev:
			default:
			}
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

	ctx := r.Context()
	for {
		select {
		case <-ctx.Done():
			return nil
		case ev := <-sub.ch:
			frame, err := formatSSEEvent(ev.Name, ev.Data)
			if err != nil {
				continue
			}
			if _, err := w.Write(frame); err != nil {
				return nil
			}
			flusher.Flush()
		case <-ticker.C:
			if _, err := w.Write([]byte(": keepalive\n\n")); err != nil {
				return nil
			}
			flusher.Flush()
		}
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
	hub.publish(u.ID, "cast_devices_updated", object{"node_id": nodeID, "removed": true})
	writeJSON(w, http.StatusOK, object{"deleted": true, "id": nodeID})
	return nil
}

func (s *server) castDevices(w http.ResponseWriter, r *http.Request, u user) error {
	nodes, err := s.castNodesForUser(r.Context(), u.ID)
	if err != nil {
		return err
	}
	hub := s.getCastHub()
	hub.mu.RLock()
	devices := []object{}
	states := object{}
	for _, conn := range hub.nodes {
		if conn.ownerUserID != u.ID {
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
	writeJSON(w, http.StatusOK, object{"nodes": nodes, "devices": devices, "states": states})
	return nil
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
	if len(body.TrackIDs) > 500 || body.StartIndex < 0 {
		return failure(http.StatusUnprocessableEntity, "invalid_cast_queue")
	}
	hub := s.getCastHub()
	hub.mu.RLock()
	conn, ok := hub.nodes[body.NodeID]
	hub.mu.RUnlock()
	if !ok || conn.ownerUserID != u.ID {
		return failure(http.StatusNotFound, "cast_node_offline")
	}

	conn.mu.Lock()
	conn.nextSeq++
	seq := conn.nextSeq
	ackCh := make(chan castAck, 1)
	if conn.pendingAcks == nil {
		conn.pendingAcks = make(map[int64]chan castAck)
	}
	conn.pendingAcks[seq] = ackCh
	payload := object{
		"type":        "command",
		"seq":         seq,
		"device_id":   body.DeviceID,
		"action":      body.Action,
		"track_ids":   body.TrackIDs,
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
			return failure(http.StatusConflict, code)
		}
		writeJSON(w, http.StatusOK, object{"ok": true, "seq": seq})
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
	token := strings.TrimSpace(r.URL.Query().Get("token"))
	if token == "" {
		authHeader := r.Header.Get("Authorization")
		if strings.HasPrefix(strings.ToLower(authHeader), "bearer ") {
			token = strings.TrimSpace(authHeader[7:])
		}
	}
	if token == "" {
		writeError(w, failure(http.StatusUnauthorized, "cast_node_unauthorized"))
		return
	}
	var nodeID, ownerUserID, nodeName string
	err := s.db.QueryRow(r.Context(), `SELECT id, owner_user_id, name
		FROM cast_nodes WHERE token_hash=$1 AND revoked_at IS NULL`, tokenHash(token)).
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
				hub.publish(ownerUserID, "cast_node_status", object{"node_id": nodeID, "online": false})
			}()

			for {
				var msg object
				if err := websocket.JSON.Receive(ws, &msg); err != nil {
					return
				}
				msgType, _ := msg["type"].(string)
				switch msgType {
				case "hello":
					lanIP, _ := msg["lan_ip"].(string)
					version, _ := msg["version"].(string)
					conn.mu.Lock()
					conn.lanIP = lanIP
					conn.version = version
					conn.mu.Unlock()
					_, _ = s.db.Exec(context.Background(), `UPDATE cast_nodes SET lan_ip=$2, version=$3, last_seen_at=now() WHERE id=$1`,
						nodeID, lanIP, version)
				case "devices":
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
					hub.publish(ownerUserID, "cast_devices_updated", object{"node_id": nodeID, "count": len(devs)})
				case "state":
					devID, _ := msg["device_id"].(string)
					if st, ok := msg["state"].(map[string]any); ok && devID != "" {
						conn.mu.Lock()
						conn.states[devID] = object(st)
						conn.mu.Unlock()
						hub.publish(ownerUserID, "cast_state", object{"node_id": nodeID, "device_id": devID, "state": st})
					}
				case "ack":
					var seq int64
					if f, ok := msg["seq"].(float64); ok {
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
	wsHandler.ServeHTTP(w, r)
}
