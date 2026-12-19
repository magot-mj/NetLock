package cli

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"netlock/server/internal/api"
	"netlock/server/internal/auth"
	"netlock/server/internal/model"
	"netlock/server/internal/store"
	"strings"
	"testing"
)

func startTestHTTPServer(t *testing.T) *httptest.Server {
	t.Helper()
	st, err := store.NewJSONStore(t.TempDir())
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}
	guard := auth.NewGuard("test-token", nil, nil)
	srv, err := api.NewServer(st, guard, "America/Vancouver", nil)
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(ts.Close)
	return ts
}

func execCLI(t *testing.T, serverURL string, args ...string) (int, string, string) {
	t.Helper()
	var stdout, stderr bytes.Buffer
	fullArgs := append([]string{"--server", serverURL}, args...)
	code := Run(fullArgs, &stdout, &stderr)
	return code, stdout.String(), stderr.String()
}

func TestCLIStatusAndGroupLifecycle(t *testing.T) {
	ts := startTestHTTPServer(t)

	code, out, errOut := execCLI(t, ts.URL, "status")
	if code != 0 || !strings.Contains(out, "default") {
		t.Fatalf("status code=%d out=%q err=%q", code, out, errOut)
	}

	code, out, errOut = execCLI(t, ts.URL, "group", "create", "phones", "--name", "Phones", "--clone-from", "default")
	if code != 0 || !strings.Contains(out, "phones") {
		t.Fatalf("group create code=%d out=%q err=%q", code, out, errOut)
	}

	code, out, errOut = execCLI(t, ts.URL, "group", "list")
	if code != 0 || !strings.Contains(out, "default") || !strings.Contains(out, "phones") {
		t.Fatalf("group list code=%d out=%q err=%q", code, out, errOut)
	}

	code, out, errOut = execCLI(t, ts.URL, "--json", "group", "show", "phones")
	if code != 0 {
		t.Fatalf("group show --json code=%d err=%q", code, errOut)
	}
	var grp model.Group
	if err := json.Unmarshal([]byte(out), &grp); err != nil || grp.Id != "phones" || grp.Name != "Phones" {
		t.Fatalf("unmarshal group show: err=%v grp=%+v", err, grp)
	}

	code, _, errOut = execCLI(t, ts.URL, "group", "delete", "default")
	if code != 1 || !strings.Contains(errOut, "cannot delete default group") {
		t.Fatalf("delete default code=%d err=%q", code, errOut)
	}

	code, _, errOut = execCLI(t, ts.URL, "group", "delete", "phones")
	if code != 0 {
		t.Fatalf("delete phones code=%d err=%q", code, errOut)
	}
}

func TestCLIScheduleParsingAndPendingCancel(t *testing.T) {
	ts := startTestHTTPServer(t)

	code, _, errOut := execCLI(
		t, ts.URL,
		"schedule", "add",
		"--id", "bed",
		"--name", "Bedtime",
		"--days", "weekdays",
		"--start", "22:30",
		"--end", "06:30",
		"--internet=true",
		"--essential=true",
	)
	if code != 0 {
		t.Fatalf("schedule add code=%d err=%q", code, errOut)
	}

	_, rawGrp, _ := execCLI(t, ts.URL, "--json", "group", "show", "default")
	var grp model.Group
	if err := json.Unmarshal([]byte(rawGrp), &grp); err != nil {
		t.Fatalf("unmarshal group: %v", err)
	}
	bed, ok := grp.Policy.Schedules["bed"]
	if !ok || bed.StartMin != 1350 || bed.EndMin != 390 || len(bed.DaysOfWeek) != 5 || !bed.AllowEssentialApps {
		t.Fatalf("unexpected schedule saved: %+v", bed)
	}

	code, out, errOut := execCLI(t, ts.URL, "schedule", "list")
	if code != 0 || !strings.Contains(out, "Bedtime") {
		t.Fatalf("schedule list code=%d out=%q err=%q", code, out, errOut)
	}

	code, out, errOut = execCLI(t, ts.URL, "schedule", "disable", "bed")
	if code != 0 || !strings.Contains(out, "queued") {
		t.Fatalf("schedule disable code=%d out=%q err=%q", code, out, errOut)
	}

	code, rawPending, errOut := execCLI(t, ts.URL, "--json", "pending", "list")
	if code != 0 {
		t.Fatalf("pending list --json code=%d err=%q", code, errOut)
	}
	var pending []model.PendingChange
	if err := json.Unmarshal([]byte(rawPending), &pending); err != nil || len(pending) != 1 {
		t.Fatalf("pending unmarshal err=%v pending=%+v", err, pending)
	}

	code, out, errOut = execCLI(t, ts.URL, "pending", "cancel", pending[0].Id)
	if code != 0 || !strings.Contains(out, "cancelled") {
		t.Fatalf("pending cancel code=%d out=%q err=%q", code, out, errOut)
	}
}

