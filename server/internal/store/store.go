package store

import "netlock/server/internal/model"

type Store interface {
	LoadConfig(defaultTimezone string) (model.ServerConfig, error)
	SaveConfig(cfg model.ServerConfig) error
	LoadState(defaultTimezone string) (*model.ServerState, error)
	SaveState(state *model.ServerState) error
	AppendAudit(events []model.AuditEvent) error
	ReadAuditTail(groupId string, limit int) ([]model.AuditEvent, error)
}
