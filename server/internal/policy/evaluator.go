package policy

import (
	"netlock/server/internal/model"
	"sort"
	"time"
)

// LoadGroupLocation parses an IANA timezone (e.g. "America/Vancouver"),
// falling back to time.Local if empty or invalid.
func LoadGroupLocation(tz string) *time.Location {
	if tz == "" {
		return time.Local
	}
	loc, err := time.LoadLocation(tz)
	if err != nil {
		return time.Local
	}
	return loc
}

// Is24x7 reports whether s is a continuous all-week schedule (StartMin == EndMin on all 7 days).
// Continuous 24/7 schedules fall back to normal delayMinutes so they remain editable.
func Is24x7(s model.Schedule) bool {
	if s.StartMin != s.EndMin {
		return false
	}
	for day := 1; day <= 7; day++ {
		if !containsDay(s.DaysOfWeek, day) {
			return false
		}
	}
	return true
}

// ActiveWindowEnd reports whether schedule s is currently active at now and, if bounded,
// when the active window ends. Continuous 24/7 schedules return (zero, true).
func ActiveWindowEnd(s model.Schedule, now time.Time) (time.Time, bool) {
	if !s.Enabled || len(s.DaysOfWeek) == 0 {
		return time.Time{}, false
	}
	if s.ExpiresAtMs > 0 && now.UnixMilli() >= s.ExpiresAtMs {
		return time.Time{}, false
	}

	var end time.Time
	var active bool
	switch {
	case s.StartMin == s.EndMin:
		end, active = active24HourEnd(s, now)
	case s.StartMin < s.EndMin:
		end, active = activeSameDayEnd(s, now)
	default:
		end, active = activeOvernightEnd(s, now)
	}
	if active && !end.IsZero() && s.ExpiresAtMs > 0 && s.ExpiresAtMs < end.UnixMilli() {
		end = time.UnixMilli(s.ExpiresAtMs).In(now.Location())
	}
	return end, active
}

func active24HourEnd(s model.Schedule, now time.Time) (time.Time, bool) {
	today := isoWeekday(now.Weekday())
	if !containsDay(s.DaysOfWeek, today) {
		return time.Time{}, false
	}
	if Is24x7(s) {
		return time.Time{}, true
	}

	// Walk forward to the first non-blocked day's 00:00.
	for offset := 1; offset <= 7; offset++ {
		nextDay := ((today - 1 + offset) % 7) + 1
		if !containsDay(s.DaysOfWeek, nextDay) {
			return atLocalMinute(now, offset, 0), true
		}
	}
	return time.Time{}, true
}

func activeSameDayEnd(s model.Schedule, now time.Time) (time.Time, bool) {
	today := isoWeekday(now.Weekday())
	if !containsDay(s.DaysOfWeek, today) {
		return time.Time{}, false
	}

	minute := now.Hour()*60 + now.Minute()
	if minute < s.StartMin || minute >= s.EndMin {
		return time.Time{}, false
	}
	return atLocalMinute(now, 0, s.EndMin), true
}

func activeOvernightEnd(s model.Schedule, now time.Time) (time.Time, bool) {
	today := isoWeekday(now.Weekday())
	yesterday := ((today + 5) % 7) + 1 // (today - 1) wrapped into 1..7
	minute := now.Hour()*60 + now.Minute()

	// Evening half (e.g. 22:00..23:59) ends tomorrow at EndMin.
	if minute >= s.StartMin && containsDay(s.DaysOfWeek, today) {
		return atLocalMinute(now, 1, s.EndMin), true
	}
	// Post-midnight half (e.g. 00:00..05:59) started yesterday and ends today.
	if minute < s.EndMin && containsDay(s.DaysOfWeek, yesterday) {
		return atLocalMinute(now, 0, s.EndMin), true
	}
	return time.Time{}, false
}

// EffectiveAtMs computes when a FIFO head item matures:
// max(nowMs + delayMinutes, activeWindowEndMs) for active-schedule lock-in.
func EffectiveAtMs(group *model.Group, item *model.PendingChange, nowMs int64) int64 {
	effective := nowMs + int64(group.Policy.DelayMinutes)*60*1000
	loc := LoadGroupLocation(group.Timezone)
	now := time.UnixMilli(nowMs).In(loc)

	lockInEnd := activeLockInEndMs(group, item.Action, now)
	if lockInEnd > effective {
		return lockInEnd
	}
	return effective
}

