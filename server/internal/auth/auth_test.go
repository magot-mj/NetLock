package auth

import (
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"
)

func TestIPClassification(t *testing.T) {
	cases := []struct {
		name     string
		addr     string
		loopback bool
		tailnet  bool
	}{
		{"ipv4 loopback", "127.0.0.1:54321", true, false},
		{"ipv6 loopback", "[::1]:54321", true, false},
		{"mapped ipv4 loopback", "[::ffff:127.0.0.1]:54321", true, false},
		{"tailnet ipv4", "100.106.217.10:44321", false, true},
		{"tailnet cgnat low", "100.64.0.1:1234", false, true},
		{"tailnet cgnat high", "100.127.255.254:1234", false, true},
		{"outside cgnat", "100.128.0.1:1234", false, false},
		{"tailnet ipv6", "[fd7a:115c:a1e0::1]:8765", false, true},
		{"mapped tailnet ipv4", "[::ffff:100.106.217.10]:44321", false, true},
		{"lan ipv4", "192.168.1.50:9999", false, false},
		{"public ipv4", "8.8.8.8:443", false, false},
		{"empty", "", false, false},
		{"malformed", "not-an-ip", false, false},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := IsLoopback(tc.addr); got != tc.loopback {
				t.Errorf("IsLoopback(%q) = %v, want %v", tc.addr, got, tc.loopback)
			}
			if got := IsTailnet(tc.addr); got != tc.tailnet {
				t.Errorf("IsTailnet(%q) = %v, want %v", tc.addr, got, tc.tailnet)
			}
		})
	}
}

func TestCheckDevice(t *testing.T) {
	guard := NewGuard("secret-token", nil, nil)

	cases := []struct {
		name       string
		remoteAddr string
		wantStatus int
	}{
		{"loopback allowed", "127.0.0.1:50000", 0},
		{"tailnet allowed", "100.106.217.20:50000", 0},
		{"lan forbidden", "192.168.1.50:50000", http.StatusForbidden},
		{"public forbidden", "8.8.8.8:50000", http.StatusForbidden},
		{"malformed forbidden", "garbage", http.StatusForbidden},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, "/v2/device/policy", nil)
			req.RemoteAddr = tc.remoteAddr

			status, err := guard.CheckDevice(req)
			if status != tc.wantStatus {
				t.Errorf("status = %d, want %d (err=%v)", status, tc.wantStatus, err)
			}
			if tc.wantStatus == 0 && err != nil {
				t.Errorf("unexpected error: %v", err)
			}
			if tc.wantStatus != 0 && err == nil {
				t.Errorf("expected error for status %d, got nil", tc.wantStatus)
			}
		})
	}
}

func TestCheckAdmin(t *testing.T) {
	mockResolver := func(remoteAddr string) string {
		switch remoteAddr {
		case "100.106.217.50:50000":
			return "idea-s3"
		case "100.106.217.60:50000":
			return "mgt-s23"
		default:
			return ""
		}
	}

	cases := []struct {
		name         string
		serverToken  string
		trustedNodes []string
		resolver     PeerResolver
		remoteAddr   string
		authHeader   string
		wantStatus   int
	}{
		{"loopback no token", "secret", nil, nil, "127.0.0.1:50000", "", 0},
		{"tailnet valid bearer", "secret", nil, nil, "100.106.217.50:50000", "Bearer secret", 0},
		{"tailnet missing header", "secret", nil, nil, "100.106.217.50:50000", "", http.StatusUnauthorized},
		{"tailnet wrong token", "secret", nil, nil, "100.106.217.50:50000", "Bearer wrong", http.StatusUnauthorized},
		{"tailnet wrong scheme", "secret", nil, nil, "100.106.217.50:50000", "Basic secret", http.StatusUnauthorized},
		{"tailnet empty server token", "", nil, nil, "100.106.217.50:50000", "Bearer ", http.StatusUnauthorized},
		{"lan rejected even with valid token", "secret", nil, nil, "192.168.1.50:50000", "Bearer secret", http.StatusForbidden},
		{"public rejected even with valid token", "secret", nil, nil, "8.8.8.8:50000", "Bearer secret", http.StatusForbidden},
		{"tailnet trusted node no token", "secret", []string{"idea-s3"}, mockResolver, "100.106.217.50:50000", "", 0},
		{"tailnet trusted node case insensitive", "secret", []string{"IDEA-S3"}, mockResolver, "100.106.217.50:50000", "", 0},
		{"tailnet untrusted node rejected without token", "secret", []string{"idea-s3"}, mockResolver, "100.106.217.60:50000", "", http.StatusUnauthorized},
		{"tailnet trusted node fails closed when whois empty", "secret", []string{"idea-s3"}, mockResolver, "100.106.217.99:50000", "", http.StatusUnauthorized},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			guard := NewGuard(tc.serverToken, tc.trustedNodes, tc.resolver)
			req := httptest.NewRequest(http.MethodGet, "/v2/admin/status", nil)
			req.RemoteAddr = tc.remoteAddr
			if tc.authHeader != "" {
				req.Header.Set("Authorization", tc.authHeader)
			}

			status, err := guard.CheckAdmin(req)
			if status != tc.wantStatus {
				t.Errorf("status = %d, want %d (err=%v)", status, tc.wantStatus, err)
			}
			if tc.wantStatus == 0 && err != nil {
				t.Errorf("unexpected error: %v", err)
			}
			if tc.wantStatus != 0 && err == nil {
				t.Errorf("expected error for status %d, got nil", tc.wantStatus)
			}
		})
	}
}

