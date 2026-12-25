package model

const (
	DefaultDelayMinutes       = 60
	MinDelayMinutes           = 0
	MaxDelayMinutes           = 1440
	DefaultScheduleExpiryDays = 30
	MaxScheduleExpiryDays     = 90

	DayMs                   int64 = 24 * 60 * 60 * 1000
	DefaultScheduleExpiryMs int64 = DefaultScheduleExpiryDays * DayMs
	MaxScheduleExpiryMs     int64 = MaxScheduleExpiryDays * DayMs
)

type DnsMode string

const (
	DnsSystemDefault DnsMode = "SYSTEM_DEFAULT"
	DnsOff           DnsMode = "OFF"
	DnsLockedHost    DnsMode = "LOCKED_HOST"
)

type PendingStatus string

const (
	PendingStatusActive PendingStatus = "ACTIVE"
	PendingStatusQueued PendingStatus = "QUEUED"
)

type PendingActionType string

const (
	ActionDecreaseDelay     PendingActionType = "decrease_delay"
	ActionDeleteSchedule    PendingActionType = "delete_schedule"
	ActionDisableSchedule   PendingActionType = "disable_schedule"
	ActionLoosenSchedule    PendingActionType = "loosen_schedule"
	ActionLoosenHardening   PendingActionType = "loosen_hardening"
	ActionLoosenDns         PendingActionType = "loosen_dns"
	ActionLoosenAllowedApps PendingActionType = "loosen_allowed_apps"
	ActionLoosenLan         PendingActionType = "loosen_lan"
	ActionLoosenDeviceGroup PendingActionType = "loosen_device_group"
)

type Schedule struct {
	Id                  string   `json:"id"`
	Name                string   `json:"name"`
	Enabled             bool     `json:"enabled"`
	DaysOfWeek          []int    `json:"daysOfWeek"`
	StartMin            int      `json:"startMin"`
	EndMin              int      `json:"endMin"`
	BlockAllInternet    bool     `json:"blockAllInternet"`
	AllowEssentialApps  bool     `json:"allowEssentialApps"`
	SuspendNonEssential bool     `json:"suspendNonEssential"`
	BlockedPackages     []string `json:"blockedPackages"`
	ExpiresAtMs         int64    `json:"expiresAtMs"`
	UpdatedAtMs         int64    `json:"updatedAtMs"`
}

type Hardening struct {
	LockVpn           bool `json:"lockVpn"`
	LockPrivateDns    bool `json:"lockPrivateDns"`
	LockDateTime      bool `json:"lockDateTime"`
	BlockSafeBoot     bool `json:"blockSafeBoot"`
	BlockAddUser      bool `json:"blockAddUser"`
	BlockDebugging    bool `json:"blockDebugging"`
	BlockFactoryReset bool `json:"blockFactoryReset"`
}

type DnsConfig struct {
	Mode     DnsMode `json:"mode"`
	Hostname string  `json:"hostname"`
}

type GroupPolicy struct {
	DelayMinutes    int                 `json:"delayMinutes"`
	Schedules       map[string]Schedule `json:"schedules"`
	Hardening       Hardening           `json:"hardening"`
	Dns             DnsConfig           `json:"dns"`
	AllowedPackages []string            `json:"allowedPackages"`
	AllowLan        bool                `json:"allowLan"`
}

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
		DelayMinutes:    DefaultDelayMinutes,
		Schedules:       map[string]Schedule{},
		Hardening:       DefaultHardening(),
		Dns:             DefaultDnsConfig(),
		AllowedPackages: []string{},
		AllowLan:        false,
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
	out.AllowedPackages = cloneStrings(p.AllowedPackages)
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
