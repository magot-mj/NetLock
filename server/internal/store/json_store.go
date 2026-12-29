package store

import (
	"bufio"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"netlock/server/internal/model"
	"os"
	"path/filepath"
	"strings"
	"sync"
)

// Struct, Constructor & Config Persistence
type JSONStore struct {
	mu         sync.RWMutex
	dataDir    string
	configPath string
	statePath  string
	auditPath  string
}

func NewJSONStore(dataDir string) (*JSONStore, error) {
	if strings.TrimSpace(dataDir) == "" {
		return nil, errors.New("dataDir cannot be empty")
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create data dir: %w", err)
	}
	if err := os.Chmod(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("chmod data dir: %w", err)
	}
	return &JSONStore{
		dataDir:    dataDir,
		configPath: filepath.Join(dataDir, "config.json"),
		statePath:  filepath.Join(dataDir, "state.json"),
		auditPath:  filepath.Join(dataDir, "audit.jsonl"),
	}, nil
}

func (s *JSONStore) LoadConfig(defaultTimezone string) (model.ServerConfig, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	raw, err := os.ReadFile(s.configPath)
	if os.IsNotExist(err) {
		token, err := generateToken()
		if err != nil {
			return model.ServerConfig{}, err
		}
		cfg := model.ServerConfig{
			AdminToken:        token,
			DefaultGroup:      model.DefaultGroupId,
			DefaultTimezone:   defaultTimezone,
			TrustedAdminNodes: []string{},
		}
		if err := writeJSONAtomic(s.configPath, cfg); err != nil {
			return model.ServerConfig{}, err
		}
		return cfg, nil
	}
	if err != nil {
		return model.ServerConfig{}, fmt.Errorf("read config.json: %w", err)
	}

	var cfg model.ServerConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return model.ServerConfig{}, fmt.Errorf("parse config.json: %w", err)
	}

	dirty := false
	if strings.TrimSpace(cfg.AdminToken) == "" {
		token, err := generateToken()
		if err != nil {
			return model.ServerConfig{}, err
		}
		cfg.AdminToken = token
		dirty = true
	}
	if cfg.DefaultGroup == "" {
		cfg.DefaultGroup = model.DefaultGroupId
		dirty = true
	}
	if cfg.DefaultTimezone == "" {
		cfg.DefaultTimezone = defaultTimezone
		dirty = true
	}
	if cfg.TrustedAdminNodes == nil {
		cfg.TrustedAdminNodes = []string{}
		dirty = true
	}
	if dirty {
		if err := writeJSONAtomic(s.configPath, cfg); err != nil {
			return model.ServerConfig{}, err
		}
	}
	return cfg, nil
}

func (s *JSONStore) SaveConfig(cfg model.ServerConfig) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	if cfg.TrustedAdminNodes == nil {
		cfg.TrustedAdminNodes = []string{}
	}
	return writeJSONAtomic(s.configPath, cfg)
}

// State Load/Save & Non-Nil Normalization
func (s *JSONStore) LoadState(defaultTimezone string) (*model.ServerState, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	raw, err := os.ReadFile(s.statePath)
	if os.IsNotExist(err) {
		st := model.NewServerState(defaultTimezone)
		if err := writeJSONAtomic(s.statePath, st); err != nil {
			return nil, err
		}
		return st, nil
	}
	if err != nil {
		return nil, fmt.Errorf("read state.json: %w", err)
	}

	var st model.ServerState
	if err := json.Unmarshal(raw, &st); err != nil {
		return nil, fmt.Errorf("parse state.json: %w", err)
	}
	normalizeState(&st, defaultTimezone)
	return &st, nil
}

