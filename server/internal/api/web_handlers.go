package api

import (
	"net/http"
	"netlock/server/internal/auth"
	"netlock/server/internal/model"
)

func (s *Server) handleAdminSession(w http.ResponseWriter, r *http.Request) {
	r = s.guard.WithResolvedPeer(r)
	authed, tier := s.guard.SessionInfo(r)
	resp := model.AdminSessionResponse{
		Authenticated:      authed,
		Tier:               tier,
		PasswordConfigured: s.guard.PasswordConfigured(),
	}
	if authed {
		resp.Actor = s.guard.ActorLabel(r)
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleAdminLogin(w http.ResponseWriter, r *http.Request) {
	r = s.guard.WithResolvedPeer(r)
	if status, err := s.guard.CheckSameOrigin(r); status != 0 {
		writeError(w, status, err.Error())
		return
	}

	var req model.AdminLoginRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	token, status, err := s.guard.LoginWithPassword(r, req.Password)
	if status != 0 {
		writeError(w, status, err.Error())
		return
	}

	http.SetCookie(w, &http.Cookie{
		Name:     auth.SessionCookieName,
		Value:    token,
		Path:     "/",
		HttpOnly: true,
		SameSite: http.SameSiteStrictMode,
		MaxAge:   int(auth.SessionTTL.Seconds()),
	})

	writeJSON(w, http.StatusOK, model.AdminSessionResponse{
		Authenticated:      true,
		Tier:               "session",
		Actor:              s.guard.ActorLabel(r),
		PasswordConfigured: true,
	})
}

func (s *Server) handleAdminLogout(w http.ResponseWriter, r *http.Request) {
	r = s.guard.WithResolvedPeer(r)
	if status, err := s.guard.CheckSameOrigin(r); status != 0 {
		writeError(w, status, err.Error())
		return
	}

	s.guard.Logout(r)
	http.SetCookie(w, &http.Cookie{
		Name:     auth.SessionCookieName,
		Value:    "",
		Path:     "/",
		HttpOnly: true,
		SameSite: http.SameSiteStrictMode,
		MaxAge:   -1,
	})
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}
