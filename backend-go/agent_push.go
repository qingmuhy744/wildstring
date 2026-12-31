package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"golang.org/x/net/http/httpguts"
)

type zhiSecret struct {
	ServerURL string `json:"server_url"`
	TargetKey string `json:"target_key"`
	AESKey    string `json:"aes_key"`
	Group     string `json:"group"`
}

type webhookSecret struct {
	WebhookURL  string `json:"webhook_url"`
	Secret      string `json:"secret"`
	BearerToken string `json:"bearer_token"`
}

var lookupNotificationIPs = net.DefaultResolver.LookupNetIP

func publicPushIP(ctx context.Context, u *url.URL) (netip.Addr, error) {
	if u.Scheme != "https" || validatePodcastURL(u) != nil {
		return netip.Addr{}, failure(422, "notification_public_https_required")
	}
	ips, err := lookupNotificationIPs(ctx, "ip", u.Hostname())
	if err != nil || len(ips) == 0 {
		return netip.Addr{}, failure(422, "notification_dns_failed")
	}
	for _, ip := range ips {
		if !publicPodcastAddress(ip) {
			return netip.Addr{}, failure(422, "notification_public_https_required")
		}
	}
	return ips[0], nil
}

func notificationURL(ctx context.Context, raw string, owner bool) (*url.URL, error) {
	u, err := url.Parse(raw)
	if err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Hostname() == "" || u.User != nil || u.Fragment != "" {
		return nil, failure(422, "invalid_notification_url")
	}
	if !owner {
		if _, err = publicPushIP(ctx, u); err != nil {
			return nil, err
		}
	}
	return u, nil
}

func (z *zhiSecret) prepare(ctx context.Context, owner bool) (string, error) {
	z.TargetKey = strings.TrimSpace(z.TargetKey)
	z.AESKey = strings.TrimSpace(z.AESKey)
	z.Group = strings.TrimSpace(z.Group)
	if z.TargetKey == "" || utf8.RuneCountInString(z.TargetKey) > 160 || utf8.RuneCountInString(z.AESKey) > 200 {
		return "", failure(422, "agent_invalid_input")
	}
	if z.Group == "" {
		z.Group = "撒野"
	}
	z.ServerURL = strings.TrimSpace(z.ServerURL)
	if z.ServerURL == "" {
		z.ServerURL = "https://push.qingmuhy.com"
	}
	u, err := notificationURL(ctx, z.ServerURL, owner)
	if err != nil {
		return "", err
	}
	if u.RawQuery != "" || u.ForceQuery {
		return "", failure(422, "invalid_notification_url")
	}
	z.ServerURL = strings.TrimRight(z.ServerURL, "/")
	if strings.HasSuffix(strings.TrimRight(u.EscapedPath(), "/"), "/push") {
		z.ServerURL = strings.TrimRight(strings.TrimSuffix(z.ServerURL, "/push"), "/")
	}
	if z.AESKey != "" {
		return u.Host + " · E2EE", nil
	}
	return u.Host + " · 明文", nil
}

func (h *webhookSecret) prepare(ctx context.Context, owner bool) (string, error) {
	if utf8.RuneCountInString(h.Secret) > 256 || utf8.RuneCountInString(h.BearerToken) > 512 || !httpguts.ValidHeaderFieldValue(h.BearerToken) {
		return "", failure(422, "agent_invalid_input")
	}
	h.WebhookURL = strings.TrimSpace(h.WebhookURL)
	u, err := notificationURL(ctx, h.WebhookURL, owner)
	if err != nil {
		return "", err
	}
	return u.Host, nil
}

type notificationMessage struct {
	ID, Event, Severity, Title, Summary string
	Created                             time.Time
}

func (z zhiSecret) payload(msg notificationMessage) (object, error) {
	level := "active"
	if msg.Severity == "error" {
		level = "timeSensitive"
	}
	body := object{"title": msg.Title, "body": msg.Summary, "group": z.Group, "level": level}
	if z.AESKey != "" {
		key := sha256.Sum256([]byte(z.AESKey))
		block, err := aes.NewCipher(key[:])
		if err != nil {
			return nil, err
		}
		gcm, err := cipher.NewGCM(block)
		if err != nil {
			return nil, err
		}
		plaintext, _ := json.Marshal(body)
		var iv [12]byte
		if _, err := rand.Read(iv[:]); err != nil {
			return nil, err
		}
		// Zhi expects one Base64 value containing the IV, ciphertext and tag.
		body = object{"ciphertext": base64.StdEncoding.EncodeToString(gcm.Seal(iv[:], iv[:], plaintext, nil))}
	}
	if strings.HasPrefix(z.TargetKey, "topic_") || strings.HasPrefix(z.TargetKey, "group_") {
		body["topic"] = z.TargetKey
	} else {
		body["device_key"] = z.TargetKey
	}
	return body, nil
}

