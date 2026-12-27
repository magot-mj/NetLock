package api

import (
	"net/http"
	"netlock/server/internal/model"
	"netlock/server/internal/policy"
	"sort"
	"strings"
	"time"
)

type hubEntity struct {
	Id         string `json:"id"`
	Label      string `json:"label"`
	Type       string `json:"type"`
	Access     string `json:"access"`
	Prominence string `json:"prominence"`
	Widget     string `json:"widget,omitempty"`
}

type hubManifest struct {
	Id       string      `json:"id"`
	Name     string      `json:"name"`
	Group    string      `json:"group"`
	Entities []hubEntity `json:"entities"`
}

type hubState struct {
	Values      map[string]any `json:"values"`
	UpdatedAtMs int64          `json:"updatedAtMs"`
}

type hubCommandRequest struct {
	Entity string `json:"entity"`
	Value  any    `json:"value,omitempty"`
	Actor  string `json:"actor,omitempty"`
}

type hubCommandResult struct {
	Ok      bool     `json:"ok"`
	Outcome string   `json:"outcome"`
	Reason  string   `json:"reason,omitempty"`
	State   hubState `json:"state"`
}

func (s *Server) handleHubManifest(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, hubManifest{
		Id:    "netlock",
		Name:  "NetLock",
		Group: "System",
		Entities: []hubEntity{
			{Id: "active_schedules", Label: "Active schedules", Type: "number", Access: "ro", Prominence: "header", Widget: "value"},
			{Id: "devices_total", Label: "Devices", Type: "number", Access: "ro", Prominence: "primary", Widget: "value"},
			{Id: "pending_total", Label: "Pending", Type: "number", Access: "ro", Prominence: "primary", Widget: "value"},
			{Id: "groups_total", Label: "Groups", Type: "number", Access: "ro", Prominence: "secondary", Widget: "value"},
			{Id: "enable_all_schedules", Label: "Enable all schedules", Type: "trigger", Access: "wo", Prominence: "secondary"},
		},
	})
}

func (s *Server) hubStateLocked(nowMs int64) hubState {
	activeSchedules := 0
	pendingTotal := 0
	for _, grp := range s.state.Groups {
		pendingTotal += len(grp.PendingQueue)
		loc := policy.LoadGroupLocation(grp.Timezone)
		now := time.UnixMilli(nowMs).In(loc)
		for _, sched := range grp.Policy.Schedules {
			if _, active := policy.ActiveWindowEnd(sched, now); active {
				activeSchedules++
			}
		}
	}
	return hubState{
		Values: map[string]any{
			"active_schedules": activeSchedules,
			"devices_total":    len(s.state.Devices),
			"pending_total":    pendingTotal,
			"groups_total":     len(s.state.Groups),
		},
		UpdatedAtMs: nowMs,
	}
}

func (s *Server) handleHubState(w http.ResponseWriter, _ *http.Request) {
	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	st := s.hubStateLocked(nowMs)
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, st)
}

func (s *Server) handleHubCommand(w http.ResponseWriter, r *http.Request) {
	var req hubCommandRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	actor := s.guard.ActorLabel(r)
	if bodyActor := strings.TrimSpace(req.Actor); strings.HasPrefix(bodyActor, "hub:") {
		actor = bodyActor
	}
	entity := strings.TrimSpace(req.Entity)

	s.mu.Lock()
	nowMs := s.nowFn()
	if err := s.matureAndPersistLocked(nowMs); err != nil {
		s.mu.Unlock()
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}

	if entity != "enable_all_schedules" {
		st := s.hubStateLocked(nowMs)
		s.mu.Unlock()
		writeJSON(w, http.StatusOK, hubCommandResult{
			Ok:      false,
			Outcome: "rejected",
			Reason:  "unknown or read-only entity",
			State:   st,
		})
		return
	}

	groupIDs := make([]string, 0, len(s.state.Groups))
	for id := range s.state.Groups {
		groupIDs = append(groupIDs, id)
	}
	sort.Strings(groupIDs)

	var allEvents []model.AuditEvent
	changed := false
	for _, gid := range groupIDs {
		grp := s.state.Groups[gid]
		schedIDs := make([]string, 0, len(grp.Policy.Schedules))
		for sid := range grp.Policy.Schedules {
			schedIDs = append(schedIDs, sid)
		}
		sort.Strings(schedIDs)
		for _, sid := range schedIDs {
			sched := grp.Policy.Schedules[sid]
			expired := sched.ExpiresAtMs > 0 && sched.ExpiresAtMs <= nowMs
			if sched.Enabled && !expired {
				continue
			}
			sched.Enabled = true
			if expired || sched.ExpiresAtMs <= nowMs {
				sched.ExpiresAtMs = nowMs + model.DefaultScheduleExpiryMs
			}
			out, err := policy.RequestScheduleUpsert(s.state, grp, sched, actor, nowMs)
			if err != nil {
				s.mu.Unlock()
				writeError(w, http.StatusInternalServerError, err.Error())
				return
			}
			if out.Status != "unchanged" {
				changed = true
				allEvents = append(allEvents, out.Events...)
			}
		}
	}

	if changed {
		if err := s.persistLocked(allEvents); err != nil {
			s.mu.Unlock()
			writeError(w, http.StatusInternalServerError, err.Error())
			return
		}
	}
	st := s.hubStateLocked(nowMs)
	s.mu.Unlock()

	reason := "all schedules already enabled"
	if changed {
		reason = "enabled schedules"
	}
	writeJSON(w, http.StatusOK, hubCommandResult{
		Ok:      true,
		Outcome: "applied",
		Reason:  reason,
		State:   st,
	})
}
