package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"net/url"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/net/http/httpproxy"
)

// Drive and owner-configured model endpoints use the default dialer. RSS has
// a separate pool because direct requests must pass its public-address checks.
type outboundTransport struct {
	proxy atomic.Pointer[proxyPools]
}

type proxyPools struct {
	fingerprint string
	upstream    *http.Transport
	podcast     *http.Transport
}

var directHTTP = sync.OnceValue(func() *http.Transport {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	return transport
})

func (s *server) initOutboundHTTP(ctx context.Context) {
	s.podcastHTTP = podcastHTTP()
	s.podcastRoutes = podcastTransport{direct: s.podcastHTTP.Transport, routes: &s.outbound}
	s.podcastHTTP.Transport = &s.podcastRoutes
	settings, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		log.Print("cannot load proxy settings, requests using the server proxy policy are blocked")
		s.outbound.configure("", "")
		return
	}
	s.outbound.configure(settings.ProxyMode, creds.ProxyURL)
}

func (t *outboundTransport) configure(mode, raw string) {
	var next *proxyPools
	if mode != "direct" {
		fingerprint := importID(mode, raw)
		if current := t.proxy.Load(); current != nil && current.fingerprint == fingerprint {
			return
		}
		transport := http.DefaultTransport.(*http.Transport).Clone()
		if mode == "environment" {
			env := httpproxy.FromEnvironment()
			all := environment("ALL_PROXY", os.Getenv("all_proxy"))
			if env.HTTPProxy == "" {
				env.HTTPProxy = all
			}
			if env.HTTPSProxy == "" {
				env.HTTPSProxy = all
			}
			resolve := env.ProxyFunc()
			transport.Proxy = func(r *http.Request) (*url.URL, error) { return resolve(r.URL) }
		} else {
			proxy, err := parseProviderProxy(raw)
			if mode != "custom" || err != nil || proxy == nil {
				transport.Proxy = func(*http.Request) (*url.URL, error) { return nil, errors.New("proxy unavailable") }
			} else {
				transport.Proxy = http.ProxyURL(proxy)
			}
		}
		next = &proxyPools{fingerprint: fingerprint, upstream: transport, podcast: transport.Clone()}
		next.podcast.ResponseHeaderTimeout = 15 * time.Second
	}
	if old := t.proxy.Swap(next); old != nil {
		old.upstream.CloseIdleConnections()
		old.podcast.CloseIdleConnections()
	}
}

func (t *outboundTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	if p := t.proxy.Load(); p != nil {
		return p.upstream.RoundTrip(r)
	}
	return directHTTP().RoundTrip(r)
}

func (s *server) outboundClient(timeout time.Duration, transport http.RoundTripper) *http.Client {
	if transport == nil {
		transport = &s.outbound
	}
	return &http.Client{Timeout: timeout, Transport: transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
}
