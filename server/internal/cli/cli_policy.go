package cli

import (
	"flag"
	"io"
	"net/http"
	"net/url"
	"netlock/server/internal/model"
	"strconv"
	"strings"
)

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

func runLock(c *Client, args []string, asJSON bool, out io.Writer) error {
	fs := flag.NewFlagSet("lock", flag.ContinueOnError)
	group := fs.String("group", model.DefaultGroupId, "Target group ID")
	lockF := fs.Bool("lock", false, "Block internet only (default)")
	focus := fs.Bool("focus", false, "Block internet and suspend apps")
	blackout := fs.Bool("blackout", false, "Block all internet (including essential) and suspend apps")
	freeze := fs.Bool("freeze", false, "Suspend apps without blocking internet")
	scopeRaw := fs.String("scope", "custom", "Suspend scope for --focus/--blackout/--freeze (custom, non-essential, all)")
	noEssential := fs.Bool("no-essential", false, "Block essential apps as well")
	reason := fs.String("reason", "", "Optional reason recorded in audit log")
	pos, err := parseFlagsInterspersed(fs, args)
	if err != nil {
		return err
	}
	if len(pos) != 1 {
		return usageErrorf("usage: netlock ctl lock <minutes> [--group default] [--lock|--focus|--blackout|--freeze] [--scope custom|non-essential|all] [--no-essential] [--reason \"...\"]")
	}
	visited := map[string]bool{}
	fs.Visit(func(f *flag.Flag) { visited[f.Name] = true })
	blockNet, allowEss, suspend, parsedScope, err := resolveModeFlags(
		*lockF, *focus, *blackout, *freeze, *noEssential, *scopeRaw,
		false, visited, true, true, false, model.SuspendModeCustom,
	)
	if err != nil {
		return err
	}
	mins, err := strconv.Atoi(pos[0])
	if err != nil || mins < 1 || mins > model.MaxKillSwitchMinutes {
		return usageErrorf("minutes must be an integer between 1 and %d", model.MaxKillSwitchMinutes)
	}
	req := model.SetKillSwitchRequest{
		DurationMinutes:     mins,
		BlockAllInternet:    &blockNet,
		AllowEssentialApps:  &allowEss,
		SuspendNonEssential: suspend,
		SuspendScope:        parsedScope,
		Reason:              *reason,
	}
	path := "/v2/admin/groups/" + url.PathEscape(*group) + "/kill-switch"
	var res model.MutationResult
	if err := c.SendJSON(http.MethodPost, path, req, &res); err != nil {
		return err
	}
	return printMutation(out, asJSON, res)
}
