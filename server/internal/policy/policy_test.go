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
	g.Policy.RestrictedPackages = []string{"com.maps", "com.old"}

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

	// Mixed restricted apps replace: adds com.new immediately, queues removal of com.old.
	appsOut, err := RequestRestrictedAppsChange(state, g, "replace", []string{"com.maps", "com.new"}, "cli@localhost", t0+2000)
	if err != nil || appsOut.Status != "queued" {
		t.Fatalf("expected queued restricted removal, got %+v err=%v", appsOut, err)
	}
	if len(g.Policy.RestrictedPackages) != 3 {
		t.Fatalf("expected com.new added immediately while keeping com.old pending removal, got %v", g.Policy.RestrictedPackages)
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

func TestDelayCap24Hours(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	t0 := vancouverTime(t, 2026, 12, 14, 10, 0).UnixMilli()

	if _, err := RequestDelayChange(state, g, -1, "cli@localhost", t0); err == nil {
		t.Fatalf("expected negative delay to be rejected")
	}
	if _, err := RequestDelayChange(state, g, model.MaxDelayMinutes+1, "cli@localhost", t0); err == nil {
		t.Fatalf("expected delay > 1440m to be rejected")
	}
	out, err := RequestDelayChange(state, g, model.MaxDelayMinutes, "cli@localhost", t0)
	if err != nil || out.Status != "applied" || g.Policy.DelayMinutes != model.MaxDelayMinutes {
		t.Fatalf("expected 1440m delay to apply, got out=%+v err=%v", out, err)
	}
}

func TestScheduleExpiryBoundsTightenLoosenAndAutoExpire(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 60
	t0 := vancouverTime(t, 2026, 12, 14, 10, 0).UnixMilli()

	base := model.Schedule{
		Id: "study", Name: "Study", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5}, StartMin: 9 * 60, EndMin: 12 * 60,
		BlockAllInternet: true,
	}

	// Expiry > 90 days rejected.
	tooLong := base.Clone()
	tooLong.ExpiresAtMs = t0 + model.MaxScheduleExpiryMs + 1
	if _, err := RequestScheduleUpsert(state, g, tooLong, "cli@localhost", t0); err == nil {
		t.Fatalf("expected expiry > 90d to be rejected")
	}

	// Expiry <= now rejected.
	past := base.Clone()
	past.ExpiresAtMs = t0
	if _, err := RequestScheduleUpsert(state, g, past, "cli@localhost", t0); err == nil {
		t.Fatalf("expected expiry <= now to be rejected")
	}

	// Expiry == 0 defaults to +30d.
	out, err := RequestScheduleUpsert(state, g, base, "cli@localhost", t0)
	if err != nil || out.Status != "applied" {
		t.Fatalf("expected add to apply, got %+v err=%v", out, err)
	}
	saved := g.Policy.Schedules["study"]
	if saved.ExpiresAtMs != t0+model.DefaultScheduleExpiryMs {
		t.Fatalf("default ExpiresAtMs = %d, want %d", saved.ExpiresAtMs, t0+model.DefaultScheduleExpiryMs)
	}

	// Extending expiry (+30d -> +60d) is tightening -> immediate.
	extended := saved.Clone()
	extended.ExpiresAtMs = t0 + 60*model.DayMs
	extOut, err := RequestScheduleUpsert(state, g, extended, "cli@localhost", t0+1000)
	if err != nil || extOut.Status != "applied" || g.Policy.Schedules["study"].ExpiresAtMs != extended.ExpiresAtMs {
		t.Fatalf("expected expiry extension to apply immediately, got %+v err=%v", extOut, err)
	}

	// Shortening expiry (+60d -> +10d) is loosening -> queued.
	shortened := extended.Clone()
	shortened.ExpiresAtMs = t0 + 10*model.DayMs
	shortOut, err := RequestScheduleUpsert(state, g, shortened, "cli@localhost", t0+2000)
	if err != nil || shortOut.Status != "queued" {
		t.Fatalf("expected expiry shortening to queue, got %+v err=%v", shortOut, err)
	}
	CancelPending(g, shortOut.Pending.Id, t0+2000)

	// Advancing past ExpiresAtMs auto-disables schedule and emits schedule_expire audit event.
	afterExpiry := extended.ExpiresAtMs + 1000
	events := MatureGroup(state, g, afterExpiry)
	if g.Policy.Schedules["study"].Enabled {
		t.Fatalf("expected schedule to auto-disable after expiry")
	}
	if len(events) != 1 || events[0].Action != "schedule_expire" || events[0].Actor != "system:expiry" {
		t.Fatalf("expected schedule_expire audit event, got %+v", events)
	}
	if _, active := ActiveWindowEnd(g.Policy.Schedules["study"], time.UnixMilli(afterExpiry)); active {
		t.Fatalf("expired schedule should never report active")
	}
}

