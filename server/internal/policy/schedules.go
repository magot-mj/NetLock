package policy

import (
	"errors"
	"fmt"
	"netlock/server/internal/model"
	"strings"
)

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
