package model

type ErrorResponse struct {
	Error string `json:"error"`
}

type DevicePolicyResponse struct {
	ServerTimeMs  int64           `json:"serverTimeMs"`
	DeviceId      string          `json:"deviceId"`
	GroupId       string          `json:"groupId"`
	GroupName     string          `json:"groupName"`
	Timezone      string          `json:"timezone"`
	GroupRevision int64           `json:"groupRevision"`
	Policy        GroupPolicy     `json:"policy"`
	PendingQueue  []PendingChange `json:"pendingQueue"`
}

type DeviceHeartbeatRequest struct {
	DeviceId           string         `json:"deviceId"`
	DeviceName         string         `json:"deviceName"`
	AppVersion         string         `json:"appVersion"`
	LastPulledRevision *int64         `json:"lastPulledRevision"`
	InstalledApps      []InstalledApp `json:"installedApps,omitempty"`
}

type AdminStatusResponse struct {
	ServerTimeMs          int64              `json:"serverTimeMs"`
	Revision              int64              `json:"revision"`
	Groups                map[string]*Group  `json:"groups"`
	Devices               map[string]*Device `json:"devices"`
	ActiveKillSwitchModes map[string]string  `json:"activeKillSwitchModes,omitempty"`
}

type MutationResult struct {
	Outcome       string         `json:"outcome"`
	Message       string         `json:"message"`
	GroupRevision int64          `json:"groupRevision"`
	Pending       *PendingChange `json:"pending,omitempty"`
}

type CreateGroupRequest struct {
	Id        string `json:"id"`
	Name      string `json:"name"`
	Timezone  string `json:"timezone,omitempty"`
	CloneFrom string `json:"cloneFrom,omitempty"`
}

type SetDelayRequest struct {
	DelayMinutes int `json:"delayMinutes"`
}

type SetAppsRequest struct {
	Mode     string   `json:"mode"`
	Packages []string `json:"packages"`
}

type SetLanRequest struct {
	AllowLan bool `json:"allowLan"`
}

type DeviceSyncEvent struct {
	GroupId  string `json:"groupId"`
	Revision int64  `json:"revision"`
}

type AdminSyncEvent struct {
	Revision int64 `json:"revision"`
}

type SetKillSwitchRequest struct {
	DurationMinutes     int         `json:"durationMinutes"`
	Extend              bool        `json:"extend,omitempty"`
	BlockAllInternet    *bool       `json:"blockAllInternet,omitempty"`
	AllowEssentialApps  *bool       `json:"allowEssentialApps,omitempty"`
	SuspendNonEssential bool        `json:"suspendNonEssential,omitempty"`
	SuspendScope        SuspendMode `json:"suspendScope,omitempty"`
	Reason              string      `json:"reason,omitempty"`
}

type AssignDeviceGroupRequest struct {
	GroupId string `json:"groupId"`
}

type AuditResponse struct {
	Events []AuditEvent `json:"events"`
}

type AdminSessionResponse struct {
	Authenticated      bool   `json:"authenticated"`
	Tier               string `json:"tier"`
	Actor              string `json:"actor,omitempty"`
	PasswordConfigured bool   `json:"passwordConfigured"`
}

type AdminLoginRequest struct {
	Password string `json:"password"`
}
