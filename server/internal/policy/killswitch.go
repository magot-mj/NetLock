package policy

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"netlock/server/internal/model"
	"strings"
)

func newKillSwitchId() string {
	var b [8]byte
	_, _ = rand.Read(b[:])
	return "ks-" + hex.EncodeToString(b[:])
}

func RequestGroupKillSwitch(
	state *model.ServerState,
	group *model.Group,
	durationMin int,
	extend bool,
	blockAllInternet bool,
	allowEssential bool,
	suspendNonEssential bool,
	suspendScope model.SuspendMode,
	reason string,
	actor string,
	nowMs int64,
) (Outcome, error) {
	if durationMin < 1 || durationMin > model.MaxKillSwitchMinutes {
		return Outcome{}, fmt.Errorf("durationMinutes must be in 1..%d", model.MaxKillSwitchMinutes)
	}
	if !blockAllInternet && !suspendNonEssential {
		return Outcome{}, errors.New("kill switch must block internet or suspend apps")
	}
	parsedScope, err := ParseSuspendScope(suspendScope)
	if err != nil {
		return Outcome{}, err
	}
	if !suspendNonEssential && parsedScope != model.SuspendModeCustom {
		return Outcome{}, errors.New("suspendScope requires suspendNonEssential")
	}
	if !suspendNonEssential {
		parsedScope = model.SuspendModeCustom
	}
	if !blockAllInternet {
		allowEssential = true
	}
	trimmedReason := strings.TrimSpace(reason)
	if trimmedReason == "" {
		trimmedReason = "Remote Kill Switch"
	}
	maxExpires := nowMs + int64(model.MaxKillSwitchMinutes)*60_000
	targetExpires := nowMs + int64(durationMin)*60_000
	cur := group.Policy.RemoteKillSwitch

	if cur.ExpiresAtMs > nowMs {
		nextExpires := cur.ExpiresAtMs
		if extend {
			ext := cur.ExpiresAtMs + int64(durationMin)*60_000
			if ext > maxExpires {
				ext = maxExpires
			}
			if ext > nextExpires {
				nextExpires = ext
			}
		} else if targetExpires > nextExpires {
			nextExpires = targetExpires
		}
		curBlocksEss := cur.BlockAllInternet && !cur.AllowEssentialApps
		reqBlocksEss := blockAllInternet && !allowEssential
		nextBlockNet := cur.BlockAllInternet || blockAllInternet
		nextAllowEss := !(curBlocksEss || reqBlocksEss)
		nextSuspend := cur.SuspendNonEssential || suspendNonEssential
		curScope := cur.SuspendScope
		if curScope == "" || !cur.SuspendNonEssential {
			curScope = model.SuspendModeCustom
		}
		nextScope := curScope
		if nextSuspend {
			nextScope = MaxSuspendMode(curScope, parsedScope)
		}
		if nextExpires == cur.ExpiresAtMs &&
			nextBlockNet == cur.BlockAllInternet &&
			nextAllowEss == cur.AllowEssentialApps &&
			nextSuspend == cur.SuspendNonEssential &&
			nextScope == curScope {
			return Outcome{Status: "unchanged", Message: "Kill switch already active with equal or stricter settings"}, nil
		}
		cur.ExpiresAtMs = nextExpires
		cur.BlockAllInternet = nextBlockNet
		cur.AllowEssentialApps = nextAllowEss
		cur.SuspendNonEssential = nextSuspend
		cur.SuspendScope = nextScope
		if trimmedReason != "" {
			cur.Reason = trimmedReason
		}
		group.Policy.RemoteKillSwitch = cur
		msg := fmt.Sprintf("Extended kill switch (%dm)", durationMin)
		if extend {
			msg = fmt.Sprintf("Extended kill switch (+%dm)", durationMin)
		}
		return applyImmediate(state, group, actor, "kill_switch_extend", "", msg, nowMs), nil
	}

	group.Policy.RemoteKillSwitch = model.RemoteKillSwitch{
		Id:                  newKillSwitchId(),
		IssuedAtMs:          nowMs,
		ExpiresAtMs:         targetExpires,
		BlockAllInternet:    blockAllInternet,
		AllowEssentialApps:  allowEssential,
		SuspendNonEssential: suspendNonEssential,
		SuspendScope:        parsedScope,
		Reason:              trimmedReason,
	}
	msg := fmt.Sprintf("Engaged kill switch (%dm)", durationMin)
	return applyImmediate(state, group, actor, "kill_switch_engage", "", msg, nowMs), nil
}
