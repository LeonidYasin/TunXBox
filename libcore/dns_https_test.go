package libcore

import (
	"context"
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	singtls "github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	mDNS "github.com/miekg/dns"
	"golang.org/x/net/http2"
)

// grpcLikeDialer simulates v2raygrpc.Client:
// 1) Each dialed connection is closed if the dial context passed to DialContext is cancelled
//    (matching grpc.ClientConn.NewStream(ctx) tearing down the stream when ctx cancels).
// 2) Optionally drops an active connection with a write/read closed-pipe failure to test transport reset + retry.
type grpcLikeDialer struct {
	targetAddr string
	dialCount  atomic.Int32
	dropNext   atomic.Bool

	mu    sync.Mutex
	conns []*contextBoundConn
}

func (d *grpcLikeDialer) DialContext(ctx context.Context, _ string, _ M.Socksaddr) (net.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	rawConn, err := (&net.Dialer{Timeout: 2 * time.Second}).DialContext(ctx, "tcp", d.targetAddr)
	if err != nil {
		return nil, err
	}
	d.dialCount.Add(1)
	wrapped := newContextBoundConn(ctx, rawConn, d.dropNext.Swap(false))
	d.mu.Lock()
	d.conns = append(d.conns, wrapped)
	d.mu.Unlock()
	return wrapped, nil
}

func (d *grpcLikeDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, io.ErrUnexpectedEOF
}

func (d *grpcLikeDialer) poisonCurrentConns() {
	d.mu.Lock()
	conns := append([]*contextBoundConn(nil), d.conns...)
	d.mu.Unlock()
	for _, c := range conns {
		c.poison()
	}
}

func (d *grpcLikeDialer) activeCtxCanceledCount() int {
	d.mu.Lock()
	defer d.mu.Unlock()
	n := 0
	for _, c := range d.conns {
		if c.ctxCanceled.Load() {
			n++
		}
	}
	return n
}

type contextBoundConn struct {
	net.Conn
	poisoned    atomic.Bool
	ctxCanceled atomic.Bool
	stopWatch   func() bool
}

func newContextBoundConn(ctx context.Context, inner net.Conn, failFirstWrite bool) *contextBoundConn {
	c := &contextBoundConn{Conn: inner}
	c.poisoned.Store(failFirstWrite)
	c.stopWatch = context.AfterFunc(ctx, func() {
		c.ctxCanceled.Store(true)
		_ = inner.Close()
	})
	return c
}

func (c *contextBoundConn) Read(p []byte) (int, error) {
	if c.poisoned.Load() {
		return 0, io.ErrClosedPipe
	}
	return c.Conn.Read(p)
}

func (c *contextBoundConn) Write(p []byte) (int, error) {
	if c.poisoned.Load() {
		return 0, io.ErrClosedPipe
	}
	return c.Conn.Write(p)
}

func (c *contextBoundConn) poison() {
	c.poisoned.Store(true)
	_ = c.Conn.Close()
}

func (c *contextBoundConn) Close() error {
	if c.stopWatch != nil {
		c.stopWatch()
	}
	return c.Conn.Close()
}

func newTestDoHServer(t *testing.T) *httptest.Server {
	t.Helper()
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(r.Body)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		var req mDNS.Msg
		if err := req.Unpack(body); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		resp := new(mDNS.Msg)
		resp.SetReply(&req)
		resp.Answer = append(resp.Answer, &mDNS.A{
			Hdr: mDNS.RR_Header{
				Name:   req.Question[0].Name,
				Rrtype: mDNS.TypeA,
				Class:  mDNS.ClassINET,
				Ttl:    60,
			},
			A: net.ParseIP("142.251.153.4").To4(),
		})
		wire, err := resp.Pack()
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", transport.MimeType)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(wire)
	}))
	srv.EnableHTTP2 = true
	srv.TLS = &tls.Config{
		NextProtos: []string{http2.NextProtoTLS},
	}
	srv.StartTLS()
	t.Cleanup(srv.Close)
	return srv
}

