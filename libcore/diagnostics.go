package libcore

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/common/bufio"
	N "github.com/sagernet/sing/common/network"
)

const (
	maxCoreLogLines    = 300
	maxClosedConnsKept = 80
)

type coreLogEntry struct {
	TimeMs  int64  `json:"timeMs"`
	Level   uint8  `json:"level"`
	Message string `json:"message"`
}

var (
	coreLogMu   sync.Mutex
	coreLogRing []coreLogEntry
)

func recordCoreLogLine(level uint8, message string) {
	trimmed := strings.TrimRight(message, "\r\n")
	if trimmed == "" {
		return
	}
	coreLogMu.Lock()
	if len(coreLogRing) >= maxCoreLogLines {
		copy(coreLogRing, coreLogRing[1:])
		coreLogRing[len(coreLogRing)-1] = coreLogEntry{
			TimeMs:  time.Now().UnixMilli(),
			Level:   level,
			Message: trimmed,
		}
	} else {
		coreLogRing = append(coreLogRing, coreLogEntry{
			TimeMs:  time.Now().UnixMilli(),
			Level:   level,
			Message: trimmed,
		})
	}
	coreLogMu.Unlock()
}

// GetRecentCoreLogsJSON returns the most recent sing-box platform log entries as JSON.
func GetRecentCoreLogsJSON(maxLines int32) string {
	limit := int(maxLines)
	if limit <= 0 || limit > maxCoreLogLines {
		limit = maxCoreLogLines
	}
	coreLogMu.Lock()
	start := 0
	if len(coreLogRing) > limit {
		start = len(coreLogRing) - limit
	}
	snapshot := make([]coreLogEntry, len(coreLogRing)-start)
	copy(snapshot, coreLogRing[start:])
	coreLogMu.Unlock()

	raw, err := json.Marshal(snapshot)
	if err != nil {
		return "[]"
	}
	return string(raw)
}

type trackedConnInfo struct {
	ID         int64  `json:"id"`
	Network    string `json:"network"`
	Inbound    string `json:"inbound"`
	Outbound   string `json:"outbound"`
	Rule       string `json:"rule"`
	DestHost   string `json:"destHost"`
	DestPort   uint16 `json:"destPort"`
	Protocol   string `json:"protocol,omitempty"`
	Process    string `json:"process,omitempty"`
	Upload     int64  `json:"uploadBytes"`
	Download   int64  `json:"downloadBytes"`
	StartedMs  int64  `json:"startedMs"`
	ClosedMs   int64  `json:"closedMs,omitempty"`
}

type trackedConn struct {
	info     trackedConnInfo
	upload   atomic.Int64
	download atomic.Int64
}

type diagnosticTracker struct {
	mu          sync.Mutex
	nextID      atomic.Int64
	active      map[int64]*trackedConn
	closed      []trackedConnInfo
	totalUpload atomic.Int64
	totalDown   atomic.Int64
}

func newDiagnosticTracker() *diagnosticTracker {
	return &diagnosticTracker{
		active: make(map[int64]*trackedConn),
	}
}

func (t *diagnosticTracker) register(metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) *trackedConn {
	id := t.nextID.Add(1)
	destHost := metadata.Domain
	if destHost == "" {
		destHost = metadata.Destination.AddrString()
	}
	inbound := metadata.InboundType
	if metadata.Inbound != "" {
		inbound = metadata.InboundType + "/" + metadata.Inbound
	}
	outboundTag := metadata.Outbound
	if matchOutbound != nil {
		outboundTag = matchOutbound.Tag()
	}
	ruleStr := "final"
	if matchedRule != nil {
		ruleStr = fmt.Sprint(matchedRule)
	}
	proc := ""
	if metadata.ProcessInfo != nil {
		if metadata.ProcessInfo.PackageName != "" {
			proc = metadata.ProcessInfo.PackageName
		} else if metadata.ProcessInfo.ProcessPath != "" {
			proc = metadata.ProcessInfo.ProcessPath
		} else if metadata.ProcessInfo.UserId >= 0 {
			proc = fmt.Sprintf("uid:%d", metadata.ProcessInfo.UserId)
		}
	}
	tc := &trackedConn{
		info: trackedConnInfo{
			ID:        id,
			Network:   metadata.Network,
			Inbound:   inbound,
			Outbound:  outboundTag,
			Rule:      ruleStr,
			DestHost:  destHost,
			DestPort:  metadata.Destination.Port,
			Protocol:  metadata.Protocol,
			Process:   proc,
			StartedMs: time.Now().UnixMilli(),
		},
	}
	t.mu.Lock()
	t.active[id] = tc
	t.mu.Unlock()
	return tc
}

