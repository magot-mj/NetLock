package cli

import (
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"netlock/server/internal/model"
	"netlock/server/internal/policy"
	"strings"
	"time"
)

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
		fmt.Fprintf(out, "Restricted Apps (%d): %s\n", len(grp.Policy.RestrictedPackages), strings.Join(grp.Policy.RestrictedPackages, ", "))
		fmt.Fprintf(out, "Suspended Apps (%d): %s\n", len(grp.Policy.SuspendedPackages), strings.Join(grp.Policy.SuspendedPackages, ", "))
		nowMs := time.Now().UnixMilli()
		if rawMode := policy.KillSwitchMode(grp.Policy.RemoteKillSwitch, nowMs); rawMode != "" {
			ks := grp.Policy.RemoteKillSwitch
			mode := strings.ToUpper(rawMode[:1]) + rawMode[1:]
			remMin := (ks.ExpiresAtMs - nowMs + 59_999) / 60_000
			scopePart := ""
			if ks.SuspendNonEssential && ks.SuspendScope != "" {
				scopePart = fmt.Sprintf("  |  scope=%s", ks.SuspendScope)
			}
			fmt.Fprintf(out, "Quick Lock: %s  |  remaining=%dm  |  until=%s  |  internet=%v  |  allowEssential=%v%s  |  reason=%q\n",
				mode, remMin, formatMs(ks.ExpiresAtMs), ks.BlockAllInternet, ks.AllowEssentialApps, scopePart, ks.Reason)
		} else {
			fmt.Fprintln(out, "Quick Lock: off")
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
