package api

import (
	"math"
	"net/http"
	"netlock/server/internal/model"
	"netlock/server/internal/policy"
	"sort"
	"strings"
	"time"
)

type hubEnumOption struct {
	Value string `json:"value"`
	Label string `json:"label"`
}

type hubEntity struct {
	Id         string          `json:"id"`
	Label      string          `json:"label"`
	Type       string          `json:"type"`
	Access     string          `json:"access"`
	Prominence string          `json:"prominence"`
	Widget     string          `json:"widget,omitempty"`
	Unit       string          `json:"unit,omitempty"`
	Min        *float64        `json:"min,omitempty"`
	Max        *float64        `json:"max,omitempty"`
	Step       *float64        `json:"step,omitempty"`
	Options    []hubEnumOption `json:"options,omitempty"`
	PathLabels []string        `json:"pathLabels,omitempty"`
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

func f64Ptr(v float64) *float64 { return &v }

func buildAppOptions(pkgs map[string]bool, labelByPkg map[string]string) []hubEnumOption {
	if len(pkgs) == 0 {
		return nil
	}
	opts := make([]hubEnumOption, 0, len(pkgs))
	for pkg := range pkgs {
		label := labelByPkg[pkg]
		if label == "" {
			label = pkg
		}
		opts = append(opts, hubEnumOption{Value: pkg, Label: label})
	}
	sort.Slice(opts, func(i, j int) bool {
		li := strings.ToLower(opts[i].Label)
		lj := strings.ToLower(opts[j].Label)
		if li != lj {
			return li < lj
		}
		return opts[i].Value < opts[j].Value
	})
	return opts
}

func buildScopeEntities(prefix string, pathPrefix []string, suspendOpts, restrictOpts []hubEnumOption) []hubEntity {
	minDur := f64Ptr(1)
	maxDur := f64Ptr(float64(model.MaxKillSwitchMinutes))
	stepDur := f64Ptr(1)

	makePath := func(leaf string) []string {
		out := make([]string, len(pathPrefix)+1)
		copy(out, pathPrefix)
		out[len(pathPrefix)] = leaf
		return out
	}

	return []hubEntity{
		{Id: prefix + ".lock", Label: "Lock", Type: "number", Access: "wo", Prominence: "hidden", Unit: "min", Min: minDur, Max: maxDur, Step: stepDur, PathLabels: makePath("Lock")},
		{Id: prefix + ".focus", Label: "Focus", Type: "number", Access: "wo", Prominence: "hidden", Unit: "min", Min: minDur, Max: maxDur, Step: stepDur, PathLabels: makePath("Focus")},
		{Id: prefix + ".suspend", Label: "Suspend", Type: "string", Access: "wo", Prominence: "hidden", Options: suspendOpts, PathLabels: makePath("Suspend")},
		{Id: prefix + ".restrict", Label: "Restrict", Type: "string", Access: "wo", Prominence: "hidden", Options: restrictOpts, PathLabels: makePath("Restrict")},
	}
}

func (s *Server) handleHubManifest(w http.ResponseWriter, _ *http.Request) {
	type groupMeta struct {
		id           string
		name         string
		suspendOpts  []hubEnumOption
		restrictOpts []hubEnumOption
	}

	s.mu.Lock()
	groupIds := make([]string, 0, len(s.state.Groups))
	for id := range s.state.Groups {
		groupIds = append(groupIds, id)
	}
	sort.Strings(groupIds)

	allLabels := map[string]string{}
	allSuspendPkgs := map[string]bool{}
	allRestrictPkgs := map[string]bool{}
	groupLabels := make(map[string]map[string]string, len(groupIds))
	groupSuspendPkgs := make(map[string]map[string]bool, len(groupIds))

	for _, gid := range groupIds {
		groupLabels[gid] = map[string]string{}
		groupSuspendPkgs[gid] = map[string]bool{}
	}

	for _, dev := range s.state.Devices {
		gLabels := groupLabels[dev.GroupId]
		gPkgs := groupSuspendPkgs[dev.GroupId]
		for _, app := range dev.InstalledApps {
			if app.Label != "" {
				if existing := allLabels[app.PackageName]; existing == "" || existing == app.PackageName {
					allLabels[app.PackageName] = app.Label
				}
				if gLabels != nil {
					if existing := gLabels[app.PackageName]; existing == "" || existing == app.PackageName {
						gLabels[app.PackageName] = app.Label
					}
				}
			}
			allSuspendPkgs[app.PackageName] = true
			if gPkgs != nil {
				gPkgs[app.PackageName] = true
			}
		}
	}

	groups := make([]groupMeta, 0, len(groupIds))
	for _, gid := range groupIds {
		grp := s.state.Groups[gid]
		gRestrict := map[string]bool{}
		gSuspend := groupSuspendPkgs[gid]
		for _, pkg := range grp.Policy.AllowedPackages {
			gRestrict[pkg] = true
			gSuspend[pkg] = true
			allRestrictPkgs[pkg] = true
			allSuspendPkgs[pkg] = true
		}
		for _, pkg := range grp.Policy.SuspendedPackages {
			gSuspend[pkg] = true
			allSuspendPkgs[pkg] = true
		}
		for _, sched := range grp.Policy.Schedules {
			for _, pkg := range sched.BlockedPackages {
				gSuspend[pkg] = true
				allSuspendPkgs[pkg] = true
			}
		}
		name := strings.TrimSpace(grp.Name)
		if name == "" {
			name = gid
		}
		groups = append(groups, groupMeta{
			id:           gid,
			name:         name,
			suspendOpts:  buildAppOptions(gSuspend, groupLabels[gid]),
			restrictOpts: buildAppOptions(gRestrict, groupLabels[gid]),
		})
	}
	s.mu.Unlock()

	allSuspendOpts := buildAppOptions(allSuspendPkgs, allLabels)
	allRestrictOpts := buildAppOptions(allRestrictPkgs, allLabels)

	entities := []hubEntity{
		{Id: "active_schedules", Label: "Active schedules", Type: "number", Access: "ro", Prominence: "header", Widget: "value"},
		{Id: "devices_total", Label: "Devices", Type: "number", Access: "ro", Prominence: "primary", Widget: "value"},
		{Id: "pending_total", Label: "Pending", Type: "number", Access: "ro", Prominence: "primary", Widget: "value"},
		{Id: "internet_blocked", Label: "Internet blocked", Type: "bool", Access: "ro", Prominence: "secondary"},
		{Id: "kill_switch_min_left", Label: "Kill switch left", Type: "number", Access: "ro", Prominence: "secondary", Unit: "min", Widget: "value"},
		{Id: "groups_total", Label: "Groups", Type: "number", Access: "ro", Prominence: "secondary", Widget: "value"},
	}

	entities = append(entities, buildScopeEntities("all", []string{"All"}, allSuspendOpts, allRestrictOpts)...)
	for _, g := range groups {
		entities = append(entities, buildScopeEntities(g.id, []string{g.name}, g.suspendOpts, g.restrictOpts)...)
	}

	writeJSON(w, http.StatusOK, hubManifest{
		Id:       "netlock",
		Name:     "NetLock",
		Group:    "System",
		Entities: entities,
	})
}

func (s *Server) hubStateLocked(nowMs int64) hubState {
	activeSchedules := 0
	pendingTotal := 0
	internetBlocked := false
	var maxKsRemMs int64

	for _, grp := range s.state.Groups {
		pendingTotal += len(grp.PendingQueue)
		if rem := grp.Policy.RemoteKillSwitch.ExpiresAtMs - nowMs; rem > 0 {
			internetBlocked = true
			if rem > maxKsRemMs {
				maxKsRemMs = rem
			}
		}
		loc := policy.LoadGroupLocation(grp.Timezone)
		now := time.UnixMilli(nowMs).In(loc)
		for _, sched := range grp.Policy.Schedules {
			if _, active := policy.ActiveWindowEnd(sched, now); active {
				activeSchedules++
				if sched.BlockAllInternet {
					internetBlocked = true
				}
			}
		}
	}

	ksMinLeft := 0
	if maxKsRemMs > 0 {
		ksMinLeft = int(math.Ceil(float64(maxKsRemMs) / 60_000.0))
	}

	return hubState{
		Values: map[string]any{
			"active_schedules":     activeSchedules,
			"devices_total":        len(s.state.Devices),
			"pending_total":        pendingTotal,
			"internet_blocked":     internetBlocked,
			"kill_switch_min_left": ksMinLeft,
			"groups_total":         len(s.state.Groups),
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

func parseHubTarget(entity string) (scope, groupId, action string, ok bool) {
	parts := strings.Split(entity, ".")
	if len(parts) == 2 && parts[0] != "" && parts[1] != "" {
		if parts[0] == "all" {
			return "all", "", parts[1], true
		}
		return "group", parts[0], parts[1], true
	}
	return "", "", "", false
}

func parseKillSwitchMinutes(raw any) (int, bool) {
	var f float64
	switch v := raw.(type) {
	case float64:
		f = v
	case int:
		f = float64(v)
	case int64:
		f = float64(v)
	default:
		return 0, false
	}
	if math.IsNaN(f) || math.IsInf(f, 0) || f != math.Trunc(f) {
		return 0, false
	}
	n := int(f)
	if n < 1 || n > model.MaxKillSwitchMinutes {
		return 0, false
	}
	return n, true
}

func parsePackageName(raw any) (string, bool) {
	s, ok := raw.(string)
	if !ok {
		return "", false
	}
	pkg := strings.TrimSpace(s)
	if pkg == "" || strings.ContainsAny(pkg, " \t\r\n") || !strings.Contains(pkg, ".") {
		return "", false
	}
	return pkg, true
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

	reject := func(reason string) {
		st := s.hubStateLocked(nowMs)
		s.mu.Unlock()
		writeJSON(w, http.StatusOK, hubCommandResult{
			Ok:      false,
			Outcome: "rejected",
			Reason:  reason,
			State:   st,
		})
	}

	scope, groupId, action, ok := parseHubTarget(entity)
	if !ok {
		reject("unknown or read-only entity")
		return
	}

	var targets []*model.Group
	if scope == "all" {
		groupIds := make([]string, 0, len(s.state.Groups))
		for id := range s.state.Groups {
			groupIds = append(groupIds, id)
		}
		sort.Strings(groupIds)
		for _, gid := range groupIds {
			targets = append(targets, s.state.Groups[gid])
		}
	} else {
		grp, exists := s.state.Groups[groupId]
		if !exists {
			reject("group not found")
			return
		}
		targets = []*model.Group{grp}
	}

	var allEvents []model.AuditEvent
	changed := false
	reason := ""

	switch action {
	case "lock", "focus":
		mins, valid := parseKillSwitchMinutes(req.Value)
		if !valid {
			reject("duration must be a whole number of minutes (1..43200)")
			return
		}
		suspendNonEss := action == "focus"
		label := "Lock"
		if suspendNonEss {
			label = "Focus"
		}
		for _, grp := range targets {
			out, err := policy.RequestGroupKillSwitch(s.state, grp, mins, true, suspendNonEss, label, actor, nowMs)
			if err != nil {
				reject(err.Error())
				return
			}
			if out.Status != "unchanged" {
				changed = true
				allEvents = append(allEvents, out.Events...)
			}
		}
		if changed {
			reason = label + " engaged"
		} else {
			reason = label + " already active with equal or stricter settings"
		}

	case "suspend":
		pkg, valid := parsePackageName(req.Value)
		if !valid {
			reject("invalid Android package name")
			return
		}
		for _, grp := range targets {
			out, err := policy.RequestSuspendedAppsChange(s.state, grp, "add", []string{pkg}, actor, nowMs)
			if err != nil {
				reject(err.Error())
				return
			}
			if out.Status != "unchanged" {
				changed = true
				allEvents = append(allEvents, out.Events...)
			}
		}
		if changed {
			reason = "suspended " + pkg
		} else {
			reason = pkg + " already suspended"
		}

	case "restrict":
		pkg, valid := parsePackageName(req.Value)
		if !valid {
			reject("invalid Android package name")
			return
		}
		for _, grp := range targets {
			out, err := policy.RequestAllowedAppsChange(s.state, grp, "remove", []string{pkg}, actor, nowMs)
			if err != nil {
				reject(err.Error())
				return
			}
			if out.Status != "unchanged" {
				changed = true
				allEvents = append(allEvents, out.Events...)
			}
		}
		if changed {
			reason = "restricted " + pkg
		} else {
			reason = pkg + " not in essential list"
		}

	default:
		reject("unknown or read-only entity")
		return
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

	writeJSON(w, http.StatusOK, hubCommandResult{
		Ok:      true,
		Outcome: "applied",
		Reason:  reason,
		State:   st,
	})
}
