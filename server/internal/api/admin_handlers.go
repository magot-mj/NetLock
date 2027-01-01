package api

import (
	"errors"
	"net/http"
	"netlock/server/internal/model"
	"netlock/server/internal/policy"
	"strconv"
	"strings"
	"time"
)

func (s *Server) handleAdminStatus(w http.ResponseWriter, _ *http.Request) {
	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	modes := map[string]string{}
	for id, g := range s.state.Groups {
		if m := policy.KillSwitchMode(g.Policy.RemoteKillSwitch, nowMs); m != "" {
			modes[id] = m
		}
	}
	if len(modes) == 0 {
		modes = nil
	}
	resp := model.AdminStatusResponse{
		ServerTimeMs:          nowMs,
		Revision:              s.state.Revision,
		Groups:                cloneGroupsMap(s.state.Groups),
		Devices:               cloneDevicesMap(s.state.Devices),
		ActiveKillSwitchModes: modes,
	}
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleAdminAudit(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	groupId := strings.TrimSpace(q.Get("group"))
	limit := 50
	if raw := strings.TrimSpace(q.Get("limit")); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil || n <= 0 {
			writeError(w, http.StatusBadRequest, "limit must be a positive integer")
			return
		}
		if n > 500 {
			n = 500
		}
		limit = n
	}

	events, err := s.store.ReadAuditTail(groupId, limit)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, model.AuditResponse{Events: events})
}

func (s *Server) handleListGroups(w http.ResponseWriter, _ *http.Request) {
	s.mu.Lock()
	if err := s.matureAndPersistLocked(s.nowFn()); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	groups := cloneGroupsMap(s.state.Groups)
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, groups)
}

func (s *Server) handleGetGroup(w http.ResponseWriter, r *http.Request) {
	groupId := strings.TrimSpace(r.PathValue("id"))

	s.mu.Lock()
	if err := s.matureAndPersistLocked(s.nowFn()); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	grp, ok := s.state.Groups[groupId]
	if !ok {
		s.mu.Unlock()
		writeError(w, http.StatusNotFound, "group not found")
		return
	}
	snap := cloneGroup(grp)
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, snap)
}

func (s *Server) handleCreateGroup(w http.ResponseWriter, r *http.Request) {
	var req model.CreateGroupRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	id := strings.TrimSpace(req.Id)
	if !isValidGroupId(id) {
		writeError(w, http.StatusBadRequest, "group id must be 1..48 chars of [a-z0-9_-]")
		return
	}
	if id == "all" {
		writeError(w, http.StatusBadRequest, "group id is reserved")
		return
	}
	name := strings.TrimSpace(req.Name)
	if name == "" {
		name = id
	}
	tz := strings.TrimSpace(req.Timezone)
	if tz != "" {
		if _, err := time.LoadLocation(tz); err != nil {
			writeError(w, http.StatusBadRequest, "invalid IANA timezone")
			return
		}
	}
	cloneId := strings.TrimSpace(req.CloneFrom)
	actor := s.guard.ActorLabel(r)

	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if _, exists := s.state.Groups[id]; exists {
		s.mu.Unlock()
		writeError(w, http.StatusConflict, "group already exists")
		return
	}

	basePol := model.DefaultPolicy()
	if cloneId != "" {
		src, ok := s.state.Groups[cloneId]
		if !ok {
			s.mu.Unlock()
			writeError(w, http.StatusNotFound, "cloneFrom group not found")
			return
		}
		basePol = src.Policy.Clone()
		if tz == "" {
			tz = src.Timezone
		}
	}
	if tz == "" {
		tz = s.defaultTZ
	}

	grp := model.NewGroup(id, name, tz, basePol)
	s.state.Groups[id] = grp
	s.state.Revision++
	events := []model.AuditEvent{{
		TimestampMs: nowMs,
		Actor:       actor,
		GroupId:     id,
		Action:      "group_create",
		Outcome:     "applied",
		Detail:      "Created group " + name,
	}}
	if err := s.persistLocked(events); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	s.events.notifyManifest()
	snap := cloneGroup(grp)
	s.mu.Unlock()

	writeJSON(w, http.StatusCreated, snap)
}

func (s *Server) handleDeleteGroup(w http.ResponseWriter, r *http.Request) {
	id := strings.TrimSpace(r.PathValue("id"))
	if id == model.DefaultGroupId {
		writeError(w, http.StatusBadRequest, "cannot delete default group")
		return
	}
	actor := s.guard.ActorLabel(r)

	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if _, ok := s.state.Groups[id]; !ok {
		s.mu.Unlock()
		writeError(w, http.StatusNotFound, "group not found")
		return
	}
	for _, dev := range s.state.Devices {
		if dev.GroupId == id {
			s.mu.Unlock()
			writeError(w, http.StatusConflict, "cannot delete group with assigned devices")
			return
		}
	}
	for _, grp := range s.state.Groups {
		for _, item := range grp.PendingQueue {
			if item.Action.Type == model.ActionLoosenDeviceGroup &&
				item.Action.TargetGroupId != nil &&
				*item.Action.TargetGroupId == id {
				s.mu.Unlock()
				writeError(w, http.StatusConflict, "cannot delete group targeted by a pending device move")
				return
			}
		}
	}

	delete(s.state.Groups, id)
	s.state.Revision++
	events := []model.AuditEvent{{
		TimestampMs: nowMs,
		Actor:       actor,
		GroupId:     id,
		Action:      "group_delete",
		Outcome:     "applied",
		Detail:      "Deleted group " + id,
	}}
	if err := s.persistLocked(events); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	s.events.notifyManifest()
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, model.MutationResult{
		Outcome: "applied",
		Message: "Deleted group " + id,
	})
}