func (t *diagnosticTracker) finish(tc *trackedConn) {
	if tc == nil {
		return
	}
	t.mu.Lock()
	if _, ok := t.active[tc.info.ID]; ok {
		delete(t.active, tc.info.ID)
		snapshot := tc.info
		snapshot.Upload = tc.upload.Load()
		snapshot.Download = tc.download.Load()
		snapshot.ClosedMs = time.Now().UnixMilli()
		if len(t.closed) >= maxClosedConnsKept {
			copy(t.closed, t.closed[1:])
			t.closed[len(t.closed)-1] = snapshot
		} else {
			t.closed = append(t.closed, snapshot)
		}
	}
	t.mu.Unlock()
}

func (t *diagnosticTracker) RoutedConnection(ctx context.Context, conn net.Conn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) net.Conn {
	tc := t.register(metadata, matchedRule, matchOutbound)
	wrapped := bufio.NewCounterConn(conn, []N.CountFunc{func(n int64) {
		tc.upload.Add(n)
		t.totalUpload.Add(n)
	}}, []N.CountFunc{func(n int64) {
		tc.download.Add(n)
		t.totalDown.Add(n)
	}})
	return &trackedStreamConn{
		ExtendedConn: wrapped,
		tracker:      t,
		entry:        tc,
	}
}

func (t *diagnosticTracker) RoutedPacketConnection(ctx context.Context, conn N.PacketConn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) N.PacketConn {
	tc := t.register(metadata, matchedRule, matchOutbound)
	wrapped := bufio.NewCounterPacketConn(conn, []N.CountFunc{func(n int64) {
		tc.upload.Add(n)
		t.totalUpload.Add(n)
	}}, []N.CountFunc{func(n int64) {
		tc.download.Add(n)
		t.totalDown.Add(n)
	}})
	return &trackedPacketConn{
		PacketConn: wrapped,
		tracker:    t,
		entry:      tc,
	}
}

type trackedStreamConn struct {
	N.ExtendedConn
	tracker *diagnosticTracker
	entry   *trackedConn
}

func (c *trackedStreamConn) Close() error {
	c.tracker.finish(c.entry)
	return c.ExtendedConn.Close()
}

func (c *trackedStreamConn) Upstream() any { return c.ExtendedConn }
func (c *trackedStreamConn) ReaderReplaceable() bool { return true }
func (c *trackedStreamConn) WriterReplaceable() bool { return true }

type trackedPacketConn struct {
	N.PacketConn
	tracker *diagnosticTracker
	entry   *trackedConn
}

func (c *trackedPacketConn) Close() error {
	c.tracker.finish(c.entry)
	return c.PacketConn.Close()
}

func (c *trackedPacketConn) Upstream() any { return c.PacketConn }
func (c *trackedPacketConn) ReaderReplaceable() bool { return true }
func (c *trackedPacketConn) WriterReplaceable() bool { return true }

func (t *diagnosticTracker) snapshot(selectedOutbound string) map[string]any {
	t.mu.Lock()
	active := make([]trackedConnInfo, 0, len(t.active))
	for _, tc := range t.active {
		item := tc.info
		item.Upload = tc.upload.Load()
		item.Download = tc.download.Load()
		active = append(active, item)
	}
	closed := make([]trackedConnInfo, len(t.closed))
	copy(closed, t.closed)
	t.mu.Unlock()
	return map[string]any{
		"selectedOutbound": selectedOutbound,
		"totalUpload":      t.totalUpload.Load(),
		"totalDownload":    t.totalDown.Load(),
		"activeCount":      len(active),
		"active":           active,
		"recentClosed":     closed,
	}
}

// GetRuntimeSnapshotJSON returns active/recent tracked connections and core state as JSON.
func GetRuntimeSnapshotJSON(b *BoxInstance) string {
	target := b
	if target == nil {
		target = getMainInstance()
	}
	if target == nil || target.diagTracker == nil {
		return `{"running":false,"activeCount":0,"active":[],"recentClosed":[]}`
	}
	selected := ""
	if target.selector != nil {
		selected = target.selector.Now()
	}
	snap := target.diagTracker.snapshot(selected)
	snap["running"] = true
	snap["state"] = target.state
	raw, err := json.Marshal(snap)
	if err != nil {
		return `{"running":true,"error":"marshal"}`
	}
	return string(raw)
}
