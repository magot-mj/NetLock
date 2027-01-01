package policy

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"netlock/server/internal/model"
	"sort"
	"strings"
	"time"
)

const (
	minutesPerDay  = 1440
	minutesPerWeek = 7 * minutesPerDay
)

func KillSwitchMode(ks model.RemoteKillSwitch, nowMs int64) string {
	if ks.ExpiresAtMs <= nowMs {
		return ""
	}
	if !ks.BlockAllInternet {
		return "freeze"
	}
	if ks.SuspendNonEssential && !ks.AllowEssentialApps {
		return "blackout"
	}
	if ks.SuspendNonEssential {
		return "focus"
	}
	return "lock"
}

type Outcome struct {
	Status  string               // "applied", "queued", "cancelled", "unchanged"
	Message string               // Human-readable summary
	Pending *model.PendingChange // Non-nil when Status == "queued"
	Events  []model.AuditEvent
}

func SuspendModeRank(m model.SuspendMode) int {
	switch m {
	case "", model.SuspendModeCustom:
		return 0
	case model.SuspendModeNonEssential:
		return 1
	case model.SuspendModeAll:
		return 2
	default:
		return -1
	}
}

func ParseSuspendScope(raw model.SuspendMode) (model.SuspendMode, error) {
	switch raw {
	case "", model.SuspendModeCustom:
		return model.SuspendModeCustom, nil
	case model.SuspendModeNonEssential:
		return model.SuspendModeNonEssential, nil
	case model.SuspendModeAll:
		return model.SuspendModeAll, nil
	default:
		return "", fmt.Errorf("invalid suspendScope %q (use CUSTOM, NON_ESSENTIAL, or ALL)", raw)
	}
}

func MaxSuspendMode(a, b model.SuspendMode) model.SuspendMode {
	if SuspendModeRank(b) > SuspendModeRank(a) {
		return b
	}
	if a == "" {
		return model.SuspendModeCustom
	}
	return a
}

func validateSchedule(s model.Schedule) error {
	if strings.TrimSpace(s.Id) == "" {
		return errors.New("schedule id cannot be empty")
	}
	if strings.TrimSpace(s.Name) == "" {
		return errors.New("schedule name cannot be blank")
	}
	if len(s.DaysOfWeek) == 0 {
		return errors.New("select at least one day of the week")
	}
	for _, d := range s.DaysOfWeek {
		if d < 1 || d > 7 {
			return fmt.Errorf("invalid weekday %d (must be 1..7)", d)
		}
	}
	if s.StartMin < 0 || s.StartMin >= minutesPerDay || s.EndMin < 0 || s.EndMin >= minutesPerDay {
		return errors.New("startMin and endMin must be in 0..1439")
	}
	if _, err := ParseSuspendScope(s.SuspendScope); err != nil {
		return err
	}
	if !s.BlockAllInternet && !s.SuspendNonEssential && len(s.BlockedPackages) == 0 {
		return errors.New("choose blockAllInternet, suspendNonEssential, or at least one blocked package")
	}
	return nil
}

// IsScheduleSuperset reports whether updated enforces at least everything old enforces
// across all 10,080 minutes of the week (including essential-app, suspension, expiry, and blocked packages).
func IsScheduleSuperset(old, updated model.Schedule) bool {
	if !old.Enabled {
		return true
	}
	if !updated.Enabled {
		return false
	}
	if old.BlockAllInternet && !updated.BlockAllInternet {
		return false
	}
	if old.BlockAllInternet && !old.AllowEssentialApps && updated.AllowEssentialApps {
		return false
	}
	if old.SuspendNonEssential && !updated.SuspendNonEssential {
		return false
	}
	if old.SuspendNonEssential && SuspendModeRank(updated.SuspendScope) < SuspendModeRank(old.SuspendScope) {
		return false
	}
	if old.ExpiresAtMs == 0 && updated.ExpiresAtMs > 0 {
		return false
	}
	if old.ExpiresAtMs > 0 && updated.ExpiresAtMs > 0 && updated.ExpiresAtMs < old.ExpiresAtMs {
		return false
	}
	if !isStringSuperset(updated.BlockedPackages, old.BlockedPackages) {
		return false
	}

	for weekMin := 0; weekMin < minutesPerWeek; weekMin++ {
		if isActiveAtWeekMin(old, weekMin) && !isActiveAtWeekMin(updated, weekMin) {
			return false
		}
	}
	return true
}