func TestScheduleSuspendNonEssentialClassification(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 60
	t0 := vancouverTime(t, 2026, 12, 14, 14, 0).UnixMilli()

	// Pure suspend-non-essential schedule (without blockAllInternet or blockedPackages) is valid.
	sched := model.Schedule{
		Id: "focus", Name: "Focus", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5}, StartMin: 9 * 60, EndMin: 12 * 60,
		BlockAllInternet: false, SuspendNonEssential: false,
		BlockedPackages: []string{"com.twitter.android"},
	}
	if _, err := RequestScheduleUpsert(state, g, sched, "cli@localhost", t0); err != nil {
		t.Fatalf("add failed: %v", err)
	}

	// false -> true is tightening -> immediate.
	tighter := g.Policy.Schedules["focus"].Clone()
	tighter.SuspendNonEssential = true
	out, err := RequestScheduleUpsert(state, g, tighter, "cli@localhost", t0+1000)
	if err != nil || out.Status != "applied" || !g.Policy.Schedules["focus"].SuspendNonEssential {
		t.Fatalf("expected suspendNonEssential false->true immediate, got %+v err=%v", out, err)
	}

	// true -> false is loosening -> queued.
	looser := g.Policy.Schedules["focus"].Clone()
	looser.SuspendNonEssential = false
	out2, err := RequestScheduleUpsert(state, g, looser, "cli@localhost", t0+2000)
	if err != nil || out2.Status != "queued" {
		t.Fatalf("expected suspendNonEssential true->false queued, got %+v err=%v", out2, err)
	}

	// Cross-group strictness check catches SuspendNonEssential loosening.
	loosePolicy := g.Policy.Clone()
	s := loosePolicy.Schedules["focus"]
	s.SuspendNonEssential = false
	loosePolicy.Schedules["focus"] = s
	if IsGroupPolicyStricterOrEqual(loosePolicy, g.Policy) {
		t.Fatalf("policy without SuspendNonEssential must not be stricter or equal")
	}
}

func TestZeroDelayRespectsActiveLockInAndImmediateGroupMove(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 0
	g.Policy.Schedules["bed"] = model.Schedule{
		Id: "bed", Name: "Bedtime", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5, 6, 7}, StartMin: 22 * 60, EndMin: 6 * 60,
		BlockAllInternet: true,
	}

	midnight := vancouverTime(t, 2026, 12, 15, 0, 0).UnixMilli()
	sixAm := vancouverTime(t, 2026, 12, 15, 6, 0).UnixMilli()
	noon := vancouverTime(t, 2026, 12, 15, 12, 0).UnixMilli()

	// Active window at 00:00 still locks in disable even when delayMinutes == 0.
	dis, err := RequestScheduleDisable(state, g, "bed", "cli@localhost", midnight)
	if err != nil || dis.Status != "queued" || dis.Pending == nil || *dis.Pending.EffectiveAtMs != sixAm {
		t.Fatalf("expected active lock-in until 06:00 at delay=0, got %+v err=%v", dis, err)
	}
	CancelPending(g, dis.Pending.Id, midnight)

	// Outside active window at 12:00 with delayMinutes == 0 -> immediate disable.
	disNoon, err := RequestScheduleDisable(state, g, "bed", "cli@localhost", noon)
	if err != nil || disNoon.Status != "applied" || g.Policy.Schedules["bed"].Enabled {
		t.Fatalf("expected immediate disable outside window at delay=0, got %+v err=%v", disNoon, err)
	}

	// Loosening group move with delayMinutes == 0 and no active schedule -> immediate (not queued).
	loosePolicy := model.DefaultPolicy()
	loosePolicy.DelayMinutes = 0
	loosePolicy.AllowLan = true
	state.Groups["loose"] = model.NewGroup("loose", "Loose", "America/Vancouver", loosePolicy)
	dev := &model.Device{Id: "s23", Name: "s23", GroupId: model.DefaultGroupId}
	state.Devices[dev.Id] = dev

	mv, err := RequestDeviceGroupMove(state, dev, "loose", "cli@localhost", noon)
	if err != nil || mv.Status != "applied" || dev.GroupId != "loose" {
		t.Fatalf("expected immediate group move at delay=0 with no active schedule, got %+v group=%s err=%v", mv, dev.GroupId, err)
	}
}