func (s *Server) handleSetDelay(w http.ResponseWriter, r *http.Request) {
	var req model.SetDelayRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		out, err := policy.RequestDelayChange(s.state, grp, req.DelayMinutes, actor, nowMs)
		return out, http.StatusBadRequest, err
	})
}

func (s *Server) handleSetHardening(w http.ResponseWriter, r *http.Request) {
	var req model.Hardening
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		return policy.RequestHardeningChange(s.state, grp, req, actor, nowMs), 0, nil
	})
}

func (s *Server) handleSetDns(w http.ResponseWriter, r *http.Request) {
	var req model.DnsConfig
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		out, err := policy.RequestDnsChange(s.state, grp, req, actor, nowMs)
		return out, http.StatusBadRequest, err
	})
}

func (s *Server) handleSetRestrictedApps(w http.ResponseWriter, r *http.Request) {
	var req model.SetAppsRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		out, err := policy.RequestRestrictedAppsChange(s.state, grp, req.Mode, req.Packages, actor, nowMs)
		return out, http.StatusBadRequest, err
	})
}

func (s *Server) handleSetSuspendedApps(w http.ResponseWriter, r *http.Request) {
	var req model.SetAppsRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		out, err := policy.RequestSuspendedAppsChange(s.state, grp, req.Mode, req.Packages, actor, nowMs)
		return out, http.StatusBadRequest, err
	})
}

func (s *Server) handleGroupKillSwitch(w http.ResponseWriter, r *http.Request) {
	var req model.SetKillSwitchRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	blockNet := true
	if req.BlockAllInternet != nil {
		blockNet = *req.BlockAllInternet
	}
	allowEss := true
	if req.AllowEssentialApps != nil {
		allowEss = *req.AllowEssentialApps
	}
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		out, err := policy.RequestGroupKillSwitch(s.state, grp, req.DurationMinutes, req.Extend, blockNet, allowEss, req.SuspendNonEssential, req.SuspendScope, req.Reason, actor, nowMs)
		return out, http.StatusBadRequest, err
	})
}

func (s *Server) handleSetLan(w http.ResponseWriter, r *http.Request) {
	var req model.SetLanRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		return policy.RequestLanChange(s.state, grp, req.AllowLan, actor, nowMs), 0, nil
	})
}

func (s *Server) handleUpsertSchedule(w http.ResponseWriter, r *http.Request) {
	sid := strings.TrimSpace(r.PathValue("sid"))
	var sched model.Schedule
	if err := decodeJSON(w, r, &sched); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if strings.TrimSpace(sched.Id) == "" {
		sched.Id = sid
	} else if sched.Id != sid {
		writeError(w, http.StatusBadRequest, "schedule id in body must match URL path")
		return
	}
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		out, err := policy.RequestScheduleUpsert(s.state, grp, sched, actor, nowMs)
		return out, http.StatusBadRequest, err
	})
}

func (s *Server) handleEnableSchedule(w http.ResponseWriter, r *http.Request) {
	sid := strings.TrimSpace(r.PathValue("sid"))
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		sched, ok := grp.Policy.Schedules[sid]
		if !ok {
			return policy.Outcome{}, http.StatusNotFound, errors.New("schedule not found")
		}
		if sched.Enabled {
			return policy.Outcome{Status: "unchanged", Message: "Schedule already enabled"}, 0, nil
		}
		sched.Enabled = true
		if sched.ExpiresAtMs <= nowMs {
			sched.ExpiresAtMs = nowMs + model.DefaultScheduleExpiryMs
		}
		out, err := policy.RequestScheduleUpsert(s.state, grp, sched, actor, nowMs)
		return out, http.StatusBadRequest, err
	})
}

func (s *Server) handleDisableSchedule(w http.ResponseWriter, r *http.Request) {
	sid := strings.TrimSpace(r.PathValue("sid"))
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		out, err := policy.RequestScheduleDisable(s.state, grp, sid, actor, nowMs)
		return out, http.StatusNotFound, err
	})
}

func (s *Server) handleDeleteSchedule(w http.ResponseWriter, r *http.Request) {
	sid := strings.TrimSpace(r.PathValue("sid"))
	s.mutateGroup(w, r, func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error) {
		out, err := policy.RequestScheduleDelete(s.state, grp, sid, actor, nowMs)
		return out, http.StatusNotFound, err
	})
}

