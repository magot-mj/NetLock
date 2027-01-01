package api

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"netlock/server/internal/model"
	"strings"
	"sync"
	"time"
)

const (
	defaultDeviceSSEKeepalive = 60 * time.Second
	defaultAdminSSEKeepalive  = 30 * time.Second
)

type deviceEventHub struct {
	mu         sync.Mutex
	subs       map[chan struct{}]struct{}
	closeCh    chan struct{}
	hubCloseCh chan struct{}
	closed     bool
}

func newDeviceEventHub() *deviceEventHub {
	return &deviceEventHub{
		subs:       make(map[chan struct{}]struct{}),
		closeCh:    make(chan struct{}),
		hubCloseCh: make(chan struct{}),
	}
}

func (h *deviceEventHub) reset() {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed {
		h.closeCh = make(chan struct{})
		h.hubCloseCh = make(chan struct{})
		h.closed = false
	}
}

func (h *deviceEventHub) subscribe() (ch <-chan struct{}, done <-chan struct{}, unsubscribe func()) {
	c := make(chan struct{}, 1)
	h.mu.Lock()
	h.subs[c] = struct{}{}
	d := h.closeCh
	h.mu.Unlock()
	return c, d, func() {
		h.mu.Lock()
		delete(h.subs, c)
		h.mu.Unlock()
	}
}

func (h *deviceEventHub) subscribeHub() (ch <-chan struct{}, done <-chan struct{}, manifestCh <-chan struct{}, unsubscribe func()) {
	c := make(chan struct{}, 1)
	h.mu.Lock()
	h.subs[c] = struct{}{}
	d := h.closeCh
	m := h.hubCloseCh
	h.mu.Unlock()
	return c, d, m, func() {
		h.mu.Lock()
		delete(h.subs, c)
		h.mu.Unlock()
	}
}

func (h *deviceEventHub) notify() {
	h.mu.Lock()
	for c := range h.subs {
		select {
		case c <- struct{}{}:
		default:
		}
	}
	h.mu.Unlock()
}

func (h *deviceEventHub) notifyManifest() {
	h.mu.Lock()
	old := h.hubCloseCh
	h.hubCloseCh = make(chan struct{})
	h.mu.Unlock()
	close(old)
}

func (h *deviceEventHub) closeAll() {
	h.mu.Lock()
	if !h.closed {
		h.closed = true
		close(h.closeCh)
	}
	h.mu.Unlock()
}

func prepareSSE(w http.ResponseWriter) (http.Flusher, func(string) bool, bool) {
	flusher, ok := w.(http.Flusher)
	if !ok {
		writeError(w, http.StatusInternalServerError, "streaming unsupported")
		return nil, nil, false
	}
	rc := http.NewResponseController(w)
	_ = rc.SetReadDeadline(time.Time{})
	_ = rc.SetWriteDeadline(time.Time{})

	w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("Connection", "keep-alive")
	w.Header().Set("X-Accel-Buffering", "no")

	writeFrame := func(payload string) bool {
		_ = rc.SetWriteDeadline(time.Now().Add(10 * time.Second))
		_, err := fmt.Fprint(w, payload)
		if err == nil {
			flusher.Flush()
		}
		_ = rc.SetWriteDeadline(time.Time{})
		return err == nil
	}
	return flusher, writeFrame, true
}

func (s *Server) keepaliveInterval(maxDur time.Duration) time.Duration {
	interval := s.sseKeepalive
	if interval <= 0 {
		return maxDur
	}
	if maxDur > 0 && interval > maxDur {
		return maxDur
	}
	return interval
}

func (s *Server) deviceSyncSnapshotLocked(deviceId string) model.DeviceSyncEvent {
	groupId := model.DefaultGroupId
	if dev, ok := s.state.Devices[deviceId]; ok && s.state.Groups[dev.GroupId] != nil {
		groupId = dev.GroupId
	}
	var rev int64
	if grp := s.state.Groups[groupId]; grp != nil {
		rev = grp.Revision
	}
	return model.DeviceSyncEvent{
		GroupId:  groupId,
		Revision: rev,
	}
}