func TestLanZeroDelayAuditMessageAndMixedAppsAuditEvents(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 0
	t0 := vancouverTime(t, 2026, 12, 14, 12, 0).UnixMilli()

	lanOut := RequestLanChange(state, g, true, "cli@localhost", t0)
	if lanOut.Status != "applied" || !g.Policy.AllowLan {
		t.Fatalf("expected immediate allowLan=true at delay=0, got %+v", lanOut)
	}
	wantMsg := "Allowed local network (LAN) during internet locks"
	if lanOut.Message != wantMsg {
		t.Fatalf("message = %q, want %q", lanOut.Message, wantMsg)
	}

	// Mixed restricted replace with non-zero delay emits both "applied" (addition) and "queued" (removal).
	g.Policy.DelayMinutes = 60
	g.Policy.RestrictedPackages = []string{"com.maps", "com.old"}
	appsOut, err := RequestRestrictedAppsChange(state, g, "replace", []string{"com.maps", "com.new"}, "cli@localhost", t0+1000)
	if err != nil || appsOut.Status != "queued" {
		t.Fatalf("expected queued mixed replace, got %+v err=%v", appsOut, err)
	}
	if len(appsOut.Events) != 2 || appsOut.Events[0].Outcome != "applied" || appsOut.Events[1].Outcome != "queued" {
		t.Fatalf("expected [applied, queued] audit events, got %+v", appsOut.Events)
	}
}

func TestLockedInScheduleDoesNotBlockFIFOAndMixedHardeningSplits(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 60
	g.Policy.Schedules["bed"] = model.Schedule{
		Id: "bed", Name: "Bedtime", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5, 6, 7}, StartMin: 22 * 60, EndMin: 6 * 60,
		BlockAllInternet: true,
	}

	// 00:00 Tue: disabling bedtime is lock-in-dominated (6h > 60m) -> LOCKED_IN, must NOT block FIFO.
	midnight := vancouverTime(t, 2026, 12, 15, 0, 0).UnixMilli()
	sixAm := vancouverTime(t, 2026, 12, 15, 6, 0).UnixMilli()
	dis, err := RequestScheduleDisable(state, g, "bed", "cli@localhost", midnight)
	if err != nil || dis.Status != "queued" || dis.Pending == nil {
		t.Fatalf("expected locked-in disable, got %+v err=%v", dis, err)
	}
	if dis.Pending.Status != model.PendingStatusLockedIn || *dis.Pending.EffectiveAtMs != sixAm {
		t.Fatalf("expected LOCKED_IN at 06:00, got status=%s eff=%v", dis.Pending.Status, dis.Pending.EffectiveAtMs)
	}

	// Subsequent unrelated loosening (allow LAN) immediately becomes ACTIVE FIFO head (60m).
	lanOut := RequestLanChange(state, g, true, "cli@localhost", midnight+60_000)
	if lanOut.Status != "queued" || lanOut.Pending == nil || lanOut.Pending.Status != model.PendingStatusActive {
		t.Fatalf("expected LAN to become ACTIVE without waiting for LOCKED_IN schedule, got %+v", lanOut.Pending)
	}

	// At 01:01: LAN matures while bedtime remains enabled and LOCKED_IN until 06:00.
	MatureGroup(state, g, midnight+61*60_000)
	if !g.Policy.AllowLan || !g.Policy.Schedules["bed"].Enabled {
		t.Fatalf("expected LAN matured and bed still enabled at 01:01")
	}
	if len(g.PendingQueue) != 1 || g.PendingQueue[0].Status != model.PendingStatusLockedIn {
		t.Fatalf("expected only LOCKED_IN bed item left, got %+v", g.PendingQueue)
	}

	// Delay-dominated active schedule disable (05:30 with 60m delay vs 06:00 end) stays ACTIVE in FIFO.
	CancelPending(g, dis.Pending.Id, midnight+61*60_000)
	fiveThirty := vancouverTime(t, 2026, 12, 15, 5, 30).UnixMilli()
	disLate, err := RequestScheduleDisable(state, g, "bed", "cli@localhost", fiveThirty)
	if err != nil || disLate.Pending == nil || disLate.Pending.Status != model.PendingStatusActive {
		t.Fatalf("expected delay-dominated active schedule to be ACTIVE in FIFO, got %+v err=%v", disLate.Pending, err)
	}

	// Mixed hardening edit applies tightenings immediately (with applied audit event) and queues loosening.
	g.Policy.Hardening = model.Hardening{BlockSafeBoot: true, BlockDebugging: false}
	hOut := RequestHardeningChange(state, g, model.Hardening{BlockSafeBoot: false, BlockDebugging: true}, "cli@localhost", fiveThirty+1000)
	if hOut.Status != "queued" || !g.Policy.Hardening.BlockDebugging || !g.Policy.Hardening.BlockSafeBoot {
		t.Fatalf("expected mixed hardening split (debug=true now, safeBoot still true), got %+v h=%+v", hOut, g.Policy.Hardening)
	}
	if len(hOut.Events) != 2 || hOut.Events[0].Outcome != "applied" || hOut.Events[1].Outcome != "queued" {
		t.Fatalf("expected [applied, queued] events for mixed hardening, got %+v", hOut.Events)
	}
}