func IsHardeningTighteningOrEqual(old, updated model.Hardening) bool {
	if old.LockVpn && !updated.LockVpn {
		return false
	}
	if old.LockPrivateDns && !updated.LockPrivateDns {
		return false
	}
	if old.LockDateTime && !updated.LockDateTime {
		return false
	}
	if old.BlockSafeBoot && !updated.BlockSafeBoot {
		return false
	}
	if old.BlockAddUser && !updated.BlockAddUser {
		return false
	}
	if old.BlockDebugging && !updated.BlockDebugging {
		return false
	}
	if old.BlockFactoryReset && !updated.BlockFactoryReset {
		return false
	}
	return true
}

func IsDnsTighteningOrEqual(old, updated model.DnsConfig) bool {
	if old == updated {
		return true
	}
	switch old.Mode {
	case model.DnsOff:
		return updated.Mode == model.DnsSystemDefault || updated.Mode == model.DnsLockedHost
	case model.DnsSystemDefault:
		return updated.Mode == model.DnsLockedHost
	case model.DnsLockedHost:
		return false
	default:
		return false
	}
}

// IsGroupPolicyStricterOrEqual reports whether target is at least as strict as current
// across every policy dimension and every minute of the 7-day week.
func IsGroupPolicyStricterOrEqual(target, current model.GroupPolicy) bool {
	if target.DelayMinutes < current.DelayMinutes {
		return false
	}
	if !IsHardeningTighteningOrEqual(current.Hardening, target.Hardening) {
		return false
	}
	if !IsDnsTighteningOrEqual(current.Dns, target.Dns) {
		return false
	}
	if !current.AllowLan && target.AllowLan {
		return false
	}
	if !isStringSuperset(target.RestrictedPackages, current.RestrictedPackages) {
		return false
	}
	if !isStringSuperset(target.SuspendedPackages, current.SuspendedPackages) {
		return false
	}
	if current.RemoteKillSwitch.ExpiresAtMs > 0 {
		if target.RemoteKillSwitch.ExpiresAtMs < current.RemoteKillSwitch.ExpiresAtMs {
			return false
		}
		if current.RemoteKillSwitch.BlockAllInternet && !target.RemoteKillSwitch.BlockAllInternet {
			return false
		}
		if current.RemoteKillSwitch.BlockAllInternet && !current.RemoteKillSwitch.AllowEssentialApps && target.RemoteKillSwitch.AllowEssentialApps {
			return false
		}
		if current.RemoteKillSwitch.SuspendNonEssential && !target.RemoteKillSwitch.SuspendNonEssential {
			return false
		}
		if current.RemoteKillSwitch.SuspendNonEssential &&
			SuspendModeRank(target.RemoteKillSwitch.SuspendScope) < SuspendModeRank(current.RemoteKillSwitch.SuspendScope) {
			return false
		}
	}

	for weekMin := 0; weekMin < minutesPerWeek; weekMin++ {
		curNet, curAllowEss, curSuspend, curScope, curApps := effectiveBlockAtWeekMin(current, weekMin)
		tgtNet, tgtAllowEss, tgtSuspend, tgtScope, tgtApps := effectiveBlockAtWeekMin(target, weekMin)

		if curNet && !tgtNet {
			return false
		}
		if curNet && !curAllowEss && tgtAllowEss {
			return false
		}
		if curSuspend && !tgtSuspend {
			return false
		}
		if curSuspend && SuspendModeRank(tgtScope) < SuspendModeRank(curScope) {
			return false
		}
		if !isStringSuperset(tgtApps, curApps) {
			return false
		}
	}
	return true
}

func isActiveAtWeekMin(s model.Schedule, weekMin int) bool {
	if !s.Enabled || len(s.DaysOfWeek) == 0 {
		return false
	}
	dayIndex := weekMin / minutesPerDay
	minOfDay := weekMin % minutesPerDay
	today := dayIndex + 1
	yesterday := ((dayIndex + 6) % 7) + 1

	switch {
	case s.StartMin == s.EndMin:
		return containsDay(s.DaysOfWeek, today)
	case s.StartMin < s.EndMin:
		return containsDay(s.DaysOfWeek, today) && minOfDay >= s.StartMin && minOfDay < s.EndMin
	default:
		return (containsDay(s.DaysOfWeek, today) && minOfDay >= s.StartMin) ||
			(containsDay(s.DaysOfWeek, yesterday) && minOfDay < s.EndMin)
	}
}

func effectiveBlockAtWeekMin(p model.GroupPolicy, weekMin int) (blockNet bool, allowEss bool, suspendOthers bool, maxScope model.SuspendMode, apps []string) {
	allowEss = true
	maxScope = model.SuspendModeCustom
	seen := map[string]bool{}
	for _, s := range p.Schedules {
		if !isActiveAtWeekMin(s, weekMin) {
			continue
		}
		if s.BlockAllInternet {
			blockNet = true
			if !s.AllowEssentialApps {
				allowEss = false
			}
		}
		if s.SuspendNonEssential {
			suspendOthers = true
			maxScope = MaxSuspendMode(maxScope, s.SuspendScope)
		}
		for _, pkg := range s.BlockedPackages {
			if !seen[pkg] {
				seen[pkg] = true
				apps = append(apps, pkg)
			}
		}
	}
	return blockNet, allowEss, suspendOthers, maxScope, apps
}