func activeLockInEndMs(group *model.Group, action model.PendingAction, now time.Time) int64 {
	switch action.Type {
	case model.ActionDisableSchedule, model.ActionDeleteSchedule, model.ActionLoosenSchedule:
		schedId := targetScheduleId(action)
		sched, ok := group.Policy.Schedules[schedId]
		if !ok || Is24x7(sched) {
			return 0
		}
		end, active := ActiveWindowEnd(sched, now)
		if !active {
			return 0
		}
		return end.UnixMilli()

	case model.ActionLoosenDeviceGroup:
		var maxEnd int64
		for _, sched := range group.Policy.Schedules {
			if Is24x7(sched) {
				continue
			}
			end, active := ActiveWindowEnd(sched, now)
			if active && end.UnixMilli() > maxEnd {
				maxEnd = end.UnixMilli()
			}
		}
		if group.Policy.RemoteKillSwitch.ExpiresAtMs > now.UnixMilli() && group.Policy.RemoteKillSwitch.ExpiresAtMs > maxEnd {
			maxEnd = group.Policy.RemoteKillSwitch.ExpiresAtMs
		}
		return maxEnd

	default:
		return 0
	}
}

func isLockInDominated(group *model.Group, action model.PendingAction, nowMs int64) (int64, bool) {
	normalEff := nowMs + int64(group.Policy.DelayMinutes)*60*1000
	loc := LoadGroupLocation(group.Timezone)
	now := time.UnixMilli(nowMs).In(loc)
	lockInEnd := activeLockInEndMs(group, action, now)
	return lockInEnd, lockInEnd > normalEff
}

func hasActiveLockIn(group *model.Group, action model.PendingAction, nowMs int64) bool {
	loc := LoadGroupLocation(group.Timezone)
	now := time.UnixMilli(nowMs).In(loc)
	return activeLockInEndMs(group, action, now) > nowMs
}

func targetScheduleId(action model.PendingAction) string {
	if action.ScheduleId != nil {
		return *action.ScheduleId
	}
	if action.UpdatedSchedule != nil {
		return action.UpdatedSchedule.Id
	}
	return ""
}

// SyncQueueHead enforces strict FIFO for normal delay-gated items while keeping
// lock-in-dominated active schedule items independent (LOCKED_IN) so they never block FIFO.
func SyncQueueHead(group *model.Group, nowMs int64) bool {
	if len(group.PendingQueue) == 0 {
		return false
	}
	changed := false
	haveActiveFIFO := false

	for i := 0; i < len(group.PendingQueue); i++ {
		item := &group.PendingQueue[i]
		if item.Status == model.PendingStatusLockedIn && item.StartedAtMs != nil && item.EffectiveAtMs != nil {
			continue
		}

		if !haveActiveFIFO {
			if item.Status == model.PendingStatusActive && item.StartedAtMs != nil && item.EffectiveAtMs != nil {
				haveActiveFIFO = true
				continue
			}
			if lockInEnd, dominated := isLockInDominated(group, item.Action, nowMs); dominated {
				start := nowMs
				eff := lockInEnd
				item.StartedAtMs = &start
				item.EffectiveAtMs = &eff
				item.Status = model.PendingStatusLockedIn
				changed = true
				continue
			}
			start := nowMs
			eff := EffectiveAtMs(group, item, nowMs)
			item.StartedAtMs = &start
			item.EffectiveAtMs = &eff
			item.Status = model.PendingStatusActive
			changed = true
			haveActiveFIFO = true
			continue
		}

		if item.StartedAtMs == nil && item.EffectiveAtMs == nil && item.Status == model.PendingStatusQueued {
			continue
		}
		item.StartedAtMs = nil
		item.EffectiveAtMs = nil
		item.Status = model.PendingStatusQueued
		changed = true
	}

	return changed
}

func expireSchedules(state *model.ServerState, group *model.Group, nowMs int64) []model.AuditEvent {
	ids := make([]string, 0, len(group.Policy.Schedules))
	for id := range group.Policy.Schedules {
		ids = append(ids, id)
	}
	sort.Strings(ids)

	var events []model.AuditEvent
	for _, id := range ids {
		sched := group.Policy.Schedules[id]
		if !sched.Enabled || sched.ExpiresAtMs <= 0 || nowMs < sched.ExpiresAtMs {
			continue
		}
		sched.Enabled = false
		sched.UpdatedAtMs = nowMs
		group.Policy.Schedules[id] = sched
		group.Revision++
		state.Revision++
		events = append(events, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       "system:expiry",
			GroupId:     group.Id,
			Action:      "schedule_expire",
			Outcome:     "applied",
			Detail:      "Expired schedule " + sched.Name,
		})
	}
	return events
}

func expireRemoteKillSwitch(state *model.ServerState, group *model.Group, nowMs int64) []model.AuditEvent {
	ks := group.Policy.RemoteKillSwitch
	if ks.ExpiresAtMs <= 0 || nowMs < ks.ExpiresAtMs {
		return nil
	}
	group.Policy.RemoteKillSwitch = model.RemoteKillSwitch{SuspendScope: model.SuspendModeCustom}
	group.Revision++
	state.Revision++
	return []model.AuditEvent{{
		TimestampMs: nowMs,
		Actor:       "system:expiry",
		GroupId:     group.Id,
		Action:      "kill_switch_expire",
		Outcome:     "applied",
		Detail:      "Expired remote kill switch " + ks.Id,
	}}
}