func TestSuspendedAppsImmediateAddDelayedRemoveAndStricterCheck(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 30
	t0 := vancouverTime(t, 2026, 12, 15, 12, 0).UnixMilli()

	// Adding frozen apps applies immediately.
	addOut, err := RequestSuspendedAppsChange(state, g, "add", []string{"com.video", "com.social"}, "hub:cli", t0)
	if err != nil || addOut.Status != "applied" || len(g.Policy.SuspendedPackages) != 2 {
		t.Fatalf("expected immediate add of frozen apps, got out=%+v pkgs=%v err=%v", addOut, g.Policy.SuspendedPackages, err)
	}

	// Mixed replace: adds com.games immediately, queues removal of com.video.
	mixOut, err := RequestSuspendedAppsChange(state, g, "replace", []string{"com.social", "com.games"}, "cli@localhost", t0+1000)
	if err != nil || mixOut.Status != "queued" || mixOut.Pending == nil || mixOut.Pending.Action.Type != model.ActionLoosenSuspendedApps {
		t.Fatalf("expected queued mixed replace, got %+v err=%v", mixOut, err)
	}
	if !slicesEqual(g.Policy.SuspendedPackages, []string{"com.games", "com.social", "com.video"}) {
		t.Fatalf("expected com.games added immediately while keeping com.video until maturation, got %v", g.Policy.SuspendedPackages)
	}
	if len(mixOut.Events) != 2 || mixOut.Events[0].Outcome != "applied" || mixOut.Events[1].Outcome != "queued" {
		t.Fatalf("expected [applied, queued] events, got %+v", mixOut.Events)
	}

	// IsGroupPolicyStricterOrEqual rejects a target group missing frozen apps.
	looser := g.Policy.Clone()
	looser.SuspendedPackages = []string{"com.social"}
	if IsGroupPolicyStricterOrEqual(looser, g.Policy) {
		t.Fatalf("expected target missing frozen apps to NOT be stricter or equal")
	}

	// After delay matures, removal takes effect.
	MatureGroup(state, g, t0+1000+31*60_000)
	if !slicesEqual(g.Policy.SuspendedPackages, []string{"com.games", "com.social"}) {
		t.Fatalf("expected matured frozen apps [com.games com.social], got %v", g.Policy.SuspendedPackages)
	}
}

