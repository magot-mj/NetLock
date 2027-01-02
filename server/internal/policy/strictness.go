package policy

import (
	"fmt"
	"netlock/server/internal/model"
	"sort"
	"strings"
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

func cloneList(src []string) []string {
	dst := make([]string, len(src))
	copy(dst, src)
	return dst
}
