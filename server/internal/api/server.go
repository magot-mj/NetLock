package api

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"netlock/server/internal/auth"
	"netlock/server/internal/model"
	"netlock/server/internal/policy"
	"netlock/server/internal/store"
	"netlock/server/internal/web"
	"os"
	"strings"
	"sync"
	"time"
)

const (
	maxBodyBytes       = 1 << 20 // 1 MB
	maturationInterval = 1 * time.Minute
	shutdownTimeout    = 5 * time.Second
)

type Server struct {
	mu           sync.Mutex
	store        store.Store
	guard        *auth.Guard
	defaultTZ    string
	nowFn        func() int64
	state        *model.ServerState
	mux          *http.ServeMux
	deviceMux    *http.ServeMux
	events       *deviceEventHub
	sseKeepalive time.Duration
}

func NewServer(st store.Store, guard *auth.Guard, defaultTZ string, nowFn func() int64) (*Server, error) {
	if st == nil {
		return nil, errors.New("store cannot be nil")
	}
	if guard == nil {
		return nil, errors.New("auth guard cannot be nil")
	}
	if strings.TrimSpace(defaultTZ) == "" {
		defaultTZ = "UTC"
	}
	if nowFn == nil {
		nowFn = func() int64 { return time.Now().UnixMilli() }
	}

	state, err := st.LoadState(defaultTZ)
	if err != nil {
		return nil, err
	}

	s := &Server{
		store:        st,
		guard:        guard,
		defaultTZ:    defaultTZ,
		nowFn:        nowFn,
		state:        state,
		mux:          http.NewServeMux(),
		deviceMux:    http.NewServeMux(),
		events:       newDeviceEventHub(),
		sseKeepalive: defaultDeviceSSEKeepalive,
	}

	s.mu.Lock()
	err = s.matureAndPersistLocked(s.nowFn())
	s.mu.Unlock()
	if err != nil {
		return nil, err
	}

	s.registerRoutes()
	return s, nil
}

func (s *Server) Handler() http.Handler {
	return s.mux
}

func (s *Server) DeviceHandler() http.Handler {
	return s.deviceMux
}

func (s *Server) registerRoutes() {
	/* web dashboard assets and session endpoints */
	webHandler := web.Handler()
	s.mux.HandleFunc("GET /{$}", s.requireDevice(webHandler.ServeHTTP))
	s.mux.HandleFunc("GET /assets/{path...}", s.requireDevice(webHandler.ServeHTTP))
	s.mux.HandleFunc("GET /v2/admin/session", s.requireDevice(s.handleAdminSession))
	s.mux.HandleFunc("POST /v2/admin/login", s.requireDevice(s.handleAdminLogin))
	s.mux.HandleFunc("POST /v2/admin/logout", s.requireDevice(s.handleAdminLogout))

	/* health and device routes (also served on device-only Tailscale listener) */
	for _, m := range []*http.ServeMux{s.mux, s.deviceMux} {
		m.HandleFunc("GET /health", s.requireDevice(s.handleHealth))
		m.HandleFunc("GET /v2/device/policy", s.requireDevice(s.handleDevicePolicy))
		m.HandleFunc("POST /v2/device/heartbeat", s.requireDevice(s.handleDeviceHeartbeat))
		m.HandleFunc("GET /v2/device/events", s.requireDevice(s.handleDeviceEvents))
	}

	/* admin overview and audit */
	s.mux.HandleFunc("GET /v2/admin/status", s.requireAdmin(s.handleAdminStatus))
	s.mux.HandleFunc("GET /v2/admin/events", s.requireAdmin(s.handleAdminEvents))
	s.mux.HandleFunc("GET /v2/admin/audit", s.requireAdmin(s.handleAdminAudit))

	/* admin groups */
	s.mux.HandleFunc("GET /v2/admin/groups", s.requireAdmin(s.handleListGroups))
	s.mux.HandleFunc("POST /v2/admin/groups", s.requireAdmin(s.handleCreateGroup))
	s.mux.HandleFunc("GET /v2/admin/groups/{id}", s.requireAdmin(s.handleGetGroup))
	s.mux.HandleFunc("DELETE /v2/admin/groups/{id}", s.requireAdmin(s.handleDeleteGroup))

	/* admin group policy settings */
	s.mux.HandleFunc("PUT /v2/admin/groups/{id}/delay", s.requireAdmin(s.handleSetDelay))
	s.mux.HandleFunc("PUT /v2/admin/groups/{id}/hardening", s.requireAdmin(s.handleSetHardening))
	s.mux.HandleFunc("PUT /v2/admin/groups/{id}/dns", s.requireAdmin(s.handleSetDns))
	s.mux.HandleFunc("PUT /v2/admin/groups/{id}/restricted-apps", s.requireAdmin(s.handleSetRestrictedApps))
	s.mux.HandleFunc("PUT /v2/admin/groups/{id}/suspended-apps", s.requireAdmin(s.handleSetSuspendedApps))
	s.mux.HandleFunc("POST /v2/admin/groups/{id}/kill-switch", s.requireAdmin(s.handleGroupKillSwitch))
	s.mux.HandleFunc("PUT /v2/admin/groups/{id}/lan", s.requireAdmin(s.handleSetLan))

	/* admin group schedules */
	s.mux.HandleFunc("PUT /v2/admin/groups/{id}/schedules/{sid}", s.requireAdmin(s.handleUpsertSchedule))
	s.mux.HandleFunc("POST /v2/admin/groups/{id}/schedules/{sid}/enable", s.requireAdmin(s.handleEnableSchedule))
	s.mux.HandleFunc("POST /v2/admin/groups/{id}/schedules/{sid}/disable", s.requireAdmin(s.handleDisableSchedule))
	s.mux.HandleFunc("DELETE /v2/admin/groups/{id}/schedules/{sid}", s.requireAdmin(s.handleDeleteSchedule))

	/* admin FIFO pending Queue */
	s.mux.HandleFunc("GET /v2/admin/groups/{id}/pending", s.requireAdmin(s.handleListPending))
	s.mux.HandleFunc("DELETE /v2/admin/groups/{id}/pending/{pid}", s.requireAdmin(s.handleCancelPending))

	/* admin devices */
	s.mux.HandleFunc("GET /v2/admin/devices", s.requireAdmin(s.handleListDevices))
	s.mux.HandleFunc("PUT /v2/admin/devices/{dev}/group", s.requireAdmin(s.handleAssignDeviceGroup))

	/* optional Hub Class A facade (read-only metrics + tighten-only actions) */
	s.mux.HandleFunc("GET /hub/manifest", s.requireAdmin(s.handleHubManifest))
	s.mux.HandleFunc("GET /hub/state", s.requireAdmin(s.handleHubState))
	s.mux.HandleFunc("GET /hub/events", s.requireAdmin(s.handleHubEvents))
	s.mux.HandleFunc("POST /hub/command", s.requireAdmin(s.handleHubCommand))
}

