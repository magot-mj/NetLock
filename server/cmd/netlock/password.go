package main

import (
	"bufio"
	"errors"
	"flag"
	"fmt"
	"io"
	"netlock/server/internal/auth"
	"netlock/server/internal/store"
	"os"
	"strings"
	"syscall"
	"unsafe"
)

func runPassword(args []string, stdin io.Reader, stdout, stderr io.Writer) error {
	if len(args) == 0 {
		return errors.New("usage: netlock password <set|clear> [--data-dir ...]")
	}
	sub := args[0]
	fs := flag.NewFlagSet("password "+sub, flag.ContinueOnError)
	fs.SetOutput(stderr)
	dataDir := fs.String("data-dir", defaultDataDir(), "Directory for config.json")
	if err := fs.Parse(args[1:]); err != nil {
		return err
	}

	st, err := store.NewJSONStore(*dataDir)
	if err != nil {
		return err
	}
	cfg, err := st.LoadConfig(detectSystemTimezone())
	if err != nil {
		return err
	}

	switch sub {
	case "set":
		reader := bufio.NewReader(stdin)
		pw1, err := readSecret(stdin, reader, stdout, "New password: ")
		if err != nil {
			return err
		}
		pw2, err := readSecret(stdin, reader, stdout, "Confirm password: ")
		if err != nil {
			return err
		}
		if pw1 != pw2 {
			return errors.New("passwords do not match")
		}
		hash, err := auth.HashPassword(pw1)
		if err != nil {
			return err
		}
		cfg.AdminPasswordHash = hash
		if err := st.SaveConfig(cfg); err != nil {
			return err
		}
		fmt.Fprintln(stdout, "Admin password updated. Restart netlock serve (e.g. systemctl --user restart netlock-sync.service) to apply.")
		return nil

	case "clear":
		cfg.AdminPasswordHash = ""
		if err := st.SaveConfig(cfg); err != nil {
			return err
		}
		fmt.Fprintln(stdout, "Admin password cleared. Restart netlock serve to apply.")
		return nil

	default:
		return fmt.Errorf("unknown password subcommand %q (use set or clear)", sub)
	}
}

func readSecret(raw io.Reader, buf *bufio.Reader, promptOut io.Writer, prompt string) (string, error) {
	if f, ok := raw.(*os.File); ok {
		fd := int(f.Fd())
		var oldState syscall.Termios
		_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), uintptr(syscall.TCGETS), uintptr(unsafe.Pointer(&oldState)))
		if errno == 0 {
			fmt.Fprint(promptOut, prompt)
			newState := oldState
			newState.Lflag &^= syscall.ECHO
			_, _, _ = syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), uintptr(syscall.TCSETS), uintptr(unsafe.Pointer(&newState)))
			defer func() {
				_, _, _ = syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), uintptr(syscall.TCSETS), uintptr(unsafe.Pointer(&oldState)))
				fmt.Fprintln(promptOut)
			}()
			line, err := buf.ReadString('\n')
			if err != nil && !errors.Is(err, io.EOF) {
				return "", err
			}
			return strings.TrimRight(line, "\r\n"), nil
		}
	}

	line, err := buf.ReadString('\n')
	if err != nil && !errors.Is(err, io.EOF) {
		return "", err
	}
	return strings.TrimRight(line, "\r\n"), nil
}
