package store

import (
	"netlock/server/internal/model"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

// Config/State Round-Trip Tests
func TestConfigCreateAndReuse(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "netlock")
	js, err := NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}
	var s Store = js // Compile-time check that *JSONStore satisfies Store.

	dirInfo, err := os.Stat(dir)
	if err != nil {
		t.Fatalf("stat dir: %v", err)
	}
	if dirInfo.Mode().Perm() != 0o700 {
		t.Fatalf("dir perm = %o, want 0700", dirInfo.Mode().Perm())
	}

	cfg1, err := s.LoadConfig("America/Vancouver")
	if err != nil {
		t.Fatalf("LoadConfig #1: %v", err)
	}
	if len(cfg1.AdminToken) < 32 {
		t.Fatalf("adminToken too short: len=%d", len(cfg1.AdminToken))
	}
	if cfg1.DefaultGroup != model.DefaultGroupId || cfg1.DefaultTimezone != "America/Vancouver" {
		t.Fatalf("unexpected defaults: %+v", cfg1)
	}
	if cfg1.TrustedAdminNodes == nil || len(cfg1.TrustedAdminNodes) != 0 {
		t.Fatalf("trustedAdminNodes = %#v, want empty non-nil slice", cfg1.TrustedAdminNodes)
	}
	cfgInfo, err := os.Stat(filepath.Join(dir, "config.json"))
	if err != nil {
		t.Fatalf("stat config.json: %v", err)
	}
	if cfgInfo.Mode().Perm() != 0o600 {
		t.Fatalf("config.json perm = %o, want 0600", cfgInfo.Mode().Perm())
	}

	// Re-open with a fresh JSONStore: token must be reused identically.
	js2, err := NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore #2: %v", err)
	}
	cfg2, err := js2.LoadConfig("UTC")
	if err != nil {
		t.Fatalf("LoadConfig #2: %v", err)
	}
	if cfg2.AdminToken != cfg1.AdminToken {
		t.Fatalf("token changed across reload: %q != %q", cfg2.AdminToken, cfg1.AdminToken)
	}
}

func TestSaveConfigPersistsPasswordHash(t *testing.T) {
	dir := t.TempDir()
	s, err := NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}

	cfg, err := s.LoadConfig("America/Vancouver")
	if err != nil {
		t.Fatalf("LoadConfig: %v", err)
	}
	origToken := cfg.AdminToken
	cfg.TrustedAdminNodes = []string{"idea-s3"}
	cfg.AdminPasswordHash = "pbkdf2-sha256$600000$00112233445566778899aabbccddeeff$abcdef"

	if err := s.SaveConfig(cfg); err != nil {
		t.Fatalf("SaveConfig: %v", err)
	}

	cfgPath := filepath.Join(dir, "config.json")
	info, err := os.Stat(cfgPath)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("config.json perm bad: info=%v err=%v", info, err)
	}

	reloaded, err := s.LoadConfig("UTC")
	if err != nil {
		t.Fatalf("LoadConfig reload: %v", err)
	}
	if reloaded.AdminToken != origToken {
		t.Fatalf("AdminToken changed: got %q, want %q", reloaded.AdminToken, origToken)
	}
	if len(reloaded.TrustedAdminNodes) != 1 || reloaded.TrustedAdminNodes[0] != "idea-s3" {
		t.Fatalf("TrustedAdminNodes lost: %+v", reloaded.TrustedAdminNodes)
	}
	if reloaded.AdminPasswordHash != cfg.AdminPasswordHash {
		t.Fatalf("AdminPasswordHash mismatch: got %q, want %q", reloaded.AdminPasswordHash, cfg.AdminPasswordHash)
	}
}

func TestFreshStateAndRoundTrip(t *testing.T) {
	dir := t.TempDir()
	s, err := NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}

	if err := s.SaveState(nil); err == nil {
		t.Fatalf("SaveState(nil) should return error")
	}

	st, err := s.LoadState("America/Vancouver")
	if err != nil {
		t.Fatalf("LoadState fresh: %v", err)
	}
	def := st.Groups[model.DefaultGroupId]
	if st.SchemaVersion != model.CurrentSchemaVersion || def == nil {
		t.Fatalf("bad fresh state: %+v", st)
	}
	if def.Policy.DelayMinutes != 15 || def.Policy.Hardening.LockVpn {
		t.Fatalf("bad default policy: %+v", def.Policy)
	}

	// Mutate state across groups, schedules, pending queue, and devices.
	phonesPol := model.DefaultPolicy()
	phonesPol.AllowLan = true
	phonesPol.RestrictedPackages = []string{"com.instagram.android"}
	phonesPol.Schedules["bed"] = model.Schedule{
		Id: "bed", Name: "Bedtime", Enabled: true,
		DaysOfWeek: []int{1, 2, 3}, StartMin: 22 * 60, EndMin: 6 * 60,
		BlockAllInternet: true, AllowEssentialApps: true, BlockedPackages: []string{},
	}
	st.Groups["phones"] = model.NewGroup("phones", "Phones", "America/Vancouver", phonesPol)
	st.Devices["uuid-s23"] = &model.Device{
		Id: "uuid-s23", Name: "s23", GroupId: "phones", AppVersion: "1.1.0", LastSeenMs: 123456,
	}
	st.Revision = 7

	if err := s.SaveState(st); err != nil {
		t.Fatalf("SaveState: %v", err)
	}

	statePath := filepath.Join(dir, "state.json")
	info, err := os.Stat(statePath)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("state.json stat/perm bad: info=%v err=%v", info, err)
	}
	if _, err := os.Stat(statePath + ".tmp"); !os.IsNotExist(err) {
		t.Fatalf("leftover state.json.tmp should not exist")
	}

	raw, _ := os.ReadFile(statePath)
	for _, wantKey := range []string{`"allowLan"`, `"restrictedPackages"`, `"startMin"`, `"lastSeenMs"`} {
		if !strings.Contains(string(raw), wantKey) {
			t.Fatalf("state.json missing unified key %s", wantKey)
		}
	}

	// Reload from a fresh store instance.
	s2, err := NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore #2: %v", err)
	}
	reloaded, err := s2.LoadState("UTC")
	if err != nil {
		t.Fatalf("LoadState reload: %v", err)
	}
	if reloaded.Revision != 7 || reloaded.Groups["phones"] == nil || !reloaded.Groups["phones"].Policy.AllowLan {
		t.Fatalf("round-trip mismatch: %+v", reloaded)
	}
	if reloaded.Devices["uuid-s23"] == nil || reloaded.Devices["uuid-s23"].Name != "s23" {
		t.Fatalf("device round-trip mismatch: %+v", reloaded.Devices)
	}
}

