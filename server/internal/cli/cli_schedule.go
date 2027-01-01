package cli

import (
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"netlock/server/internal/model"
	"sort"
	"strconv"
	"strings"
	"time"
)

func runSchedule(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 {
		return usageErrorf("usage: netlock ctl schedule <list|add|edit|enable|disable|delete> ...")
	}
	sub := args[0]
	switch sub {
	case "list":
		fs := flag.NewFlagSet("schedule list", flag.ContinueOnError)
		group := fs.String("group", model.DefaultGroupId, "Target group ID")
		if _, err := parseFlagsInterspersed(fs, args[1:]); err != nil {
			return err
		}
		var grp model.Group
		if err := c.GetJSON("/v2/admin/groups/"+url.PathEscape(*group), &grp); err != nil {
			return err
		}
		if asJSON {
			return printJSON(out, grp.Policy.Schedules)
		}
		ids := make([]string, 0, len(grp.Policy.Schedules))
		for id := range grp.Policy.Schedules {
			ids = append(ids, id)
		}
		sort.Strings(ids)
		for _, id := range ids {
			s := grp.Policy.Schedules[id]
			scope := s.SuspendScope
			if scope == "" {
				scope = model.SuspendModeCustom
			}
			window := "24h"
			if s.StartMin != s.EndMin {
				window = fmt.Sprintf("%02d:%02d-%02d:%02d", s.StartMin/60, s.StartMin%60, s.EndMin/60, s.EndMin%60)
			}
			mode := "lock"
			switch {
			case s.BlockAllInternet && s.SuspendNonEssential && !s.AllowEssentialApps:
				mode = "blackout"
			case s.BlockAllInternet && s.SuspendNonEssential:
				mode = "focus"
			case !s.BlockAllInternet && s.SuspendNonEssential:
				mode = "freeze"
			}
			extra := ""
			if mode == "lock" && !s.AllowEssentialApps {
				extra += "  essential=false"
			}
			if s.SuspendNonEssential {
				extra += fmt.Sprintf("  scope=%s", scope)
			}
			fmt.Fprintf(out, "%-12s  name=%q  enabled=%v  %s  days=%v  mode=%s%s  apps=%d  expires=%s\n",
				s.Id, s.Name, s.Enabled, window, s.DaysOfWeek, mode, extra, len(s.BlockedPackages), formatDateMs(s.ExpiresAtMs))
		}
		return nil

	case "add", "edit":
		fs := flag.NewFlagSet("schedule "+sub, flag.ContinueOnError)
		group := fs.String("group", model.DefaultGroupId, "Target group ID")
		id := fs.String("id", "", "Schedule ID")
		name := fs.String("name", "", "Schedule display name")
		daysRaw := fs.String("days", "", "Days (daily, weekdays, weekends, mon,tue,... or 1,2,...)")
		startRaw := fs.String("start", "", "Start time HH:MM")
		endRaw := fs.String("end", "", "End time HH:MM")
		lockF := fs.Bool("lock", false, "Block internet only (default)")
		focus := fs.Bool("focus", false, "Block internet and suspend apps")
		blackout := fs.Bool("blackout", false, "Block all internet (including essential) and suspend apps")
		freeze := fs.Bool("freeze", false, "Suspend apps without blocking internet")
		noEssential := fs.Bool("no-essential", false, "Block essential apps as well")
		scopeRaw := fs.String("scope", "custom", "Suspend scope for --focus/--blackout/--freeze (custom, non-essential, all)")
		appsRaw := fs.String("apps", "", "Comma-separated blocked package names")
		enabled := fs.Bool("enabled", true, "Schedule enabled")
		expiresDays := fs.Int("expires-days", model.DefaultScheduleExpiryDays, "Expiry duration in days (1..90)")
		pos, err := parseFlagsInterspersed(fs, args[1:])
		if err != nil {
			return err
		}
		visited := map[string]bool{}
		fs.Visit(func(f *flag.Flag) { visited[f.Name] = true })
		if visited["expires-days"] && (*expiresDays < 1 || *expiresDays > model.MaxScheduleExpiryDays) {
			return usageErrorf("--expires-days must be between 1 and %d", model.MaxScheduleExpiryDays)
		}

		var sched model.Schedule
		if sub == "edit" {
			schedId := strings.TrimSpace(*id)
			if schedId == "" && len(pos) == 1 {
				schedId = strings.TrimSpace(pos[0])
			}
			if schedId == "" {
				return usageErrorf("--id (or positional schedule id) is required for edit")
			}
			var grp model.Group
			if err := c.GetJSON("/v2/admin/groups/"+url.PathEscape(*group), &grp); err != nil {
				return err
			}
			existing, ok := grp.Policy.Schedules[schedId]
			if !ok {
				return fmt.Errorf("schedule %q not found in group %q", schedId, *group)
			}
			sched = existing
			if visited["name"] {
				sched.Name = strings.TrimSpace(*name)
			}
			if visited["days"] {
				days, err := parseDays(*daysRaw)
				if err != nil {
					return err
				}
				sched.DaysOfWeek = days
			}
			if visited["start"] {
				startMin, err := parseHHMM(*startRaw)
				if err != nil {
					return err
				}
				sched.StartMin = startMin
			}
			if visited["end"] {
				endMin, err := parseHHMM(*endRaw)
				if err != nil {
					return err
				}
				sched.EndMin = endMin
			}
			blockNet, allowEss, suspend, parsedScope, err := resolveModeFlags(
				*lockF, *focus, *blackout, *freeze, *noEssential, *scopeRaw,
				true, visited,
				sched.BlockAllInternet, sched.AllowEssentialApps, sched.SuspendNonEssential, sched.SuspendScope,
			)
			if err != nil {
				return err
			}
			sched.BlockAllInternet = blockNet
			sched.AllowEssentialApps = allowEss
			sched.SuspendNonEssential = suspend
			sched.SuspendScope = parsedScope
			if visited["apps"] {
				if strings.TrimSpace(*appsRaw) == "" {
					sched.BlockedPackages = []string{}
				} else {
					sched.BlockedPackages = strings.Split(*appsRaw, ",")
				}
			}
			if visited["enabled"] {
				sched.Enabled = *enabled
			}
			if visited["expires-days"] {
				sched.ExpiresAtMs = time.Now().UnixMilli() + int64(*expiresDays)*model.DayMs
			}
		} else {
			if strings.TrimSpace(*id) == "" || strings.TrimSpace(*name) == "" {
				return usageErrorf("--id and --name are required")
			}
			days, err := parseDays(*daysRaw)
			if err != nil {
				return err
			}
			startMin, err := parseHHMM(*startRaw)
			if err != nil {
				return err
			}
			endMin, err := parseHHMM(*endRaw)
			if err != nil {
				return err
			}
			var blocked []string
			if strings.TrimSpace(*appsRaw) != "" {
				blocked = strings.Split(*appsRaw, ",")
			}
			var expMs int64
			if visited["expires-days"] {
				expMs = time.Now().UnixMilli() + int64(*expiresDays)*model.DayMs
			}
			blockNet, allowEss, suspend, parsedScope, err := resolveModeFlags(
				*lockF, *focus, *blackout, *freeze, *noEssential, *scopeRaw,
				false, visited,
				true, true, false, model.SuspendModeCustom,
			)
			if err != nil {
				return err
			}
			sched = model.Schedule{
				Id:                  strings.TrimSpace(*id),
				Name:                strings.TrimSpace(*name),
				Enabled:             *enabled,
				DaysOfWeek:          days,
				StartMin:            startMin,
				EndMin:              endMin,
				BlockAllInternet:    blockNet,
				AllowEssentialApps:  allowEss,
				SuspendNonEssential: suspend,
				SuspendScope:        parsedScope,
				BlockedPackages:     blocked,
				ExpiresAtMs:         expMs,
			}
		}

		path := "/v2/admin/groups/" + url.PathEscape(*group) + "/schedules/" + url.PathEscape(sched.Id)
		var res model.MutationResult
		if err := c.SendJSON(http.MethodPut, path, sched, &res); err != nil {
			return err
		}
		return printMutation(out, asJSON, res)

	case "enable", "disable", "delete":
		fs := flag.NewFlagSet("schedule "+sub, flag.ContinueOnError)
		group := fs.String("group", model.DefaultGroupId, "Target group ID")
		pos, err := parseFlagsInterspersed(fs, args[1:])
		if err != nil {
			return err
		}
		if len(pos) != 1 {
			return usageErrorf("usage: netlock ctl schedule %s <schedule-id> [--group default]", sub)
		}
		base := "/v2/admin/groups/" + url.PathEscape(*group) + "/schedules/" + url.PathEscape(pos[0])
		var res model.MutationResult
		if sub == "delete" {
			err = c.SendJSON(http.MethodDelete, base, nil, &res)
		} else {
			err = c.SendJSON(http.MethodPost, base+"/"+sub, nil, &res)
		}
		if err != nil {
			return err
		}
		return printMutation(out, asJSON, res)

	default:
		return usageErrorf("unknown schedule subcommand %q", sub)
	}
}

