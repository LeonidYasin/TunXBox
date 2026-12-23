package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"libcore"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

type coreDaemon struct {
	mu      sync.Mutex
	active  *libcore.BoxInstance
	token   string
	started bool
	lastErr string
}

func newCoreDaemon(token string) *coreDaemon {
	return &coreDaemon{token: token}
}

func (d *coreDaemon) startConfig(raw string) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.active != nil {
		_ = d.active.Close()
		d.active = nil
		d.started = false
	}
	inst, err := libcore.NewDesktopBoxInstance(raw)
	if err != nil {
		d.lastErr = err.Error()
		return err
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		d.lastErr = err.Error()
		return err
	}
	d.active = inst
	d.started = true
	d.lastErr = ""
	return nil
}

func (d *coreDaemon) stopBox() {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.active != nil {
		_ = d.active.Close()
		d.active = nil
	}
	d.started = false
}

func (d *coreDaemon) statusJSON() string {
	d.mu.Lock()
	inst := d.active
	running := d.started && inst != nil
	lastErr := d.lastErr
	d.mu.Unlock()

	if !running {
		out, _ := json.Marshal(map[string]any{
			"running":   false,
			"lastError": lastErr,
			"version":   libcore.VersionBox(),
		})
		return string(out)
	}
	return libcore.GetRuntimeSnapshotJSON(inst)
}

func loadOrCreateToken(tokenFile string) (string, error) {
	if tokenFile != "" {
		if existing, err := os.ReadFile(tokenFile); err == nil {
			t := strings.TrimSpace(string(existing))
			if len(t) >= 32 {
				return t, nil
			}
		}
		if err := os.MkdirAll(filepath.Dir(tokenFile), 0o755); err != nil {
			return "", err
		}
	}
	buf := make([]byte, 24)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	tok := hex.EncodeToString(buf)
	if tokenFile != "" {
		if err := os.WriteFile(tokenFile, []byte(tok+"\n"), 0o600); err != nil {
			return "", err
		}
	}
	return tok, nil
}

func (d *coreDaemon) authorized(r *http.Request) bool {
	auth := strings.TrimSpace(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "))
	return auth != "" && auth == d.token
}

func (d *coreDaemon) serve(ctx context.Context, listenAddr string) error {
	mux := http.NewServeMux()
	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	})
	mux.HandleFunc("/status", func(w http.ResponseWriter, r *http.Request) {
		if !d.authorized(r) {
			http.Error(w, `{"error":"unauthorized"}`, http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(d.statusJSON()))
	})
	mux.HandleFunc("/logs", func(w http.ResponseWriter, r *http.Request) {
		if !d.authorized(r) {
			http.Error(w, `{"error":"unauthorized"}`, http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(libcore.GetRecentCoreLogsJSON(120)))
	})
	mux.HandleFunc("/check", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || !d.authorized(r) {
			http.Error(w, `{"error":"unauthorized"}`, http.StatusUnauthorized)
			return
		}
		raw, err := io.ReadAll(io.LimitReader(r.Body, 4*1024*1024))
		if err != nil {
			http.Error(w, `{"error":"read body"}`, http.StatusBadRequest)
			return
		}
		if err := libcore.CheckDesktopConfig(string(raw)); err != nil {
			w.WriteHeader(http.StatusBadRequest)
			_ = json.NewEncoder(w).Encode(map[string]any{"ok": false, "error": err.Error()})
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	})
	mux.HandleFunc("/start", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || !d.authorized(r) {
			http.Error(w, `{"error":"unauthorized"}`, http.StatusUnauthorized)
			return
		}
		raw, err := io.ReadAll(io.LimitReader(r.Body, 4*1024*1024))
		if err != nil {
			http.Error(w, `{"error":"read body"}`, http.StatusBadRequest)
			return
		}
		if err := d.startConfig(string(raw)); err != nil {
			w.WriteHeader(http.StatusBadRequest)
			_ = json.NewEncoder(w).Encode(map[string]any{"ok": false, "error": err.Error()})
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	})
	mux.HandleFunc("/stop", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || !d.authorized(r) {
			http.Error(w, `{"error":"unauthorized"}`, http.StatusUnauthorized)
			return
		}
		d.stopBox()
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	})

	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return err
	}
	srv := &http.Server{Handler: mux}
	go func() {
		<-ctx.Done()
		d.stopBox()
		shutCtx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutCtx)
	}()
	err = srv.Serve(ln)
	if errors.Is(err, http.ErrServerClosed) {
		return nil
	}
	return err
}
