package cli

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"netlock/server/internal/model"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"
)

type usageError struct {
	msg string
}

func (e usageError) Error() string { return e.msg }

func usageErrorf(format string, a ...any) error {
	return usageError{msg: fmt.Sprintf(format, a...)}
}

func Run(args []string, stdout, stderr io.Writer) int {
	serverURL, token, asJSON, rest, err := extractGlobalFlags(args)
	if err != nil {
		fmt.Fprintln(stderr, "error:", err)
		printUsage(stderr)
		return 2
	}
	if len(rest) == 0 {
		printUsage(stderr)
		return 2
	}
	if rest[0] == "help" || rest[0] == "--help" || rest[0] == "-h" {
		printUsage(stdout)
		return 0
	}

	client := NewClient(serverURL, token, "")
	if err := dispatch(client, rest[0], rest[1:], asJSON, stdout); err != nil {
		fmt.Fprintln(stderr, "error:", err)
		var ue usageError
		if errors.As(err, &ue) {
			return 2
		}
		return 1
	}
	return 0
}

func dispatch(c *Client, cmd string, args []string, asJSON bool, out io.Writer) error {
	switch cmd {
	case "status":
		return runStatus(c, asJSON, out)
	case "group":
		return runGroup(c, args, asJSON, out)
	case "device":
		return runDevice(c, args, asJSON, out)
	case "delay":
		return runDelay(c, args, asJSON, out)
	case "lan":
		return runLan(c, args, asJSON, out)
	case "dns":
		return runDns(c, args, asJSON, out)
	case "hardening":
		return runHardening(c, args, asJSON, out)
	case "apps":
		return runApps(c, args, asJSON, out)
	case "suspended":
		return runSuspended(c, args, asJSON, out)
	case "lock":
		return runLock(c, args, asJSON, out)
	case "schedule":
		return runSchedule(c, args, asJSON, out)
	case "pending":
		return runPending(c, args, asJSON, out)
	case "audit":
		return runAudit(c, args, asJSON, out)
	default:
		return usageErrorf("unknown ctl command %q", cmd)
	}
}

func runStatus(c *Client, asJSON bool, out io.Writer) error {
	var resp model.AdminStatusResponse
	if err := c.GetJSON("/v2/admin/status", &resp); err != nil {
		return err
	}
	if asJSON {
		return printJSON(out, resp)
	}

	fmt.Fprintf(out, "Server Time: %s  |  Revision: %d\n\n", formatMs(resp.ServerTimeMs), resp.Revision)
	fmt.Fprintf(out, "GROUPS (%d):\n", len(resp.Groups))
	for _, id := range sortedGroupIds(resp.Groups) {
		g := resp.Groups[id]
		lockStr := formatLockSummary(g.Policy.RemoteKillSwitch, resp.ServerTimeMs)
		fmt.Fprintf(out, "  %-14s  delay=%dm  schedules=%d  pending=%d  lan=%v  apps=%d  frozen=%d%s  tz=%s\n",
			g.Id, g.Policy.DelayMinutes, len(g.Policy.Schedules), len(g.PendingQueue),
			g.Policy.AllowLan, len(g.Policy.AllowedPackages), len(g.Policy.SuspendedPackages), lockStr, g.Timezone)
	}

	fmt.Fprintf(out, "\nDEVICES (%d):\n", len(resp.Devices))
	for _, id := range sortedDeviceIds(resp.Devices) {
		d := resp.Devices[id]
		fmt.Fprintf(out, "  %-14s  id=%-20s  group=%-12s  ver=%-8s  seen=%s\n",
			d.Name, d.Id, d.GroupId, d.AppVersion, formatMs(d.LastSeenMs))
	}
	return nil
}

