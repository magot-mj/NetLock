package policy

import (
	"encoding/json"
	"netlock/server/internal/model"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func loadFixture(t *testing.T, name string, dst any) {
	t.Helper()
	path := filepath.Join("..", "..", "..", "spec", "conformance", name)
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read fixture %s: %v", path, err)
	}
	if err := json.Unmarshal(raw, dst); err != nil {
		t.Fatalf("parse fixture %s: %v", path, err)
	}
}

func TestConformanceDnsOrder(t *testing.T) {
	var cases []struct {
		Name                      string          `json:"name"`
		Old                       model.DnsConfig `json:"old"`
		Updated                   model.DnsConfig `json:"updated"`
		ExpectedTighteningOrEqual bool            `json:"expectedTighteningOrEqual"`
	}
	loadFixture(t, "dns_order.json", &cases)

	for _, tc := range cases {
		t.Run(tc.Name, func(t *testing.T) {
			got := IsDnsTighteningOrEqual(tc.Old, tc.Updated)
			if got != tc.ExpectedTighteningOrEqual {
				t.Fatalf("IsDnsTighteningOrEqual(%+v, %+v) = %v, want %v",
					tc.Old, tc.Updated, got, tc.ExpectedTighteningOrEqual)
			}
		})
	}
}

func TestConformanceActiveWindow(t *testing.T) {
	var cases []struct {
		Name            string         `json:"name"`
		Schedule        model.Schedule `json:"schedule"`
		NowIso          string         `json:"nowIso"`
		Timezone        string         `json:"timezone"`
		ExpectedActive  bool           `json:"expectedActive"`
		ExpectedBounded bool           `json:"expectedBounded"`
		ExpectedEndIso  string         `json:"expectedEndIso"`
	}
	loadFixture(t, "active_window.json", &cases)

	for _, tc := range cases {
		t.Run(tc.Name, func(t *testing.T) {
			instant, err := time.Parse(time.RFC3339, tc.NowIso)
			if err != nil {
				t.Fatalf("parse nowIso: %v", err)
			}
			loc := LoadGroupLocation(tc.Timezone)
			end, active := ActiveWindowEnd(tc.Schedule, instant.In(loc))
			if active != tc.ExpectedActive {
				t.Fatalf("active = %v, want %v", active, tc.ExpectedActive)
			}
			if !active {
				return
			}
			bounded := !end.IsZero()
			if bounded != tc.ExpectedBounded {
				t.Fatalf("bounded = %v (end=%v), want %v", bounded, end, tc.ExpectedBounded)
			}
			if tc.ExpectedBounded {
				wantEnd, err := time.Parse(time.RFC3339, tc.ExpectedEndIso)
				if err != nil {
					t.Fatalf("parse expectedEndIso: %v", err)
				}
				if end.UnixMilli() != wantEnd.UnixMilli() {
					t.Fatalf("endMs = %d (%s), want %d (%s)",
						end.UnixMilli(), end.UTC().Format(time.RFC3339),
						wantEnd.UnixMilli(), wantEnd.UTC().Format(time.RFC3339))
				}
			}
		})
	}
}

func TestConformanceScheduleSuperset(t *testing.T) {
	var cases []struct {
		Name             string         `json:"name"`
		Old              model.Schedule `json:"old"`
		Updated          model.Schedule `json:"updated"`
		ExpectedSuperset bool           `json:"expectedSuperset"`
	}
	loadFixture(t, "schedule_superset.json", &cases)

	for _, tc := range cases {
		t.Run(tc.Name, func(t *testing.T) {
			got := IsScheduleSuperset(tc.Old, tc.Updated)
			if got != tc.ExpectedSuperset {
				t.Fatalf("IsScheduleSuperset(%s) = %v, want %v", tc.Name, got, tc.ExpectedSuperset)
			}
		})
	}
}

func TestConformanceWireRoundtrip(t *testing.T) {
	var fixture struct {
		DevicePolicy model.DevicePolicyResponse    `json:"devicePolicy"`
		Heartbeat    model.DeviceHeartbeatResponse `json:"heartbeat"`
		Health       model.HealthResponse          `json:"health"`
	}
	loadFixture(t, "wire_roundtrip.json", &fixture)

	dp := fixture.DevicePolicy
	if dp.GroupId != "phones" || dp.Timezone != "America/Vancouver" || dp.GroupRevision != 7 {
		t.Fatalf("unexpected devicePolicy header: %+v", dp)
	}
	if dp.Policy.DelayMinutes != 90 || !dp.Policy.AllowLan {
		t.Fatalf("unexpected group policy: %+v", dp.Policy)
	}
	bed, ok := dp.Policy.Schedules["bed"]
	if !ok || bed.AllowEssentialApps || !bed.SuspendNonEssential || bed.ExpiresAtMs != 1800254120919 {
		t.Fatalf("unexpected bed schedule: %+v", bed)
	}
	if len(dp.PendingQueue) != 1 || dp.PendingQueue[0].Status != model.PendingStatusActive {
		t.Fatalf("unexpected pendingQueue: %+v", dp.PendingQueue)
	}
	if fixture.Heartbeat.GroupId != "phones" || fixture.Heartbeat.GroupRevision != 7 {
		t.Fatalf("unexpected heartbeat: %+v", fixture.Heartbeat)
	}
	if !fixture.Health.Ok || fixture.Health.Revision != 12 {
		t.Fatalf("unexpected health: %+v", fixture.Health)
	}
}
