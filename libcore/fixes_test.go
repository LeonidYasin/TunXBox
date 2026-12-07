package libcore

import (
	"context"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

type stubBoxPlatform struct {
	wifi string
}

func (s *stubBoxPlatform) AutoDetectInterfaceControl(fd int32) error { return nil }
func (s *stubBoxPlatform) OpenTun(singTunOptionsJson, tunPlatformOptionsJson string) (int, error) {
	return -1, nil
}
func (s *stubBoxPlatform) UseProcFS() bool { return false }
func (s *stubBoxPlatform) FindConnectionOwner(ipProto int32, srcIp string, srcPort int32, destIp string, destPort int32) (int32, error) {
	return -1, nil
}
func (s *stubBoxPlatform) PackageNameByUid(uid int32) (string, error) { return "", nil }
func (s *stubBoxPlatform) UIDByPackageName(packageName string) (int32, error) { return 0, nil }
func (s *stubBoxPlatform) WIFIState() string                                  { return s.wifi }

func TestReadWifiStateMalformedInput(t *testing.T) {
	prev := intfBox
	defer func() { intfBox = prev }()

	wrapper := &boxPlatformInterfaceWrapper{}
	for _, input := range []string{"", "only-ssid", "MyWifi,00:11:22:33:44:55", "a,b,c"} {
		intfBox = &stubBoxPlatform{wifi: input}
		got := wrapper.ReadWIFIState()
		if input == "MyWifi,00:11:22:33:44:55" && (got.SSID != "MyWifi" || got.BSSID != "00:11:22:33:44:55") {
			t.Fatalf("unexpected wifi state: %+v", got)
		}
		if input == "only-ssid" && (got.SSID != "only-ssid" || got.BSSID != "") {
			t.Fatalf("unexpected single-field wifi state: %+v", got)
		}
	}
}

func TestExchangeContextSuccessSignalsDone(t *testing.T) {
	done := make(chan struct{})
	ctx := &ExchangeContext{
		context: context.Background(),
		done: sync.OnceFunc(func() {
			close(done)
		}),
	}
	ctx.Success("1.2.3.4\n::1\n")
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("ExchangeContext.Success did not close done channel")
	}
	if len(ctx.addresses) != 2 {
		t.Fatalf("expected 2 addresses, got %d", len(ctx.addresses))
	}
}

func TestPlatformLocalDNSTransportRejectsEmptyQuestion(t *testing.T) {
	transport := &platformLocalDNSTransport{raw: false}
	_, err := transport.Exchange(context.Background(), &mDNS.Msg{})
	if err == nil || !strings.Contains(err.Error(), "empty DNS question") {
		t.Fatalf("expected empty DNS question error, got %v", err)
	}
}

func TestHttpRequestAllowInsecureDoesNotMutateClient(t *testing.T) {
	client := NewHttpClient().(*httpClient)
	req1 := client.NewRequest().(*httpRequest)
	req1.AllowInsecure()

	req2 := client.NewRequest().(*httpRequest)
	if client.tls.InsecureSkipVerify {
		t.Fatal("AllowInsecure mutated shared httpClient.tls")
	}
	if req2.effectiveTLS().InsecureSkipVerify {
		t.Fatal("second request inherited InsecureSkipVerify")
	}
	if !req1.effectiveTLS().InsecureSkipVerify {
		t.Fatal("first request did not enable InsecureSkipVerify")
	}
}

func TestCoreLogRingAndDiagnosticTracker(t *testing.T) {
	coreLogMu.Lock()
	coreLogRing = nil
	coreLogMu.Unlock()

	for i := 0; i < maxCoreLogLines+20; i++ {
		recordCoreLogLine(3, "line")
	}
	rawLogs := GetRecentCoreLogsJSON(50)
	var logs []coreLogEntry
	if err := json.Unmarshal([]byte(rawLogs), &logs); err != nil {
		t.Fatal(err)
	}
	if len(logs) != 50 {
		t.Fatalf("expected 50 logs, got %d", len(logs))
	}

	tracker := newDiagnosticTracker()
	c1, c2 := net.Pipe()
	defer c2.Close()
	meta := adapter.InboundContext{
		Network:     "tcp",
		InboundType: "tun",
		Inbound:     "tun-in",
		Outbound:    "proxy",
		Domain:      "example.com",
		Destination: M.Socksaddr{Port: 443},
	}
	tracked := tracker.RoutedConnection(context.Background(), c1, meta, nil, nil)
	snap := tracker.snapshot("proxy")
	if snap["activeCount"] != 1 {
		t.Fatalf("expected activeCount=1, got %v", snap["activeCount"])
	}
	_ = tracked.Close()
	snapAfter := tracker.snapshot("proxy")
	if snapAfter["activeCount"] != 0 {
		t.Fatalf("expected activeCount=0 after close, got %v", snapAfter["activeCount"])
	}
}

func TestAutoDetectInterfaceControlSkipsMissingProtectPathWhenStopped(t *testing.T) {
	prevBg := isBgProcess
	isBgProcess = false
	defer func() { isBgProcess = prevBg }()

	tmp := t.TempDir()
	origWd, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Chdir(tmp); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = os.Chdir(origWd) }()

	wrapper := &boxPlatformInterfaceWrapper{}
	if err := wrapper.AutoDetectInterfaceControl(1); err != nil {
		t.Fatalf("expected nil when protect_path is absent (%s), got %v", filepath.Join(tmp, "protect_path"), err)
	}
}