func isStringSuperset(superset, subset []string) bool {
	set := make(map[string]bool, len(superset))
	for _, item := range superset {
		set[item] = true
	}
	for _, item := range subset {
		if !set[item] {
			return false
		}
	}
	return true
}

func normalizePackages(pkgs []string) []string {
	seen := map[string]bool{}
	out := make([]string, 0, len(pkgs))
	for _, raw := range pkgs {
		trimmed := strings.TrimSpace(raw)
		if trimmed == "" || seen[trimmed] {
			continue
		}
		seen[trimmed] = true
		out = append(out, trimmed)
	}
	sort.Strings(out)
	return out
}

func slicesEqual(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

func cancelByDedupKey(group *model.Group, key string, nowMs int64) *model.PendingChange {
	for i := range group.PendingQueue {
		if group.PendingQueue[i].DedupKey != key {
			continue
		}
		removed := group.PendingQueue[i]
		group.PendingQueue = append(group.PendingQueue[:i], group.PendingQueue[i+1:]...)
		SyncQueueHead(group, nowMs)
		return &removed
	}
	return nil
}

func enqueueOrUpdate(
	state *model.ServerState,
	group *model.Group,
	actor, actionVerb, dedupKey, summary string,
	action model.PendingAction,
	nowMs int64,
) Outcome {
	for i := range group.PendingQueue {
		if group.PendingQueue[i].DedupKey != dedupKey {
			continue
		}
		// Update payload in place without resetting countdown or jumping FIFO position.
		group.PendingQueue[i].Summary = summary
		group.PendingQueue[i].Action = action
		if (group.PendingQueue[i].Status == model.PendingStatusActive || group.PendingQueue[i].Status == model.PendingStatusLockedIn) &&
			group.PendingQueue[i].EffectiveAtMs != nil {
			loc := LoadGroupLocation(group.Timezone)
			lockInEnd := activeLockInEndMs(group, action, time.UnixMilli(nowMs).In(loc))
			if lockInEnd > *group.PendingQueue[i].EffectiveAtMs {
				group.PendingQueue[i].EffectiveAtMs = &lockInEnd
			}
		} else if group.PendingQueue[i].Status == model.PendingStatusQueued {
			if lockInEnd, dominated := isLockInDominated(group, action, nowMs); dominated {
				start := nowMs
				eff := lockInEnd
				group.PendingQueue[i].Status = model.PendingStatusLockedIn
				group.PendingQueue[i].StartedAtMs = &start
				group.PendingQueue[i].EffectiveAtMs = &eff
			}
		}
		targetId := group.PendingQueue[i].Id
		SyncQueueHead(group, nowMs)
		group.Revision++
		state.Revision++
		itemCopy := group.PendingQueue[0]
		for j := range group.PendingQueue {
			if group.PendingQueue[j].Id == targetId {
				itemCopy = group.PendingQueue[j]
				break
			}
		}
		return Outcome{
			Status:  "queued",
			Message: "Updated queued change: " + summary,
			Pending: &itemCopy,
			Events: []model.AuditEvent{{
				TimestampMs: nowMs,
				Actor:       actor,
				GroupId:     group.Id,
				Action:      actionVerb,
				Outcome:     "queued",
				Detail:      summary,
			}},
		}
	}

	item := model.PendingChange{
		Id:          newPendingId(),
		Summary:     summary,
		DedupKey:    dedupKey,
		Status:      model.PendingStatusQueued,
		CreatedAtMs: nowMs,
		Action:      action,
	}
	if lockInEnd, dominated := isLockInDominated(group, action, nowMs); dominated {
		start := nowMs
		eff := lockInEnd
		item.Status = model.PendingStatusLockedIn
		item.StartedAtMs = &start
		item.EffectiveAtMs = &eff
	}
	group.PendingQueue = append(group.PendingQueue, item)
	SyncQueueHead(group, nowMs)
	group.Revision++
	state.Revision++
	stored := group.PendingQueue[len(group.PendingQueue)-1]
	for j := range group.PendingQueue {
		if group.PendingQueue[j].Id == item.Id {
			stored = group.PendingQueue[j]
			break
		}
	}

	return Outcome{
		Status:  "queued",
		Message: "Queued: " + summary,
		Pending: &stored,
		Events: []model.AuditEvent{{
			TimestampMs: nowMs,
			Actor:       actor,
			GroupId:     group.Id,
			Action:      actionVerb,
			Outcome:     "queued",
			Detail:      summary,
		}},
	}
}

func newPendingId() string {
	var b [8]byte
	_, _ = rand.Read(b[:])
	return "p-" + hex.EncodeToString(b[:])
}

func applyImmediate(
	state *model.ServerState,
	group *model.Group,
	actor, actionVerb, dedupKey, msg string,
	nowMs int64,
) Outcome {
	var events []model.AuditEvent
	if dedupKey != "" {
		if cancelled := cancelByDedupKey(group, dedupKey, nowMs); cancelled != nil {
			events = append(events, model.AuditEvent{
				TimestampMs: nowMs,
				Actor:       actor,
				GroupId:     group.Id,
				Action:      actionVerb,
				Outcome:     "cancelled",
				Detail:      "Superseded pending change: " + cancelled.Summary,
			})
		}
	}
	group.Revision++
	state.Revision++
	events = append(events, model.AuditEvent{
		TimestampMs: nowMs,
		Actor:       actor,
		GroupId:     group.Id,
		Action:      actionVerb,
		Outcome:     "applied",
		Detail:      msg,
	})
	return Outcome{Status: "applied", Message: msg, Events: events}
}

func formatMinutes(mins int) string {
	if mins <= 0 {
		return "0m"
	}
	if mins%60 == 0 {
		return fmt.Sprintf("%dh", mins/60)
	}
	if mins >= 60 {
		return fmt.Sprintf("%dh %dm", mins/60, mins%60)
	}
	return fmt.Sprintf("%dm", mins)
}

func RequestDelayChange(state *model.ServerState, group *model.Group, newDelay int, actor string, nowMs int64) (Outcome, error) {
	if newDelay < model.MinDelayMinutes {
		return Outcome{}, errors.New("delayMinutes cannot be negative")
	}
	if newDelay > model.MaxDelayMinutes {
		return Outcome{}, fmt.Errorf("delayMinutes cannot exceed %d (24 hours)", model.MaxDelayMinutes)
	}
	oldDelay := group.Policy.DelayMinutes
	if newDelay == oldDelay {
		return Outcome{Status: "unchanged", Message: fmt.Sprintf("Delay is already %dm", newDelay)}, nil
	}
	if newDelay > oldDelay || oldDelay == 0 {
		group.Policy.DelayMinutes = newDelay
		msg := fmt.Sprintf("Delay set to %dm", newDelay)
		return applyImmediate(state, group, actor, "delay_set", "delay", msg, nowMs), nil
	}

	summary := fmt.Sprintf("Delay → %s", formatMinutes(newDelay))
	action := model.PendingAction{Type: model.ActionDecreaseDelay, NewDelayMinutes: &newDelay}
	return enqueueOrUpdate(state, group, actor, "delay_set", "delay", summary, action, nowMs), nil
}

func RequestScheduleUpsert(state *model.ServerState, group *model.Group, raw model.Schedule, actor string, nowMs int64) (Outcome, error) {
	if err := validateSchedule(raw); err != nil {
		return Outcome{}, err
	}
	s := raw.Clone()
	parsedScope, _ := ParseSuspendScope(s.SuspendScope)
	if !s.SuspendNonEssential {
		s.SuspendScope = model.SuspendModeCustom
	} else {
		s.SuspendScope = parsedScope
	}
	s.BlockedPackages = normalizePackages(s.BlockedPackages)
	s.UpdatedAtMs = nowMs

	old, exists := group.Policy.Schedules[s.Id]
	if s.ExpiresAtMs < 0 {
		return Outcome{}, errors.New("schedule expiry must be positive")
	}
	if s.ExpiresAtMs == 0 {
		if exists && old.ExpiresAtMs > nowMs {
			s.ExpiresAtMs = old.ExpiresAtMs
		} else {
			s.ExpiresAtMs = nowMs + model.DefaultScheduleExpiryMs
		}
	}
	expiryChanged := !exists || s.ExpiresAtMs != old.ExpiresAtMs
	if s.Enabled || expiryChanged {
		if s.ExpiresAtMs <= nowMs {
			return Outcome{}, errors.New("schedule expiry must be in the future")
		}
		if s.ExpiresAtMs > nowMs+model.MaxScheduleExpiryMs {
			return Outcome{}, fmt.Errorf("schedule expiry cannot exceed %d days", model.MaxScheduleExpiryDays)
		}
	}

	action := model.PendingAction{Type: model.ActionLoosenSchedule, UpdatedSchedule: &s}
	if !exists || IsScheduleSuperset(old, s) || (group.Policy.DelayMinutes == 0 && !hasActiveLockIn(group, action, nowMs)) {
		group.Policy.Schedules[s.Id] = s
		verb := "schedule_add"
		if exists {
			verb = "schedule_update"
		}
		return applyImmediate(state, group, actor, verb, "schedule:"+s.Id, "Saved schedule "+s.Name, nowMs), nil
	}

	summary := "Edit " + s.Name
	return enqueueOrUpdate(state, group, actor, "schedule_loosen", "schedule:"+s.Id, summary, action, nowMs), nil
}

func RequestScheduleDisable(state *model.ServerState, group *model.Group, schedId, actor string, nowMs int64) (Outcome, error) {
	sched, ok := group.Policy.Schedules[schedId]
	if !ok {
		return Outcome{}, errors.New("schedule not found")
	}
	if !sched.Enabled {
		return Outcome{Status: "unchanged", Message: "Schedule already disabled"}, nil
	}

	idCopy := schedId
	action := model.PendingAction{Type: model.ActionDisableSchedule, ScheduleId: &idCopy}
	if group.Policy.DelayMinutes == 0 && !hasActiveLockIn(group, action, nowMs) {
		sched.Enabled = false
		sched.UpdatedAtMs = nowMs
		group.Policy.Schedules[schedId] = sched
		return applyImmediate(state, group, actor, "schedule_disable", "schedule:"+schedId, "Disabled schedule "+sched.Name, nowMs), nil
	}

	summary := "Disable " + sched.Name
	return enqueueOrUpdate(state, group, actor, "schedule_disable", "schedule:"+schedId, summary, action, nowMs), nil
}

func RequestScheduleDelete(state *model.ServerState, group *model.Group, schedId, actor string, nowMs int64) (Outcome, error) {
	sched, ok := group.Policy.Schedules[schedId]
	if !ok {
		return Outcome{}, errors.New("schedule not found")
	}

	idCopy := schedId
	action := model.PendingAction{Type: model.ActionDeleteSchedule, ScheduleId: &idCopy}
	if !sched.Enabled || (group.Policy.DelayMinutes == 0 && !hasActiveLockIn(group, action, nowMs)) {
		delete(group.Policy.Schedules, schedId)
		return applyImmediate(state, group, actor, "schedule_delete", "schedule:"+schedId, "Deleted schedule "+sched.Name, nowMs), nil
	}

	summary := "Delete " + sched.Name
	return enqueueOrUpdate(state, group, actor, "schedule_delete", "schedule:"+schedId, summary, action, nowMs), nil
}

func RequestHardeningChange(state *model.ServerState, group *model.Group, updated model.Hardening, actor string, nowMs int64) Outcome {
	old := group.Policy.Hardening
	if old == updated {
		return Outcome{Status: "unchanged", Message: "Hardening unchanged"}
	}

	// Split mixed edits: apply any newly enabled flags immediately, queue only loosenings.
	tightenedNow := model.Hardening{
		LockVpn:           old.LockVpn || updated.LockVpn,
		LockPrivateDns:    old.LockPrivateDns || updated.LockPrivateDns,
		LockDateTime:      old.LockDateTime || updated.LockDateTime,
		BlockSafeBoot:     old.BlockSafeBoot || updated.BlockSafeBoot,
		BlockAddUser:      old.BlockAddUser || updated.BlockAddUser,
		BlockDebugging:    old.BlockDebugging || updated.BlockDebugging,
		BlockFactoryReset: old.BlockFactoryReset || updated.BlockFactoryReset,
	}

	if tightenedNow == updated || group.Policy.DelayMinutes == 0 {
		group.Policy.Hardening = updated
		return applyImmediate(state, group, actor, "hardening_set", "hardening", "Updated hardening", nowMs)
	}

	var immediateEvents []model.AuditEvent
	if tightenedNow != old {
		group.Policy.Hardening = tightenedNow
		group.Revision++
		state.Revision++
		immediateEvents = append(immediateEvents, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       actor,
			GroupId:     group.Id,
			Action:      "hardening_set",
			Outcome:     "applied",
			Detail:      "Tightened hardening settings immediately",
		})
	}

	hCopy := updated
	action := model.PendingAction{Type: model.ActionLoosenHardening, UpdatedHardening: &hCopy}
	out := enqueueOrUpdate(state, group, actor, "hardening_set", "hardening", "Locks", action, nowMs)
	out.Events = append(immediateEvents, out.Events...)
	return out
}