func TestActorLabel(t *testing.T) {
	mockResolver := func(remoteAddr string) string {
		if remoteAddr == "100.106.217.50:50000" {
			return "idea-s3"
		}
		return ""
	}

	cases := []struct {
		name       string
		resolver   PeerResolver
		remoteAddr string
		actorHdr   string
		want       string
	}{
		{"loopback default", nil, "127.0.0.1:50000", "", "cli@localhost"},
		{"loopback with header", nil, "127.0.0.1:50000", "magot@opti-7040f", "cli:magot@opti-7040f"},
		{"loopback sanitizes control chars", nil, "127.0.0.1:50000", "  magot\r\nfake\t ", "cli:magotfake"},
		{"loopback blank header falls back", nil, "127.0.0.1:50000", "   ", "cli@localhost"},
		{"tailnet resolved peer ignores header", mockResolver, "100.106.217.50:50000", "spoofed", "admin@idea-s3"},
		{"tailnet resolver empty falls back to ip", mockResolver, "100.106.217.99:50000", "", "admin@100.106.217.99"},
		{"tailnet nil resolver falls back to ip", nil, "100.106.217.50:50000", "", "admin@100.106.217.50"},
		{"tailnet mapped ipv6 unmapped cleanly", nil, "[::ffff:100.106.217.50]:9000", "", "admin@100.106.217.50"},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			guard := NewGuard("secret", nil, tc.resolver)
			req := httptest.NewRequest(http.MethodPost, "/v2/admin/groups", nil)
			req.RemoteAddr = tc.remoteAddr
			if tc.actorHdr != "" {
				req.Header.Set(ActorHeader, tc.actorHdr)
			}

			if got := guard.ActorLabel(req); got != tc.want {
				t.Errorf("ActorLabel() = %q, want %q", got, tc.want)
			}
		})
	}
}

func TestTailscaleWhoisResolver(t *testing.T) {
	sockPath := filepath.Join(t.TempDir(), "ts.sock")
	ln, err := net.Listen("unix", sockPath)
	if err != nil {
		t.Fatalf("listen unix: %v", err)
	}

	mux := http.NewServeMux()
	mux.HandleFunc("GET /localapi/v0/whois", func(w http.ResponseWriter, r *http.Request) {
		if r.Host != "local-tailscaled.sock" {
			http.Error(w, "bad host", http.StatusForbidden)
			return
		}
		switch r.URL.Query().Get("addr") {
		case "100.106.217.50:54321":
			w.Write([]byte(`{"Node":{"ComputedName":"idea-s3","Name":"idea-s3.tailnet.ts.net."}}`))
		case "100.106.217.51:54321":
			w.Write([]byte(`{"Node":{"ComputedName":"","Name":"pixel-9.tailnet.ts.net."}}`))
		default:
			http.NotFound(w, r)
		}
	})

	srv := &http.Server{Handler: mux}
	go srv.Serve(ln)
	t.Cleanup(func() { _ = srv.Close() })

	resolve := NewTailscaleWhoisResolver(sockPath)

	if got := resolve("100.106.217.50:54321"); got != "idea-s3" {
		t.Errorf("ComputedName case = %q, want %q", got, "idea-s3")
	}
	if got := resolve("100.106.217.51:54321"); got != "pixel-9" {
		t.Errorf("Name fallback case = %q, want %q", got, "pixel-9")
	}
	if got := resolve("100.106.217.99:54321"); got != "" {
		t.Errorf("not-found case = %q, want empty", got)
	}

	missing := NewTailscaleWhoisResolver(filepath.Join(t.TempDir(), "missing.sock"))
	if got := missing("100.106.217.50:54321"); got != "" {
		t.Errorf("missing socket = %q, want empty", got)
	}
}

