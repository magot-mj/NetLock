package policy

import (
	"netlock/server/internal/model"
	"testing"
	"time"
)

func vancouverTime(t *testing.T, year int, month time.Month, day, hour, min int) time.Time {
	t.Helper()
	loc := LoadGroupLocation("America/Vancouver")
	return time.Date(year, month, day, hour, min, 0, 0, loc)
}

func TestActiveWindowEnd(t *testing.T) {
	// 2026-12-14 is Monday (ISO 1), 2026-12-15 is Tuesday (ISO 2), 2026-12-16 is Wednesday (ISO 3).
	sameDay := model.Schedule{
		Id: "work", Name: "Work", Enabled: true,
		DaysOfWeek: []int{1}, StartMin: 9 * 60, EndMin: 17 * 60,
		BlockAllInternet: true,
	}
	overnight := model.Schedule{
		Id: "bed", Name: "Bedtime", Enabled: true,
		DaysOfWeek: []int{1}, StartMin: 22 * 60, EndMin: 6 * 60,
		BlockAllInternet: true,
	}
	twoDay24h := model.Schedule{
		Id: "mon-tue", Name: "Mon-Tue", Enabled: true,
		DaysOfWeek: []int{1, 2}, StartMin: 0, EndMin: 0,
		BlockAllInternet: true,
	}
	always := model.Schedule{
		Id: "all", Name: "24/7", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5, 6, 7}, StartMin: 0, EndMin: 0,
		BlockAllInternet: true,
	}

	tests := []struct {
		name       string
		sched      model.Schedule
		now        time.Time
		wantActive bool
		wantEnd    time.Time
	}{
		{"same-day before", sameDay, vancouverTime(t, 2026, 12, 14, 8, 59), false, time.Time{}},
		{"same-day start", sameDay, vancouverTime(t, 2026, 12, 14, 9, 0), true, vancouverTime(t, 2026, 12, 14, 17, 0)},
		{"same-day end exclusive", sameDay, vancouverTime(t, 2026, 12, 14, 17, 0), false, time.Time{}},
		{"overnight evening", overnight, vancouverTime(t, 2026, 12, 14, 23, 30), true, vancouverTime(t, 2026, 12, 15, 6, 0)},
		{"overnight after midnight", overnight, vancouverTime(t, 2026, 12, 15, 0, 30), true, vancouverTime(t, 2026, 12, 15, 6, 0)},
		{"overnight end exclusive", overnight, vancouverTime(t, 2026, 12, 15, 6, 0), false, time.Time{}},
		{"24h multi-day ends wed 00:00", twoDay24h, vancouverTime(t, 2026, 12, 14, 12, 0), true, vancouverTime(t, 2026, 12, 16, 0, 0)},
		{"24/7 active with zero end", always, vancouverTime(t, 2026, 12, 14, 12, 0), true, time.Time{}},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			gotEnd, gotActive := ActiveWindowEnd(tc.sched, tc.now)
			if gotActive != tc.wantActive {
				t.Fatalf("active = %v, want %v", gotActive, tc.wantActive)
			}
			if !gotEnd.Equal(tc.wantEnd) {
				t.Fatalf("end = %v, want %v", gotEnd, tc.wantEnd)
			}
		})
	}

	if !Is24x7(always) || Is24x7(twoDay24h) {
		t.Fatalf("Is24x7 check failed")
	}
}