func describeDns(cfg model.DnsConfig) string {
	switch cfg.Mode {
	case model.DnsSystemDefault:
		return "Default"
	case model.DnsOff:
		return "Off"
	case model.DnsLockedHost:
		return cfg.Hostname
	default:
		return string(cfg.Mode)
	}
}

func RequestDnsChange(state *model.ServerState, group *model.Group, raw model.DnsConfig, actor string, nowMs int64) (Outcome, error) {
	cfg := raw
	switch cfg.Mode {
	case model.DnsSystemDefault, model.DnsOff:
		cfg.Hostname = ""
	case model.DnsLockedHost:
		cfg.Hostname = strings.TrimSpace(cfg.Hostname)
		if cfg.Hostname == "" {
			return Outcome{}, errors.New("LOCKED_HOST requires a non-empty hostname")
		}
	default:
		return Outcome{}, fmt.Errorf("invalid dns mode %q", cfg.Mode)
	}

	if group.Policy.Dns == cfg {
		return Outcome{Status: "unchanged", Message: "DNS unchanged"}, nil
	}
	if IsDnsTighteningOrEqual(group.Policy.Dns, cfg) || group.Policy.DelayMinutes == 0 {
		group.Policy.Dns = cfg
		return applyImmediate(state, group, actor, "dns_set", "dns", fmt.Sprintf("Set DNS to %s", cfg.Mode), nowMs), nil
	}

	dCopy := cfg
	summary := fmt.Sprintf("DNS → %s", describeDns(cfg))
	action := model.PendingAction{Type: model.ActionLoosenDns, UpdatedDns: &dCopy}
	return enqueueOrUpdate(state, group, actor, "dns_set", "dns", summary, action, nowMs), nil
}