func TestGroupRemoteKillSwitchExtendOnlyAndExpiry(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	t0 := vancouverTime(t, 2026, 12, 15, 12, 0).UnixMilli()

	// Reject invalid durations and no-op mode.
	if _, err := RequestGroupKillSwitch(state, g, 0, false, true, true, false, model.SuspendModeCustom, "bad", "hub:cli", t0); err == nil {
		t.Fatalf("expected error for 0m duration")
	}
	if _, err := RequestGroupKillSwitch(state, g, model.MaxKillSwitchMinutes+1, false, true, true, false, model.SuspendModeCustom, "bad", "hub:cli", t0); err == nil {
		t.Fatalf("expected error for >30d duration")
	}
	if _, err := RequestGroupKillSwitch(state, g, 30, false, false, true, false, model.SuspendModeCustom, "bad", "hub:cli", t0); err == nil {
		t.Fatalf("expected error when both blockAllInternet and suspendNonEssential are false")
	}

	// Engage 60m normal kill switch.
	out, err := RequestGroupKillSwitch(state, g, 60, false, true, true, false, model.SuspendModeCustom, "Kill Switch", "hub:cli", t0)
	if err != nil || out.Status != "applied" {
		t.Fatalf("engage 60m failed: %+v err=%v", out, err)
	}
	end60 := t0 + 60*60_000
	if g.Policy.RemoteKillSwitch.ExpiresAtMs != end60 || !g.Policy.RemoteKillSwitch.BlockAllInternet || !g.Policy.RemoteKillSwitch.AllowEssentialApps || g.Policy.RemoteKillSwitch.SuspendNonEssential {
		t.Fatalf("unexpected kill switch state: %+v", g.Policy.RemoteKillSwitch)
	}

	// Shorter duration with same/looser flags -> unchanged, never shortens.
	sameOut, err := RequestGroupKillSwitch(state, g, 30, false, true, true, false, model.SuspendModeCustom, "Shorter", "hub:cli", t0+1000)
	if err != nil || sameOut.Status != "unchanged" || g.Policy.RemoteKillSwitch.ExpiresAtMs != end60 {
		t.Fatalf("expected unchanged on shorter duration, got %+v ks=%+v err=%v", sameOut, g.Policy.RemoteKillSwitch, err)
	}

	// Shorter duration with stricter flags (deep focus suspendNonEssential=true) tightens flag without shortening deadline.
	tightOut, err := RequestGroupKillSwitch(state, g, 30, false, true, true, true, model.SuspendModeCustom, "Deep Focus", "hub:cli", t0+2000)
	if err != nil || tightOut.Status != "applied" || g.Policy.RemoteKillSwitch.ExpiresAtMs != end60 || !g.Policy.RemoteKillSwitch.SuspendNonEssential {
		t.Fatalf("expected one-way flag tighten keeping end60, got %+v ks=%+v err=%v", tightOut, g.Policy.RemoteKillSwitch, err)
	}

	// Longer duration extends deadline while keeping suspendNonEssential=true (cannot loosen back to false).
	extOut, err := RequestGroupKillSwitch(state, g, 120, false, true, true, false, model.SuspendModeCustom, "Extend", "hub:cli", t0+3000)
	if err != nil || extOut.Status != "applied" || g.Policy.RemoteKillSwitch.ExpiresAtMs != t0+3000+120*60_000 || !g.Policy.RemoteKillSwitch.SuspendNonEssential {
		t.Fatalf("expected extended deadline keeping suspendNonEssential=true, got %+v ks=%+v err=%v", extOut, g.Policy.RemoteKillSwitch, err)
	}

	// Group move out of a group with active remote kill switch is rejected as immediate move.
	plain := model.DefaultPolicy()
	if IsGroupPolicyStricterOrEqual(plain, g.Policy) {
		t.Fatalf("expected plain group NOT to be stricter than group with active remote kill switch")
	}

	// Maturation clears expired remote kill switch.
	evs := MatureGroup(state, g, g.Policy.RemoteKillSwitch.ExpiresAtMs)
	if g.Policy.RemoteKillSwitch.ExpiresAtMs != 0 || len(evs) == 0 || evs[0].Action != "kill_switch_expire" {
		t.Fatalf("expected expired kill switch cleared, got ks=%+v evs=%+v", g.Policy.RemoteKillSwitch, evs)
	}
}

