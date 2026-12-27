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
	"sync"
	"time"
)

const (
	ActorHeader              = "X-NetLock-Actor"
	UIHeader                 = "X-NetLock-UI"
	SessionCookieName        = "netlock_session"
	DefaultTailscaleSockPath = "/run/tailscale/tailscaled.sock"
	SessionTTL               = 24 * time.Hour
	MaxLoginFailures         = 5
	LoginLockoutWindow       = 60 * time.Second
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

	mu           sync.Mutex
	passwordHash string
	sessions     map[string]time.Time
	failures     map[string][]time.Time
	nowFn        func() time.Time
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
		sessions:     map[string]time.Time{},
		failures:     map[string][]time.Time{},
		nowFn:        time.Now,
	}
}

func (g *Guard) SetPasswordHash(hash string) {
	g.mu.Lock()
	g.passwordHash = strings.TrimSpace(hash)
	g.mu.Unlock()
}

func (g *Guard) SetClock(fn func() time.Time) {
	g.mu.Lock()
	if fn == nil {
		g.nowFn = time.Now
	} else {
		g.nowFn = fn
	}
	g.mu.Unlock()
}

func (g *Guard) PasswordConfigured() bool {
	g.mu.Lock()
	ok := g.passwordHash != ""
	g.mu.Unlock()
	return ok
}

func (g *Guard) nowLocked() time.Time {
	if g.nowFn == nil {
		return time.Now()
	}
	return g.nowFn()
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

func (g *Guard) hasValidBearer(r *http.Request) bool {
	token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	return ok && g.adminToken != "" && subtle.ConstantTimeCompare([]byte(token), []byte(g.adminToken)) == 1
}

func (g *Guard) hasValidSession(r *http.Request) bool {
	cookie, err := r.Cookie(SessionCookieName)
	if err != nil || cookie.Value == "" {
		return false
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	exp, ok := g.sessions[cookie.Value]
	if !ok {
		return false
	}
	now := g.nowLocked()
	if !now.Before(exp) {
		delete(g.sessions, cookie.Value)
		return false
	}
	g.sessions[cookie.Value] = now.Add(SessionTTL)
	return true
}

func (g *Guard) SessionInfo(r *http.Request) (authenticated bool, tier string) {
	if IsLoopback(r.RemoteAddr) {
		return true, "loopback"
	}
	if !IsTailnet(r.RemoteAddr) {
		return false, "none"
	}
	if g.isTrustedPeer(r) {
		return true, "trusted"
	}
	if g.hasValidBearer(r) {
		return true, "bearer"
	}
	if g.hasValidSession(r) {
		return true, "session"
	}
	return false, "none"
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
	if g.hasValidBearer(r) || g.hasValidSession(r) {
		return 0, nil
	}
	return http.StatusUnauthorized, errors.New("authentication required")
}

func (g *Guard) CheckSameOrigin(r *http.Request) (int, error) {
	switch r.Method {
	case http.MethodGet, http.MethodHead, http.MethodOptions:
		return 0, nil
	}

	if sfs := strings.ToLower(strings.TrimSpace(r.Header.Get("Sec-Fetch-Site"))); sfs != "" {
		if sfs != "same-origin" && sfs != "none" {
			return http.StatusForbidden, errors.New("cross-site request rejected")
		}
	}
	if origin := strings.TrimSpace(r.Header.Get("Origin")); origin != "" {
		u, err := url.Parse(origin)
		if err != nil || u.Host == "" || !strings.EqualFold(u.Host, r.Host) {
			return http.StatusForbidden, errors.New("cross-origin request rejected")
		}
	}
	if !IsLoopback(r.RemoteAddr) && !g.isTrustedPeer(r) && !g.hasValidBearer(r) {
		if _, err := r.Cookie(SessionCookieName); err == nil {
			if r.Header.Get(UIHeader) != "1" {
				return http.StatusForbidden, errors.New("missing UI request header")
			}
		}
	}
	return 0, nil
}

func (g *Guard) LoginWithPassword(r *http.Request, password string) (string, int, error) {
	if status, err := g.CheckDevice(r); status != 0 {
		return "", status, err
	}

	g.mu.Lock()
	defer g.mu.Unlock()

	if g.passwordHash == "" {
		return "", http.StatusServiceUnavailable, errors.New("admin password not configured")
	}

	ipKey := r.RemoteAddr
	if addr, ok := parseRemoteIP(r.RemoteAddr); ok {
		ipKey = addr.String()
	}

	now := g.nowLocked()
	cutoff := now.Add(-LoginLockoutWindow)
	recent := g.failures[ipKey][:0]
	for _, ts := range g.failures[ipKey] {
		if ts.After(cutoff) {
			recent = append(recent, ts)
		}
	}
	if len(recent) == 0 {
		delete(g.failures, ipKey)
	} else {
		g.failures[ipKey] = recent
	}
	if len(recent) >= MaxLoginFailures {
		return "", http.StatusTooManyRequests, errors.New("too many failed attempts; try again later")
	}

	if !VerifyPassword(password, g.passwordHash) {
		g.failures[ipKey] = append(g.failures[ipKey], now)
		return "", http.StatusUnauthorized, errors.New("invalid password")
	}

	delete(g.failures, ipKey)
	token, err := generateSessionToken()
	if err != nil {
		return "", http.StatusInternalServerError, err
	}
	g.sessions[token] = now.Add(SessionTTL)
	return token, 0, nil
}

func (g *Guard) Logout(r *http.Request) {
	cookie, err := r.Cookie(SessionCookieName)
	if err != nil || cookie.Value == "" {
		return
	}
	g.mu.Lock()
	delete(g.sessions, cookie.Value)
	g.mu.Unlock()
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
			if strings.HasPrefix(actor, "hub:") {
				return actor
			}
			return "cli:" + actor
		}
		if r.Header.Get(UIHeader) == "1" {
			return "web@localhost"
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