func (s *Server) requireDevice(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if status, err := s.guard.CheckDevice(r); status != 0 {
			writeError(w, status, err.Error())
			return
		}
		next(w, r)
	}
}

func (s *Server) requireAdmin(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		r = s.guard.WithResolvedPeer(r)
		if status, err := s.guard.CheckAdmin(r); status != 0 {
			writeError(w, status, err.Error())
			return
		}
		if status, err := s.guard.CheckSameOrigin(r); status != 0 {
			writeError(w, status, err.Error())
			return
		}
		next(w, r)
	}
}

type ListenerBinding struct {
	Addr    string
	Handler http.Handler
}

func (s *Server) Run(ctx context.Context, listenAddrs []string) error {
	bindings := make([]ListenerBinding, 0, len(listenAddrs))
	for _, a := range listenAddrs {
		bindings = append(bindings, ListenerBinding{Addr: a, Handler: s.mux})
	}
	return s.RunBindings(ctx, bindings)
}

func (s *Server) RunBindings(ctx context.Context, rawBindings []ListenerBinding) error {
	var bindings []ListenerBinding
	seen := map[string]bool{}
	for _, b := range rawBindings {
		addr := strings.TrimSpace(b.Addr)
		if addr != "" && !seen[addr] {
			seen[addr] = true
			h := b.Handler
			if h == nil {
				h = s.mux
			}
			bindings = append(bindings, ListenerBinding{Addr: addr, Handler: h})
		}
	}
	if len(bindings) == 0 {
		return errors.New("at least one listen address required")
	}

	type activeListener struct {
		ln      net.Listener
		handler http.Handler
	}
	listeners := make([]activeListener, 0, len(bindings))
	for _, b := range bindings {
		ln, err := net.Listen("tcp", b.Addr)
		if err != nil {
			for _, open := range listeners {
				_ = open.ln.Close()
			}
			return fmt.Errorf("listen %s: %w", b.Addr, err)
		}
		listeners = append(listeners, activeListener{ln: ln, handler: b.Handler})
	}

	s.events.reset()
	loopCtx, cancelLoop := context.WithCancel(ctx)
	defer cancelLoop()
	go s.runMaturationLoop(loopCtx)

	servers := make([]*http.Server, 0, len(listeners))
	errCh := make(chan error, len(listeners))
	var wg sync.WaitGroup

	for _, entry := range listeners {
		httpSrv := &http.Server{
			Handler:           entry.handler,
			ReadHeaderTimeout: 5 * time.Second,
			ReadTimeout:       10 * time.Second,
			WriteTimeout:      10 * time.Second,
			IdleTimeout:       60 * time.Second,
		}
		servers = append(servers, httpSrv)

		wg.Add(1)
		go func(srv *http.Server, listener net.Listener) {
			defer wg.Done()
			if err := srv.Serve(listener); err != nil && !errors.Is(err, http.ErrServerClosed) {
				errCh <- err
			}
		}(httpSrv, entry.ln)
	}

	var runErr error
	select {
	case <-ctx.Done():
	case runErr = <-errCh:
	}

	cancelLoop()
	s.events.closeAll()
	shutdownCtx, cancelShutdown := context.WithTimeout(context.Background(), shutdownTimeout)
	defer cancelShutdown()
	for _, srv := range servers {
		_ = srv.Shutdown(shutdownCtx)
	}
	wg.Wait()
	return runErr
}

