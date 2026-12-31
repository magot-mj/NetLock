package api

import (
	"bytes"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"netlock/server/internal/auth"
	"netlock/server/internal/model"
	"netlock/server/internal/store"
	"strings"
	"sync"
	"testing"
	"time"
)

const (
	loopbackPeer = "127.0.0.1:50000"
	trustedPeer  = "100.88.65.106:50000"  // resolves to "idea-s3"
	phonePeer    = "100.108.84.113:50000" // resolves to "mgt-s23" (not in trustedNodes)
	lanPeer      = "192.168.1.50:50000"
	testToken    = "test-admin-token"
)

type fakeClock struct {
	mu sync.Mutex
	ms int64
}

func newFakeClock(t time.Time) *fakeClock {
	return &fakeClock{ms: t.UnixMilli()}
}

func (c *fakeClock) NowMs() int64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.ms
}

func (c *fakeClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.ms += d.Milliseconds()
}

func newTestServer(t *testing.T, start time.Time) (*Server, *fakeClock) {
	t.Helper()
	st, err := store.NewJSONStore(t.TempDir())
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}
	resolver := func(remoteAddr string) string {
		switch remoteAddr {
		case trustedPeer:
			return "idea-s3"
		case phonePeer:
			return "mgt-s23"
		default:
			return ""
		}
	}
	guard := auth.NewGuard(testToken, []string{"idea-s3"}, resolver)
	clk := newFakeClock(start)

	srv, err := NewServer(st, guard, "America/Vancouver", clk.NowMs)
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	return srv, clk
}

func doJSON(
	t *testing.T,
	h http.Handler,
	method, path, remoteAddr, token, actor string,
	reqBody any,
	respOut any,
) int {
	t.Helper()
	var bodyReader *bytes.Reader
	if reqBody != nil {
		raw, err := json.Marshal(reqBody)
		if err != nil {
			t.Fatalf("marshal req: %v", err)
		}
		bodyReader = bytes.NewReader(raw)
	} else {
		bodyReader = bytes.NewReader(nil)
	}

	req := httptest.NewRequest(method, path, bodyReader)
	req.RemoteAddr = remoteAddr
	if reqBody != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if actor != "" {
		req.Header.Set(auth.ActorHeader, actor)
	}

	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)

	if respOut != nil && rec.Body.Len() > 0 {
		if err := json.Unmarshal(rec.Body.Bytes(), respOut); err != nil {
			t.Fatalf("%s %s (status %d) unmarshal: %v; body=%s", method, path, rec.Code, err, rec.Body.String())
		}
	}
	return rec.Code
}

func vancouverDate(t *testing.T, year int, month time.Month, day, hour, min int) time.Time {
	t.Helper()
	loc, err := time.LoadLocation("America/Vancouver")
	if err != nil {
		t.Fatalf("LoadLocation: %v", err)
	}
	return time.Date(year, month, day, hour, min, 0, 0, loc)
}

func TestHealthAndAuthBoundaries(t *testing.T) {
	start := vancouverDate(t, 2026, 12, 14, 10, 0)
	srv, clk := newTestServer(t, start)
	h := srv.Handler()

	var health model.HealthResponse
	if code := doJSON(t, h, http.MethodGet, "/health", phonePeer, "", "", nil, &health); code != http.StatusOK {
		t.Fatalf("tailnet /health = %d, want 200", code)
	}
	if !health.Ok || health.ServerTimeMs != clk.NowMs() {
		t.Fatalf("unexpected health: %+v", health)
	}

	if code := doJSON(t, h, http.MethodGet, "/health", lanPeer, "", "", nil, nil); code != http.StatusForbidden {
		t.Fatalf("lan /health = %d, want 403", code)
	}
	if code := doJSON(t, h, http.MethodGet, "/v2/device/policy?deviceId=d1", lanPeer, "", "", nil, nil); code != http.StatusForbidden {
		t.Fatalf("lan device policy = %d, want 403", code)
	}

	// Admin boundaries: loopback ok, trusted node ok without token, phone 401 without token & 200 with token, LAN 403 even with token.
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/status", loopbackPeer, "", "", nil, nil); code != http.StatusOK {
		t.Fatalf("loopback admin = %d, want 200", code)
	}
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/status", trustedPeer, "", "", nil, nil); code != http.StatusOK {
		t.Fatalf("trusted node admin = %d, want 200", code)
	}
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/status", phonePeer, "", "", nil, nil); code != http.StatusUnauthorized {
		t.Fatalf("untrusted tailnet admin no token = %d, want 401", code)
	}
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/status", phonePeer, testToken, "", nil, nil); code != http.StatusOK {
		t.Fatalf("tailnet admin with token = %d, want 200", code)
	}
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/status", lanPeer, testToken, "", nil, nil); code != http.StatusForbidden {
		t.Fatalf("lan admin with token = %d, want 403", code)
	}
}

func TestDeviceAutoRegistrationAndHeartbeat(t *testing.T) {
	srv, _ := newTestServer(t, vancouverDate(t, 2026, 12, 14, 10, 0))
	h := srv.Handler()

	if code := doJSON(t, h, http.MethodGet, "/v2/device/policy", phonePeer, "", "", nil, nil); code != http.StatusBadRequest {
		t.Fatalf("missing deviceId = %d, want 400", code)
	}

	var polResp model.DevicePolicyResponse
	code := doJSON(t, h, http.MethodGet, "/v2/device/policy?deviceId=uuid-s23&deviceName=s23&appVersion=1.1.0", phonePeer, "", "", nil, &polResp)
	if code != http.StatusOK {
		t.Fatalf("device policy = %d, want 200", code)
	}
	if polResp.GroupId != model.DefaultGroupId || polResp.Policy.DelayMinutes != 15 || polResp.Policy.Hardening.LockVpn {
		t.Fatalf("unexpected initial policy: %+v", polResp)
	}

	rev4 := int64(4)
	hbReq := model.DeviceHeartbeatRequest{
		DeviceId:           "uuid-s23",
		DeviceName:         "s23",
		AppVersion:         "1.1.1",
		LastPulledRevision: &rev4,
	}
	var hbResp model.DeviceHeartbeatResponse
	if code := doJSON(t, h, http.MethodPost, "/v2/device/heartbeat", phonePeer, "", "", hbReq, &hbResp); code != http.StatusOK || !hbResp.Ok {
		t.Fatalf("heartbeat = %d, resp=%+v", code, hbResp)
	}

	var devices map[string]*model.Device
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/devices", loopbackPeer, "", "", nil, &devices); code != http.StatusOK {
		t.Fatalf("get devices = %d", code)
	}
	dev := devices["uuid-s23"]
	if dev == nil || dev.AppVersion != "1.1.1" || dev.LastPulledRevision != 4 {
		t.Fatalf("device not updated: %+v", dev)
	}
}