func TestActiveScheduleLockIn(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 60

	bedtime := model.Schedule{
		Id: "bed", Name: "Bedtime", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5, 6, 7}, StartMin: 22 * 60, EndMin: 6 * 60,
		BlockAllInternet: true,
	}
	g.Policy.Schedules["bed"] = bedtime

	// Case A: Toggle off at 00:00 -> waits until 06:00 (window end beats 1h delay).
	midnight := vancouverTime(t, 2026, 12, 15, 0, 0)
	wantSixAm := vancouverTime(t, 2026, 12, 15, 6, 0).UnixMilli()
	out, err := RequestScheduleDisable(state, g, "bed", "cli@localhost", midnight.UnixMilli())
	if err != nil || out.Status != "queued" || out.Pending == nil {
		t.Fatalf("expected queued disable, got status=%q err=%v", out.Status, err)
	}
	if *out.Pending.EffectiveAtMs != wantSixAm {
		t.Fatalf("effective = %d, want 06:00 (%d)", *out.Pending.EffectiveAtMs, wantSixAm)
	}

	// Case B: Toggle off at 05:30 with 1h delay -> waits until 06:30 (delay beats 06:00 end).
	CancelPending(g, out.Pending.Id, midnight.UnixMilli())
	fiveThirty := vancouverTime(t, 2026, 12, 15, 5, 30)
	wantSixThirty := vancouverTime(t, 2026, 12, 15, 6, 30).UnixMilli()
	out2, err := RequestScheduleDisable(state, g, "bed", "cli@localhost", fiveThirty.UnixMilli())
	if err != nil || *out2.Pending.EffectiveAtMs != wantSixThirty {
		t.Fatalf("effective = %v, want 06:30 (%d)", out2.Pending.EffectiveAtMs, wantSixThirty)
	}

	// Case C: Continuous 24/7 schedule falls back to normal 1h delay.
	g.Policy.Schedules["always"] = model.Schedule{
		Id: "always", Name: "24/7", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5, 6, 7}, StartMin: 0, EndMin: 0,
		BlockAllInternet: true,
	}
	CancelPending(g, out2.Pending.Id, fiveThirty.UnixMilli())
	out3, err := RequestScheduleDisable(state, g, "always", "cli@localhost", midnight.UnixMilli())
	if err != nil || *out3.Pending.EffectiveAtMs != midnight.Add(60*time.Minute).UnixMilli() {
		t.Fatalf("24/7 fallback failed: got %v", out3.Pending.EffectiveAtMs)
	}
}

func TestStrictSerialFIFOQueue(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 60

	t0 := vancouverTime(t, 2026, 12, 14, 10, 0).UnixMilli()
	minMs := int64(60 * 1000)

	// Queue #1: lower delay 60m -> 15m at T=0
	out1, err := RequestDelayChange(state, g, 15, "cli@localhost", t0)
	if err != nil || out1.Status != "queued" {
		t.Fatalf("expected queued delay decrease, got %+v err=%v", out1, err)
	}
	// Queue #2: allow LAN at T+10m
	out2 := RequestLanChange(state, g, true, "cli@localhost", t0+10*minMs)
	if out2.Status != "queued" {
		t.Fatalf("expected queued LAN change, got %+v", out2)
	}

	if len(g.PendingQueue) != 2 {
		t.Fatalf("queue len = %d, want 2", len(g.PendingQueue))
	}
	if g.PendingQueue[0].Status != model.PendingStatusActive || g.PendingQueue[0].StartedAtMs == nil {
		t.Fatalf("item 0 should be ACTIVE")
	}
	if g.PendingQueue[1].Status != model.PendingStatusQueued || g.PendingQueue[1].StartedAtMs != nil {
		t.Fatalf("item 1 should be paused QUEUED with nil timestamps")
	}

	// At T+60m: item #1 matures (DelayMinutes becomes 15), item #2 starts fresh (matures at T+75m).
	MatureGroup(state, g, t0+60*minMs)
	if g.Policy.DelayMinutes != 15 {
		t.Fatalf("delay = %d, want 15", g.Policy.DelayMinutes)
	}
	if g.Policy.AllowLan {
		t.Fatalf("AllowLan should still be false while item #2 counts down")
	}
	if len(g.PendingQueue) != 1 || *g.PendingQueue[0].EffectiveAtMs != t0+75*minMs {
		t.Fatalf("item #2 should mature at T+75m, got queue=%+v", g.PendingQueue)
	}

	// At T+75m: item #2 matures.
	MatureGroup(state, g, t0+75*minMs)
	if !g.Policy.AllowLan || len(g.PendingQueue) != 0 {
		t.Fatalf("expected AllowLan=true and empty queue, got lan=%v len=%d", g.Policy.AllowLan, len(g.PendingQueue))
	}
}