func (s *Server) runMaturationLoop(ctx context.Context) {
	ticker := time.NewTicker(maturationInterval)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			s.mu.Lock()
			if err := s.matureAndPersistLocked(s.nowFn()); err != nil {
				fmt.Fprintln(os.Stderr, "netlock maturation error:", err)
			}
			s.mu.Unlock()
		}
	}
}

func (s *Server) matureAndPersistLocked(nowMs int64) error {
	var allEvents []model.AuditEvent
	changed := false

	for _, grp := range s.state.Groups {
		if policy.SyncQueueHead(grp, nowMs) {
			changed = true
		}
		events := policy.MatureGroup(s.state, grp, nowMs)
		if len(events) > 0 {
			changed = true
			allEvents = append(allEvents, events...)
		}
	}

	if !changed {
		return nil
	}
	return s.persistLocked(allEvents)
}

func (s *Server) persistLocked(events []model.AuditEvent) error {
	if err := s.store.SaveState(s.state); err != nil {
		if reloaded, reloadErr := s.store.LoadState(s.defaultTZ); reloadErr == nil {
			s.state = reloaded
		}
		return err
	}
	if len(events) > 0 {
		if err := s.store.AppendAudit(events); err != nil {
			return err
		}
	}
	if s.events != nil {
		s.events.notify()
	}
	return nil
}

func clonePtr[T any](p *T) *T {
	if p == nil {
		return nil
	}
	cp := *p
	return &cp
}

func clonePendingSlice(src []model.PendingChange) []model.PendingChange {
	out := make([]model.PendingChange, len(src))
	for i, item := range src {
		item.StartedAtMs = clonePtr(item.StartedAtMs)
		item.EffectiveAtMs = clonePtr(item.EffectiveAtMs)
		item.Action.NewDelayMinutes = clonePtr(item.Action.NewDelayMinutes)
		item.Action.ScheduleId = clonePtr(item.Action.ScheduleId)
		if item.Action.UpdatedSchedule != nil {
			schedCopy := item.Action.UpdatedSchedule.Clone()
			item.Action.UpdatedSchedule = &schedCopy
		}
		item.Action.UpdatedHardening = clonePtr(item.Action.UpdatedHardening)
		item.Action.UpdatedDns = clonePtr(item.Action.UpdatedDns)
		if item.Action.UpdatedPackages != nil {
			pkgs := make([]string, len(item.Action.UpdatedPackages))
			copy(pkgs, item.Action.UpdatedPackages)
			item.Action.UpdatedPackages = pkgs
		}
		item.Action.AllowLan = clonePtr(item.Action.AllowLan)
		item.Action.DeviceId = clonePtr(item.Action.DeviceId)
		item.Action.TargetGroupId = clonePtr(item.Action.TargetGroupId)
		out[i] = item
	}
	return out
}

func cloneGroup(g *model.Group) *model.Group {
	return &model.Group{
		Id:           g.Id,
		Name:         g.Name,
		Timezone:     g.Timezone,
		Revision:     g.Revision,
		Policy:       g.Policy.Clone(),
		PendingQueue: clonePendingSlice(g.PendingQueue),
	}
}

func cloneGroupsMap(src map[string]*model.Group) map[string]*model.Group {
	out := make(map[string]*model.Group, len(src))
	for id, g := range src {
		out[id] = cloneGroup(g)
	}
	return out
}

func cloneDevicesMap(src map[string]*model.Device) map[string]*model.Device {
	out := make(map[string]*model.Device, len(src))
	for id, d := range src {
		cp := *d
		if d.InstalledApps != nil {
			cp.InstalledApps = append([]model.InstalledApp(nil), d.InstalledApps...)
		}
		out[id] = &cp
	}
	return out
}

func decodeJSON(w http.ResponseWriter, r *http.Request, dst any) error {
	r.Body = http.MaxBytesReader(w, r.Body, maxBodyBytes)
	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(dst); err != nil {
		return fmt.Errorf("invalid JSON body: %w", err)
	}
	if err := dec.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return errors.New("request body must contain a single JSON object")
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	data, err := json.Marshal(payload)
	if err != nil {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`{"error":"failed to encode response"}` + "\n"))
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_, _ = w.Write(append(data, '\n'))
}

func writeError(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, model.ErrorResponse{Error: msg})
}