func TestGroupCreateCloneAndDeleteGuards(t *testing.T) {
	srv, _ := newTestServer(t, vancouverDate(t, 2026, 12, 14, 10, 0))
	h := srv.Handler()

	// Tighten default delay to 90m, then clone "phones" from "default".
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 90}, nil)

	var created model.Group
	code := doJSON(t, h, http.MethodPost, "/v2/admin/groups", loopbackPeer, "", "", model.CreateGroupRequest{
		Id:        "phones",
		Name:      "Phones",
		CloneFrom: "default",
	}, &created)
	if code != http.StatusCreated || created.Policy.DelayMinutes != 90 {
		t.Fatalf("create cloned group = %d, group=%+v", code, created)
	}

	// Mutating default further must not mutate cloned "phones".
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 120}, nil)
	var phones model.Group
	doJSON(t, h, http.MethodGet, "/v2/admin/groups/phones", loopbackPeer, "", "", nil, &phones)
	if phones.Policy.DelayMinutes != 90 {
		t.Fatalf("clone was not independent: got delay %d, want 90", phones.Policy.DelayMinutes)
	}

	// Invalid timezone -> 400, duplicate group -> 409, deleting default -> 400.
	if code := doJSON(t, h, http.MethodPost, "/v2/admin/groups", loopbackPeer, "", "", model.CreateGroupRequest{Id: "bad", Timezone: "Mars/Olympus"}, nil); code != http.StatusBadRequest {
		t.Fatalf("bad timezone = %d, want 400", code)
	}
	if code := doJSON(t, h, http.MethodPost, "/v2/admin/groups", loopbackPeer, "", "", model.CreateGroupRequest{Id: "phones"}, nil); code != http.StatusConflict {
		t.Fatalf("duplicate group = %d, want 409", code)
	}
	if code := doJSON(t, h, http.MethodDelete, "/v2/admin/groups/default", loopbackPeer, "", "", nil, nil); code != http.StatusBadRequest {
		t.Fatalf("delete default = %d, want 400", code)
	}

	// Tighten phones to 150m, register device in default (120m), move immediately to phones (150m), verify delete blocked (409).
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/phones/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 150}, nil)
	doJSON(t, h, http.MethodGet, "/v2/device/policy?deviceId=uuid-s23&deviceName=s23", phonePeer, "", "", nil, nil)
	doJSON(t, h, http.MethodPut, "/v2/admin/devices/uuid-s23/group", loopbackPeer, "", "", model.AssignDeviceGroupRequest{GroupId: "phones"}, nil)

	if code := doJSON(t, h, http.MethodDelete, "/v2/admin/groups/phones", loopbackPeer, "", "", nil, nil); code != http.StatusConflict {
		t.Fatalf("delete non-empty group = %d, want 409", code)
	}

	// Tighten default to 180m, move device back immediately, then delete empty "phones" -> 200.
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 180}, nil)
	doJSON(t, h, http.MethodPut, "/v2/admin/devices/uuid-s23/group", loopbackPeer, "", "", model.AssignDeviceGroupRequest{GroupId: "default"}, nil)
	if code := doJSON(t, h, http.MethodDelete, "/v2/admin/groups/phones", loopbackPeer, "", "", nil, nil); code != http.StatusOK {
		t.Fatalf("delete empty group = %d, want 200", code)
	}
}

func TestAdminTightenLoosenFIFOAndMaturationOverHTTP(t *testing.T) {
	srv, clk := newTestServer(t, vancouverDate(t, 2026, 12, 14, 10, 0))
	h := srv.Handler()

	// Tighten default delay to 60m first (default is 15m), then queue 60m -> 15m.
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 60}, nil)

	var res1 model.MutationResult
	code := doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 15}, &res1)
	if code != http.StatusOK || res1.Outcome != "queued" || res1.Pending == nil || res1.Pending.Status != model.PendingStatusActive {
		t.Fatalf("queue #1 = %d, res=%+v", code, res1)
	}

	clk.Advance(10 * time.Minute)
	var res2 model.MutationResult
	code = doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/lan", loopbackPeer, "", "", model.SetLanRequest{AllowLan: true}, &res2)
	if code != http.StatusOK || res2.Outcome != "queued" || res2.Pending == nil || res2.Pending.Status != model.PendingStatusQueued {
		t.Fatalf("queue #2 = %d, res=%+v", code, res2)
	}

	// Advance +50m (total +60m): delay decrease matures to 15m, LAN item becomes ACTIVE head.
	clk.Advance(50 * time.Minute)
	var pol model.DevicePolicyResponse
	doJSON(t, h, http.MethodGet, "/v2/device/policy?deviceId=uuid-s23", phonePeer, "", "", nil, &pol)
	if pol.Policy.DelayMinutes != 15 || pol.Policy.AllowLan {
		t.Fatalf("expected delay=15 and allowLan=false at T+60m, got %+v", pol.Policy)
	}
	if len(pol.PendingQueue) != 1 || pol.PendingQueue[0].Status != model.PendingStatusActive {
		t.Fatalf("expected LAN item active at head, got %+v", pol.PendingQueue)
	}

	// Cancel LAN item over HTTP.
	lanPendingId := pol.PendingQueue[0].Id
	var cancelRes model.MutationResult
	code = doJSON(t, h, http.MethodDelete, "/v2/admin/groups/default/pending/"+lanPendingId, loopbackPeer, "", "", nil, &cancelRes)
	if code != http.StatusOK || cancelRes.Outcome != "cancelled" {
		t.Fatalf("cancel pending = %d, res=%+v", code, cancelRes)
	}

	var remaining []model.PendingChange
	doJSON(t, h, http.MethodGet, "/v2/admin/groups/default/pending", loopbackPeer, "", "", nil, &remaining)
	if len(remaining) != 0 {
		t.Fatalf("expected empty pending queue, got %+v", remaining)
	}
}

