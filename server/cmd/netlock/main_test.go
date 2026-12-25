package main

import (
	"bytes"
	"netlock/server/internal/auth"
	"netlock/server/internal/store"
	"strings"
	"testing"
)

func TestPasswordSetAndClearCLI(t *testing.T) {
	dir := t.TempDir()

	// Mismatched confirmation fails with exit code 1.
	var out, errOut bytes.Buffer
	code := runWithInput(
		[]string{"password", "set", "--data-dir", dir},
		strings.NewReader("valid-pass-1\nvalid-pass-2\n"),
		&out, &errOut,
	)
	if code != 1 {
		t.Fatalf("mismatch code = %d, want 1 (stderr=%q)", code, errOut.String())
	}

	// Short password fails with exit code 1.
	out.Reset()
	errOut.Reset()
	code = runWithInput(
		[]string{"password", "set", "--data-dir", dir},
		strings.NewReader("short\nshort\n"),
		&out, &errOut,
	)
	if code != 1 {
		t.Fatalf("short code = %d, want 1 (stderr=%q)", code, errOut.String())
	}

	// Matching valid password persists verifiable PBKDF2 hash.
	out.Reset()
	errOut.Reset()
	code = runWithInput(
		[]string{"password", "set", "--data-dir", dir},
		strings.NewReader("my-secret-pw\nmy-secret-pw\n"),
		&out, &errOut,
	)
	if code != 0 {
		t.Fatalf("set code = %d, want 0 (stderr=%q)", code, errOut.String())
	}

	st, err := store.NewJSONStore(dir)
	if err != nil {
		t.Fatalf("NewJSONStore: %v", err)
	}
	cfg, err := st.LoadConfig("America/Vancouver")
	if err != nil {
		t.Fatalf("LoadConfig: %v", err)
	}
	if !auth.VerifyPassword("my-secret-pw", cfg.AdminPasswordHash) {
		t.Fatalf("saved hash did not verify password: %q", cfg.AdminPasswordHash)
	}

	// Clear removes hash cleanly.
	out.Reset()
	errOut.Reset()
	code = runWithInput(
		[]string{"password", "clear", "--data-dir", dir},
		strings.NewReader(""),
		&out, &errOut,
	)
	if code != 0 {
		t.Fatalf("clear code = %d, want 0 (stderr=%q)", code, errOut.String())
	}
	cfg2, err := st.LoadConfig("America/Vancouver")
	if err != nil {
		t.Fatalf("LoadConfig after clear: %v", err)
	}
	if cfg2.AdminPasswordHash != "" {
		t.Fatalf("expected empty AdminPasswordHash after clear, got %q", cfg2.AdminPasswordHash)
	}
}