// Corruption, Legacy Migration, Audit Tail & Concurrency Tests
func TestCorruptStateFailsLoud(t *testing.T) {
	dir := t.TempDir()
	statePath := filepath.Join(dir, "state.json")
	if err := os.WriteFile(statePath, []byte("{corrupt json"), 0o600); err != nil {
		t.Fatalf("write corrupt file: %v", err)
	}

	s, err := NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}
	if _, err := s.LoadState("America/Vancouver"); err == nil {
		t.Fatalf("expected error on corrupt state.json, got nil")
	}

	// Verify corrupt file was NOT overwritten with blank defaults.
	raw, _ := os.ReadFile(statePath)
	if string(raw) != "{corrupt json" {
		t.Fatalf("corrupt state.json was unexpectedly modified: %q", string(raw))
	}
}

func TestAuditAppendAndTail(t *testing.T) {
	dir := t.TempDir()
	s, err := NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}

	// Missing audit.jsonl returns empty slice, no error.
	empty, err := s.ReadAuditTail("", 10)
	if err != nil || len(empty) != 0 {
		t.Fatalf("expected empty audit tail, got len=%d err=%v", len(empty), err)
	}

	events := []model.AuditEvent{
		{TimestampMs: 1, Actor: "cli", GroupId: "default", Action: "a1", Outcome: "applied"},
		{TimestampMs: 2, Actor: "cli", GroupId: "phones", Action: "a2", Outcome: "queued"},
		{TimestampMs: 3, Actor: "cli", GroupId: "default", Action: "a3", Outcome: "applied"},
		{TimestampMs: 4, Actor: "cli", GroupId: "phones", Action: "a4", Outcome: "cancelled"},
		{TimestampMs: 5, Actor: "cli", GroupId: "default", Action: "a5", Outcome: "applied"},
	}
	if err := s.AppendAudit(events); err != nil {
		t.Fatalf("AppendAudit: %v", err)
	}

	last3, err := s.ReadAuditTail("", 3)
	if err != nil || len(last3) != 3 || last3[0].TimestampMs != 3 || last3[2].TimestampMs != 5 {
		t.Fatalf("tail(3) = %+v, err=%v", last3, err)
	}

	phonesOnly, err := s.ReadAuditTail("phones", 10)
	if err != nil || len(phonesOnly) != 2 || phonesOnly[0].Action != "a2" || phonesOnly[1].Action != "a4" {
		t.Fatalf("phones tail = %+v, err=%v", phonesOnly, err)
	}

	auditPath := filepath.Join(dir, "audit.jsonl")
	info, err := os.Stat(auditPath)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("audit.jsonl perm bad: info=%v err=%v", info, err)
	}
	raw, _ := os.ReadFile(auditPath)
	if !strings.Contains(string(raw), `"timestampMs"`) {
		t.Fatalf("audit.jsonl missing unified timestampMs key: %s", string(raw))
	}
}

func TestConcurrentSavesAndAudit(t *testing.T) {
	dir := t.TempDir()
	s, err := NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(worker int) {
			defer wg.Done()
			st := model.NewServerState("America/Vancouver")
			st.Revision = int64(worker + 1)
			if err := s.SaveState(st); err != nil {
				t.Errorf("worker %d SaveState: %v", worker, err)
			}
			ev := model.AuditEvent{
				TimestampMs: int64(worker + 1),
				Actor:       "worker",
				GroupId:     "default",
				Action:      "concurrent",
				Outcome:     "applied",
			}
			if err := s.AppendAudit([]model.AuditEvent{ev}); err != nil {
				t.Errorf("worker %d AppendAudit: %v", worker, err)
			}
		}(i)
	}
	wg.Wait()

	if _, err := s.LoadState("America/Vancouver"); err != nil {
		t.Fatalf("LoadState after concurrent saves: %v", err)
	}
	all, err := s.ReadAuditTail("", 100)
	if err != nil || len(all) != 8 {
		t.Fatalf("expected 8 audit events, got len=%d err=%v", len(all), err)
	}
}