func TestSingleWhoisLookupPerAdminRequest(t *testing.T) {
	t.Run("trusted node caches positive whois result", func(t *testing.T) {
		calls := 0
		resolver := func(remoteAddr string) string {
			calls++
			return "idea-s3"
		}
		guard := NewGuard("secret", []string{"idea-s3"}, resolver)
		req := httptest.NewRequest(http.MethodGet, "/v2/admin/status", nil)
		req.RemoteAddr = "100.106.217.50:50000"

		req = guard.WithResolvedPeer(req)
		if status, err := guard.CheckAdmin(req); status != 0 || err != nil {
			t.Fatalf("CheckAdmin failed: status=%d err=%v", status, err)
		}
		if got := guard.ActorLabel(req); got != "admin@idea-s3" {
			t.Fatalf("ActorLabel = %q, want admin@idea-s3", got)
		}
		if calls != 1 {
			t.Fatalf("whois called %d times, want 1", calls)
		}
	})

	t.Run("empty whois result is also cached for bearer auth", func(t *testing.T) {
		calls := 0
		resolver := func(remoteAddr string) string {
			calls++
			return ""
		}
		guard := NewGuard("secret", []string{"idea-s3"}, resolver)
		req := httptest.NewRequest(http.MethodGet, "/v2/admin/status", nil)
		req.RemoteAddr = "100.106.217.99:50000"
		req.Header.Set("Authorization", "Bearer secret")

		req = guard.WithResolvedPeer(req)
		if status, err := guard.CheckAdmin(req); status != 0 || err != nil {
			t.Fatalf("CheckAdmin failed: status=%d err=%v", status, err)
		}
		if got := guard.ActorLabel(req); got != "admin@100.106.217.99" {
			t.Fatalf("ActorLabel = %q, want admin@100.106.217.99", got)
		}
		if calls != 1 {
			t.Fatalf("whois called %d times, want 1", calls)
		}
	})
}

func TestPasswordHashAndVerify(t *testing.T) {
	if _, err := HashPassword(""); err == nil {
		t.Fatalf("expected error for empty password")
	}
	if _, err := HashPassword("short"); err == nil {
		t.Fatalf("expected error for < 8 char password")
	}

	h1, err := HashPassword("correct-horse")
	if err != nil {
		t.Fatalf("HashPassword #1: %v", err)
	}
	h2, err := HashPassword("correct-horse")
	if err != nil {
		t.Fatalf("HashPassword #2: %v", err)
	}
	if h1 == h2 {
		t.Fatalf("expected unique random salts per hash")
	}
	if !VerifyPassword("correct-horse", h1) {
		t.Fatalf("expected VerifyPassword to succeed")
	}
	if VerifyPassword("wrong-password", h1) {
		t.Fatalf("expected VerifyPassword to reject wrong password")
	}
	if VerifyPassword("correct-horse", "") || VerifyPassword("correct-horse", "not-a-hash") {
		t.Fatalf("expected VerifyPassword to fail closed on empty/malformed hash")
	}
}