func TestScheduleUpsertDisableDeleteEndpoints(t *testing.T) {
	// Monday 2026-12-14 23:00 Vancouver (inside 22:00..06:00 overnight window).
	start := vancouverDate(t, 2026, 12, 14, 23, 0)
	wantSixAm := vancouverDate(t, 2026, 12, 15, 6, 0).UnixMilli()
	srv, clk := newTestServer(t, start)
	h := srv.Handler()

	bed := model.Schedule{
		Name:             "Bedtime",
		Enabled:          true,
		DaysOfWeek:       []int{1, 2, 3, 4, 5, 6, 7},
		StartMin:         22 * 60,
		EndMin:           6 * 60,
		BlockAllInternet: true,
	}
	var addRes model.MutationResult
	if code := doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/schedules/bed", loopbackPeer, "", "", bed, &addRes); code != http.StatusOK || addRes.Outcome != "applied" {
		t.Fatalf("upsert schedule = %d, res=%+v", code, addRes)
	}

	// Disable during active window -> locked in until 06:00 Tuesday (7h > 60m delay).
	var disRes model.MutationResult
	if code := doJSON(t, h, http.MethodPost, "/v2/admin/groups/default/schedules/bed/disable", loopbackPeer, "", "", nil, &disRes); code != http.StatusOK || disRes.Outcome != "queued" {
		t.Fatalf("disable schedule = %d, res=%+v", code, disRes)
	}
	if disRes.Pending == nil || disRes.Pending.EffectiveAtMs == nil || *disRes.Pending.EffectiveAtMs != wantSixAm {
		t.Fatalf("lock-in effectiveAtMs = %v, want %d", disRes.Pending, wantSixAm)
	}

	// Advance 7 hours to 06:00 -> schedule is now disabled; test re-enable then disable+delete.
	clk.Advance(7 * time.Hour)
	var enRes model.MutationResult
	if code := doJSON(t, h, http.MethodPost, "/v2/admin/groups/default/schedules/bed/enable", loopbackPeer, "", "", nil, &enRes); code != http.StatusOK || enRes.Outcome != "applied" {
		t.Fatalf("enable schedule = %d, res=%+v", code, enRes)
	}

	// At 06:00 window is inactive, so delete only waits normal 60m delay.
	var delRes model.MutationResult
	if code := doJSON(t, h, http.MethodDelete, "/v2/admin/groups/default/schedules/bed", loopbackPeer, "", "", nil, &delRes); code != http.StatusOK || delRes.Outcome != "queued" {
		t.Fatalf("delete schedule = %d, res=%+v", code, delRes)
	}
	clk.Advance(60 * time.Minute)

	var grp model.Group
	doJSON(t, h, http.MethodGet, "/v2/admin/groups/default", loopbackPeer, "", "", nil, &grp)
	if len(grp.Policy.Schedules) != 0 {
		t.Fatalf("expected schedule deleted after maturation, got %+v", grp.Policy.Schedules)
	}
}

func TestDeviceAssignByNameAndAntiBypass(t *testing.T) {
	srv, clk := newTestServer(t, vancouverDate(t, 2026, 12, 14, 12, 0))
	h := srv.Handler()

	// Register "uuid-s23" with friendly name "s23" in default (60m).
	doJSON(t, h, http.MethodGet, "/v2/device/policy?deviceId=uuid-s23&deviceName=s23", phonePeer, "", "", nil, nil)

	// Create "strict" (120m) and "loose" (15m).
	doJSON(t, h, http.MethodPost, "/v2/admin/groups", loopbackPeer, "", "", model.CreateGroupRequest{Id: "strict", Name: "Strict"}, nil)
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/strict/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 120}, nil)

	doJSON(t, h, http.MethodPost, "/v2/admin/groups", loopbackPeer, "", "", model.CreateGroupRequest{Id: "loose", Name: "Loose"}, nil)
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/loose/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 5}, nil)
	clk.Advance(15 * time.Minute) // let loose's 15m -> 5m delay reduction mature

	// Move by friendly name "s23" to stricter group -> immediate!
	var upRes model.MutationResult
	if code := doJSON(t, h, http.MethodPut, "/v2/admin/devices/s23/group", loopbackPeer, "", "", model.AssignDeviceGroupRequest{GroupId: "strict"}, &upRes); code != http.StatusOK || upRes.Outcome != "applied" {
		t.Fatalf("move to strict = %d, res=%+v", code, upRes)
	}

	// Move "s23" from strict (120m) to loose (15m) -> queued in strict's pending queue!
	var downRes model.MutationResult
	if code := doJSON(t, h, http.MethodPut, "/v2/admin/devices/s23/group", loopbackPeer, "", "", model.AssignDeviceGroupRequest{GroupId: "loose"}, &downRes); code != http.StatusOK || downRes.Outcome != "queued" {
		t.Fatalf("move to loose = %d, res=%+v", code, downRes)
	}

	// Deleting "loose" while a pending move targets it must fail with 409 Conflict.
	if code := doJSON(t, h, http.MethodDelete, "/v2/admin/groups/loose", loopbackPeer, "", "", nil, nil); code != http.StatusConflict {
		t.Fatalf("delete pending target group = %d, want 409", code)
	}

	clk.Advance(120 * time.Minute)
	var pol model.DevicePolicyResponse
	doJSON(t, h, http.MethodGet, "/v2/device/policy?deviceId=uuid-s23", phonePeer, "", "", nil, &pol)
	if pol.GroupId != "loose" {
		t.Fatalf("device group after maturation = %q, want loose", pol.GroupId)
	}
}