// Resolve again using the current account role. Pin the checked IP for both
// direct dials and proxy CONNECT, retaining the original Host and TLS identity.
func (s *server) publicPushTransport(req *http.Request, mode string) (*http.Transport, error) {
	ip, err := publicPushIP(req.Context(), req.URL)
	if err != nil {
		return nil, err
	}
	transport := directHTTP().Clone()
	transport.DisableKeepAlives = true
	if pools := s.outbound.proxy.Load(); mode == "inherit" && pools != nil {
		proxy, err := pools.upstream.Proxy(req)
		if err != nil {
			return nil, err
		}
		if proxy != nil {
			transport.Proxy = http.ProxyURL(proxy)
			if proxy.Scheme == "https" {
				// The first TLS handshake authenticates the proxy itself.
				transport.DialTLSContext = (&tls.Dialer{}).DialContext
			}
		}
	}
	transport.TLSClientConfig = &tls.Config{ServerName: req.URL.Hostname(), MinVersion: tls.VersionTLS12}
	port := req.URL.Port()
	if port == "" {
		port = "443"
	}
	req.URL.Host = net.JoinHostPort(ip.String(), port)
	return transport, nil
}

func (s *server) agentSendNotification(ctx context.Context, t notificationTarget, owner bool, msg notificationMessage) (string, *deliveryFailure) {
	if t.Kind == "telegram" {
		text := "WildString · " + msg.Title + "\n" + msg.Summary
		if msg.Event == "notification.test" {
			text = "WildString notification test: target verified."
		}
		return s.agentSendTelegram(ctx, t, text)
	}
	data, err := os.ReadFile(filepath.Join(agentSecretsDir(), t.SecretRef))
	if err != nil {
		return "", &deliveryFailure{code: "agent_secret_unavailable"}
	}
	var endpoint string
	var payload object
	var hook webhookSecret
	switch t.Kind {
	case "zhi":
		var zhi zhiSecret
		if json.Unmarshal(data, &zhi) != nil {
			return "", &deliveryFailure{code: "agent_secret_unavailable"}
		}
		endpoint = zhi.ServerURL + "/push"
		payload, err = zhi.payload(msg)
		if err != nil {
			return "", &deliveryFailure{code: "zhi_encryption_failed"}
		}
	case "webhook":
		if json.Unmarshal(data, &hook) != nil {
			return "", &deliveryFailure{code: "agent_secret_unavailable"}
		}
		endpoint = hook.WebhookURL
		payload = object{"event_id": msg.ID, "event_type": msg.Event, "severity": msg.Severity,
			"title": msg.Title, "summary": msg.Summary, "timestamp": msg.Created.UTC().Format(time.RFC3339)}
	default:
		return "", &deliveryFailure{code: "notification_kind_unknown"}
	}
	raw, _ := json.Marshal(payload)
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(raw))
	if err != nil {
		return "", &deliveryFailure{code: t.Kind + "_request_failed"}
	}
	req.Header.Set("Content-Type", "application/json")
	if hook.Secret != "" {
		mac := hmac.New(sha256.New, []byte(hook.Secret))
		mac.Write(raw)
		req.Header.Set("X-Wildstring-Signature", "sha256="+hex.EncodeToString(mac.Sum(nil)))
	}
	if hook.BearerToken != "" {
		req.Header.Set("Authorization", "Bearer "+hook.BearerToken)
	}
	var transport http.RoundTripper
	if !owner {
		transport, err = s.publicPushTransport(req, t.ProxyMode)
		if err != nil {
			return "", &deliveryFailure{code: t.Kind + "_endpoint_unavailable"}
		}
	} else if t.ProxyMode == "direct" {
		transport = directHTTP()
	}
	resp, err := s.outboundClient(20*time.Second, transport).Do(req)
	if err != nil {
		return "", &deliveryFailure{code: t.Kind + "_outcome_unknown", unknown: true}
	}
	defer resp.Body.Close()
	switch {
	case resp.StatusCode == http.StatusTooManyRequests:
		retry, _ := strconv.ParseInt(resp.Header.Get("Retry-After"), 10, 32)
		return "", &deliveryFailure{code: t.Kind + "_rate_limited", retryAfter: max(60, int(retry))}
	case resp.StatusCode >= 500:
		return "", &deliveryFailure{code: t.Kind + "_server_error", retryAfter: 60}
	case resp.StatusCode < 200 || resp.StatusCode >= 300:
		return "", &deliveryFailure{code: t.Kind + "_rejected"}
	default:
		return "", nil
	}
}
