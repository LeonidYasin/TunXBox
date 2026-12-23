package main

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestDaemonAuthAndTokenGeneration(t *testing.T) {
	dir := t.TempDir()
	tokPath := filepath.Join(dir, "daemon-token")
	tok1, err := loadOrCreateToken(tokPath)
	if err != nil {
		t.Fatalf("loadOrCreateToken failed: %v", err)
	}
	if len(tok1) < 32 {
		t.Fatalf("expected >= 32 hex chars, got %d", len(tok1))
	}
	tok2, err := loadOrCreateToken(tokPath)
	if err != nil || tok2 != tok1 {
		t.Fatalf("expected persisted token reload, got %q vs %q (%v)", tok1, tok2, err)
	}

	d := newCoreDaemon(tok1)
	req := httptest.NewRequest(http.MethodPost, "/start", bytes.NewBufferString("{}"))
	if d.authorized(req) {
		t.Fatalf("expected unauthorized request without header")
	}
	req.Header.Set("Authorization", "Bearer "+tok1)
	if !d.authorized(req) {
		t.Fatalf("expected valid bearer token authorization")
	}
	status := d.statusJSON()
	if !strings.Contains(status, `"running":false`) {
		t.Fatalf("unexpected stopped status JSON: %s", status)
	}
}
