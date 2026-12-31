package cli

import (
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"netlock/server/internal/model"
	"strconv"
	"strings"
)

func runRestricted(c *Client, args []string, asJSON bool, out io.Writer) error {
	if len(args) == 0 {
		return usageErrorf("usage: netlock ctl restricted <list|add|remove|replace> [--group default] [pkg...]")
	}
	sub := args[0]
	fs := flag.NewFlagSet("restricted "+sub, flag.ContinueOnError)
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
			return printJSON(out, grp.Policy.RestrictedPackages)
		}
		if len(grp.Policy.RestrictedPackages) == 0 {
			fmt.Fprintln(out, "(none)")
			return nil
		}
		for _, pkg := range grp.Policy.RestrictedPackages {
			fmt.Fprintln(out, pkg)
		}
		return nil
	}

	if sub != "add" && sub != "remove" && sub != "replace" {
		return usageErrorf("unknown restricted subcommand %q", sub)
	}
	if (sub == "add" || sub == "remove") && len(pkgs) == 0 {
		return usageErrorf("at least one package name is required")
	}
	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/restricted-apps"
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