// MatureGroup expires elapsed schedules and remote kill switches, applies matured ACTIVE or LOCKED_IN items,
// and starts the next FIFO item's countdown.
func MatureGroup(state *model.ServerState, group *model.Group, nowMs int64) []model.AuditEvent {
	events := expireSchedules(state, group, nowMs)
	events = append(events, expireRemoteKillSwitch(state, group, nowMs)...)

	for {
		SyncQueueHead(group, nowMs)
		idx := -1
		for i := range group.PendingQueue {
			item := group.PendingQueue[i]
			if (item.Status == model.PendingStatusActive || item.Status == model.PendingStatusLockedIn) &&
				item.EffectiveAtMs != nil && nowMs >= *item.EffectiveAtMs {
				idx = i
				break
			}
		}
		if idx == -1 {
			break
		}

		matured := group.PendingQueue[idx]
		applyAction(state, group, matured.Action, nowMs)
		group.Revision++
		state.Revision++
		events = append(events, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       "system:maturation",
			GroupId:     group.Id,
			Action:      string(matured.Action.Type),
			Outcome:     "applied",
			Detail:      matured.Summary,
		})

		group.PendingQueue = append(group.PendingQueue[:idx], group.PendingQueue[idx+1:]...)
	}

	return events
}

// CancelPending removes a pending item by Id and starts the next FIFO head if index 0 was removed.
func CancelPending(group *model.Group, pendingId string, nowMs int64) (*model.PendingChange, bool) {
	for i := range group.PendingQueue {
		if group.PendingQueue[i].Id != pendingId {
			continue
		}
		removed := group.PendingQueue[i]
		group.PendingQueue = append(group.PendingQueue[:i], group.PendingQueue[i+1:]...)
		SyncQueueHead(group, nowMs)
		return &removed, true
	}
	return nil, false
}

func applyAction(state *model.ServerState, group *model.Group, action model.PendingAction, nowMs int64) {
	switch action.Type {
	case model.ActionDecreaseDelay:
		if action.NewDelayMinutes == nil {
			return
		}
		group.Policy.DelayMinutes = *action.NewDelayMinutes

	case model.ActionDeleteSchedule:
		if action.ScheduleId == nil {
			return
		}
		delete(group.Policy.Schedules, *action.ScheduleId)

	case model.ActionDisableSchedule:
		if action.ScheduleId == nil {
			return
		}
		sched, ok := group.Policy.Schedules[*action.ScheduleId]
		if !ok {
			return
		}
		sched.Enabled = false
		sched.UpdatedAtMs = nowMs
		group.Policy.Schedules[*action.ScheduleId] = sched

	case model.ActionLoosenSchedule:
		if action.UpdatedSchedule == nil {
			return
		}
		sched := action.UpdatedSchedule.Clone()
		sched.UpdatedAtMs = nowMs
		group.Policy.Schedules[sched.Id] = sched

	case model.ActionLoosenHardening:
		if action.UpdatedHardening == nil {
			return
		}
		group.Policy.Hardening = *action.UpdatedHardening

	case model.ActionLoosenDns:
		if action.UpdatedDns == nil {
			return
		}
		group.Policy.Dns = *action.UpdatedDns

	case model.ActionLoosenRestrictedApps:
		pkgs := make([]string, len(action.UpdatedPackages))
		copy(pkgs, action.UpdatedPackages)
		group.Policy.RestrictedPackages = pkgs

	case model.ActionLoosenSuspendedApps:
		pkgs := make([]string, len(action.UpdatedPackages))
		copy(pkgs, action.UpdatedPackages)
		group.Policy.SuspendedPackages = pkgs

	case model.ActionLoosenLan:
		if action.AllowLan == nil {
			return
		}
		group.Policy.AllowLan = *action.AllowLan

	case model.ActionLoosenDeviceGroup:
		if action.DeviceId == nil || action.TargetGroupId == nil {
			return
		}
		dev, ok := state.Devices[*action.DeviceId]
		if !ok {
			return
		}
		if _, targetExists := state.Groups[*action.TargetGroupId]; !targetExists {
			return
		}
		dev.GroupId = *action.TargetGroupId
	}
}

func isoWeekday(wd time.Weekday) int {
	if wd == time.Sunday {
		return 7
	}
	return int(wd)
}

func containsDay(days []int, target int) bool {
	for _, d := range days {
		if d == target {
			return true
		}
	}
	return false
}

func atLocalMinute(base time.Time, dayOffset int, minuteOfDay int) time.Time {
	y, m, d := base.Date()
	return time.Date(y, m, d+dayOffset, minuteOfDay/60, minuteOfDay%60, 0, 0, base.Location())
}