func RequestRestrictedAppsChange(state *model.ServerState, group *model.Group, mode string, rawPkgs []string, actor string, nowMs int64) (Outcome, error) {
	current := normalizePackages(group.Policy.RestrictedPackages)
	input := normalizePackages(rawPkgs)
	var target []string

	switch mode {
	case "replace":
		target = input
	case "add":
		target = normalizePackages(append(cloneList(current), input...))
	case "remove":
		removeSet := make(map[string]bool, len(input))
		for _, p := range input {
			removeSet[p] = true
		}
		target = make([]string, 0, len(current))
		for _, p := range current {
			if !removeSet[p] {
				target = append(target, p)
			}
		}
	default:
		return Outcome{}, fmt.Errorf("invalid apps mode %q (use replace, add, or remove)", mode)
	}

	if slicesEqual(current, target) {
		return Outcome{Status: "unchanged", Message: "Restricted apps unchanged"}, nil
	}

	// Any additions tighten immediately; only removals wait behind delay.
	if isStringSuperset(target, current) || group.Policy.DelayMinutes == 0 {
		group.Policy.RestrictedPackages = target
		msg := fmt.Sprintf("Updated restricted apps (%d total)", len(target))
		return applyImmediate(state, group, actor, "restricted_apps_set", "restricted_apps", msg, nowMs), nil
	}

	// Apply any additions now before queueing the removals.
	tightenedNow := normalizePackages(append(cloneList(current), target...))
	var immediateEvents []model.AuditEvent
	if !slicesEqual(current, tightenedNow) {
		group.Policy.RestrictedPackages = tightenedNow
		group.Revision++
		state.Revision++
		immediateEvents = append(immediateEvents, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       actor,
			GroupId:     group.Id,
			Action:      "restricted_apps_set",
			Outcome:     "applied",
			Detail:      fmt.Sprintf("Restricted added app(s) immediately (%d total)", len(tightenedNow)),
		})
	}

	summary := "Restrict"
	action := model.PendingAction{Type: model.ActionLoosenRestrictedApps, UpdatedPackages: target}
	out := enqueueOrUpdate(state, group, actor, "restricted_apps_set", "restricted_apps", summary, action, nowMs)
	out.Events = append(immediateEvents, out.Events...)
	return out, nil
}

