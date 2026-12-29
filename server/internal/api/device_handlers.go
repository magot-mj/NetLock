package api

import (
	"net/http"
	"netlock/server/internal/model"
	"sort"
	"strings"
)

func (s *Server) handleHealth(w http.ResponseWriter, _ *http.Request) {
	nowMs := s.nowFn()
	s.mu.Lock()
	rev := s.state.Revision
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, model.HealthResponse{
		Ok:           true,
		ServerTimeMs: nowMs,
		Revision:     rev,
	})
}

func (s *Server) handleDevicePolicy(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	deviceId := strings.TrimSpace(q.Get("deviceId"))
	if deviceId == "" {
		writeError(w, http.StatusBadRequest, "deviceId query param is required")
		return
	}
	deviceName := strings.TrimSpace(q.Get("deviceName"))
	appVersion := strings.TrimSpace(q.Get("appVersion"))

	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}

	dev, created := s.touchDeviceLocked(deviceId, deviceName, appVersion, nowMs)
	grp := s.state.Groups[dev.GroupId]
	dev.LastPulledRevision = grp.Revision

	var events []model.AuditEvent
	if created {
		s.state.Revision++
		events = append(events, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       "device:" + dev.Id,
			GroupId:     grp.Id,
			Action:      "device_register",
			Outcome:     "applied",
			Detail:      "Auto-registered device " + dev.Name,
		})
	}
	if err := s.persistLocked(events); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}

	resp := model.DevicePolicyResponse{
		ServerTimeMs:  nowMs,
		DeviceId:      dev.Id,
		GroupId:       grp.Id,
		GroupName:     grp.Name,
		Timezone:      grp.Timezone,
		GroupRevision: grp.Revision,
		Policy:        grp.Policy.Clone(),
		PendingQueue:  clonePendingSlice(grp.PendingQueue),
	}
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleDeviceHeartbeat(w http.ResponseWriter, r *http.Request) {
	var req model.DeviceHeartbeatRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	deviceId := strings.TrimSpace(req.DeviceId)
	if deviceId == "" {
		writeError(w, http.StatusBadRequest, "deviceId is required")
		return
	}
	deviceName := strings.TrimSpace(req.DeviceName)
	appVersion := strings.TrimSpace(req.AppVersion)

	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}

	dev, created := s.touchDeviceLocked(deviceId, deviceName, appVersion, nowMs)
	if req.LastPulledRevision != nil && *req.LastPulledRevision >= 0 {
		dev.LastPulledRevision = *req.LastPulledRevision
	}
	if req.InstalledApps != nil {
		dev.InstalledApps = normalizeInstalledApps(req.InstalledApps)
	}
	grp := s.state.Groups[dev.GroupId]

	var events []model.AuditEvent
	if created {
		s.state.Revision++
		events = append(events, model.AuditEvent{
			TimestampMs: nowMs,
			Actor:       "device:" + dev.Id,
			GroupId:     grp.Id,
			Action:      "device_register",
			Outcome:     "applied",
			Detail:      "Auto-registered device " + dev.Name,
		})
	}
	if err := s.persistLocked(events); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}

	resp := model.DeviceHeartbeatResponse{
		Ok:            true,
		ServerTimeMs:  nowMs,
		GroupId:       grp.Id,
		GroupRevision: grp.Revision,
	}
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) touchDeviceLocked(deviceId, deviceName, appVersion string, nowMs int64) (*model.Device, bool) {
	dev, exists := s.state.Devices[deviceId]

	if !exists {
		name := deviceName
		if name == "" {
			name = deviceId
		}
		dev = &model.Device{
			Id:         deviceId,
			Name:       name,
			GroupId:    model.DefaultGroupId,
			AppVersion: appVersion,
			LastSeenMs: nowMs,
		}
		s.state.Devices[deviceId] = dev
		return dev, true
	}

	dev.LastSeenMs = nowMs
	if deviceName != "" {
		dev.Name = deviceName
	}
	if appVersion != "" {
		dev.AppVersion = appVersion
	}
	if s.state.Groups[dev.GroupId] == nil {
		dev.GroupId = model.DefaultGroupId
	}
	return dev, false
}

const maxInstalledApps = 500

func normalizeInstalledApps(raw []model.InstalledApp) []model.InstalledApp {
	seen := make(map[string]model.InstalledApp, len(raw))
	for _, item := range raw {
		pkg := strings.TrimSpace(item.PackageName)
		if pkg == "" || strings.ContainsAny(pkg, " \t\r\n") || !strings.Contains(pkg, ".") {
			continue
		}
		label := strings.TrimSpace(item.Label)
		if label == "" {
			label = pkg
		}
		if existing, ok := seen[pkg]; ok && existing.Label != pkg {
			continue
		}
		seen[pkg] = model.InstalledApp{PackageName: pkg, Label: label}
	}
	out := make([]model.InstalledApp, 0, len(seen))
	for _, app := range seen {
		out = append(out, app)
	}
	sort.Slice(out, func(i, j int) bool {
		li := strings.ToLower(out[i].Label)
		lj := strings.ToLower(out[j].Label)
		if li != lj {
			return li < lj
		}
		return out[i].PackageName < out[j].PackageName
	})
	if len(out) > maxInstalledApps {
		out = out[:maxInstalledApps]
	}
	return out
}