func TestSessionLoginRateLimitAndExpiry(t *testing.T) {
	resolver := func(remoteAddr string) string {
		switch remoteAddr {
		case "100.106.217.50:50000":
			return "idea-s3"
		case "100.106.217.60:50000":
			return "mgt-s23"
		default:
			return ""
		}
	}

	now := time.Date(2026, 12, 25, 12, 0, 0, 0, time.UTC)
	guard := NewGuard("bearer-secret", []string{"idea-s3"}, resolver)
	guard.SetClock(func() time.Time { return now })

	phoneReq := func(method, path string) *http.Request {
		r := httptest.NewRequest(method, path, nil)
		r.RemoteAddr = "100.106.217.60:50000"
		return r
	}

	// Unconfigured password -> 503.
	if _, status, err := guard.LoginWithPassword(phoneReq(http.MethodPost, "/v2/admin/login"), "anything123"); status != http.StatusServiceUnavailable || err == nil {
		t.Fatalf("unconfigured login: status=%d err=%v, want 503", status, err)
	}

	hash, err := HashPassword("strong-pass-1")
	if err != nil {
		t.Fatalf("HashPassword: %v", err)
	}
	guard.SetPasswordHash(hash)

	// LAN/public rejected -> 403.
	lanReq := httptest.NewRequest(http.MethodPost, "/v2/admin/login", nil)
	lanReq.RemoteAddr = "192.168.1.10:50000"
	if _, status, _ := guard.LoginWithPassword(lanReq, "strong-pass-1"); status != http.StatusForbidden {
		t.Fatalf("LAN login status=%d, want 403", status)
	}

	// Bearer token submitted as password must fail -> 401.
	if _, status, _ := guard.LoginWithPassword(phoneReq(http.MethodPost, "/v2/admin/login"), "bearer-secret"); status != http.StatusUnauthorized {
		t.Fatalf("bearer-as-password status=%d, want 401", status)
	}

	// 4 more wrong attempts -> total 5 failures -> next attempt gets 429.
	for i := 0; i < 4; i++ {
		if _, status, _ := guard.LoginWithPassword(phoneReq(http.MethodPost, "/v2/admin/login"), "wrong-pass"); status != http.StatusUnauthorized {
			t.Fatalf("wrong attempt %d status=%d, want 401", i+2, status)
		}
	}
	if _, status, _ := guard.LoginWithPassword(phoneReq(http.MethodPost, "/v2/admin/login"), "strong-pass-1"); status != http.StatusTooManyRequests {
		t.Fatalf("expected 429 during lockout, got %d", status)
	}

	// Advance clock past 60s lockout window -> valid login succeeds.
	now = now.Add(LoginLockoutWindow + time.Second)
	token, status, err := guard.LoginWithPassword(phoneReq(http.MethodPost, "/v2/admin/login"), "strong-pass-1")
	if status != 0 || err != nil || len(token) < 32 {
		t.Fatalf("login after lockout failed: status=%d err=%v tokenLen=%d", status, err, len(token))
	}

	// SessionInfo tiers.
	loopReq := httptest.NewRequest(http.MethodGet, "/v2/admin/session", nil)
	loopReq.RemoteAddr = "127.0.0.1:50000"
	if ok, tier := guard.SessionInfo(loopReq); !ok || tier != "loopback" {
		t.Fatalf("loopback SessionInfo = (%v, %q)", ok, tier)
	}

	trustedReq := httptest.NewRequest(http.MethodGet, "/v2/admin/session", nil)
	trustedReq.RemoteAddr = "100.106.217.50:50000"
	if ok, tier := guard.SessionInfo(trustedReq); !ok || tier != "trusted" {
		t.Fatalf("trusted SessionInfo = (%v, %q)", ok, tier)
	}

	if ok, tier := guard.SessionInfo(phoneReq(http.MethodGet, "/v2/admin/session")); ok || tier != "none" {
		t.Fatalf("unauth phone SessionInfo = (%v, %q)", ok, tier)
	}

	bearerReq := phoneReq(http.MethodGet, "/v2/admin/session")
	bearerReq.Header.Set("Authorization", "Bearer bearer-secret")
	if ok, tier := guard.SessionInfo(bearerReq); !ok || tier != "bearer" {
		t.Fatalf("bearer SessionInfo = (%v, %q)", ok, tier)
	}

	sessReq := phoneReq(http.MethodGet, "/v2/admin/status")
	sessReq.AddCookie(&http.Cookie{Name: SessionCookieName, Value: token})
	if ok, tier := guard.SessionInfo(sessReq); !ok || tier != "session" {
		t.Fatalf("session SessionInfo = (%v, %q)", ok, tier)
	}
	if st, err := guard.CheckAdmin(sessReq); st != 0 || err != nil {
		t.Fatalf("CheckAdmin with valid session failed: status=%d err=%v", st, err)
	}

	// Logout invalidates session immediately.
	guard.Logout(sessReq)
	if st, _ := guard.CheckAdmin(sessReq); st != http.StatusUnauthorized {
		t.Fatalf("expected 401 after logout, got %d", st)
	}

	// Re-login and verify 24h expiry.
	token2, status, err := guard.LoginWithPassword(phoneReq(http.MethodPost, "/v2/admin/login"), "strong-pass-1")
	if status != 0 || err != nil {
		t.Fatalf("re-login failed: status=%d err=%v", status, err)
	}
	now = now.Add(SessionTTL + time.Second)
	expReq := phoneReq(http.MethodGet, "/v2/admin/status")
	expReq.AddCookie(&http.Cookie{Name: SessionCookieName, Value: token2})
	if st, _ := guard.CheckAdmin(expReq); st != http.StatusUnauthorized {
		t.Fatalf("expected 401 after session expiry, got %d", st)
	}
}