func TestCLIPolicyMutationsAndPartialHardening(t *testing.T) {
	ts := startTestHTTPServer(t)

	if code, _, errOut := execCLI(t, ts.URL, "delay", "set", "90"); code != 0 {
		t.Fatalf("delay set: code=%d err=%q", code, errOut)
	}
	if code, _, errOut := execCLI(t, ts.URL, "hardening", "set", "--block-debugging=true"); code != 0 {
		t.Fatalf("hardening set: code=%d err=%q", code, errOut)
	}
	if code, _, errOut := execCLI(t, ts.URL, "dns", "set", "--mode", "LOCKED_HOST", "--host", "family.cloudflare-dns.com"); code != 0 {
		t.Fatalf("dns set: code=%d err=%q", code, errOut)
	}
	if code, _, errOut := execCLI(t, ts.URL, "apps", "add", "com.maps"); code != 0 {
		t.Fatalf("apps add: code=%d err=%q", code, errOut)
	}
	if code, _, errOut := execCLI(t, ts.URL, "lan", "set", "off"); code != 0 {
		t.Fatalf("lan set: code=%d err=%q", code, errOut)
	}

	_, rawGrp, _ := execCLI(t, ts.URL, "--json", "group", "show", "default")
	var grp model.Group
	if err := json.Unmarshal([]byte(rawGrp), &grp); err != nil {
		t.Fatalf("unmarshal group: %v", err)
	}
	if grp.Policy.DelayMinutes != 90 {
		t.Fatalf("delay = %d, want 90", grp.Policy.DelayMinutes)
	}
	if !grp.Policy.Hardening.BlockDebugging || !grp.Policy.Hardening.LockPrivateDns {
		t.Fatalf("partial hardening clobbered other fields: %+v", grp.Policy.Hardening)
	}
	if grp.Policy.Dns.Mode != model.DnsLockedHost || grp.Policy.Dns.Hostname != "family.cloudflare-dns.com" {
		t.Fatalf("unexpected dns: %+v", grp.Policy.Dns)
	}
	if len(grp.PendingQueue) != 1 {
		t.Fatalf("expected queued apps addition, got %+v", grp.PendingQueue)
	}
}

func TestCLIDeviceAssignAndAudit(t *testing.T) {
	ts := startTestHTTPServer(t)

	resp, err := http.Get(ts.URL + "/v2/device/policy?deviceId=uuid-s23&deviceName=s23&appVersion=1.1.0")
	if err != nil {
		t.Fatalf("register device: %v", err)
	}
	_ = resp.Body.Close()

	if code, _, errOut := execCLI(t, ts.URL, "group", "create", "phones", "--clone-from", "default"); code != 0 {
		t.Fatalf("group create: code=%d err=%q", code, errOut)
	}

	code, out, errOut := execCLI(t, ts.URL, "device", "list")
	if code != 0 || !strings.Contains(out, "s23") || !strings.Contains(out, "uuid-s23") {
		t.Fatalf("device list code=%d out=%q err=%q", code, out, errOut)
	}

	code, out, errOut = execCLI(t, ts.URL, "device", "assign", "s23", "phones")
	if code != 0 || !strings.Contains(out, "applied") {
		t.Fatalf("device assign code=%d out=%q err=%q", code, out, errOut)
	}

	code, out, errOut = execCLI(t, ts.URL, "audit", "--tail", "10")
	if code != 0 || !strings.Contains(out, "group_create") || !strings.Contains(out, "cli:") {
		t.Fatalf("audit code=%d out=%q err=%q", code, out, errOut)
	}
}

func TestCLIUsageAndHTTPErrors(t *testing.T) {
	ts := startTestHTTPServer(t)

	var stdout, stderr bytes.Buffer
	if code := Run(nil, &stdout, &stderr); code != 2 {
		t.Fatalf("empty args code = %d, want 2", code)
	}
	if code, _, _ := execCLI(t, ts.URL, "unknown-cmd"); code != 2 {
		t.Fatalf("unknown cmd code = %d, want 2", code)
	}
	if code, _, _ := execCLI(t, ts.URL, "schedule", "add", "--id", "x", "--name", "X", "--days", "daily", "--start", "25:99", "--end", "07:00"); code != 2 {
		t.Fatalf("bad time code = %d, want 2", code)
	}
	if code, _, _ := execCLI(t, ts.URL, "device", "assign", "only-one-arg"); code != 2 {
		t.Fatalf("missing arg code = %d, want 2", code)
	}
	if code, _, errOut := execCLI(t, ts.URL, "group", "show", "nonexistent"); code != 1 || !strings.Contains(errOut, "404") {
		t.Fatalf("404 group show code=%d err=%q", code, errOut)
	}
}
