package model

const (
	CurrentSchemaVersion = 2
	DefaultGroupId       = "default"
)

type Group struct {
	Id           string          `json:"id"`
	Name         string          `json:"name"`
	Timezone     string          `json:"timezone"`
	Revision     int64           `json:"revision"`
	Policy       GroupPolicy     `json:"policy"`
	PendingQueue []PendingChange `json:"pendingQueue"`
}

type InstalledApp struct {
	PackageName string `json:"packageName"`
	Label       string `json:"label"`
}

type Device struct {
	Id                 string         `json:"id"`
	Name               string         `json:"name"`
	GroupId            string         `json:"groupId"`
	AppVersion         string         `json:"appVersion"`
	LastSeenMs         int64          `json:"lastSeenMs"`
	LastPulledRevision int64          `json:"lastPulledRevision"`
	InstalledApps      []InstalledApp `json:"installedApps,omitempty"`
}

type ServerState struct {
	SchemaVersion int                `json:"schemaVersion"`
	Revision      int64              `json:"revision"`
	Groups        map[string]*Group  `json:"groups"`
	Devices       map[string]*Device `json:"devices"`
}

type ServerConfig struct {
	AdminToken        string   `json:"adminToken"`
	AdminPasswordHash string   `json:"adminPasswordHash,omitempty"`
	DefaultGroup      string   `json:"defaultGroup"`
	DefaultTimezone   string   `json:"defaultTimezone"`
	TrustedAdminNodes []string `json:"trustedAdminNodes"`
}

type AuditEvent struct {
	TimestampMs int64  `json:"timestampMs"`
	Actor       string `json:"actor"`
	GroupId     string `json:"groupId,omitempty"`
	Action      string `json:"action"`
	Outcome     string `json:"outcome"`
	Detail      string `json:"detail,omitempty"`
}

func NewGroup(id, name, timezone string, basePolicy GroupPolicy) *Group {
	return &Group{
		Id:           id,
		Name:         name,
		Timezone:     timezone,
		Revision:     0,
		Policy:       basePolicy.Clone(),
		PendingQueue: []PendingChange{},
	}
}

func NewServerState(defaultTimezone string) *ServerState {
	defaultGroup := NewGroup(
		DefaultGroupId,
		"Default",
		defaultTimezone,
		DefaultPolicy(),
	)
	return &ServerState{
		SchemaVersion: CurrentSchemaVersion,
		Revision:      0,
		Groups: map[string]*Group{
			DefaultGroupId: defaultGroup,
		},
		Devices: map[string]*Device{},
	}
}