func buildTestResilientHTTPS(t *testing.T, srv *httptest.Server, rawDialer N.Dialer) *resilientHTTPSTransport {
	t.Helper()
	u, err := url.Parse(srv.URL + "/dns-query")
	if err != nil {
		t.Fatal(err)
	}
	addrPort := M.ParseSocksaddr(srv.Listener.Addr().String())
	tlsConfig, err := singtls.NewSTDClient(context.Background(), addrPort.AddrString(), option.OutboundTLSOptions{
		Enabled:    true,
		Insecure:   true,
		ServerName: "example.com",
	})
	if err != nil {
		t.Fatal(err)
	}
	tlsConfig.SetNextProtos([]string{http2.NextProtoTLS})
	wrappedDialer := newPersistentHTTPSDialer(rawDialer)
	adapterMeta := dns.NewTransportAdapterWithRemoteOptions(C.DNSTypeHTTPS, "dns-remote", option.RemoteDNSServerOptions{})
	inner := transport.NewHTTPSRaw(adapterMeta, log.NewNOPFactory().Logger(), wrappedDialer, u, http.Header{}, addrPort, tlsConfig)
	return &resilientHTTPSTransport{
		HTTPSTransport: inner,
		rawDialer:      rawDialer,
		dialer:         wrappedDialer,
	}
}

func queryMessage(domain string) *mDNS.Msg {
	msg := new(mDNS.Msg)
	msg.SetQuestion(mDNS.Fqdn(domain), mDNS.TypeA)
	return msg
}

func TestResilientHTTPSTransportSurvivesQueryContextCancelAndClosedPipe(t *testing.T) {
	srv := newTestDoHServer(t)
	dialer := &grpcLikeDialer{targetAddr: srv.Listener.Addr().String()}
	doh := buildTestResilientHTTPS(t, srv, dialer)

	// 1. Mimic sing-box dns.Client.Exchange: cancel the per-query context right after Exchange returns.
	for i := 0; i < 3; i++ {
		qCtx, qCancel := context.WithTimeout(context.Background(), 2*time.Second)
		resp, err := doh.Exchange(qCtx, queryMessage("www.youtube.com"))
		qCancel()
		if err != nil {
			t.Fatalf("query %d failed: %v", i+1, err)
		}
		if len(resp.Answer) == 0 {
			t.Fatalf("query %d returned empty answer", i+1)
		}
		addr := resp.Answer[0].(*mDNS.A).A
		if !netip.MustParseAddr(addr.String()).IsValid() {
			t.Fatalf("query %d returned invalid A record", i+1)
		}
	}
	// Pooled HTTP/2 connection was never torn down by per-query qCancel().
	if got := dialer.dialCount.Load(); got != 1 {
		t.Fatalf("expected pooled HTTP/2 connection reuse across cancelled query contexts (dialCount=1), got %d", got)
	}
	if got := dialer.activeCtxCanceledCount(); got != 0 {
		t.Fatalf("expected dial context not cancelled by query completion, got %d canceled", got)
	}

	// 2. Poison the pooled stream with io.ErrClosedPipe (like v2raygrpc ClientConn.Close / stream reset).
	// ResilientHTTPSTransport must reset the HTTP/2 transport and retry once cleanly.
	dialer.poisonCurrentConns()
	qCtx, qCancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer qCancel()
	resp, err := doh.Exchange(qCtx, queryMessage("rr2---sn-2op5q5-5g.googlevideo.com"))
	if err != nil {
		t.Fatalf("expected recovery after poisoned pipe, got: %v", err)
	}
	if len(resp.Answer) == 0 {
		t.Fatal("expected A record after recovery")
	}
	if got := dialer.dialCount.Load(); got != 2 {
		t.Fatalf("expected exactly one redial after closed pipe reset, got dialCount=%d", got)
	}

	// 3. Closing the transport shuts down lifecycle context and tears down underlying gRPC-like streams.
	if err := doh.Close(); err != nil {
		t.Fatalf("Close returned error: %v", err)
	}
	if got := dialer.activeCtxCanceledCount(); got == 0 {
		t.Fatal("expected Close() to cancel lifecycle dial context on pooled streams")
	}
}