func RequestSuspendedAppsChange(state *model.ServerState, group *model.Group, mode string, rawPkgs []string, actor string, nowMs int64) (Outcome, error) {
	current := normalizePackages(group.Policy.SuspendedPackages)
	input := normalizePackages(rawPkgs)
	var target []string

	switch mode {
	case "replace":
		target = input
	case "add":
		target = normalizePackages(append(cloneList(current), input...))
	case "remove":
		removeSet := make(map[string]bool, len(input))
		for _, p := range input {
			removeSet[p] = true
		}
		target = make([]string, 0, len(current))
		for _, p := range current {
			if !removeSet[p] {
				target = append(target, p)
			}
		}
	default:
		return Outcome{}, fmt.Errorf("invalid apps mode %q (use replace, add, or remove)", mode)
	}

	if slicesEqual(current, target) {
		return Outcome{Status: "unchanged", Message: "Suspended apps unchanged"}, nil
	}

	// Any additions tighten immediately; only removals wait behind delay.
	if isStringSuperset(target, current) || group.Policy.DelayMinutes == 0 {
		group.Policy.SuspendedPackages = target
		msg := fmt.Sprintf("Updated suspended apps (%d total)", len(target))
		return applyImmediate(state, group, actor, "suspended_apps_set", "suspended_apps", msg, nowMs), nil
	}

	// Apply any additions now before queueing the removals.
	tightenedNow := normalizePackages(append(cloneList(current), target...))
	var immediateEvents []model.AuditEvent
	if !slicesEqual(current, tightenedNow) {
		group.Policy.SuspendedPackages = tightenedNow
		group.Revision++
		state.Revision++
		immediateEvents = append(immediateEvents, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       actor,
			GroupId:     group.Id,
			Action:      "suspended_apps_set",
			Outcome:     "applied",
			Detail:      fmt.Sprintf("Suspended added app(s) immediately (%d total)", len(tightenedNow)),
		})
	}

	summary := "Suspend"
	action := model.PendingAction{Type: model.ActionLoosenSuspendedApps, UpdatedPackages: target}
	out := enqueueOrUpdate(state, group, actor, "suspended_apps_set", "suspended_apps", summary, action, nowMs)
	out.Events = append(immediateEvents, out.Events...)
	return out, nil
}

