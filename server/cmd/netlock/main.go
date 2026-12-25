package main

import (
	"context"
	"flag"
	"fmt"
	"io"
	"netlock/server/internal/api"
	"netlock/server/internal/auth"
	"netlock/server/internal/cli"
	"netlock/server/internal/store"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
)

const version = "2.1.0"

func main() {
	os.Exit(run(os.Args[1:], os.Stdout, os.Stderr))
}

func run(args []string, stdout, stderr io.Writer) int {
	return runWithInput(args, os.Stdin, stdout, stderr)
}

func runWithInput(args []string, stdin io.Reader, stdout, stderr io.Writer) int {
	if len(args) == 0 {
		printRootUsage(stderr)
		return 2
	}

	switch args[0] {
	case "serve":
		if err := runServe(args[1:], stdout, stderr); err != nil {
			fmt.Fprintln(stderr, "error:", err)
			return 1
		}
		return 0
	case "ctl":
		return cli.Run(args[1:], stdout, stderr)
	case "password":
		if err := runPassword(args[1:], stdin, stdout, stderr); err != nil {
			fmt.Fprintln(stderr, "error:", err)
			return 1
		}
		return 0
	case "version", "--version", "-v":
		fmt.Fprintf(stdout, "netlock v%s\n", version)
		return 0
	case "help", "--help", "-h":
		printRootUsage(stdout)
		return 0
	default:
		fmt.Fprintf(stderr, "error: unknown command %q\n", args[0])
		printRootUsage(stderr)
		return 2
	}
}

func runServe(args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	fs.SetOutput(stderr)

	dataDir := fs.String("data-dir", defaultDataDir(), "Directory for config.json, state.json, and audit.jsonl")
	listenLocal := fs.String("listen-local", "127.0.0.1:8765", "Loopback bind address")
	listenTailscale := fs.String("listen-tailscale", "", "Optional Tailscale bind address (e.g. 100.106.217.111:8765)")
	tz := fs.String("tz", detectSystemTimezone(), "Default IANA timezone")
	tsSock := fs.String("tailscale-sock", auth.DefaultTailscaleSockPath, "Path to tailscaled Unix socket")

	if err := fs.Parse(args); err != nil {
		return err
	}

	st, err := store.NewJSONStore(*dataDir)
	if err != nil {
		return err
	}
	cfg, err := st.LoadConfig(*tz)
	if err != nil {
		return err
	}

	resolver := auth.NewTailscaleWhoisResolver(*tsSock)
	guard := auth.NewGuard(cfg.AdminToken, cfg.TrustedAdminNodes, resolver)
	guard.SetPasswordHash(cfg.AdminPasswordHash)

	srv, err := api.NewServer(st, guard, cfg.DefaultTimezone, nil)
	if err != nil {
		return err
	}

	var addrs []string
	if strings.TrimSpace(*listenLocal) != "" {
		addrs = append(addrs, strings.TrimSpace(*listenLocal))
	}
	if strings.TrimSpace(*listenTailscale) != "" {
		addrs = append(addrs, strings.TrimSpace(*listenTailscale))
	}

	fmt.Fprintf(stdout, "netlock v%s serving on %s (data=%s, tz=%s, trusted=%v)\n",
		version, strings.Join(addrs, ", "), *dataDir, cfg.DefaultTimezone, cfg.TrustedAdminNodes)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	return srv.Run(ctx, addrs)
}

func defaultDataDir() string {
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		return ".netlock-data"
	}
	return filepath.Join(home, ".local", "share", "netlock")
}

func detectSystemTimezone() string {
	if envTZ := strings.TrimSpace(os.Getenv("TZ")); envTZ != "" {
		return envTZ
	}
	if target, err := os.Readlink("/etc/localtime"); err == nil {
		if _, tz, ok := strings.Cut(target, "zoneinfo/"); ok && tz != "" {
			return tz
		}
	}
	return "UTC"
}

func printRootUsage(w io.Writer) {
	fmt.Fprintln(w, "Usage: netlock <serve|ctl|password|version> [options]")
}
