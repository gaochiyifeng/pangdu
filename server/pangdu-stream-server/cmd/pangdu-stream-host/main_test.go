// Copyright (c) 2026 Pangdu (胖嘟).
// Licensed under the GNU General Public License v3.0 (GPL-3.0) or a Pangdu Commercial License.

package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestResolvePasswordStdinAndFile(t *testing.T) {
	pw, usedCli, err := resolvePassword("", true, "", strings.NewReader("StrongPass9876\r\nignored-second-line\n"))
	if err != nil {
		t.Fatalf("stdin failed: %v", err)
	}
	if pw != "StrongPass9876" || usedCli {
		t.Fatalf("unexpected stdin result: pw=%q usedCli=%v", pw, usedCli)
	}

	f := filepath.Join(t.TempDir(), "pw.txt")
	if err := os.WriteFile(f, []byte("FileStrong2027!\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	pw, usedCli, err = resolvePassword("", false, f, nil)
	if err != nil {
		t.Fatalf("file failed: %v", err)
	}
	if pw != "FileStrong2027!" || usedCli {
		t.Fatalf("unexpected file result: pw=%q usedCli=%v", pw, usedCli)
	}
}

func TestResolvePasswordRejectsLegacyDefaultAndShort(t *testing.T) {
	revoked := string([]byte{112, 97, 110, 103, 100, 117, 50, 48, 50, 54})
	for _, tc := range []struct {
		name string
		pw   string
	}{
		{"legacy_lower", revoked},
		{"legacy_upper", strings.ToUpper(revoked)},
		{"legacy_padded", "  " + revoked + "\r\n"},
		{"empty", ""},
		{"too_short", "abc"},
	} {
		if _, _, err := resolvePassword("", true, "", strings.NewReader(tc.pw)); err == nil {
			t.Errorf("%s: expected error via stdin, got nil", tc.name)
		}
		if _, _, err := resolvePassword(tc.pw, false, "", nil); err == nil {
			t.Errorf("%s: expected error via cli flag, got nil", tc.name)
		}
	}
}
