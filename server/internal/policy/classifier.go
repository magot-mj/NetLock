package policy

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"netlock/server/internal/model"
	"strings"
	"time"
)

type Outcome struct {
	Status  string               // "applied", "queued", "cancelled", "unchanged"
	Message string               // Human-readable summary
	Pending *model.PendingChange // Non-nil when Status == "queued"
	Events  []model.AuditEvent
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

type packageListSpec struct {
	field       *[]string
	noun        string
	labelTitle  string
	actionVerb  string
	dedupKey    string
	summary     string
	pendingType model.PendingActionType
	tightenVerb string
}

func requestPackageListChange(
	state *model.ServerState,
	group *model.Group,
	spec packageListSpec,
	mode string,
	rawPkgs []string,
	actor string,
	nowMs int64,
) (Outcome, error) {
	current := normalizePackages(*spec.field)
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
		return Outcome{Status: "unchanged", Message: spec.labelTitle + " apps unchanged"}, nil
	}

	// Any additions tighten immediately; only removals wait behind delay.
	if isStringSuperset(target, current) || group.Policy.DelayMinutes == 0 {
		*spec.field = target
		msg := fmt.Sprintf("Updated %s apps (%d total)", spec.noun, len(target))
		return applyImmediate(state, group, actor, spec.actionVerb, spec.dedupKey, msg, nowMs), nil
	}

	// Apply any additions now before queueing the removals.
	tightenedNow := normalizePackages(append(cloneList(current), target...))
	var immediateEvents []model.AuditEvent
	if !slicesEqual(current, tightenedNow) {
		*spec.field = tightenedNow
		group.Revision++
		state.Revision++
		immediateEvents = append(immediateEvents, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       actor,
			GroupId:     group.Id,
			Action:      spec.actionVerb,
			Outcome:     "applied",
			Detail:      fmt.Sprintf("%s added app(s) immediately (%d total)", spec.tightenVerb, len(tightenedNow)),
		})
	}

	action := model.PendingAction{Type: spec.pendingType, UpdatedPackages: target}
	out := enqueueOrUpdate(state, group, actor, spec.actionVerb, spec.dedupKey, spec.summary, action, nowMs)
	out.Events = append(immediateEvents, out.Events...)
	return out, nil
}

func RequestRestrictedAppsChange(state *model.ServerState, group *model.Group, mode string, rawPkgs []string, actor string, nowMs int64) (Outcome, error) {
	return requestPackageListChange(state, group, packageListSpec{
		field:       &group.Policy.RestrictedPackages,
		noun:        "restricted",
		labelTitle:  "Restricted",
		actionVerb:  "restricted_apps_set",
		dedupKey:    "restricted_apps",
		summary:     "Restrict",
		pendingType: model.ActionLoosenRestrictedApps,
		tightenVerb: "Restricted",
	}, mode, rawPkgs, actor, nowMs)
}

func RequestSuspendedAppsChange(state *model.ServerState, group *model.Group, mode string, rawPkgs []string, actor string, nowMs int64) (Outcome, error) {
	return requestPackageListChange(state, group, packageListSpec{
		field:       &group.Policy.SuspendedPackages,
		noun:        "suspended",
		labelTitle:  "Suspended",
		actionVerb:  "suspended_apps_set",
		dedupKey:    "suspended_apps",
		summary:     "Suspend",
		pendingType: model.ActionLoosenSuspendedApps,
		tightenVerb: "Suspended",
	}, mode, rawPkgs, actor, nowMs)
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
