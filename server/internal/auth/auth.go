package auth

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"time"
)

const (
	ActorHeader              = "X-NetLock-Actor"
	DefaultTailscaleSockPath = "/run/tailscale/tailscaled.sock"
	maxActorLength           = 64
	whoisTimeout             = 500 * time.Millisecond
)

var (
	tailnetV4 = netip.MustParsePrefix("100.64.0.0/10")
	tailnetV6 = netip.MustParsePrefix("fd7a:115c:a1e0::/48")
)

type PeerResolver func(remoteAddr string) string
type peerContextKey struct{}

type Guard struct {
	adminToken   string
	trustedNodes map[string]bool
	resolvePeer  PeerResolver
}

func NewGuard(adminToken string, trustedNodes []string, resolvePeer PeerResolver) *Guard {
	trusted := make(map[string]bool, len(trustedNodes))
	for _, node := range trustedNodes {
		clean := strings.ToLower(strings.TrimSpace(node))
		if clean != "" {
			trusted[clean] = true
		}
	}
	return &Guard{
		adminToken:   adminToken,
		trustedNodes: trusted,
		resolvePeer:  resolvePeer,
	}
}

func parseRemoteIP(remoteAddr string) (netip.Addr, bool) {
	host := remoteAddr
	if h, _, err := net.SplitHostPort(remoteAddr); err == nil {
		host = h
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		return netip.Addr{}, false
	}
	return addr.Unmap(), true
}

func IsLoopback(remoteAddr string) bool {
	addr, ok := parseRemoteIP(remoteAddr)
	return ok && addr.IsLoopback()
}

func IsTailnet(remoteAddr string) bool {
	addr, ok := parseRemoteIP(remoteAddr)
	if !ok {
		return false
	}
	return tailnetV4.Contains(addr) || tailnetV6.Contains(addr)
}

func (g *Guard) CheckDevice(r *http.Request) (int, error) {
	if IsLoopback(r.RemoteAddr) || IsTailnet(r.RemoteAddr) {
		return 0, nil
	}
	return http.StatusForbidden, errors.New("device requires tailnet or loopback")
}

func (g *Guard) WithResolvedPeer(r *http.Request) *http.Request {
	if r == nil || !IsTailnet(r.RemoteAddr) || g.resolvePeer == nil {
		return r
	}
	if _, cached := r.Context().Value(peerContextKey{}).(string); cached {
		return r
	}
	peer := sanitizeActor(g.resolvePeer(r.RemoteAddr))
	return r.WithContext(context.WithValue(r.Context(), peerContextKey{}, peer))
}

func (g *Guard) resolvedPeer(r *http.Request) string {
	if r != nil {
		if cached, ok := r.Context().Value(peerContextKey{}).(string); ok {
			return cached
		}
	}
	if g.resolvePeer == nil {
		return ""
	}
	return sanitizeActor(g.resolvePeer(r.RemoteAddr))
}

func (g *Guard) isTrustedPeer(r *http.Request) bool {
	if len(g.trustedNodes) == 0 {
		return false
	}
	peer := strings.ToLower(g.resolvedPeer(r))
	return peer != "" && g.trustedNodes[peer]
}

func (g *Guard) CheckAdmin(r *http.Request) (int, error) {
	if IsLoopback(r.RemoteAddr) {
		return 0, nil
	}
	if !IsTailnet(r.RemoteAddr) {
		return http.StatusForbidden, errors.New("admin access requires loopback or tailnet")
	}
	if g.isTrustedPeer(r) {
		return 0, nil
	}

	token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok || g.adminToken == "" || subtle.ConstantTimeCompare([]byte(token), []byte(g.adminToken)) != 1 {
		return http.StatusUnauthorized, errors.New("valid bearer token required")
	}
	return 0, nil
}

func sanitizeActor(raw string) string {
	var b strings.Builder
	for _, ch := range strings.TrimSpace(raw) {
		if ch < 0x20 || ch == 0x7f {
			continue
		}
		if b.Len() >= maxActorLength {
			break
		}
		b.WriteRune(ch)
	}
	return b.String()
}

func (g *Guard) ActorLabel(r *http.Request) string {
	if IsLoopback(r.RemoteAddr) {
		if actor := sanitizeActor(r.Header.Get(ActorHeader)); actor != "" {
			return "cli:" + actor
		}
		return "cli@localhost"
	}
	if IsTailnet(r.RemoteAddr) {
		if peer := g.resolvedPeer(r); peer != "" {
			return "admin@" + peer
		}
		if addr, ok := parseRemoteIP(r.RemoteAddr); ok {
			return "admin@" + addr.String()
		}
		return "admin@unknown"
	}

	if addr, ok := parseRemoteIP(r.RemoteAddr); ok {
		return "unknown@" + addr.String()
	}
	return "unknown"

}

type whoisResponse struct {
	Node struct {
		ComputedName string `json:"ComputedName"`
		Name         string `json:"Name"`
	} `json:"Node"`
}

func NewTailscaleWhoisResolver(socketPath string) PeerResolver {
	if socketPath == "" {
		socketPath = DefaultTailscaleSockPath
	}

	dialer := &net.Dialer{Timeout: whoisTimeout}
	client := &http.Client{
		Timeout: whoisTimeout,
		Transport: &http.Transport{
			DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
				return dialer.DialContext(ctx, "unix", socketPath)
			},
		},
	}

	return func(remoteAddr string) string {
		endpoint := "http://local-tailscaled.sock/localapi/v0/whois?addr=" + url.QueryEscape(remoteAddr)
		resp, err := client.Get(endpoint)
		if err != nil {
			return ""
		}
		defer resp.Body.Close()

		if resp.StatusCode != http.StatusOK {
			return ""
		}

		var body whoisResponse
		if err := json.NewDecoder(resp.Body).Decode(&body); err != nil {
			return ""
		}
		if name := strings.TrimSpace(body.Node.ComputedName); name != "" {
			return name
		}
		short, _, _ := strings.Cut(strings.TrimSpace(body.Node.Name), ".")
		return short
	}
}