func TestAuditEndpointRecordsHistory(t *testing.T) {
	srv, _ := newTestServer(t, vancouverDate(t, 2026, 12, 14, 12, 0))
	h := srv.Handler()

	doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/delay", loopbackPeer, "", "magot@opti-7040f", model.SetDelayRequest{DelayMinutes: 90}, nil)
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/delay", trustedPeer, "", "", model.SetDelayRequest{DelayMinutes: 120}, nil)

	var auditResp model.AuditResponse
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/audit?group=default&limit=10", loopbackPeer, "", "", nil, &auditResp); code != http.StatusOK {
		t.Fatalf("get audit = %d, want 200", code)
	}
	if len(auditResp.Events) < 2 {
		t.Fatalf("expected >= 2 audit events, got %+v", auditResp.Events)
	}

	var sawCLI, sawTrusted bool
	for _, ev := range auditResp.Events {
		if ev.Actor == "cli:magot@opti-7040f" && ev.TimestampMs > 0 {
			sawCLI = true
		}
		if ev.Actor == "admin@idea-s3" && ev.TimestampMs > 0 {
			sawTrusted = true
		}
	}
	if !sawCLI || !sawTrusted {
		t.Fatalf("missing expected actors in audit events: %+v", auditResp.Events)
	}
}

type failSaveStore struct {
	store.Store
	failSave bool
}

func (f *failSaveStore) SaveState(state *model.ServerState) error {
	if f.failSave {
		return errors.New("simulated disk full")
	}
	return f.Store.SaveState(state)
}

func TestHeartbeatOmittedRevisionPreservesStoredValue(t *testing.T) {
	srv, _ := newTestServer(t, vancouverDate(t, 2026, 12, 14, 10, 0))
	h := srv.Handler()

	doJSON(t, h, http.MethodGet, "/v2/device/policy?deviceId=uuid-s23&deviceName=s23", phonePeer, "", "", nil, nil)

	rev7 := int64(7)
	doJSON(t, h, http.MethodPost, "/v2/device/heartbeat", phonePeer, "", "", model.DeviceHeartbeatRequest{
		DeviceId:           "uuid-s23",
		AppVersion:         "1.1.0",
		LastPulledRevision: &rev7,
	}, nil)

	// Heartbeat omitting lastPulledRevision must preserve 7 instead of resetting to 0.
	if code := doJSON(t, h, http.MethodPost, "/v2/device/heartbeat", phonePeer, "", "", model.DeviceHeartbeatRequest{
		DeviceId:   "uuid-s23",
		AppVersion: "1.1.2",
	}, nil); code != http.StatusOK {
		t.Fatalf("omitted-rev heartbeat = %d, want 200", code)
	}

	var devices map[string]*model.Device
	doJSON(t, h, http.MethodGet, "/v2/admin/devices", loopbackPeer, "", "", nil, &devices)
	if devices["uuid-s23"].LastPulledRevision != 7 || devices["uuid-s23"].AppVersion != "1.1.2" {
		t.Fatalf("unexpected device state after omitted revision: %+v", devices["uuid-s23"])
	}

	// Explicit 0 still updates LastPulledRevision to 0.
	rev0 := int64(0)
	doJSON(t, h, http.MethodPost, "/v2/device/heartbeat", phonePeer, "", "", model.DeviceHeartbeatRequest{
		DeviceId:           "uuid-s23",
		LastPulledRevision: &rev0,
	}, nil)
	doJSON(t, h, http.MethodGet, "/v2/admin/devices", loopbackPeer, "", "", nil, &devices)
	if devices["uuid-s23"].LastPulledRevision != 0 {
		t.Fatalf("expected explicit 0 to update revision, got %d", devices["uuid-s23"].LastPulledRevision)
	}
}

func TestSaveStateFailureRollsBackMemory(t *testing.T) {
	baseStore, err := store.NewJSONStore(t.TempDir())
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}
	fs := &failSaveStore{Store: baseStore}
	guard := auth.NewGuard(testToken, nil, nil)
	clk := newFakeClock(vancouverDate(t, 2026, 12, 14, 10, 0))

	srv, err := NewServer(fs, guard, "America/Vancouver", clk.NowMs)
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	h := srv.Handler()

	fs.failSave = true
	if code := doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 90}, nil); code != http.StatusInternalServerError {
		t.Fatalf("failed save status = %d, want 500", code)
	}

	// In-memory state must match disk (still 60m, not 90m).
	fs.failSave = false
	var status model.AdminStatusResponse
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/status", loopbackPeer, "", "", nil, &status); code != http.StatusOK {
		t.Fatalf("status = %d, want 200", code)
	}
	if got := status.Groups[model.DefaultGroupId].Policy.DelayMinutes; got != 15 {
		t.Fatalf("in-memory delay after failed save = %d, want 15", got)
	}
}