func runGroup(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 {
		return usageErrorf("usage: netlock ctl group <list|show|create|delete> ...")
	}
	switch args[0] {
	case "list":
		var groups map[string]*model.Group
		if err := c.GetJSON("/v2/admin/groups", &groups); err != nil {
			return err
		}
		if asJSON {
			return printJSON(out, groups)
		}
		for _, id := range sortedGroupIds(groups) {
			g := groups[id]
			fmt.Fprintf(out, "%-14s  name=%q  delay=%dm  schedules=%d  pending=%d  tz=%s\n",
				g.Id, g.Name, g.Policy.DelayMinutes, len(g.Policy.Schedules), len(g.PendingQueue), g.Timezone)
		}
		return nil

	case "show":
		if len(args) != 2 {
			return usageErrorf("usage: netlock ctl group show <id>")
		}
		var grp model.Group
		if err := c.GetJSON("/v2/admin/groups/"+url.PathEscape(args[1]), &grp); err != nil {
			return err
		}
		if asJSON {
			return printJSON(out, grp)
		}
		fmt.Fprintf(out, "Group: %s (%s)  |  TZ: %s  |  Rev: %d\n", grp.Id, grp.Name, grp.Timezone, grp.Revision)
		fmt.Fprintf(out, "Delay: %dm  |  AllowLAN: %v  |  DNS: %s (%s)\n",
			grp.Policy.DelayMinutes, grp.Policy.AllowLan, grp.Policy.Dns.Mode, grp.Policy.Dns.Hostname)
		fmt.Fprintf(out, "Allowed Apps (%d): %s\n", len(grp.Policy.AllowedPackages), strings.Join(grp.Policy.AllowedPackages, ", "))
		fmt.Fprintf(out, "Frozen Apps (%d): %s\n", len(grp.Policy.SuspendedPackages), strings.Join(grp.Policy.SuspendedPackages, ", "))
		nowMs := time.Now().UnixMilli()
		if grp.Policy.RemoteKillSwitch.ExpiresAtMs > nowMs {
			ks := grp.Policy.RemoteKillSwitch
			mode := "Lock"
			if ks.SuspendNonEssential {
				mode = "Focus"
			}
			remMin := (ks.ExpiresAtMs - nowMs + 59_999) / 60_000
			fmt.Fprintf(out, "Kill Switch: %s  |  remaining=%dm  |  until=%s  |  allowEssential=%v  |  reason=%q\n",
				mode, remMin, formatMs(ks.ExpiresAtMs), ks.AllowEssentialApps, ks.Reason)
		} else {
			fmt.Fprintln(out, "Kill Switch: off")
		}
		fmt.Fprintf(out, "Schedules: %d  |  Pending: %d\n", len(grp.Policy.Schedules), len(grp.PendingQueue))
		return nil

	case "create":
		fs := flag.NewFlagSet("group create", flag.ContinueOnError)
		name := fs.String("name", "", "Display name")
		tz := fs.String("tz", "", "IANA timezone")
		cloneFrom := fs.String("clone-from", "", "Source group ID to clone policy from")
		pos, err := parseFlagsInterspersed(fs, args[1:])
		if err != nil {
			return err
		}
		if len(pos) != 1 {
			return usageErrorf("usage: netlock ctl group create <id> [--name ...] [--tz ...] [--clone-from ...]")
		}
		req := model.CreateGroupRequest{Id: pos[0], Name: *name, Timezone: *tz, CloneFrom: *cloneFrom}
		var created model.Group
		if err := c.SendJSON(http.MethodPost, "/v2/admin/groups", req, &created); err != nil {
			return err
		}
		if asJSON {
			return printJSON(out, created)
		}
		fmt.Fprintf(out, "[applied] Created group %s (%s, tz=%s)\n", created.Id, created.Name, created.Timezone)
		return nil

	case "delete":
		if len(args) != 2 {
			return usageErrorf("usage: netlock ctl group delete <id>")
		}
		var res model.MutationResult
		if err := c.SendJSON(http.MethodDelete, "/v2/admin/groups/"+url.PathEscape(args[1]), nil, &res); err != nil {
			return err
		}
		return printMutation(out, asJSON, res)

	default:
		return usageErrorf("unknown group subcommand %q", args[0])
	}
}

