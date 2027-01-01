package cli

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"netlock/server/internal/model"
	"netlock/server/internal/policy"
	"os"
	"sort"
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
	case "restricted":
		return runRestricted(c, args, asJSON, out)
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
		fmt.Fprintf(out, "  %-14s  delay=%dm  schedules=%d  pending=%d  lan=%v  restricted=%d  suspended=%d%s  tz=%s\n",
			g.Id, g.Policy.DelayMinutes, len(g.Policy.Schedules), len(g.PendingQueue),
			g.Policy.AllowLan, len(g.Policy.RestrictedPackages), len(g.Policy.SuspendedPackages), lockStr, g.Timezone)
	}

	fmt.Fprintf(out, "\nDEVICES (%d):\n", len(resp.Devices))
	for _, id := range sortedDeviceIds(resp.Devices) {
		d := resp.Devices[id]
		fmt.Fprintf(out, "  %-14s  id=%-20s  group=%-12s  ver=%-8s  seen=%s\n",
			d.Name, d.Id, d.GroupId, d.AppVersion, formatMs(d.LastSeenMs))
	}
	return nil
}

func parseCLISuspendScope(raw string) (model.SuspendMode, error) {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "", "custom":
		return model.SuspendModeCustom, nil
	case "non-essential", "non_essential":
		return model.SuspendModeNonEssential, nil
	case "all":
		return model.SuspendModeAll, nil
	default:
		return "", usageErrorf("invalid --scope %q (use custom, non-essential, or all)", raw)
	}
}

func resolveModeFlags(
	lockF, focusF, blackoutF, freezeF, noEssF bool,
	scopeRaw string,
	isEdit bool,
	visited map[string]bool,
	curBlockNet, curAllowEss, curSuspend bool,
	curScope model.SuspendMode,
) (blockNet, allowEss, suspend bool, scope model.SuspendMode, err error) {
	modeCount := 0
	if lockF {
		modeCount++
	}
	if focusF {
		modeCount++
	}
	if blackoutF {
		modeCount++
	}
	if freezeF {
		modeCount++
	}
	if modeCount > 1 {
		return false, false, false, "", usageErrorf("choose at most one of --lock, --focus, --blackout, --freeze")
	}

	parsedScope, err := parseCLISuspendScope(scopeRaw)
	if err != nil {
		return false, false, false, "", err
	}

	if curScope == "" {
		curScope = model.SuspendModeCustom
	}

	if !isEdit {
		switch {
		case blackoutF:
			if visited["no-essential"] && !noEssF {
				return false, false, false, "", usageErrorf("--blackout cannot be combined with --no-essential=false")
			}
			return true, false, true, parsedScope, nil
		case freezeF:
			if noEssF {
				return false, false, false, "", usageErrorf("--freeze cannot be combined with --no-essential")
			}
			return false, true, true, parsedScope, nil
		case focusF:
			return true, !noEssF, true, parsedScope, nil
		default:
			if parsedScope != model.SuspendModeCustom {
				return false, false, false, "", usageErrorf("--scope requires --focus, --blackout, or --freeze")
			}
			return true, !noEssF, false, model.SuspendModeCustom, nil
		}
	}

	blockNet, allowEss, suspend, scope = curBlockNet, curAllowEss, curSuspend, curScope
	switch {
	case blackoutF:
		if visited["no-essential"] && !noEssF {
			return false, false, false, "", usageErrorf("--blackout cannot be combined with --no-essential=false")
		}
		blockNet, allowEss, suspend = true, false, true
		if visited["scope"] {
			scope = parsedScope
		}
	case freezeF:
		if visited["no-essential"] && noEssF {
			return false, false, false, "", usageErrorf("--freeze cannot be combined with --no-essential")
		}
		blockNet, allowEss, suspend = false, true, true
		if visited["scope"] {
			scope = parsedScope
		}
	case focusF:
		blockNet, suspend = true, true
		if visited["no-essential"] {
			allowEss = !noEssF
		} else if !curBlockNet {
			allowEss = true
		}
		if visited["scope"] {
			scope = parsedScope
		}
	case lockF:
		blockNet, suspend, scope = true, false, model.SuspendModeCustom
		if visited["no-essential"] {
			allowEss = !noEssF
		} else if !curBlockNet {
			allowEss = true
		}
		if visited["scope"] && parsedScope != model.SuspendModeCustom {
			return false, false, false, "", usageErrorf("--scope requires --focus, --blackout, or --freeze")
		}
	default:
		if visited["no-essential"] {
			if !blockNet && noEssF {
				return false, false, false, "", usageErrorf("--no-essential cannot be combined with freeze mode")
			}
			allowEss = !noEssF
		}
		if visited["scope"] {
			if !suspend && parsedScope != model.SuspendModeCustom {
				return false, false, false, "", usageErrorf("--scope requires --focus, --blackout, or --freeze")
			}
			scope = parsedScope
		}
	}
	if !suspend {
		scope = model.SuspendModeCustom
	}
	return blockNet, allowEss, suspend, scope, nil
}

func formatLockSummary(ks model.RemoteKillSwitch, nowMs int64) string {
	mode := policy.KillSwitchMode(ks, nowMs)
	if mode == "" {
		return ""
	}
	remMin := (ks.ExpiresAtMs - nowMs + 59_999) / 60_000
	if mode == "lock" && !ks.AllowEssentialApps {
		return fmt.Sprintf("  lock=%dm(no-essential)", remMin)
	}
	if ks.SuspendNonEssential && ks.SuspendScope != "" && ks.SuspendScope != model.SuspendModeCustom {
		return fmt.Sprintf("  %s=%dm(%s)", mode, remMin, ks.SuspendScope)
	}
	return fmt.Sprintf("  %s=%dm", mode, remMin)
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
	fmt.Fprintln(w, "Usage: netlock ctl [--server URL] [--token TOKEN] [--json] <status|group|device|delay|lan|dns|hardening|restricted|suspended|lock|schedule|pending|audit> ...")
	fmt.Fprintln(w, "  restricted <list|add|remove|replace> [--group default] [pkg...]")
	fmt.Fprintln(w, "  suspended <list|add|remove|replace> [--group default] [pkg...]")
	fmt.Fprintln(w, "  lock <minutes> [--group default] [--lock|--focus|--blackout|--freeze] [--scope custom|non-essential|all] [--no-essential] [--reason \"...\"]")
	fmt.Fprintln(w, "  schedule <list|add|edit|enable|disable|delete> [--lock|--focus|--blackout|--freeze] [--scope custom|non-essential|all] [--no-essential] ...")
}