func newKillSwitchId() string {
	var b [8]byte
	_, _ = rand.Read(b[:])
	return "ks-" + hex.EncodeToString(b[:])
}

func RequestGroupKillSwitch(
	state *model.ServerState,
	group *model.Group,
	durationMin int,
	extend bool,
	blockAllInternet bool,
	allowEssential bool,
	suspendNonEssential bool,
	suspendScope model.SuspendMode,
	reason string,
	actor string,
	nowMs int64,
) (Outcome, error) {
	if durationMin < 1 || durationMin > model.MaxKillSwitchMinutes {
		return Outcome{}, fmt.Errorf("durationMinutes must be in 1..%d", model.MaxKillSwitchMinutes)
	}
	if !blockAllInternet && !suspendNonEssential {
		return Outcome{}, errors.New("kill switch must block internet or suspend apps")
	}
	parsedScope, err := ParseSuspendScope(suspendScope)
	if err != nil {
		return Outcome{}, err
	}
	if !suspendNonEssential && parsedScope != model.SuspendModeCustom {
		return Outcome{}, errors.New("suspendScope requires suspendNonEssential")
	}
	if !suspendNonEssential {
		parsedScope = model.SuspendModeCustom
	}
	if !blockAllInternet {
		allowEssential = true
	}
	trimmedReason := strings.TrimSpace(reason)
	if trimmedReason == "" {
		trimmedReason = "Remote Kill Switch"
	}
	maxExpires := nowMs + int64(model.MaxKillSwitchMinutes)*60_000
	targetExpires := nowMs + int64(durationMin)*60_000
	cur := group.Policy.RemoteKillSwitch

	if cur.ExpiresAtMs > nowMs {
		nextExpires := cur.ExpiresAtMs
		if extend {
			ext := cur.ExpiresAtMs + int64(durationMin)*60_000
			if ext > maxExpires {
				ext = maxExpires
			}
			if ext > nextExpires {
				nextExpires = ext
			}
		} else if targetExpires > nextExpires {
			nextExpires = targetExpires
		}
		curBlocksEss := cur.BlockAllInternet && !cur.AllowEssentialApps
		reqBlocksEss := blockAllInternet && !allowEssential
		nextBlockNet := cur.BlockAllInternet || blockAllInternet
		nextAllowEss := !(curBlocksEss || reqBlocksEss)
		nextSuspend := cur.SuspendNonEssential || suspendNonEssential
		curScope := cur.SuspendScope
		if curScope == "" || !cur.SuspendNonEssential {
			curScope = model.SuspendModeCustom
		}
		nextScope := curScope
		if nextSuspend {
			nextScope = MaxSuspendMode(curScope, parsedScope)
		}
		if nextExpires == cur.ExpiresAtMs &&
			nextBlockNet == cur.BlockAllInternet &&
			nextAllowEss == cur.AllowEssentialApps &&
			nextSuspend == cur.SuspendNonEssential &&
			nextScope == curScope {
			return Outcome{Status: "unchanged", Message: "Kill switch already active with equal or stricter settings"}, nil
		}
		cur.ExpiresAtMs = nextExpires
		cur.BlockAllInternet = nextBlockNet
		cur.AllowEssentialApps = nextAllowEss
		cur.SuspendNonEssential = nextSuspend
		cur.SuspendScope = nextScope
		if trimmedReason != "" {
			cur.Reason = trimmedReason
		}
		group.Policy.RemoteKillSwitch = cur
		msg := fmt.Sprintf("Extended kill switch (%dm)", durationMin)
		if extend {
			msg = fmt.Sprintf("Extended kill switch (+%dm)", durationMin)
		}
		return applyImmediate(state, group, actor, "kill_switch_extend", "", msg, nowMs), nil
	}

	group.Policy.RemoteKillSwitch = model.RemoteKillSwitch{
		Id:                  newKillSwitchId(),
		IssuedAtMs:          nowMs,
		ExpiresAtMs:         targetExpires,
		BlockAllInternet:    blockAllInternet,
		AllowEssentialApps:  allowEssential,
		SuspendNonEssential: suspendNonEssential,
		SuspendScope:        parsedScope,
		Reason:              trimmedReason,
	}
	msg := fmt.Sprintf("Engaged kill switch (%dm)", durationMin)
	return applyImmediate(state, group, actor, "kill_switch_engage", "", msg, nowMs), nil
}