func parseDays(raw string) ([]int, error) {
	clean := strings.ToLower(strings.TrimSpace(raw))
	switch clean {
	case "":
		return nil, usageErrorf("--days is required")
	case "daily", "all":
		return []int{1, 2, 3, 4, 5, 6, 7}, nil
	case "weekdays":
		return []int{1, 2, 3, 4, 5}, nil
	case "weekends":
		return []int{6, 7}, nil
	}

	names := map[string]int{
		"1": 1, "mon": 1, "monday": 1,
		"2": 2, "tue": 2, "tuesday": 2,
		"3": 3, "wed": 3, "wednesday": 3,
		"4": 4, "thu": 4, "thursday": 4,
		"5": 5, "fri": 5, "friday": 5,
		"6": 6, "sat": 6, "saturday": 6,
		"7": 7, "sun": 7, "sunday": 7,
	}
	seen := map[int]bool{}
	var out []int
	for _, part := range strings.Split(clean, ",") {
		d, ok := names[strings.TrimSpace(part)]
		if !ok {
			return nil, usageErrorf("invalid day %q in --days", part)
		}
		if !seen[d] {
			seen[d] = true
			out = append(out, d)
		}
	}
	sort.Ints(out)
	return out, nil
}

func parseHHMM(raw string) (int, error) {
	hStr, mStr, ok := strings.Cut(strings.TrimSpace(raw), ":")
	if !ok || len(mStr) != 2 {
		return 0, usageErrorf("invalid time %q (expected HH:MM)", raw)
	}
	h, errH := strconv.Atoi(hStr)
	m, errM := strconv.Atoi(mStr)
	if errH != nil || errM != nil || h < 0 || h > 23 || m < 0 || m > 59 {
		return 0, usageErrorf("invalid time %q (expected 00:00..23:59)", raw)
	}
	return h*60 + m, nil
}