func (s *JSONStore) SaveState(state *model.ServerState) error {
	if state == nil {
		return errors.New("cannot save nil state")
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	return writeJSONAtomic(s.statePath, state)
}

func normalizeState(st *model.ServerState, defaultTimezone string) {
	if st.SchemaVersion == 0 {
		st.SchemaVersion = model.CurrentSchemaVersion
	}
	if st.Groups == nil {
		st.Groups = map[string]*model.Group{}
	}
	if st.Devices == nil {
		st.Devices = map[string]*model.Device{}
	}
	if _, ok := st.Groups[model.DefaultGroupId]; !ok {
		st.Groups[model.DefaultGroupId] = model.NewGroup(
			model.DefaultGroupId,
			"Default",
			defaultTimezone,
			model.DefaultPolicy(),
		)
	}
	for _, g := range st.Groups {
		if g.Policy.Schedules == nil {
			g.Policy.Schedules = map[string]model.Schedule{}
		}
		if g.Policy.AllowedPackages == nil {
			g.Policy.AllowedPackages = []string{}
		}
		if g.Policy.SuspendedPackages == nil {
			g.Policy.SuspendedPackages = []string{}
		}
		if g.PendingQueue == nil {
			g.PendingQueue = []model.PendingChange{}
		}
		for id, sched := range g.Policy.Schedules {
			if sched.DaysOfWeek == nil {
				sched.DaysOfWeek = []int{}
			}
			if sched.BlockedPackages == nil {
				sched.BlockedPackages = []string{}
			}
			g.Policy.Schedules[id] = sched
		}
	}
}

// Append-Only Audit Log & Atomic fsync Writer
func (s *JSONStore) AppendAudit(events []model.AuditEvent) error {
	if len(events) == 0 {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	f, err := os.OpenFile(s.auditPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600)
	if err != nil {
		return fmt.Errorf("open audit.jsonl: %w", err)
	}
	defer f.Close()

	for _, ev := range events {
		line, err := json.Marshal(ev)
		if err != nil {
			return fmt.Errorf("marshal audit event: %w", err)
		}
		if _, err := f.Write(append(line, '\n')); err != nil {
			return fmt.Errorf("write audit.jsonl: %w", err)
		}
	}
	return f.Sync()
}

func (s *JSONStore) ReadAuditTail(groupId string, limit int) ([]model.AuditEvent, error) {
	if limit <= 0 {
		limit = 50
	}
	s.mu.RLock()
	defer s.mu.RUnlock()

	f, err := os.Open(s.auditPath)
	if os.IsNotExist(err) {
		return []model.AuditEvent{}, nil
	}
	if err != nil {
		return nil, fmt.Errorf("open audit.jsonl: %w", err)
	}
	defer f.Close()

	var matched []model.AuditEvent
	scanner := bufio.NewScanner(f)
	scanner.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var ev model.AuditEvent
		if err := json.Unmarshal([]byte(line), &ev); err != nil {
			continue
		}
		if groupId != "" && ev.GroupId != groupId {
			continue
		}
		matched = append(matched, ev)
	}
	if err := scanner.Err(); err != nil {
		return nil, fmt.Errorf("scan audit.jsonl: %w", err)
	}
	if len(matched) > limit {
		matched = matched[len(matched)-limit:]
	}
	if matched == nil {
		return []model.AuditEvent{}, nil
	}
	return matched, nil
}

func writeJSONAtomic(path string, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return fmt.Errorf("marshal %s: %w", filepath.Base(path), err)
	}
	data = append(data, '\n')

	tmpPath := path + ".tmp"
	f, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return fmt.Errorf("create temp file: %w", err)
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		_ = os.Remove(tmpPath)
		return fmt.Errorf("write temp file: %w", err)
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		_ = os.Remove(tmpPath)
		return fmt.Errorf("fsync temp file: %w", err)
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return fmt.Errorf("close temp file: %w", err)
	}
	if err := os.Rename(tmpPath, path); err != nil {
		_ = os.Remove(tmpPath)
		return fmt.Errorf("rename temp file: %w", err)
	}
	return nil
}

func generateToken() (string, error) {
	var b [24]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", fmt.Errorf("generate token: %w", err)
	}
	return hex.EncodeToString(b[:]), nil
}