func RequestLanChange(state *model.ServerState, group *model.Group, allowLan bool, actor string, nowMs int64) Outcome {
	if group.Policy.AllowLan == allowLan {
		return Outcome{Status: "unchanged", Message: "LAN setting unchanged"}
	}
	if !allowLan || group.Policy.DelayMinutes == 0 {
		group.Policy.AllowLan = allowLan
		msg := "Disabled LAN access during internet locks"
		if allowLan {
			msg = "Allowed local network (LAN) during internet locks"
		}
		return applyImmediate(state, group, actor, "lan_set", "lan", msg, nowMs)
	}

	val := true
	action := model.PendingAction{Type: model.ActionLoosenLan, AllowLan: &val}
	return enqueueOrUpdate(state, group, actor, "lan_set", "lan", "LAN → On", action, nowMs)
}

func RequestDeviceGroupMove(state *model.ServerState, dev *model.Device, targetGroupId, actor string, nowMs int64) (Outcome, error) {
	target, ok := state.Groups[targetGroupId]
	if !ok {
		return Outcome{}, fmt.Errorf("target group %q not found", targetGroupId)
	}
	current, ok := state.Groups[dev.GroupId]
	if !ok {
		current = state.Groups[model.DefaultGroupId]
	}

	dedupKey := "device_group:" + dev.Id
	if dev.GroupId == targetGroupId {
		if cancelled := cancelByDedupKey(current, dedupKey, nowMs); cancelled != nil {
			current.Revision++
			state.Revision++
			return Outcome{
				Status:  "cancelled",
				Message: "Cancelled pending move out of " + targetGroupId,
				Events: []model.AuditEvent{{
					TimestampMs: nowMs,
					Actor:       actor,
					GroupId:     current.Id,
					Action:      "device_assign",
					Outcome:     "cancelled",
					Detail:      cancelled.Summary,
				}},
			}, nil
		}
		return Outcome{Status: "unchanged", Message: "Device already in group " + targetGroupId}, nil
	}

	devIdCopy := dev.Id
	targetCopy := targetGroupId
	action := model.PendingAction{
		Type:          model.ActionLoosenDeviceGroup,
		DeviceId:      &devIdCopy,
		TargetGroupId: &targetCopy,
	}
	if IsGroupPolicyStricterOrEqual(target.Policy, current.Policy) ||
		(current.Policy.DelayMinutes == 0 && !hasActiveLockIn(current, action, nowMs)) {
		dev.GroupId = targetGroupId
		msg := fmt.Sprintf("Moved device %s to %s", dev.Name, targetGroupId)
		var events []model.AuditEvent
		if cancelled := cancelByDedupKey(current, dedupKey, nowMs); cancelled != nil {
			current.Revision++
			events = append(events, model.AuditEvent{
				TimestampMs: nowMs,
				Actor:       actor,
				GroupId:     current.Id,
				Action:      "device_assign",
				Outcome:     "cancelled",
				Detail:      "Superseded pending change: " + cancelled.Summary,
			})
		}
		state.Revision++
		events = append(events, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       actor,
			GroupId:     targetGroupId,
			Action:      "device_assign",
			Outcome:     "applied",
			Detail:      msg,
		})
		return Outcome{Status: "applied", Message: msg, Events: events}, nil
	}

	summary := fmt.Sprintf("Move %s → %s", dev.Name, targetGroupId)
	return enqueueOrUpdate(state, current, actor, "device_assign", dedupKey, summary, action, nowMs), nil
}

func cloneList(src []string) []string {
	dst := make([]string, len(src))
	copy(dst, src)
	return dst
}
