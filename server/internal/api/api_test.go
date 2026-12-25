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
	if polResp.GroupId != model.DefaultGroupId || polResp.Policy.DelayMinutes != 60 || polResp.Policy.Hardening.LockVpn {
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
	doJSON(t, h, http.MethodPut, "/v2/admin/groups/loose/delay", loopbackPeer, "", "", model.SetDelayRequest{DelayMinutes: 15}, nil)
	clk.Advance(60 * time.Minute) // let loose's 60m -> 15m delay reduction mature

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
	if got := status.Groups[model.DefaultGroupId].Policy.DelayMinutes; got != 60 {
		t.Fatalf("in-memory delay after failed save = %d, want 60", got)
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