func TestEnableExpiredScheduleRefreshes30DayExpiry(t *testing.T) {
	start := vancouverDate(t, 2026, 12, 14, 12, 0)
	srv, clk := newTestServer(t, start)
	h := srv.Handler()

	sched := model.Schedule{
		Name:             "Study",
		Enabled:          true,
		DaysOfWeek:       []int{1, 2, 3, 4, 5},
		StartMin:         9 * 60,
		EndMin:           11 * 60,
		BlockAllInternet: true,
	}
	if code := doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/schedules/study", loopbackPeer, "", "", sched, nil); code != http.StatusOK {
		t.Fatalf("add schedule = %d, want 200", code)
	}

	// Advance 31 days -> schedule auto-expires on next request.
	clk.Advance(31 * 24 * time.Hour)
	var grp model.Group
	doJSON(t, h, http.MethodGet, "/v2/admin/groups/default", loopbackPeer, "", "", nil, &grp)
	if grp.Policy.Schedules["study"].Enabled {
		t.Fatalf("expected schedule to be auto-disabled after 31 days")
	}

	// POST /enable reactivates immediately with a fresh 30-day expiry.
	nowAtEnable := clk.NowMs()
	var enRes model.MutationResult
	if code := doJSON(t, h, http.MethodPost, "/v2/admin/groups/default/schedules/study/enable", loopbackPeer, "", "", nil, &enRes); code != http.StatusOK || enRes.Outcome != "applied" {
		t.Fatalf("reactivate = %d, res=%+v", code, enRes)
	}

	doJSON(t, h, http.MethodGet, "/v2/admin/groups/default", loopbackPeer, "", "", nil, &grp)
	got := grp.Policy.Schedules["study"]
	if !got.Enabled || got.ExpiresAtMs != nowAtEnable+model.DefaultScheduleExpiryMs {
		t.Fatalf("reactivated schedule = %+v, want Enabled=true ExpiresAtMs=%d", got, nowAtEnable+model.DefaultScheduleExpiryMs)
	}
}

func TestWebDashboardAuthAndCSRFCycle(t *testing.T) {
	srv, _ := newTestServer(t, vancouverDate(t, 2026, 12, 14, 10, 0))
	hash, err := auth.HashPassword("dashboard-pass")
	if err != nil {
		t.Fatalf("HashPassword: %v", err)
	}
	srv.guard.SetPasswordHash(hash)
	h := srv.Handler()

	// Static UI served on loopback & tailnet with security headers, blocked on LAN.
	for _, tc := range []struct {
		name     string
		path     string
		addr     string
		want     int
		wantType string
	}{
		{"loopback index", "/", loopbackPeer, http.StatusOK, "text/html; charset=utf-8"},
		{"tailnet index", "/", phonePeer, http.StatusOK, "text/html; charset=utf-8"},
		{"tailnet asset", "/assets/app.js", phonePeer, http.StatusOK, "application/javascript; charset=utf-8"},
		{"manifest mime", "/assets/manifest.webmanifest", loopbackPeer, http.StatusOK, "application/manifest+json; charset=utf-8"},
		{"svg icon mime", "/assets/netlock-admin-icon.svg", loopbackPeer, http.StatusOK, "image/svg+xml"},
		{"png 192 icon mime", "/assets/netlock-admin-192.png", loopbackPeer, http.StatusOK, "image/png"},
		{"png 512 icon mime", "/assets/netlock-admin-512.png", loopbackPeer, http.StatusOK, "image/png"},
		{"lan index blocked", "/", lanPeer, http.StatusForbidden, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, tc.path, nil)
			req.RemoteAddr = tc.addr
			rec := httptest.NewRecorder()
			h.ServeHTTP(rec, req)
			if rec.Code != tc.want {
				t.Fatalf("GET %s from %s = %d, want %d", tc.path, tc.addr, rec.Code, tc.want)
			}
			if tc.want == http.StatusOK {
				if rec.Header().Get("X-Content-Type-Options") != "nosniff" ||
					rec.Header().Get("X-Frame-Options") != "SAMEORIGIN" ||
					rec.Header().Get("Content-Security-Policy") == "" {
					t.Fatalf("missing security headers: %+v", rec.Header())
				}
				if tc.wantType != "" && rec.Header().Get("Content-Type") != tc.wantType {
					t.Fatalf("GET %s Content-Type = %q, want %q", tc.path, rec.Header().Get("Content-Type"), tc.wantType)
				}
			}
		})
	}

	// GET /v2/admin/session across all 3 tiers.
	var sess model.AdminSessionResponse
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/session", loopbackPeer, "", "", nil, &sess); code != http.StatusOK || !sess.Authenticated || sess.Tier != "loopback" {
		t.Fatalf("loopback session = %d %+v", code, sess)
	}
	sess = model.AdminSessionResponse{}
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/session", trustedPeer, "", "", nil, &sess); code != http.StatusOK || !sess.Authenticated || sess.Tier != "trusted" {
		t.Fatalf("trusted session = %d %+v", code, sess)
	}
	sess = model.AdminSessionResponse{}
	if code := doJSON(t, h, http.MethodGet, "/v2/admin/session", phonePeer, "", "", nil, &sess); code != http.StatusOK || sess.Authenticated || sess.Tier != "none" || !sess.PasswordConfigured {
		t.Fatalf("phone unauth session = %d %+v", code, sess)
	}

	// Wrong password -> 401.
	badBody, _ := json.Marshal(model.AdminLoginRequest{Password: "wrong"})
	badReq := httptest.NewRequest(http.MethodPost, "/v2/admin/login", bytes.NewReader(badBody))
	badReq.RemoteAddr = phonePeer
	badReq.Header.Set("Content-Type", "application/json")
	badReq.Header.Set(auth.UIHeader, "1")
	badRec := httptest.NewRecorder()
	h.ServeHTTP(badRec, badReq)
	if badRec.Code != http.StatusUnauthorized {
		t.Fatalf("wrong password login = %d, want 401", badRec.Code)
	}

	// Valid password -> 200 with HttpOnly SameSite=Strict cookie.
	okBody, _ := json.Marshal(model.AdminLoginRequest{Password: "dashboard-pass"})
	okReq := httptest.NewRequest(http.MethodPost, "/v2/admin/login", bytes.NewReader(okBody))
	okReq.RemoteAddr = phonePeer
	okReq.Header.Set("Content-Type", "application/json")
	okReq.Header.Set(auth.UIHeader, "1")
	okRec := httptest.NewRecorder()
	h.ServeHTTP(okRec, okReq)
	if okRec.Code != http.StatusOK {
		t.Fatalf("valid login = %d body=%s", okRec.Code, okRec.Body.String())
	}
	var sessionCookie *http.Cookie
	for _, c := range okRec.Result().Cookies() {
		if c.Name == auth.SessionCookieName {
			sessionCookie = c
			break
		}
	}
	if sessionCookie == nil || !sessionCookie.HttpOnly || sessionCookie.SameSite != http.SameSiteStrictMode {
		t.Fatalf("unexpected session cookie: %+v", sessionCookie)
	}

	// GET with cookie -> 200.
	statusReq := httptest.NewRequest(http.MethodGet, "/v2/admin/status", nil)
	statusReq.RemoteAddr = phonePeer
	statusReq.AddCookie(sessionCookie)
	statusRec := httptest.NewRecorder()
	h.ServeHTTP(statusRec, statusReq)
	if statusRec.Code != http.StatusOK {
		t.Fatalf("status with cookie = %d, want 200", statusRec.Code)
	}

	// PUT with cookie and NO X-NetLock-UI -> 403.
	delayBody, _ := json.Marshal(model.SetDelayRequest{DelayMinutes: 90})
	noUIMut := httptest.NewRequest(http.MethodPut, "/v2/admin/groups/default/delay", bytes.NewReader(delayBody))
	noUIMut.RemoteAddr = phonePeer
	noUIMut.AddCookie(sessionCookie)
	noUIRec := httptest.NewRecorder()
	h.ServeHTTP(noUIRec, noUIMut)
	if noUIRec.Code != http.StatusForbidden {
		t.Fatalf("cookie mutation without UI header = %d, want 403", noUIRec.Code)
	}

	// PUT with cookie AND X-NetLock-UI: 1 -> 200.
	uiMut := httptest.NewRequest(http.MethodPut, "/v2/admin/groups/default/delay", bytes.NewReader(delayBody))
	uiMut.RemoteAddr = phonePeer
	uiMut.Header.Set(auth.UIHeader, "1")
	uiMut.AddCookie(sessionCookie)
	uiRec := httptest.NewRecorder()
	h.ServeHTTP(uiRec, uiMut)
	if uiRec.Code != http.StatusOK {
		t.Fatalf("cookie mutation with UI header = %d, want 200 body=%s", uiRec.Code, uiRec.Body.String())
	}

	// Logout -> 200, then old cookie -> 401.
	logoutReq := httptest.NewRequest(http.MethodPost, "/v2/admin/logout", nil)
	logoutReq.RemoteAddr = phonePeer
	logoutReq.Header.Set(auth.UIHeader, "1")
	logoutReq.AddCookie(sessionCookie)
	logoutRec := httptest.NewRecorder()
	h.ServeHTTP(logoutRec, logoutReq)
	if logoutRec.Code != http.StatusOK {
		t.Fatalf("logout = %d, want 200", logoutRec.Code)
	}

	afterReq := httptest.NewRequest(http.MethodGet, "/v2/admin/status", nil)
	afterReq.RemoteAddr = phonePeer
	afterReq.AddCookie(sessionCookie)
	afterRec := httptest.NewRecorder()
	h.ServeHTTP(afterRec, afterReq)
	if afterRec.Code != http.StatusUnauthorized {
		t.Fatalf("status after logout = %d, want 401", afterRec.Code)
	}

	// Cross-origin mutation from loopback -> 403.
	evilReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:8765/v2/admin/groups/default/schedules/bed/disable", nil)
	evilReq.RemoteAddr = loopbackPeer
	evilReq.Header.Set("Origin", "https://evil.example")
	evilRec := httptest.NewRecorder()
	h.ServeHTTP(evilRec, evilReq)
	if evilRec.Code != http.StatusForbidden {
		t.Fatalf("cross-origin loopback mutation = %d, want 403", evilRec.Code)
	}
}

