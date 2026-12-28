package main

import (
	"crypto/rand"
	"errors"
	"fmt"
	"math"
	"math/big"
	"net"
	"net/http"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/skip2/go-qrcode"
)

const qrLifetime = 2 * time.Minute

type qrLogin struct {
	source, device, transport string
	code, pollHash, status    string
	approverHash              string
	expires                   time.Time
}

type qrLogins struct {
	mu       sync.Mutex
	requests map[string]*qrLogin
}

// Count cancelled and redeemed requests until their original deadline too.
func (q *qrLogins) add(id string, login *qrLogin) bool {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.requests == nil {
		q.requests = make(map[string]*qrLogin)
	}
	now := time.Now()
	fromSource := 0
	for key, old := range q.requests {
		if !old.expires.After(now) {
			delete(q.requests, key)
		} else if old.source == login.source {
			fromSource++
		}
	}
	if fromSource >= 30 || len(q.requests) >= 256 {
		return false
	}
	q.requests[id] = login
	return true
}

func (s *server) startQR(w http.ResponseWriter, r *http.Request) error {
	if err := readJSON(w, r, &struct{}{}); err != nil {
		return err
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	number, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		return err
	}
	token := rand.Text()
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	login := &qrLogin{source: host, device: loginDevice(r), transport: requestTransport(r),
		code: fmt.Sprintf("%06d", number), pollHash: tokenHash(token), status: "pending", expires: time.Now().Add(qrLifetime)}
	if !s.qr.add(id, login) {
		w.Header().Set("Retry-After", "120")
		return failure(429, "login_rate_limited")
	}
	png, err := qrcode.Encode("wildstring:login:"+id, qrcode.Medium, -8)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"request_id": id, "poll_token": token, "code": login.code, "qr_png": png,
		"expires_in": int(qrLifetime.Seconds()), "interval": 2})
	return nil
}

func (q *qrLogins) review(id string, approve *bool, session string) (qrLogin, error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	login := q.requests[id]
	if login == nil || login.status != "pending" || !login.expires.After(time.Now()) {
		return qrLogin{}, failure(410, "qr_expired")
	}
	switch {
	case approve == nil: // Inspection leaves the request open.
	case *approve:
		login.status = "approved"
		login.approverHash = tokenHash(session)
	default:
		login.status = "denied"
	}
	return *login, nil
}

func (s *server) inspectQR(w http.ResponseWriter, r *http.Request, _ user) error {
	var body struct {
		ID string `json:"request_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	login, err := s.qr.review(body.ID, nil, "")
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"code": login.code, "device": login.device, "transport": login.transport,
		"expires_in": int(math.Ceil(time.Until(login.expires).Seconds()))})
	return nil
}

func (s *server) confirmQR(w http.ResponseWriter, r *http.Request, _ user) error {
	var body struct {
		ID      string `json:"request_id"`
		Approve *bool  `json:"approve"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Approve == nil {
		return failure(422, "invalid_request")
	}
	if _, err := s.qr.review(body.ID, body.Approve, requestSessionToken(r)); err != nil {
		return err
	}
	w.WriteHeader(204)
	return nil
}

type qrPoll struct {
	ID    string `json:"request_id"`
	Token string `json:"poll_token"`
}

func (q *qrLogins) poll(body qrPoll, transport string, cancel bool) qrLogin {
	hash := tokenHash(body.Token)
	q.mu.Lock()
	defer q.mu.Unlock()
	login := q.requests[body.ID]
	if login == nil || login.pollHash != hash || login.transport != transport || !login.expires.After(time.Now()) {
		return qrLogin{status: "expired"}
	}
	result := *login
	if cancel || result.status == "approved" {
		login.status = "expired"
		login.approverHash, login.pollHash = "", ""
	}
	return result
}

func (s *server) cancelQR(w http.ResponseWriter, r *http.Request) error {
	var body qrPoll
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	s.qr.poll(body, requestTransport(r), true)
	w.WriteHeader(204)
	return nil
}

func (s *server) pollQR(w http.ResponseWriter, r *http.Request) error {
	var body qrPoll
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	login := s.qr.poll(body, requestTransport(r), false)
	if login.status == "approved" {
		ctx := r.Context()
		tx, err := s.db.Begin(ctx)
		if err != nil {
			return err
		}
		defer tx.Rollback(ctx)
		var id string
		err = tx.QueryRow(ctx, `SELECT u.id FROM users u JOIN sessions ss ON ss.user_id=u.id
			WHERE ss.token_hash=$1 AND ss.expires_at>now() AND u.enabled FOR SHARE`, login.approverHash).Scan(&id)
		if errors.Is(err, pgx.ErrNoRows) {
			login.status = "expired"
		} else if err != nil {
			return err
		} else if err := s.commitSession(w, r, tx, id, login.device); err != nil {
			return err
		}
	}
	writeJSON(w, 200, object{"status": login.status})
	return nil
}