func TestTighteningCancelsPendingAndMixedApps(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 60
	g.Policy.AllowedPackages = []string{"com.maps", "com.old"}

	t0 := vancouverTime(t, 2026, 12, 14, 12, 0).UnixMilli()

	// Queue lowering delay 60 -> 30, then tighten 60 -> 90 -> pending item must be cancelled.
	_, _ = RequestDelayChange(state, g, 30, "cli@localhost", t0)
	if len(g.PendingQueue) != 1 {
		t.Fatalf("expected 1 pending change")
	}
	inc, err := RequestDelayChange(state, g, 90, "cli@localhost", t0+1000)
	if err != nil || inc.Status != "applied" || g.Policy.DelayMinutes != 90 || len(g.PendingQueue) != 0 {
		t.Fatalf("tightening should apply and cancel pending: out=%+v delay=%d q=%d", inc, g.Policy.DelayMinutes, len(g.PendingQueue))
	}

	// Mixed apps replace: removes com.old immediately, queues addition of com.new.
	appsOut, err := RequestAllowedAppsChange(state, g, "replace", []string{"com.maps", "com.new"}, "cli@localhost", t0+2000)
	if err != nil || appsOut.Status != "queued" {
		t.Fatalf("expected queued apps addition, got %+v err=%v", appsOut, err)
	}
	if len(g.Policy.AllowedPackages) != 1 || g.Policy.AllowedPackages[0] != "com.maps" {
		t.Fatalf("expected com.old removed immediately, got %v", g.Policy.AllowedPackages)
	}
}

func TestDeviceGroupMoveAntiBypass(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	strict := state.Groups[model.DefaultGroupId]
	strict.Policy.DelayMinutes = 60
	strict.Policy.AllowLan = false
	strict.Policy.Schedules["bed"] = model.Schedule{
		Id: "bed", Name: "Bedtime", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5, 6, 7}, StartMin: 22 * 60, EndMin: 6 * 60,
		BlockAllInternet: true,
	}

	loosePolicy := model.DefaultPolicy()
	loosePolicy.DelayMinutes = 15
	loosePolicy.AllowLan = true
	state.Groups["loose"] = model.NewGroup("loose", "Loose", "America/Vancouver", loosePolicy)

	dev := &model.Device{Id: "s23-uuid", Name: "s23", GroupId: "loose"}
	state.Devices[dev.Id] = dev

	midnight := vancouverTime(t, 2026, 12, 15, 0, 0)
	sixAm := vancouverTime(t, 2026, 12, 15, 6, 0)

	// Moving loose -> strict is tightening -> immediate!
	up, err := RequestDeviceGroupMove(state, dev, model.DefaultGroupId, "cli@localhost", midnight.UnixMilli())
	if err != nil || up.Status != "applied" || dev.GroupId != model.DefaultGroupId {
		t.Fatalf("expected immediate move to stricter group, got %+v group=%s err=%v", up, dev.GroupId, err)
	}

	// Moving strict -> loose during active bedtime -> queued until 06:00 (lock-in)!
	down, err := RequestDeviceGroupMove(state, dev, "loose", "cli@localhost", midnight.UnixMilli())
	if err != nil || down.Status != "queued" || dev.GroupId != model.DefaultGroupId {
		t.Fatalf("expected queued move to looser group, got %+v group=%s err=%v", down, dev.GroupId, err)
	}
	if *down.Pending.EffectiveAtMs != sixAm.UnixMilli() {
		t.Fatalf("group move effective = %d, want 06:00 (%d)", *down.Pending.EffectiveAtMs, sixAm.UnixMilli())
	}

	// Mature at 06:00 -> device moves to loose.
	MatureGroup(state, strict, sixAm.UnixMilli())
	if dev.GroupId != "loose" {
		t.Fatalf("expected device moved to loose at 06:00, still in %s", dev.GroupId)
	}
}

func TestDnsStrictnessClassification(t *testing.T) {
	off := model.DnsConfig{Mode: model.DnsOff}
	sys := model.DnsConfig{Mode: model.DnsSystemDefault}
	hostA := model.DnsConfig{Mode: model.DnsLockedHost, Hostname: "family.cloudflare-dns.com"}
	hostB := model.DnsConfig{Mode: model.DnsLockedHost, Hostname: "dns.quad9.net"}

	cases := []struct {
		name    string
		old     model.DnsConfig
		updated model.DnsConfig
		want    bool
	}{
		{"same config", hostA, hostA, true},
		{"off to system default", off, sys, true},
		{"off to locked host", off, hostA, true},
		{"system default to locked host", sys, hostA, true},
		{"system default to off", sys, off, false},
		{"locked host to off", hostA, off, false},
		{"locked host to system default", hostA, sys, false},
		{"locked host change hostname", hostA, hostB, false},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := IsDnsTighteningOrEqual(tc.old, tc.updated); got != tc.want {
				t.Errorf("IsDnsTighteningOrEqual(%+v, %+v) = %v, want %v", tc.old, tc.updated, got, tc.want)
			}
		})
	}
}