func TestGroupRemoteKillSwitchFreezeAndBlackoutTransitions(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	t0 := vancouverTime(t, 2026, 12, 15, 12, 0).UnixMilli()

	// Engage 60m Freeze (internet stays ON, suspend ON).
	out, err := RequestGroupKillSwitch(state, g, 60, false, false, false, true, model.SuspendModeCustom, "Freeze", "hub:cli", t0)
	if err != nil || out.Status != "applied" {
		t.Fatalf("engage freeze failed: %+v err=%v", out, err)
	}
	end60 := t0 + 60*60_000
	if g.Policy.RemoteKillSwitch.BlockAllInternet || !g.Policy.RemoteKillSwitch.AllowEssentialApps || !g.Policy.RemoteKillSwitch.SuspendNonEssential {
		t.Fatalf("freeze must store blockNet=false allowEss=true suspend=true: %+v", g.Policy.RemoteKillSwitch)
	}

	// Tighten Freeze -> Lock (30m) keeps end60, upgrades blockNet=true, preserves suspend=true and allowEss=true.
	lockOut, err := RequestGroupKillSwitch(state, g, 30, false, true, true, false, model.SuspendModeCustom, "Lock", "hub:cli", t0+1000)
	if err != nil || lockOut.Status != "applied" {
		t.Fatalf("tighten freeze->lock failed: %+v err=%v", lockOut, err)
	}
	if g.Policy.RemoteKillSwitch.ExpiresAtMs != end60 || !g.Policy.RemoteKillSwitch.BlockAllInternet || !g.Policy.RemoteKillSwitch.AllowEssentialApps || !g.Policy.RemoteKillSwitch.SuspendNonEssential {
		t.Fatalf("unexpected state after freeze->lock: %+v", g.Policy.RemoteKillSwitch)
	}

	// Reset and test Freeze -> Blackout -> extend via Freeze (never loosens back).
	g.Policy.RemoteKillSwitch = model.RemoteKillSwitch{SuspendScope: model.SuspendModeCustom}
	_, _ = RequestGroupKillSwitch(state, g, 60, false, false, true, true, model.SuspendModeCustom, "Freeze", "hub:cli", t0)
	boOut, err := RequestGroupKillSwitch(state, g, 30, false, true, false, true, model.SuspendModeCustom, "Blackout", "hub:cli", t0+2000)
	if err != nil || boOut.Status != "applied" {
		t.Fatalf("tighten freeze->blackout failed: %+v err=%v", boOut, err)
	}
	if g.Policy.RemoteKillSwitch.ExpiresAtMs != end60 || !g.Policy.RemoteKillSwitch.BlockAllInternet || g.Policy.RemoteKillSwitch.AllowEssentialApps || !g.Policy.RemoteKillSwitch.SuspendNonEssential {
		t.Fatalf("unexpected state after freeze->blackout: %+v", g.Policy.RemoteKillSwitch)
	}

	extOut, err := RequestGroupKillSwitch(state, g, 120, false, false, true, true, model.SuspendModeCustom, "Freeze", "hub:cli", t0+3000)
	if err != nil || extOut.Status != "applied" {
		t.Fatalf("extend blackout via freeze failed: %+v err=%v", extOut, err)
	}
	if g.Policy.RemoteKillSwitch.ExpiresAtMs != t0+3000+120*60_000 || !g.Policy.RemoteKillSwitch.BlockAllInternet || g.Policy.RemoteKillSwitch.AllowEssentialApps || !g.Policy.RemoteKillSwitch.SuspendNonEssential {
		t.Fatalf("extending blackout via freeze must keep blackout flags: %+v", g.Policy.RemoteKillSwitch)
	}

	// IsGroupPolicyStricterOrEqual rejects dropping BlockAllInternet.
	freezeOnly := model.DefaultPolicy()
	freezeOnly.RemoteKillSwitch = model.RemoteKillSwitch{
		ExpiresAtMs:         g.Policy.RemoteKillSwitch.ExpiresAtMs,
		BlockAllInternet:    false,
		AllowEssentialApps:  true,
		SuspendNonEssential: true,
		SuspendScope:        model.SuspendModeCustom,
	}
	if IsGroupPolicyStricterOrEqual(freezeOnly, g.Policy) {
		t.Fatalf("freeze-only group must NOT be stricter than blackout group")
	}
}