func runDevice(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 {
		return usageErrorf("usage: netlock ctl device <list|assign> ...")
	}
	switch args[0] {
	case "list":
		var devices map[string]*model.Device
		if err := c.GetJSON("/v2/admin/devices", &devices); err != nil {
			return err
		}
		if asJSON {
			return printJSON(out, devices)
		}
		for _, id := range sortedDeviceIds(devices) {
			d := devices[id]
			fmt.Fprintf(out, "%-14s  id=%-20s  group=%-12s  ver=%-8s  rev=%d  seen=%s\n",
				d.Name, d.Id, d.GroupId, d.AppVersion, d.LastPulledRevision, formatMs(d.LastSeenMs))
		}
		return nil

	case "assign":
		if len(args) != 3 {
			return usageErrorf("usage: netlock ctl device assign <device-id-or-name> <group-id>")
		}
		path := "/v2/admin/devices/" + url.PathEscape(args[1]) + "/group"
		var res model.MutationResult
		if err := c.SendJSON(http.MethodPut, path, model.AssignDeviceGroupRequest{GroupId: args[2]}, &res); err != nil {
			return err
		}
		return printMutation(out, asJSON, res)

	default:
		return usageErrorf("unknown device subcommand %q", args[0])
	}
}

func runDelay(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 || args[0] != "set" {
		return usageErrorf("usage: netlock ctl delay set <minutes> [--group default]")
	}
	fs := flag.NewFlagSet("delay set", flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	pos, err := parseFlagsInterspersed(fs, args[1:])
	if err != nil {
		return err
	}
	if len(pos) != 1 {
		return usageErrorf("usage: netlock ctl delay set <minutes> [--group default]")
	}
	mins, err := strconv.Atoi(pos[0])
	if err != nil || mins < model.MinDelayMinutes || mins > model.MaxDelayMinutes {
		return usageErrorf("minutes must be an integer between %d and %d (24 hours)", model.MinDelayMinutes, model.MaxDelayMinutes)
	}
	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/delay"
	var res model.MutationResult
	if err := c.SendJSON(http.MethodPut, path, model.SetDelayRequest{DelayMinutes: mins}, &res); err != nil {
		return err
	}
	return printMutation(out, asJSON, res)
}

func runLan(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 || args[0] != "set" {
		return usageErrorf("usage: netlock ctl lan set <on|off> [--group default]")
	}
	fs := flag.NewFlagSet("lan set", flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	pos, err := parseFlagsInterspersed(fs, args[1:])
	if err != nil {
		return err
	}
	if len(pos) != 1 {
		return usageErrorf("usage: netlock ctl lan set <on|off> [--group default]")
	}
	var allow bool
	switch strings.ToLower(pos[0]) {
	case "on", "true", "1":
		allow = true
	case "off", "false", "0":
		allow = false
	default:
		return usageErrorf("lan value must be on or off")
	}
	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/lan"
	var res model.MutationResult
	if err := c.SendJSON(http.MethodPut, path, model.SetLanRequest{AllowLan: allow}, &res); err != nil {
		return err
	}
	return printMutation(out, asJSON, res)
}

func runDns(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 || args[0] != "set" {
		return usageErrorf("usage: netlock ctl dns set --mode <SYSTEM_DEFAULT|OFF|LOCKED_HOST> [--host ...] [--group default]")
	}
	fs := flag.NewFlagSet("dns set", flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	mode := fs.String("mode", "", "DNS mode (SYSTEM_DEFAULT, OFF, LOCKED_HOST)")
	host := fs.String("host", "", "DoT hostname for LOCKED_HOST")
	if _, err := parseFlagsInterspersed(fs, args[1:]); err != nil {
		return err
	}
	if strings.TrimSpace(*mode) == "" {
		return usageErrorf("--mode is required")
	}
	req := model.DnsConfig{Mode: model.DnsMode(strings.ToUpper(strings.TrimSpace(*mode))), Hostname: *host}
	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/dns"
	var res model.MutationResult
	if err := c.SendJSON(http.MethodPut, path, req, &res); err != nil {
		return err
	}
	return printMutation(out, asJSON, res)
}

func runHardening(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 || args[0] != "set" {
		return usageErrorf("usage: netlock ctl hardening set [--group default] [--lock-vpn=true|false] ...")
	}
	fs := flag.NewFlagSet("hardening set", flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	lockVpn := fs.Bool("lock-vpn", false, "Lock VPN settings")
	lockDns := fs.Bool("lock-dns", false, "Lock Private DNS")
	lockTime := fs.Bool("lock-time", false, "Lock date & time")
	safeBoot := fs.Bool("block-safe-boot", false, "Block safe boot")
	addUser := fs.Bool("block-add-user", false, "Block adding users")
	debugging := fs.Bool("block-debugging", false, "Block USB debugging")
	factoryReset := fs.Bool("block-factory-reset", false, "Block factory reset")

	if _, err := parseFlagsInterspersed(fs, args[1:]); err != nil {
		return err
	}
	visited := map[string]bool{}
	fs.Visit(func(f *flag.Flag) { visited[f.Name] = true })

	var grp model.Group
	if err := c.GetJSON("/v2/admin/groups/"+url.PathEscape(*group), &grp); err != nil {
		return err
	}
	h := grp.Policy.Hardening
	if visited["lock-vpn"] {
		h.LockVpn = *lockVpn
	}
	if visited["lock-dns"] {
		h.LockPrivateDns = *lockDns
	}
	if visited["lock-time"] {
		h.LockDateTime = *lockTime
	}
	if visited["block-safe-boot"] {
		h.BlockSafeBoot = *safeBoot
	}
	if visited["block-add-user"] {
		h.BlockAddUser = *addUser
	}
	if visited["block-debugging"] {
		h.BlockDebugging = *debugging
	}
	if visited["block-factory-reset"] {
		h.BlockFactoryReset = *factoryReset
	}

	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/hardening"
	var res model.MutationResult
	if err := c.SendJSON(http.MethodPut, path, h, &res); err != nil {
		return err
	}
	return printMutation(out, asJSON, res)
}

func runApps(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 {
		return usageErrorf("usage: netlock ctl apps <list|add|remove|replace> [--group default] [pkg...]")
	}
	sub := args[0]
	fs := flag.NewFlagSet("apps "+sub, flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	pkgs, err := parseFlagsInterspersed(fs, args[1:])
	if err != nil {
		return err
	}

	if sub == "list" {
		var grp model.Group
		if err := c.GetJSON("/v2/admin/groups/"+url.PathEscape(*group), &grp); err != nil {
			return err
		}
		if asJSON {
			return printJSON(out, grp.Policy.AllowedPackages)
		}
		for _, pkg := range grp.Policy.AllowedPackages {
			fmt.Fprintln(out, pkg)
		}
		return nil
	}

	if sub != "add" && sub != "remove" && sub != "replace" {
		return usageErrorf("unknown apps subcommand %q", sub)
	}
	if (sub == "add" || sub == "remove") && len(pkgs) == 0 {
		return usageErrorf("at least one package name is required")
	}
	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/apps"
	var res model.MutationResult
	if err := c.SendJSON(http.MethodPut, path, model.SetAppsRequest{Mode: sub, Packages: pkgs}, &res); err != nil {
		return err
	}
	return printMutation(out, asJSON, res)
}

func runSuspended(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 {
		return usageErrorf("usage: netlock ctl suspended <list|add|remove|replace> [--group default] [pkg...]")
	}
	sub := args[0]
	fs := flag.NewFlagSet("suspended "+sub, flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	pkgs, err := parseFlagsInterspersed(fs, args[1:])
	if err != nil {
		return err
	}

	if sub == "list" {
		var grp model.Group
		if err := c.GetJSON("/v2/admin/groups/"+url.PathEscape(*group), &grp); err != nil {
			return err
		}
		if asJSON {
			return printJSON(out, grp.Policy.SuspendedPackages)
		}
		if len(grp.Policy.SuspendedPackages) == 0 {
			fmt.Fprintln(out, "(none)")
			return nil
		}
		for _, pkg := range grp.Policy.SuspendedPackages {
			fmt.Fprintln(out, pkg)
		}
		return nil
	}

	if sub != "add" && sub != "remove" && sub != "replace" {
		return usageErrorf("unknown suspended subcommand %q", sub)
	}
	if (sub == "add" || sub == "remove") && len(pkgs) == 0 {
		return usageErrorf("at least one package name is required")
	}
	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/suspended-apps"
	var res model.MutationResult
	if err := c.SendJSON(http.MethodPut, path, model.SetAppsRequest{Mode: sub, Packages: pkgs}, &res); err != nil {
		return err
	}
	return printMutation(out, asJSON, res)
}

func runLock(c *Client, args []string, asJSON bool, out io.Writer) error {
	fs := flag.NewFlagSet("lock", flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	focus := fs.Bool("focus", false, "Also freeze non-essential apps (Focus mode)")
	noEssential := fs.Bool("no-essential", false, "Block essential apps as well")
	reason := fs.String("reason", "", "Optional reason recorded in audit log")
	pos, err := parseFlagsInterspersed(fs, args)
	if err != nil {
		return err
	}
	if len(pos) != 1 {
		return usageErrorf("usage: netlock ctl lock <minutes> [--group default] [--focus] [--no-essential] [--reason \"...\"]")
	}
	mins, err := strconv.Atoi(pos[0])
	if err != nil || mins < 1 || mins > model.MaxKillSwitchMinutes {
		return usageErrorf("minutes must be an integer between 1 and %d", model.MaxKillSwitchMinutes)
	}
	allowEss := !*noEssential
	req := model.SetKillSwitchRequest{
		DurationMinutes:     mins,
		AllowEssentialApps:  &allowEss,
		SuspendNonEssential: *focus,
		Reason:              *reason,
	}
	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/kill-switch"
	var res model.MutationResult
	if err := c.SendJSON(http.MethodPost, path, req, &res); err != nil {
		return err
	}
	return printMutation(out, asJSON, res)
}

func formatLockSummary(ks model.RemoteKillSwitch, nowMs int64) string {
	if ks.ExpiresAtMs <= nowMs {
		return ""
	}
	mode := "lock"
	if ks.SuspendNonEssential {
		mode = "focus"
	}
	remMin := (ks.ExpiresAtMs - nowMs + 59_999) / 60_000
	if !ks.AllowEssentialApps {
		return fmt.Sprintf("  %s=%dm(no-essential)", mode, remMin)
	}
	return fmt.Sprintf("  %s=%dm", mode, remMin)
}

func runSchedule(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 {
		return usageErrorf("usage: netlock ctl schedule <list|add|edit|set|enable|disable|delete> ...")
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
			fmt.Fprintf(out, "%-12s  name=%q  enabled=%v  %02d:%02d-%02d:%02d  days=%v  internet=%v  essential=%v  suspend=%v  apps=%d  expires=%s\n",
				s.Id, s.Name, s.Enabled, s.StartMin/60, s.StartMin%60, s.EndMin/60, s.EndMin%60,
				s.DaysOfWeek, s.BlockAllInternet, s.AllowEssentialApps, s.SuspendNonEssential, len(s.BlockedPackages), formatDateMs(s.ExpiresAtMs))
		}
		return nil

	case "add", "edit", "set":
		fs := flag.NewFlagSet("schedule "+sub, flag.ContinueOnError)
		group := fs.String("group", model.DefaultGroupId, "Target group ID")
		id := fs.String("id", "", "Schedule ID")
		name := fs.String("name", "", "Schedule display name")
		daysRaw := fs.String("days", "", "Days (daily, weekdays, weekends, mon,tue,... or 1,2,...)")
		startRaw := fs.String("start", "", "Start time HH:MM")
		endRaw := fs.String("end", "", "End time HH:MM")
		internet := fs.Bool("internet", true, "Block whole internet")
		essential := fs.Bool("essential", true, "Allow essential apps during internet block")
		suspendOthers := fs.Bool("suspend-others", false, "Suspend all non-essential apps while active")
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
			if visited["internet"] {
				sched.BlockAllInternet = *internet
			}
			if visited["essential"] {
				sched.AllowEssentialApps = *essential
			}
			if visited["suspend-others"] {
				sched.SuspendNonEssential = *suspendOthers
			}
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
			sched = model.Schedule{
				Id:                  strings.TrimSpace(*id),
				Name:                strings.TrimSpace(*name),
				Enabled:             *enabled,
				DaysOfWeek:          days,
				StartMin:            startMin,
				EndMin:              endMin,
				BlockAllInternet:    *internet,
				AllowEssentialApps:  *essential,
				SuspendNonEssential: *suspendOthers,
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

func runPending(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 {
		return usageErrorf("usage: netlock ctl pending <list|cancel> ...")
	}
	sub := args[0]
	fs := flag.NewFlagSet("pending "+sub, flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	pos, err := parseFlagsInterspersed(fs, args[1:])
	if err != nil {
		return err
	}

	switch sub {
	case "list":
		var list []model.PendingChange
		if err := c.GetJSON("/v2/admin/groups/"+url.PathEscape(*group)+"/pending", &list); err != nil {
			return err
		}
		if asJSON {
			return printJSON(out, list)
		}
		if len(list) == 0 {
			fmt.Fprintln(out, "No pending changes.")
			return nil
		}
		for i, p := range list {
			eff := "queued"
			if p.EffectiveAtMs != nil {
				eff = formatMs(*p.EffectiveAtMs)
			}
			fmt.Fprintf(out, "#%d  %-18s  %-9s  effective=%-19s  %s\n", i+1, p.Id, p.Status, eff, p.Summary)
		}
		return nil

	case "cancel":
		if len(pos) != 1 {
			return usageErrorf("usage: netlock ctl pending cancel <pending-id> [--group default]")
		}
		path := "/v2/admin/groups/" + url.PathEscape(*group) + "/pending/" + url.PathEscape(pos[0])
		var res model.MutationResult
		if err := c.SendJSON(http.MethodDelete, path, nil, &res); err != nil {
			return err
		}
		return printMutation(out, asJSON, res)

	default:
		return usageErrorf("unknown pending subcommand %q", sub)
	}
}

func runAudit(c *Client, args []string, asJSON bool, out io.Writer) error {
	fs := flag.NewFlagSet("audit", flag.ContinueOnError)
	group := fs.String("group", "", "Optional group ID filter")
	tail := fs.Int("tail", 20, "Max recent events")
	if _, err := parseFlagsInterspersed(fs, args); err != nil {
		return err
	}

	q := url.Values{}
	if strings.TrimSpace(*group) != "" {
		q.Set("group", strings.TrimSpace(*group))
	}
	q.Set("limit", strconv.Itoa(*tail))

	var resp model.AuditResponse
	if err := c.GetJSON("/v2/admin/audit?"+q.Encode(), &resp); err != nil {
		return err
	}
	if asJSON {
		return printJSON(out, resp)
	}
	for _, ev := range resp.Events {
		fmt.Fprintf(out, "%s  %-22s  %-10s  %-16s  %-9s  %s\n",
			formatMs(ev.TimestampMs), ev.Actor, ev.GroupId, ev.Action, ev.Outcome, ev.Detail)
	}
	return nil
}

func extractGlobalFlags(args []string) (serverURL, token string, asJSON bool, rest []string, err error) {
	serverURL = strings.TrimSpace(os.Getenv("NETLOCK_SERVER"))
	if serverURL == "" {
		serverURL = DefaultServerURL
	}
	token = strings.TrimSpace(os.Getenv("NETLOCK_ADMIN_TOKEN"))

	for i := 0; i < len(args); i++ {
		arg := args[i]
		switch {
		case arg == "--json":
			asJSON = true
		case strings.HasPrefix(arg, "--server="):
			serverURL = strings.TrimPrefix(arg, "--server=")
		case arg == "--server":
			if i+1 >= len(args) {
				return "", "", false, nil, usageErrorf("missing value for --server")
			}
			i++
			serverURL = args[i]
		case strings.HasPrefix(arg, "--token="):
			token = strings.TrimPrefix(arg, "--token=")
		case arg == "--token":
			if i+1 >= len(args) {
				return "", "", false, nil, usageErrorf("missing value for --token")
			}
			i++
			token = args[i]
		default:
			rest = append(rest, arg)
		}
	}
	return serverURL, token, asJSON, rest, nil
}

type boolFlag interface {
	IsBoolFlag() bool
}

func parseFlagsInterspersed(fs *flag.FlagSet, args []string) ([]string, error) {
	fs.SetOutput(io.Discard)
	var flagArgs []string
	var posArgs []string

	for i := 0; i < len(args); i++ {
		arg := args[i]
		if arg == "--" {
			posArgs = append(posArgs, args[i+1:]...)
			break
		}
		if !strings.HasPrefix(arg, "-") || arg == "-" {
			posArgs = append(posArgs, arg)
			continue
		}
		flagArgs = append(flagArgs, arg)
		name := strings.TrimLeft(arg, "-")
		if strings.Contains(name, "=") {
			continue
		}
		f := fs.Lookup(name)
		if f == nil {
			continue
		}
		if bf, ok := f.Value.(boolFlag); ok && bf.IsBoolFlag() {
			continue
		}
		if i+1 < len(args) {
			i++
			flagArgs = append(flagArgs, args[i])
		}
	}
	if err := fs.Parse(flagArgs); err != nil {
		return nil, usageErrorf("%v", err)
	}
	posArgs = append(posArgs, fs.Args()...)
	return posArgs, nil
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

func printJSON(out io.Writer, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	_, err = fmt.Fprintln(out, string(data))
	return err
}

func printMutation(out io.Writer, asJSON bool, res model.MutationResult) error {
	if asJSON {
		return printJSON(out, res)
	}
	if res.Pending != nil {
		eff := "queued"
		if res.Pending.EffectiveAtMs != nil {
			eff = formatMs(*res.Pending.EffectiveAtMs)
		}
		fmt.Fprintf(out, "[%s] %s (id=%s, effective=%s, rev=%d)\n",
			res.Outcome, res.Message, res.Pending.Id, eff, res.GroupRevision)
		return nil
	}
	fmt.Fprintf(out, "[%s] %s (rev=%d)\n", res.Outcome, res.Message, res.GroupRevision)
	return nil
}

func formatMs(ms int64) string {
	if ms <= 0 {
		return "-"
	}
	return time.UnixMilli(ms).Local().Format("2006-01-02 15:04:05")
}

func formatDateMs(ms int64) string {
	if ms <= 0 {
		return "-"
	}
	return time.UnixMilli(ms).Local().Format("2006-01-02")
}

func sortedGroupIds(m map[string]*model.Group) []string {
	ids := make([]string, 0, len(m))
	for id := range m {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	return ids
}

func sortedDeviceIds(m map[string]*model.Device) []string {
	ids := make([]string, 0, len(m))
	for id := range m {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	return ids
}

func printUsage(w io.Writer) {
	fmt.Fprintln(w, "Usage: netlock ctl [--server URL] [--token TOKEN] [--json] <status|group|device|delay|lan|dns|hardening|apps|suspended|lock|schedule|pending|audit> ...")
	fmt.Fprintln(w, "  suspended <list|add|remove|replace> [--group default] [pkg...]")
	fmt.Fprintln(w, "  lock <minutes> [--group default] [--focus] [--no-essential] [--reason \"...\"]")
}