func TestDeviceOnlyHandlerAndHubFacade(t *testing.T) {
	srv, _ := newTestServer(t, vancouverDate(t, 2026, 12, 14, 10, 0))
	dh := srv.DeviceHandler()
	h := srv.Handler()

	// Device-only handler serves /health and /v2/device/policy, rejects admin/web/hub.
	for _, tc := range []struct {
		method string
		path   string
		want   int
	}{
		{http.MethodGet, "/health", http.StatusOK},
		{http.MethodGet, "/v2/device/policy?deviceId=dev-1&name=s23", http.StatusOK},
		{http.MethodGet, "/", http.StatusNotFound},
		{http.MethodGet, "/v2/admin/status", http.StatusNotFound},
		{http.MethodGet, "/hub/manifest", http.StatusNotFound},
	} {
		req := httptest.NewRequest(tc.method, tc.path, nil)
		req.RemoteAddr = phonePeer
		rec := httptest.NewRecorder()
		dh.ServeHTTP(rec, req)
		if rec.Code != tc.want {
			t.Fatalf("DeviceHandler %s %s = %d, want %d", tc.method, tc.path, rec.Code, tc.want)
		}
	}

	// Send heartbeat with installed apps so manifest options for both suspend and restrict get enriched.
	if code := doJSON(t, h, http.MethodPost, "/v2/device/heartbeat", phonePeer, "", "", model.DeviceHeartbeatRequest{
		DeviceId:   "dev-1",
		DeviceName: "s23",
		AppVersion: "2.2.0",
		InstalledApps: []model.InstalledApp{
			{PackageName: "com.google.android.youtube", Label: "YouTube"},
			{PackageName: "com.maps", Label: "Maps"},
		},
	}, nil); code != http.StatusOK {
		t.Fatalf("POST heartbeat with installedApps = %d, want 200", code)
	}
	srv.mu.Lock()
	srv.state.Groups["default"].Policy.RestrictedPackages = []string{"com.notes"}
	srv.mu.Unlock()

	// Create an empty second group to verify fallback app-catalog inheritance.
	if code := doJSON(t, h, http.MethodPost, "/v2/admin/groups", loopbackPeer, "", "", model.CreateGroupRequest{Id: "study", Name: "Study"}, nil); code != http.StatusCreated {
		t.Fatalf("create group study = %d, want 201", code)
	}

	// GET /hub/manifest returns id=netlock with 7 RO + 6 all + 6 default + 6 study = 25 entities.
	var manifest hubManifest
	if code := doJSON(t, h, http.MethodGet, "/hub/manifest", loopbackPeer, "", "", nil, &manifest); code != http.StatusOK {
		t.Fatalf("GET /hub/manifest = %d, want 200", code)
	}
	if manifest.Id != "netlock" || len(manifest.Entities) != 7+6+6+6 {
		t.Fatalf("manifest = %+v, want id=netlock with 25 entities (7 ro + 6 all + 6 default + 6 study)", manifest)
	}
	var sawDefaultLock, sawDefaultBlackout, sawDefaultFreeze, sawYouTube, sawMapsLabel, sawNotesFallback, sawStudyYouTube, sawStudyMaps, sawSuspendActive bool
	for _, ent := range manifest.Entities {
		if strings.HasPrefix(ent.Id, "device.") || strings.HasPrefix(ent.Id, "group.") {
			t.Fatalf("unexpected prefixed entity in manifest: %s", ent.Id)
		}
		if ent.Id == "suspend_active" {
			sawSuspendActive = true
		}
		if ent.Id == "default.lock" {
			sawDefaultLock = true
			if len(ent.PathLabels) != 2 || ent.PathLabels[0] != "Default" || ent.PathLabels[1] != "Lock" {
				t.Fatalf("unexpected pathLabels for default.lock: %v", ent.PathLabels)
			}
		}
		if ent.Id == "default.blackout" {
			sawDefaultBlackout = true
		}
		if ent.Id == "default.freeze" {
			sawDefaultFreeze = true
		}
		if ent.Id == "default.suspend" {
			for _, opt := range ent.Options {
				if opt.Value == "com.google.android.youtube" && opt.Label == "YouTube" {
					sawYouTube = true
				}
			}
		}
		if ent.Id == "default.restrict" {
			for _, opt := range ent.Options {
				if opt.Value == "com.maps" && opt.Label == "Maps" {
					sawMapsLabel = true
				}
				if opt.Value == "com.notes" && opt.Label == "com.notes" {
					sawNotesFallback = true
				}
			}
		}
		if ent.Id == "study.suspend" {
			for _, opt := range ent.Options {
				if opt.Value == "com.google.android.youtube" && opt.Label == "YouTube" {
					sawStudyYouTube = true
				}
			}
		}
		if ent.Id == "study.restrict" {
			for _, opt := range ent.Options {
				if opt.Value == "com.maps" && opt.Label == "Maps" {
					sawStudyMaps = true
				}
			}
		}
	}
	if !sawDefaultLock || !sawDefaultBlackout || !sawDefaultFreeze || !sawSuspendActive || !sawYouTube || !sawMapsLabel || !sawNotesFallback || !sawStudyYouTube || !sawStudyMaps {
		t.Fatalf("manifest check failed: lock=%v blackout=%v freeze=%v suspActive=%v yt=%v maps=%v notes=%v studyYt=%v studyMaps=%v",
			sawDefaultLock, sawDefaultBlackout, sawDefaultFreeze, sawSuspendActive, sawYouTube, sawMapsLabel, sawNotesFallback, sawStudyYouTube, sawStudyMaps)
	}

	// Reserved group ID "all" must be rejected.
	if code := doJSON(t, h, http.MethodPost, "/v2/admin/groups", loopbackPeer, "", "", model.CreateGroupRequest{Id: "all", Name: "all"}, nil); code != http.StatusBadRequest {
		t.Fatalf("create reserved group %q = %d, want 400", "all", code)
	}

	var st hubState
	if code := doJSON(t, h, http.MethodGet, "/hub/state", loopbackPeer, "", "", nil, &st); code != http.StatusOK {
		t.Fatalf("GET /hub/state = %d, want 200", code)
	}
	if st.Values["devices_total"] != float64(1) || st.Values["groups_total"] != float64(2) || st.Values["internet_blocked"] != false || st.Values["suspend_active"] != false || st.Values["kill_switch_min_left"] != float64(0) {
		t.Fatalf("unexpected initial hub state values: %+v", st.Values)
	}

	// Unknown/read-only/per-device/dropped entities -> ok: false, outcome: rejected.
	for _, bad := range []string{
		"devices_total",
		"device.dev-1.lock",
		"group.default.lock",
		"group.missing.lock",
		"enable_all_schedules",
		"all.enable_all_schedules",
		"default.lock_safe_hardening",
		"default.cancel_all_pending",
	} {
		var badRes hubCommandResult
		if code := doJSON(t, h, http.MethodPost, "/hub/command", loopbackPeer, "", "", hubCommandRequest{Entity: bad, Value: 15}, &badRes); code != http.StatusOK {
			t.Fatalf("POST /hub/command %s = %d, want 200", bad, code)
		}
		if badRes.Ok || badRes.Outcome != "rejected" {
			t.Fatalf("bad command %s result = %+v, want ok=false outcome=rejected", bad, badRes)
		}
	}

	// Hub actor header cleanly propagated without "cli:" prefix.
	reqBody, _ := json.Marshal(hubCommandRequest{Entity: "default.suspend", Value: "com.video"})
	req := httptest.NewRequest(http.MethodPost, "/hub/command", bytes.NewReader(reqBody))
	req.RemoteAddr = loopbackPeer
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set(auth.ActorHeader, "hub:ts:idea-s3")
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("POST /hub/command default.suspend = %d body=%s", rec.Code, rec.Body.String())
	}
	var cmdRes hubCommandResult
	if err := json.Unmarshal(rec.Body.Bytes(), &cmdRes); err != nil {
		t.Fatalf("decode hubCommandResult: %v", err)
	}
	if !cmdRes.Ok || cmdRes.Outcome != "applied" {
		t.Fatalf("suspend failed: %+v", cmdRes)
	}

	events, err := srv.store.ReadAuditTail("default", 5)
	if err != nil || len(events) == 0 {
		t.Fatalf("ReadAuditTail err=%v len=%d", err, len(events))
	}
	if last := events[len(events)-1]; last.Actor != "hub:ts:idea-s3" {
		t.Fatalf("audit actor = %q, want %q", last.Actor, "hub:ts:idea-s3")
	}

	doJSON(t, h, http.MethodPost, "/hub/command", loopbackPeer, "", "", hubCommandRequest{Entity: "default.restrict", Value: "com.maps"}, &cmdRes)
	if !cmdRes.Ok || cmdRes.Outcome != "applied" {
		t.Fatalf("restrict failed: %+v", cmdRes)
	}
	// Freeze keeps internet_blocked=false and sets suspend_active=true.
	doJSON(t, h, http.MethodPost, "/hub/command", loopbackPeer, "", "", hubCommandRequest{Entity: "default.freeze", Value: 30}, &cmdRes)
	if !cmdRes.Ok || cmdRes.Outcome != "applied" || cmdRes.State.Values["internet_blocked"] != false || cmdRes.State.Values["suspend_active"] != true || cmdRes.State.Values["kill_switch_min_left"] != float64(30) {
		t.Fatalf("freeze failed: %+v", cmdRes)
	}
	var freezeGrp model.Group
	doJSON(t, h, http.MethodGet, "/v2/admin/groups/default", loopbackPeer, "", "", nil, &freezeGrp)
	if freezeGrp.Policy.RemoteKillSwitch.BlockAllInternet || !freezeGrp.Policy.RemoteKillSwitch.SuspendNonEssential || !freezeGrp.Policy.RemoteKillSwitch.AllowEssentialApps {
		t.Fatalf("freeze flags unexpected: %+v", freezeGrp.Policy.RemoteKillSwitch)
	}

	// Blackout upgrades Freeze to blockAllInternet=true, allowEssentialApps=false, suspendNonEssential=true.
	doJSON(t, h, http.MethodPost, "/hub/command", loopbackPeer, "", "", hubCommandRequest{Entity: "default.blackout", Value: 45}, &cmdRes)
	if !cmdRes.Ok || cmdRes.Outcome != "applied" || cmdRes.State.Values["internet_blocked"] != true || cmdRes.State.Values["suspend_active"] != true || cmdRes.State.Values["kill_switch_min_left"] != float64(45) {
		t.Fatalf("blackout failed: %+v", cmdRes)
	}
	// Extending 45m blackout to 60m via default.lock keeps blackout flags.
	doJSON(t, h, http.MethodPost, "/hub/command", loopbackPeer, "", "", hubCommandRequest{Entity: "default.lock", Value: 60}, &cmdRes)
	if !cmdRes.Ok || cmdRes.Outcome != "applied" || cmdRes.State.Values["kill_switch_min_left"] != float64(60) {
		t.Fatalf("default.lock extend failed: %+v", cmdRes)
	}

	var grp model.Group
	doJSON(t, h, http.MethodGet, "/v2/admin/groups/default", loopbackPeer, "", "", nil, &grp)
	if !grp.Policy.RemoteKillSwitch.BlockAllInternet || grp.Policy.RemoteKillSwitch.AllowEssentialApps || !grp.Policy.RemoteKillSwitch.SuspendNonEssential {
		t.Fatalf("blackout must keep blockAllInternet=true allowEssentialApps=false suspendNonEssential=true: %+v", grp.Policy.RemoteKillSwitch)
	}
	if len(grp.Policy.SuspendedPackages) != 1 || grp.Policy.SuspendedPackages[0] != "com.video" {
		t.Fatalf("unexpected suspendedPackages: %v", grp.Policy.SuspendedPackages)
	}
	if len(grp.Policy.RestrictedPackages) != 2 || grp.Policy.RestrictedPackages[0] != "com.maps" || grp.Policy.RestrictedPackages[1] != "com.notes" {
		t.Fatalf("unexpected restrictedPackages: %v", grp.Policy.RestrictedPackages)
	}

	// Native admin endpoints for restricted-apps, suspended-apps, and kill-switch.
	var mut model.MutationResult
	if code := doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/restricted-apps", loopbackPeer, "", "", model.SetAppsRequest{Mode: "add", Packages: []string{"com.chat"}}, &mut); code != http.StatusOK || mut.Outcome != "applied" {
		t.Fatalf("PUT restricted-apps = %d res=%+v", code, mut)
	}
	if code := doJSON(t, h, http.MethodPut, "/v2/admin/groups/default/suspended-apps", loopbackPeer, "", "", model.SetAppsRequest{Mode: "add", Packages: []string{"com.social"}}, &mut); code != http.StatusOK || mut.Outcome != "applied" {
		t.Fatalf("PUT suspended-apps = %d res=%+v", code, mut)
	}
	if code := doJSON(t, h, http.MethodPost, "/v2/admin/groups/default/kill-switch", loopbackPeer, "", "", model.SetKillSwitchRequest{DurationMinutes: 90, Reason: "Admin"}, &mut); code != http.StatusOK || mut.Outcome != "applied" {
		t.Fatalf("POST kill-switch = %d res=%+v", code, mut)
	}
}