func TestKillSwitchAndScheduleSuspendScopeMonotonicity(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	g.Policy.DelayMinutes = 60
	t0 := vancouverTime(t, 2026, 12, 15, 12, 0).UnixMilli()

	// Reject invalid suspendScope and non-CUSTOM suspendScope when suspendNonEssential is false.
	if _, err := RequestGroupKillSwitch(state, g, 30, false, true, true, true, model.SuspendMode("BOGUS"), "bad", "cli", t0); err == nil {
		t.Fatalf("expected error for invalid suspendScope")
	}
	if _, err := RequestGroupKillSwitch(state, g, 30, false, true, true, false, model.SuspendModeAll, "bad", "cli", t0); err == nil {
		t.Fatalf("expected error when suspendScope != CUSTOM and suspendNonEssential == false")
	}

	// Engage Focus with CUSTOM, tighten to NON_ESSENTIAL (shorter duration), then ALL (shorter), then extend with CUSTOM (preserves ALL).
	out, err := RequestGroupKillSwitch(state, g, 60, false, true, true, true, model.SuspendModeCustom, "Focus", "cli", t0)
	if err != nil || out.Status != "applied" || g.Policy.RemoteKillSwitch.SuspendScope != model.SuspendModeCustom {
		t.Fatalf("engage CUSTOM failed: %+v ks=%+v err=%v", out, g.Policy.RemoteKillSwitch, err)
	}
	end60 := g.Policy.RemoteKillSwitch.ExpiresAtMs

	outNE, err := RequestGroupKillSwitch(state, g, 30, false, true, true, true, model.SuspendModeNonEssential, "Focus NE", "cli", t0+1000)
	if err != nil || outNE.Status != "applied" || g.Policy.RemoteKillSwitch.SuspendScope != model.SuspendModeNonEssential || g.Policy.RemoteKillSwitch.ExpiresAtMs != end60 {
		t.Fatalf("tighten CUSTOM->NON_ESSENTIAL failed: %+v ks=%+v err=%v", outNE, g.Policy.RemoteKillSwitch, err)
	}

	outAll, err := RequestGroupKillSwitch(state, g, 15, false, true, true, true, model.SuspendModeAll, "Focus ALL", "cli", t0+2000)
	if err != nil || outAll.Status != "applied" || g.Policy.RemoteKillSwitch.SuspendScope != model.SuspendModeAll || g.Policy.RemoteKillSwitch.ExpiresAtMs != end60 {
		t.Fatalf("tighten NON_ESSENTIAL->ALL failed: %+v ks=%+v err=%v", outAll, g.Policy.RemoteKillSwitch, err)
	}

	outNoop, err := RequestGroupKillSwitch(state, g, 15, false, true, true, true, model.SuspendModeCustom, "Lower", "cli", t0+3000)
	if err != nil || outNoop.Status != "unchanged" || g.Policy.RemoteKillSwitch.SuspendScope != model.SuspendModeAll {
		t.Fatalf("expected unchanged on looser shorter scope: %+v ks=%+v err=%v", outNoop, g.Policy.RemoteKillSwitch, err)
	}

	outExt, err := RequestGroupKillSwitch(state, g, 120, false, true, true, true, model.SuspendModeCustom, "Extend", "cli", t0+4000)
	if err != nil || outExt.Status != "applied" || g.Policy.RemoteKillSwitch.SuspendScope != model.SuspendModeAll {
		t.Fatalf("expected extend to preserve ALL scope: %+v ks=%+v err=%v", outExt, g.Policy.RemoteKillSwitch, err)
	}

	// IsGroupPolicyStricterOrEqual rejects a target group with weaker kill switch suspendScope.
	weakerKs := g.Policy.Clone()
	weakerKs.RemoteKillSwitch.SuspendScope = model.SuspendModeNonEssential
	if IsGroupPolicyStricterOrEqual(weakerKs, g.Policy) {
		t.Fatalf("target kill switch NON_ESSENTIAL must NOT satisfy current ALL")
	}

	// Clear kill switch and verify schedule suspendScope tightening/loosening + cross-group check + revision bump on queue.
	g.Policy.RemoteKillSwitch = model.RemoteKillSwitch{SuspendScope: model.SuspendModeCustom}
	sched := model.Schedule{
		Id: "sc", Name: "Scoped", Enabled: true,
		DaysOfWeek: []int{1, 2, 3, 4, 5}, StartMin: 9 * 60, EndMin: 12 * 60,
		BlockAllInternet: false, AllowEssentialApps: true,
		SuspendNonEssential: true, SuspendScope: model.SuspendModeCustom,
	}
	if _, err := RequestScheduleUpsert(state, g, sched, "cli", t0); err != nil {
		t.Fatalf("add scoped schedule failed: %v", err)
	}
	schedNE := g.Policy.Schedules["sc"].Clone()
	schedNE.SuspendScope = model.SuspendModeNonEssential
	if outS, err := RequestScheduleUpsert(state, g, schedNE, "cli", t0+1000); err != nil || outS.Status != "applied" || g.Policy.Schedules["sc"].SuspendScope != model.SuspendModeNonEssential {
		t.Fatalf("expected schedule CUSTOM->NON_ESSENTIAL applied: %+v err=%v", outS, err)
	}
	schedAll := g.Policy.Schedules["sc"].Clone()
	schedAll.SuspendScope = model.SuspendModeAll
	if outS, err := RequestScheduleUpsert(state, g, schedAll, "cli", t0+2000); err != nil || outS.Status != "applied" || g.Policy.Schedules["sc"].SuspendScope != model.SuspendModeAll {
		t.Fatalf("expected schedule NON_ESSENTIAL->ALL applied: %+v err=%v", outS, err)
	}

	// Cross-group check catches weaker schedule suspendScope.
	weakerSched := g.Policy.Clone()
	ws := weakerSched.Schedules["sc"]
	ws.SuspendScope = model.SuspendModeNonEssential
	weakerSched.Schedules["sc"] = ws
	if IsGroupPolicyStricterOrEqual(weakerSched, g.Policy) {
		t.Fatalf("target schedule NON_ESSENTIAL must NOT satisfy current ALL")
	}

	// Downgrading schedule suspendScope queues behind delay and bumps group.Revision & state.Revision.
	revBefore := g.Revision
	stateRevBefore := state.Revision
	schedDown := g.Policy.Schedules["sc"].Clone()
	schedDown.SuspendScope = model.SuspendModeCustom
	outDown, err := RequestScheduleUpsert(state, g, schedDown, "cli", t0+3000)
	if err != nil || outDown.Status != "queued" {
		t.Fatalf("expected schedule ALL->CUSTOM queued: %+v err=%v", outDown, err)
	}
	if g.Revision != revBefore+1 || state.Revision != stateRevBefore+1 {
		t.Fatalf("expected enqueueOrUpdate to bump revisions: grp %d->%d state %d->%d", revBefore, g.Revision, stateRevBefore, state.Revision)
	}

	// Queueing a delay decrease also bumps revisions and formats human-readable duration.
	revBefore2 := g.Revision
	outDelay, err := RequestDelayChange(state, g, 30, "cli", t0+4000)
	if err != nil || outDelay.Status != "queued" {
		t.Fatalf("expected delay decrease queued: %+v err=%v", outDelay, err)
	}
	if g.Revision != revBefore2+1 {
		t.Fatalf("expected delay enqueue to bump group.Revision: %d -> %d", revBefore2, g.Revision)
	}

	// Formatted Delay summary uses hours/minutes and restricted summary uses "Restrict".
	g2 := state.Groups[model.DefaultGroupId]
	g2.Policy.DelayMinutes = 180
	g2.PendingQueue = nil
	out2h, err := RequestDelayChange(state, g2, 120, "cli", t0+5000)
	if err != nil || out2h.Pending == nil || out2h.Pending.Summary != "Delay → 2h" {
		t.Fatalf("expected summary 'Delay → 2h', got %+v err=%v", out2h, err)
	}
	out90, err := RequestDelayChange(state, g2, 90, "cli", t0+5500)
	if err != nil || out90.Pending == nil || out90.Pending.Summary != "Delay → 1h 30m" {
		t.Fatalf("expected summary 'Delay → 1h 30m', got %+v err=%v", out90, err)
	}
	g2.Policy.RestrictedPackages = []string{"com.old"}
	outRest, err := RequestRestrictedAppsChange(state, g2, "remove", []string{"com.old"}, "cli", t0+6000)
	if err != nil || outRest.Pending == nil || outRest.Pending.Summary != "Restrict" {
		t.Fatalf("expected summary 'Restrict', got %+v err=%v", outRest, err)
	}
}

