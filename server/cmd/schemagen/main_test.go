package main

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestGenerateRealSchemaValidAndDeterministic(t *testing.T) {
	schemaPath := filepath.Join("..", "..", "..", "spec", "schema.json")
	raw, err := os.ReadFile(schemaPath)
	if err != nil {
		t.Fatalf("read schema: %v", err)
	}
	var spec Schema
	if err := json.Unmarshal(raw, &spec); err != nil {
		t.Fatalf("parse schema: %v", err)
	}

	go1, kt1, err := Generate(spec)
	if err != nil {
		t.Fatalf("first generate failed: %v", err)
	}
	go2, kt2, err := Generate(spec)
	if err != nil {
		t.Fatalf("second generate failed: %v", err)
	}

	if !bytes.Equal(go1, go2) {
		t.Fatal("Go output is not deterministic")
	}
	if !bytes.Equal(kt1, kt2) {
		t.Fatal("Kotlin output is not deterministic")
	}
	if !strings.HasPrefix(string(go1), "// Code generated") {
		t.Fatal("Go output missing generated header")
	}
	if !strings.HasPrefix(string(kt1), "// Code generated") {
		t.Fatal("Kotlin output missing generated header")
	}
	if !strings.Contains(string(go1), "type GroupPolicy struct") {
		t.Fatal("Go output missing GroupPolicy struct")
	}
	if !strings.Contains(string(kt1), "data class GroupPolicy(") {
		t.Fatal("Kotlin output missing GroupPolicy data class")
	}
}

func TestValidateRejectsInvalidSchema(t *testing.T) {
	cases := []struct {
		name string
		spec Schema
	}{
		{
			name: "missing goPackage",
			spec: Schema{KotlinPackage: "com.example"},
		},
		{
			name: "empty enum",
			spec: Schema{
				GoPackage:     "model",
				KotlinPackage: "com.example",
				Enums:         []EnumDef{{Name: "Mode"}},
			},
		},
		{
			name: "duplicate struct name",
			spec: Schema{
				GoPackage:     "model",
				KotlinPackage: "com.example",
				Structs: []StructDef{
					{Name: "Item", Fields: []FieldDef{{Name: "id", Type: "string"}}},
					{Name: "Item", Fields: []FieldDef{{Name: "id", Type: "string"}}},
				},
			},
		},
		{
			name: "unknown field type",
			spec: Schema{
				GoPackage:     "model",
				KotlinPackage: "com.example",
				Structs: []StructDef{
					{Name: "Item", Fields: []FieldDef{{Name: "x", Type: "float128"}}},
				},
			},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if err := Validate(tc.spec); err == nil {
				t.Fatalf("expected validation error for %s, got nil", tc.name)
			}
		})
	}
}

func TestCheckModeDetectsFreshAndStaleFiles(t *testing.T) {
	dir := t.TempDir()
	schemaPath := filepath.Join("..", "..", "..", "spec", "schema.json")
	goOut := filepath.Join(dir, "schema_gen.go")
	ktOut := filepath.Join(dir, "GeneratedSchema.kt")

	var stdout, stderr bytes.Buffer
	if code := run([]string{"--schema", schemaPath, "--go-out", goOut, "--kt-out", ktOut}, &stdout, &stderr); code != 0 {
		t.Fatalf("generate failed (code=%d): %s", code, stderr.String())
	}

	stdout.Reset()
	stderr.Reset()
	if code := run([]string{"--schema", schemaPath, "--go-out", goOut, "--kt-out", ktOut, "--check"}, &stdout, &stderr); code != 0 {
		t.Fatalf("expected --check to pass on fresh files (code=%d): %s", code, stderr.String())
	}

	if err := os.WriteFile(ktOut, []byte("// mutated\n"), 0o644); err != nil {
		t.Fatalf("mutate file: %v", err)
	}

	stdout.Reset()
	stderr.Reset()
	if code := run([]string{"--schema", schemaPath, "--go-out", goOut, "--kt-out", ktOut, "--check"}, &stdout, &stderr); code == 0 {
		t.Fatal("expected --check to fail on stale Kotlin file")
	}
}