func (s *Server) handleDeviceEvents(w http.ResponseWriter, r *http.Request) {
	deviceId := strings.TrimSpace(r.URL.Query().Get("deviceId"))
	if deviceId == "" {
		writeError(w, http.StatusBadRequest, "deviceId query param is required")
		return
	}
	_, writeFrame, ok := prepareSSE(w)
	if !ok {
		return
	}

	subCh, shutdownCh, unsubscribe := s.events.subscribe()
	defer unsubscribe()

	emitSync := func(ev model.DeviceSyncEvent) bool {
		raw, err := json.Marshal(ev)
		if err != nil {
			return false
		}
		return writeFrame(fmt.Sprintf("event: sync\ndata: %s\n\n", raw))
	}

	s.mu.Lock()
	last := s.deviceSyncSnapshotLocked(deviceId)
	s.mu.Unlock()

	if !emitSync(last) {
		return
	}

	ticker := time.NewTicker(s.keepaliveInterval(defaultDeviceSSEKeepalive))
	defer ticker.Stop()

	for {
		select {
		case <-r.Context().Done():
			return
		case <-shutdownCh:
			return
		case <-subCh:
			s.mu.Lock()
			curr := s.deviceSyncSnapshotLocked(deviceId)
			s.mu.Unlock()
			if curr != last {
				last = curr
				if !emitSync(curr) {
					return
				}
			}
		case <-ticker.C:
			if !writeFrame(": keepalive\n\n") {
				return
			}
		}
	}
}

func (s *Server) handleAdminEvents(w http.ResponseWriter, r *http.Request) {
	_, writeFrame, ok := prepareSSE(w)
	if !ok {
		return
	}

	subCh, shutdownCh, unsubscribe := s.events.subscribe()
	defer unsubscribe()

	emitSync := func(rev int64) bool {
		raw, err := json.Marshal(model.AdminSyncEvent{Revision: rev})
		if err != nil {
			return false
		}
		return writeFrame(fmt.Sprintf("event: sync\ndata: %s\n\n", raw))
	}

	s.mu.Lock()
	lastRev := s.state.Revision
	s.mu.Unlock()

	if !emitSync(lastRev) {
		return
	}

	ticker := time.NewTicker(s.keepaliveInterval(defaultAdminSSEKeepalive))
	defer ticker.Stop()

	for {
		select {
		case <-r.Context().Done():
			return
		case <-shutdownCh:
			return
		case <-subCh:
			s.mu.Lock()
			currRev := s.state.Revision
			s.mu.Unlock()
			if currRev != lastRev {
				lastRev = currRev
				if !emitSync(currRev) {
					return
				}
			}
		case <-ticker.C:
			if !writeFrame(": keepalive\n\n") {
				return
			}
		}
	}
}

func (s *Server) handleHubEvents(w http.ResponseWriter, r *http.Request) {
	_, writeFrame, ok := prepareSSE(w)
	if !ok {
		return
	}

	subCh, shutdownCh, manifestCh, unsubscribe := s.events.subscribeHub()
	defer unsubscribe()

	snapshot := func() (hubState, []byte) {
		s.mu.Lock()
		st := s.hubStateLocked(s.nowFn())
		s.mu.Unlock()
		valBytes, _ := json.Marshal(st.Values)
		return st, valBytes
	}

	emitState := func(st hubState) bool {
		raw, err := json.Marshal(st)
		if err != nil {
			return false
		}
		return writeFrame(fmt.Sprintf("event: state\ndata: %s\n\n", raw))
	}

	st, lastVals := snapshot()
	if !emitState(st) {
		return
	}

	ticker := time.NewTicker(s.keepaliveInterval(defaultAdminSSEKeepalive))
	defer ticker.Stop()

	for {
		select {
		case <-r.Context().Done():
			return
		case <-shutdownCh:
			return
		case <-manifestCh:
			return
		case <-subCh:
			curr, currVals := snapshot()
			if !bytes.Equal(currVals, lastVals) {
				lastVals = currVals
				if !emitState(curr) {
					return
				}
			}
		case <-ticker.C:
			curr, currVals := snapshot()
			if !bytes.Equal(currVals, lastVals) {
				lastVals = currVals
				if !emitState(curr) {
					return
				}
			} else if !writeFrame(": keepalive\n\n") {
				return
			}
		}
	}
}