func TestCheckSameOriginAndCSRF(t *testing.T) {
	guard := NewGuard("bearer-secret", nil, nil)
	hash, _ := HashPassword("strong-pass-1")
	guard.SetPasswordHash(hash)

	loginReq := httptest.NewRequest(http.MethodPost, "/v2/admin/login", nil)
	loginReq.RemoteAddr = "100.106.217.60:50000"
	token, _, err := guard.LoginWithPassword(loginReq, "strong-pass-1")
	if err != nil {
		t.Fatalf("login: %v", err)
	}

	// Cross-origin Origin rejected on mutation.
	rOrigin := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:8765/v2/admin/groups", nil)
	rOrigin.RemoteAddr = "127.0.0.1:50000"
	rOrigin.Header.Set("Origin", "https://evil.example")
	if st, _ := guard.CheckSameOrigin(rOrigin); st != http.StatusForbidden {
		t.Fatalf("cross-origin Origin status=%d, want 403", st)
	}

	// Sec-Fetch-Site: cross-site rejected on mutation.
	rSFS := httptest.NewRequest(http.MethodDelete, "http://127.0.0.1:8765/v2/admin/groups/x", nil)
	rSFS.RemoteAddr = "127.0.0.1:50000"
	rSFS.Header.Set("Sec-Fetch-Site", "cross-site")
	if st, _ := guard.CheckSameOrigin(rSFS); st != http.StatusForbidden {
		t.Fatalf("cross-site Sec-Fetch-Site status=%d, want 403", st)
	}

	// Cookie mutation without X-NetLock-UI: 1 rejected.
	rNoUI := httptest.NewRequest(http.MethodPut, "http://opti-7040f:8765/v2/admin/groups/default/delay", nil)
	rNoUI.RemoteAddr = "100.106.217.60:50000"
	rNoUI.AddCookie(&http.Cookie{Name: SessionCookieName, Value: token})
	if st, _ := guard.CheckSameOrigin(rNoUI); st != http.StatusForbidden {
		t.Fatalf("cookie mutation missing UI header status=%d, want 403", st)
	}

	// Cookie mutation with matching Origin + X-NetLock-UI: 1 allowed.
	rWithUI := httptest.NewRequest(http.MethodPut, "http://opti-7040f:8765/v2/admin/groups/default/delay", nil)
	rWithUI.RemoteAddr = "100.106.217.60:50000"
	rWithUI.Header.Set("Origin", "http://opti-7040f:8765")
	rWithUI.Header.Set("Sec-Fetch-Site", "same-origin")
	rWithUI.Header.Set(UIHeader, "1")
	rWithUI.AddCookie(&http.Cookie{Name: SessionCookieName, Value: token})
	if st, err := guard.CheckSameOrigin(rWithUI); st != 0 || err != nil {
		t.Fatalf("valid same-origin UI mutation failed: status=%d err=%v", st, err)
	}

	// Cookie GET without X-NetLock-UI allowed.
	rGet := httptest.NewRequest(http.MethodGet, "http://opti-7040f:8765/v2/admin/status", nil)
	rGet.RemoteAddr = "100.106.217.60:50000"
	rGet.AddCookie(&http.Cookie{Name: SessionCookieName, Value: token})
	if st, err := guard.CheckSameOrigin(rGet); st != 0 || err != nil {
		t.Fatalf("cookie GET should be allowed: status=%d err=%v", st, err)
	}

	// CLI/curl loopback mutation with no browser headers/cookie allowed.
	rCLI := httptest.NewRequest(http.MethodPut, "http://127.0.0.1:8765/v2/admin/groups/default/delay", nil)
	rCLI.RemoteAddr = "127.0.0.1:50000"
	if st, err := guard.CheckSameOrigin(rCLI); st != 0 || err != nil {
		t.Fatalf("CLI loopback mutation should be allowed: status=%d err=%v", st, err)
	}
}

func TestActorLabelHubPrefix(t *testing.T) {
	guard := NewGuard("secret", nil, nil)

	hubReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:8765/v2/admin/groups/default/delay", nil)
	hubReq.RemoteAddr = "127.0.0.1:50000"
	hubReq.Header.Set(ActorHeader, "hub:ts:idea-s3")
	if got := guard.ActorLabel(hubReq); got != "hub:ts:idea-s3" {
		t.Fatalf("hub ActorLabel = %q, want %q", got, "hub:ts:idea-s3")
	}

	cliReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:8765/v2/admin/groups/default/delay", nil)
	cliReq.RemoteAddr = "127.0.0.1:50000"
	cliReq.Header.Set(ActorHeader, "magot")
	if got := guard.ActorLabel(cliReq); got != "cli:magot" {
		t.Fatalf("cli ActorLabel = %q, want %q", got, "cli:magot")
	}
}
