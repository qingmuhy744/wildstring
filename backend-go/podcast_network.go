package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"time"
)

var invalidPodcastURL = errors.New("invalid podcast URL")

var nonPublicNetwork = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"),
	netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("2001:db8::/32"),
}

func publicPodcastAddress(ip netip.Addr) bool {
	ip = ip.Unmap()
	if !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.Zone() != "" {
		return false
	}
	for _, blocked := range nonPublicNetwork {
		if blocked.Contains(ip) {
			return false
		}
	}
	return true
}

func validatePodcastURL(u *url.URL) error {
	host := strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))
	if (u.Scheme != "http" && u.Scheme != "https") || host == "" || u.User != nil ||
		host == "localhost" || strings.HasSuffix(host, ".localhost") ||
		strings.HasSuffix(host, ".local") || strings.HasSuffix(host, ".internal") {
		return invalidPodcastURL
	}
	if ip, err := netip.ParseAddr(host); err == nil && !publicPodcastAddress(ip) {
		return invalidPodcastURL
	}
	return nil
}

func feedURL(raw string) (*url.URL, error) {
	raw = strings.TrimSpace(raw)
	if len(raw) > 1024 {
		return nil, invalidPodcastURL
	}
	u, err := url.Parse(raw)
	if err != nil {
		return nil, invalidPodcastURL
	}
	u.Scheme, u.Host, u.Fragment = strings.ToLower(u.Scheme), strings.ToLower(u.Host), ""
	if u.Path == "" {
		u.Path = "/"
	}
	if err := validatePodcastURL(u); err != nil {
		return nil, err
	}
	return u, nil
}

func podcastHTTP() *http.Client {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	transport.ResponseHeaderTimeout = 15 * time.Second
	dialer := &net.Dialer{Timeout: 10 * time.Second}
	transport.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
		host, port, err := net.SplitHostPort(address)
		if err != nil {
			return nil, err
		}
		addresses, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
		if err != nil {
			return nil, err
		}
		// Dial only the addresses inspected here. This avoids resolving a hostname
		// again after accepting the public endpoint.
		for _, ip := range addresses {
			if !publicPodcastAddress(ip) {
				return nil, invalidPodcastURL
			}
		}
		var last error = invalidPodcastURL
		for _, ip := range addresses {
			conn, err := dialer.DialContext(ctx, network, net.JoinHostPort(ip.String(), port))
			if err == nil {
				return conn, nil
			}
			last = err
		}
		return nil, last
	}
	return &http.Client{
		Transport: transport,
		CheckRedirect: func(r *http.Request, via []*http.Request) error {
			if len(via) >= 5 {
				return errors.New("too many podcast redirects")
			}
			return validatePodcastURL(r.URL)
		},
	}
}

// Direct connections (including NO_PROXY) always use the public-address dialer.
// Only a configured proxy may resolve the remote host on our behalf.
type podcastTransport struct {
	direct http.RoundTripper
	routes *outboundTransport
}

func (t *podcastTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	if pools := t.routes.proxy.Load(); pools != nil {
		p := pools.podcast
		proxy, err := p.Proxy(r)
		if err != nil {
			return nil, err
		}
		if proxy != nil {
			return p.RoundTrip(r)
		}
	}
	return t.direct.RoundTrip(r)
}