func (s *Server) handleListPending(w http.ResponseWriter, r *http.Request) {
	groupId := strings.TrimSpace(r.PathValue("id"))

	s.mu.Lock()
	if err := s.matureAndPersistLocked(s.nowFn()); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	grp, ok := s.state.Groups[groupId]
	if !ok {
		s.mu.Unlock()
		writeError(w, http.StatusNotFound, "group not found")
		return
	}
	pending := clonePendingSlice(grp.PendingQueue)
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, pending)
}

func (s *Server) handleCancelPending(w http.ResponseWriter, r *http.Request) {
	groupId := strings.TrimSpace(r.PathValue("id"))
	pendingId := strings.TrimSpace(r.PathValue("pid"))
	actor := s.guard.ActorLabel(r)

	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	grp, ok := s.state.Groups[groupId]
	if !ok {
		s.mu.Unlock()
		writeError(w, http.StatusNotFound, "group not found")
		return
	}
	removed, found := policy.CancelPending(grp, pendingId, nowMs)
	if !found {
		s.mu.Unlock()
		writeError(w, http.StatusNotFound, "pending change not found")
		return
	}

	grp.Revision++
	s.state.Revision++
	events := []model.AuditEvent{{
		TimestampMs: nowMs,
		Actor:       actor,
		GroupId:     grp.Id,
		Action:      "pending_cancel",
		Outcome:     "cancelled",
		Detail:      removed.Summary,
	}}
	if err := s.persistLocked(events); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	rev := grp.Revision
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, model.MutationResult{
		Outcome:       "cancelled",
		Message:       "Cancelled: " + removed.Summary,
		GroupRevision: rev,
	})
}

func (s *Server) handleListDevices(w http.ResponseWriter, _ *http.Request) {
	s.mu.Lock()
	if err := s.matureAndPersistLocked(s.nowFn()); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	devices := cloneDevicesMap(s.state.Devices)
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, devices)
}

func (s *Server) handleAssignDeviceGroup(w http.ResponseWriter, r *http.Request) {
	devRef := strings.TrimSpace(r.PathValue("dev"))
	var req model.AssignDeviceGroupRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	targetGroupId := strings.TrimSpace(req.GroupId)
	if targetGroupId == "" {
		writeError(w, http.StatusBadRequest, "groupId is required")
		return
	}
	actor := s.guard.ActorLabel(r)

	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	dev, status, err := s.findDeviceLocked(devRef)
	if err != nil {
		s.mu.Unlock()
		writeError(w, status, err.Error())
		return
	}
	if _, ok := s.state.Groups[targetGroupId]; !ok {
		s.mu.Unlock()
		writeError(w, http.StatusNotFound, "target group not found")
		return
	}

	out, err := policy.RequestDeviceGroupMove(s.state, dev, targetGroupId, actor, nowMs)
	if err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if out.Status != "unchanged" {
		if err := s.persistLocked(out.Events); err != nil {
			s.mu.Unlock()
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
	}

	var grpRev int64
	if g := s.state.Groups[dev.GroupId]; g != nil {
		grpRev = g.Revision
	}
	resp := toMutationResult(grpRev, out)
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) mutateGroup(
	w http.ResponseWriter,
	r *http.Request,
	fn func(grp *model.Group, actor string, nowMs int64) (policy.Outcome, int, error),
) {
	groupId := strings.TrimSpace(r.PathValue("id"))
	actor := s.guard.ActorLabel(r)

	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	grp, ok := s.state.Groups[groupId]
	if !ok {
		s.mu.Unlock()
		writeError(w, http.StatusNotFound, "group not found")
		return
	}

	out, errStatus, err := fn(grp, actor, nowMs)
	if err != nil {
		s.mu.Unlock()
		writeError(w, errStatus, err.Error())
		return
	}
	if out.Status != "unchanged" {
		if err := s.persistLocked(out.Events); err != nil {
			s.mu.Unlock()
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
	}

	resp := toMutationResult(grp.Revision, out)
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) findDeviceLocked(ref string) (*model.Device, int, error) {
	if dev, ok := s.state.Devices[ref]; ok {
		return dev, 0, nil
	}
	var match *model.Device
	for _, d := range s.state.Devices {
		if strings.EqualFold(d.Name, ref) {
			if match != nil {
				return nil, http.StatusConflict, errors.New("ambiguous device name; use device id")
			}
			match = d
		}
	}
	if match == nil {
		return nil, http.StatusNotFound, errors.New("device not found")
	}
	return match, 0, nil
}

func toMutationResult(groupRev int64, out policy.Outcome) model.MutationResult {
	var pendingCopy *model.PendingChange
	if out.Pending != nil {
		copied := clonePendingSlice([]model.PendingChange{*out.Pending})
		pendingCopy = &copied[0]
	}
	return model.MutationResult{
		Outcome:       out.Status,
		Message:       out.Message,
		GroupRevision: groupRev,
		Pending:       pendingCopy,
	}
}

func isValidGroupId(id string) bool {
	if len(id) == 0 || len(id) > 48 {
		return false
	}
	for _, ch := range id {
		valid := (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '-' || ch == '_'
		if !valid {
			return false
		}
	}
	return true
}
