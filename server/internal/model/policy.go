package model

const (
	DefaultDelayMinutes = 15
	MinDelayMinutes     = 0
)

type PendingActionType string

const (
	ActionDecreaseDelay        PendingActionType = "decrease_delay"
	ActionDeleteSchedule       PendingActionType = "delete_schedule"
	ActionDisableSchedule      PendingActionType = "disable_schedule"
	ActionLoosenSchedule       PendingActionType = "loosen_schedule"
	ActionLoosenHardening      PendingActionType = "loosen_hardening"
	ActionLoosenDns            PendingActionType = "loosen_dns"
	ActionLoosenRestrictedApps PendingActionType = "loosen_restricted_apps"
	ActionLoosenSuspendedApps  PendingActionType = "loosen_suspended_apps"
	ActionLoosenLan            PendingActionType = "loosen_lan"
	ActionLoosenDeviceGroup    PendingActionType = "loosen_device_group"
)

type PendingAction struct {
	Type             PendingActionType `json:"type"`
	NewDelayMinutes  *int              `json:"newDelayMinutes,omitempty"`
	ScheduleId       *string           `json:"scheduleId,omitempty"`
	UpdatedSchedule  *Schedule         `json:"updatedSchedule,omitempty"`
	UpdatedHardening *Hardening        `json:"updatedHardening,omitempty"`
	UpdatedDns       *DnsConfig        `json:"updatedDns,omitempty"`
	UpdatedPackages  []string          `json:"updatedPackages,omitempty"`
	AllowLan         *bool             `json:"allowLan,omitempty"`
	DeviceId         *string           `json:"deviceId,omitempty"`
	TargetGroupId    *string           `json:"targetGroupId,omitempty"`
}

type PendingChange struct {
	Id            string        `json:"id"`
	Summary       string        `json:"summary"`
	DedupKey      string        `json:"dedupKey"`
	Status        PendingStatus `json:"status"`
	CreatedAtMs   int64         `json:"createdAtMs"`
	StartedAtMs   *int64        `json:"startedAtMs"`
	EffectiveAtMs *int64        `json:"effectiveAtMs"`
	Action        PendingAction `json:"action"`
}

func DefaultHardening() Hardening {
	return Hardening{
		LockVpn:           false,
		LockPrivateDns:    true,
		LockDateTime:      true,
		BlockSafeBoot:     true,
		BlockAddUser:      true,
		BlockDebugging:    false,
		BlockFactoryReset: false,
	}
}

func DefaultDnsConfig() DnsConfig {
	return DnsConfig{
		Mode:     DnsSystemDefault,
		Hostname: "",
	}
}

func DefaultPolicy() GroupPolicy {
	return GroupPolicy{
		DelayMinutes:       DefaultDelayMinutes,
		Schedules:          map[string]Schedule{},
		Hardening:          DefaultHardening(),
		Dns:                DefaultDnsConfig(),
		RestrictedPackages: []string{},
		SuspendedPackages:  []string{},
		RemoteKillSwitch:   RemoteKillSwitch{SuspendScope: SuspendModeCustom},
		AllowLan:           false,
	}
}

func (s Schedule) Clone() Schedule {
	out := s
	out.DaysOfWeek = cloneInts(s.DaysOfWeek)
	out.BlockedPackages = cloneStrings(s.BlockedPackages)
	return out
}

func (p GroupPolicy) Clone() GroupPolicy {
	out := p
	out.Schedules = make(map[string]Schedule, len(p.Schedules))
	for id, sched := range p.Schedules {
		out.Schedules[id] = sched.Clone()
	}
	out.RestrictedPackages = cloneStrings(p.RestrictedPackages)
	out.SuspendedPackages = cloneStrings(p.SuspendedPackages)
	return out
}

func cloneStrings(src []string) []string {
	dst := make([]string, len(src))
	copy(dst, src)
	return dst
}

func cloneInts(src []int) []int {
	dst := make([]int, len(src))
	copy(dst, src)
	return dst
}
