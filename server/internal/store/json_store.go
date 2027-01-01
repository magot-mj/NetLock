package store

import (
	"bufio"
	"compress/gzip"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"netlock/server/internal/model"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const (
	DefaultMaxAuditBytes int64 = 5 * 1024 * 1024
	DefaultArchiveDir          = "/mnt/data/archive"
)

// Struct, Constructor & Config Persistence
type JSONStore struct {
	mu            sync.RWMutex
	dataDir       string
	configPath    string
	statePath     string
	auditPath     string
	maxAuditBytes int64
	archiveDir    string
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
		dataDir:       dataDir,
		configPath:    filepath.Join(dataDir, "config.json"),
		statePath:     filepath.Join(dataDir, "state.json"),
		auditPath:     filepath.Join(dataDir, "audit.jsonl"),
		maxAuditBytes: DefaultMaxAuditBytes,
		archiveDir:    filepath.Join(DefaultArchiveDir, "netlock"),
	}, nil
}

func (s *JSONStore) SetArchiveDir(dir string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.archiveDir = strings.TrimSpace(dir)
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
		if !recoverFromBak(s.configPath, &cfg) {
			return model.ServerConfig{}, fmt.Errorf("parse config.json: %w", err)
		}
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
		if !recoverFromBak(s.statePath, &st) {
			return nil, fmt.Errorf("parse state.json: %w", err)
		}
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
		if g.Policy.RestrictedPackages == nil {
			g.Policy.RestrictedPackages = []string{}
		}
		if g.Policy.SuspendedPackages == nil {
			g.Policy.SuspendedPackages = []string{}
		}
		if g.PendingQueue == nil {
			g.PendingQueue = []model.PendingChange{}
		}
		if g.Policy.RemoteKillSwitch.ExpiresAtMs > 0 &&
			!g.Policy.RemoteKillSwitch.BlockAllInternet &&
			!g.Policy.RemoteKillSwitch.SuspendNonEssential {
			g.Policy.RemoteKillSwitch.BlockAllInternet = true
		}
		if g.Policy.RemoteKillSwitch.SuspendScope == "" || !g.Policy.RemoteKillSwitch.SuspendNonEssential {
			g.Policy.RemoteKillSwitch.SuspendScope = model.SuspendModeCustom
		}
		for id, sched := range g.Policy.Schedules {
			if sched.DaysOfWeek == nil {
				sched.DaysOfWeek = []int{}
			}
			if sched.BlockedPackages == nil {
				sched.BlockedPackages = []string{}
			}
			if sched.SuspendScope == "" || !sched.SuspendNonEssential {
				sched.SuspendScope = model.SuspendModeCustom
			}
			g.Policy.Schedules[id] = sched
		}
		for i := range g.PendingQueue {
			if g.PendingQueue[i].Action.UpdatedSchedule != nil &&
				(g.PendingQueue[i].Action.UpdatedSchedule.SuspendScope == "" ||
					!g.PendingQueue[i].Action.UpdatedSchedule.SuspendNonEssential) {
				g.PendingQueue[i].Action.UpdatedSchedule.SuspendScope = model.SuspendModeCustom
			}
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

	s.rotateAuditIfNeededLocked()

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

func (s *JSONStore) rotateAuditIfNeededLocked() {
	if s.maxAuditBytes <= 0 {
		return
	}
	info, err := os.Stat(s.auditPath)
	if err != nil || info.Size() < s.maxAuditBytes {
		return
	}

	rot1 := s.auditPath + ".1"
	rot2 := s.auditPath + ".2"

	if _, err := os.Stat(rot2); err == nil {
		if err := s.archiveAuditFileLocked(rot2); err != nil {
			fmt.Fprintf(os.Stderr, "store: archive %s: %v\n", filepath.Base(rot2), err)
			return
		}
	}
	if _, err := os.Stat(rot1); err == nil {
		if err := os.Rename(rot1, rot2); err != nil {
			fmt.Fprintf(os.Stderr, "store: rotate .1 -> .2: %v\n", err)
			return
		}
	}
	if err := os.Rename(s.auditPath, rot1); err != nil {
		fmt.Fprintf(os.Stderr, "store: rotate audit.jsonl -> .1: %v\n", err)
	}
}

func (s *JSONStore) archiveAuditFileLocked(srcPath string) error {
	name := fmt.Sprintf("netlock-audit-%s.jsonl.gz", time.Now().UTC().Format("2006-01-02_150405"))
	var targetDir string
	if s.archiveDir != "" {
		primary := filepath.Join(s.archiveDir, "audit")
		if err := os.MkdirAll(primary, 0o700); err == nil {
			if err := gzipFileAtomic(srcPath, filepath.Join(primary, name)); err == nil {
				return os.Remove(srcPath)
			} else {
				fmt.Fprintf(os.Stderr, "store: archive to %s failed (%v); falling back locally\n", primary, err)
			}
		} else {
			fmt.Fprintf(os.Stderr, "store: archive dir %s unavailable (%v); falling back locally\n", primary, err)
		}
	}
	targetDir = filepath.Join(s.dataDir, "audit-archive")
	if err := os.MkdirAll(targetDir, 0o700); err != nil {
		return err
	}
	if err := gzipFileAtomic(srcPath, filepath.Join(targetDir, name)); err != nil {
		return err
	}
	return os.Remove(srcPath)
}

func gzipFileAtomic(srcPath, dstPath string) error {
	in, err := os.Open(srcPath)
	if err != nil {
		return err
	}
	defer in.Close()

	tmpPath := dstPath + ".tmp"
	out, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	gz := gzip.NewWriter(out)
	if _, err := io.Copy(gz, in); err != nil {
		_ = gz.Close()
		_ = out.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := gz.Close(); err != nil {
		_ = out.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := out.Sync(); err != nil {
		_ = out.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := out.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	if err := os.Rename(tmpPath, dstPath); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	return nil
}

func recoverFromBak(path string, dst any) bool {
	bakPath := path + ".bak"
	raw, err := os.ReadFile(bakPath)
	if err != nil || len(raw) == 0 {
		return false
	}
	if err := json.Unmarshal(raw, dst); err != nil {
		return false
	}
	fmt.Fprintf(os.Stderr, "store: recovered %s from .bak\n", filepath.Base(path))
	if err := writeFileAtomic(path, raw); err != nil {
		fmt.Fprintf(os.Stderr, "store: restore %s from .bak failed: %v\n", filepath.Base(path), err)
	}
	return true
}

func writeJSONAtomic(path string, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return fmt.Errorf("marshal %s: %w", filepath.Base(path), err)
	}
	data = append(data, '\n')

	if existing, err := os.ReadFile(path); err == nil && len(existing) > 0 && json.Valid(existing) {
		_ = writeFileAtomic(path+".bak", existing)
	}
	return writeFileAtomic(path, data)
}

func writeFileAtomic(path string, data []byte) error {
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
