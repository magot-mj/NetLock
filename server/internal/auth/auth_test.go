package auth

import (
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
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