func TestKillSwitchAdditiveExtendAndCap(t *testing.T) {
	state := model.NewServerState("America/Vancouver")
	g := state.Groups[model.DefaultGroupId]
	t0 := vancouverTime(t, 2026, 12, 15, 12, 0).UnixMilli()

	// When inactive, extend=true behaves like a fresh engage.
	out1, err := RequestGroupKillSwitch(state, g, 60, true, true, true, false, model.SuspendModeCustom, "Lock", "web", t0)
	if err != nil || out1.Status != "applied" || g.Policy.RemoteKillSwitch.ExpiresAtMs != t0+60*60_000 {
		t.Fatalf("initial engage with extend=true failed: %+v ks=%+v err=%v", out1, g.Policy.RemoteKillSwitch, err)
	}

	// When active, extend=true adds 30m onto cur.ExpiresAtMs (60m -> 90m).
	out2, err := RequestGroupKillSwitch(state, g, 30, true, true, true, false, model.SuspendModeCustom, "Extend", "web", t0+1000)
	if err != nil || out2.Status != "applied" || g.Policy.RemoteKillSwitch.ExpiresAtMs != t0+90*60_000 {
		t.Fatalf("additive extend failed: %+v ks=%+v err=%v", out2, g.Policy.RemoteKillSwitch, err)
	}

	// Adding more than remaining headroom caps cleanly at nowMs + MaxKillSwitchMinutes.
	now3 := t0 + 2000
	out3, err := RequestGroupKillSwitch(state, g, model.MaxKillSwitchMinutes, true, true, true, false, model.SuspendModeCustom, "Max", "web", now3)
	wantCap := now3 + int64(model.MaxKillSwitchMinutes)*60_000
	if err != nil || out3.Status != "applied" || g.Policy.RemoteKillSwitch.ExpiresAtMs != wantCap {
		t.Fatalf("expected cap at %d, got %d status=%s err=%v", wantCap, g.Policy.RemoteKillSwitch.ExpiresAtMs, out3.Status, err)
	}

	// Already at cap with no flag/scope tightening -> unchanged.
	out4, err := RequestGroupKillSwitch(state, g, 15, true, true, true, false, model.SuspendModeCustom, "Max", "web", now3)
	if err != nil || out4.Status != "unchanged" {
		t.Fatalf("expected unchanged at cap, got %+v err=%v", out4, err)
	}
}
