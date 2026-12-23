package libcore

import (
	"context"
	"net"
	"net/url"
	"strconv"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	sHTTP "github.com/sagernet/sing/protocol/http"

	mDNS "github.com/miekg/dns"
	"golang.org/x/net/http2"
)

var _ adapter.DNSTransport = (*resilientHTTPSTransport)(nil)

func registerResilientHTTPS(registry *dns.TransportRegistry) {
	dns.RegisterTransport[option.RemoteHTTPSDNSServerOptions](registry, C.DNSTypeHTTPS, newResilientHTTPS)
}

type resilientHTTPSTransport struct {
	*transport.HTTPSTransport
	rawDialer   N.Dialer
	dialer      *persistentHTTPSDialer
	resetAccess sync.Mutex
	resetAt     time.Time
}

func newResilientHTTPS(ctx context.Context, logger log.ContextLogger, tag string, options option.RemoteHTTPSDNSServerOptions) (adapter.DNSTransport, error) {
	rawDialer, err := dns.NewRemoteDialer(ctx, options.RemoteDNSServerOptions)
	if err != nil {
		return nil, err
	}
	tlsOptions := common.PtrValueOrDefault(options.TLS)
	tlsOptions.Enabled = true
	tlsConfig, err := tls.NewClient(ctx, options.Server, tlsOptions)
	if err != nil {
		return nil, err
	}
	if len(tlsConfig.NextProtos()) == 0 {
		tlsConfig.SetNextProtos([]string{http2.NextProtoTLS, "http/1.1"})
	}
	headers := options.Headers.Build()
	host := headers.Get("Host")
	if host != "" {
		headers.Del("Host")
	} else if tlsConfig.ServerName() != "" {
		host = tlsConfig.ServerName()
	} else {
		host = options.Server
	}
	destinationURL := url.URL{
		Scheme: "https",
		Host:   host,
	}
	if destinationURL.Host == "" {
		destinationURL.Host = options.Server
	}
	if options.ServerPort != 0 && options.ServerPort != 443 {
		destinationURL.Host = net.JoinHostPort(destinationURL.Host, strconv.Itoa(int(options.ServerPort)))
	}
	path := options.Path
	if path == "" {
		path = "/dns-query"
	}
	if err = sHTTP.URLSetPath(&destinationURL, path); err != nil {
		return nil, err
	}
	serverAddr := options.DNSServerAddressOptions.Build()
	if serverAddr.Port == 0 {
		serverAddr.Port = 443
	}
	if !serverAddr.IsValid() {
		return nil, E.New("invalid server address: ", serverAddr)
	}
	wrappedDialer := newPersistentHTTPSDialer(rawDialer)
	inner := transport.NewHTTPSRaw(
		dns.NewTransportAdapterWithRemoteOptions(C.DNSTypeHTTPS, tag, options.RemoteDNSServerOptions),
		logger,
		wrappedDialer,
		&destinationURL,
		headers,
		serverAddr,
		tlsConfig,
	)
	return &resilientHTTPSTransport{
		HTTPSTransport: inner,
		rawDialer:      rawDialer,
		dialer:         wrappedDialer,
	}, nil
}

func (t *resilientHTTPSTransport) Start(stage adapter.StartStage) error {
	if stage == adapter.StartStateStart {
		if err := dialer.InitializeDetour(t.rawDialer); err != nil {
			return err
		}
	}
	return t.HTTPSTransport.Start(stage)
}

func (t *resilientHTTPSTransport) Close() error {
	t.dialer.Close()
	return t.HTTPSTransport.Close()
}

func (t *resilientHTTPSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	startAt := time.Now()
	response, err := t.HTTPSTransport.Exchange(ctx, message)
	if err == nil || ctx.Err() != nil {
		return response, err
	}
	// Reset stale HTTP/2 connection pool on any non-timeout/non-canceled transport failure
	// (e.g. "http2: client connection force closed via ClientConn.Close" or "io: read/write on closed pipe")
	// and retry once on a clean connection.
	t.resetTransport(startAt)
	return t.HTTPSTransport.Exchange(ctx, message)
}

func (t *resilientHTTPSTransport) resetTransport(startAt time.Time) {
	t.resetAccess.Lock()
	defer t.resetAccess.Unlock()
	if t.resetAt.After(startAt) {
		return
	}
	_ = t.HTTPSTransport.Close()
	t.resetAt = time.Now()
}

// persistentHTTPSDialer decouples pooled connection lifetimes (notably gRPC/HTTP2 streams whose Close()
// may be a no-op and whose lifetime is tied to the dial context) from individual DNS query contexts.
type persistentHTTPSDialer struct {
	upstream      N.Dialer
	lifecycleCtx  context.Context
	lifecycleStop context.CancelFunc
}

func newPersistentHTTPSDialer(upstream N.Dialer) *persistentHTTPSDialer {
	ctx, cancel := context.WithCancel(context.Background())
	return &persistentHTTPSDialer{
		upstream:      upstream,
		lifecycleCtx:  ctx,
		lifecycleStop: cancel,
	}
}

func (d *persistentHTTPSDialer) DialContext(reqCtx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if err := reqCtx.Err(); err != nil {
		return nil, err
	}
	dialCtx, dialCancel := context.WithCancel(d.lifecycleCtx)
	// Abort an in-flight dial if the caller's request context cancels, but unhook once connected so
	// request completion cannot tear down a pooled HTTP/2 connection or gRPC stream.
	stopWatch := context.AfterFunc(reqCtx, dialCancel)
	conn, err := d.upstream.DialContext(dialCtx, network, destination)
	if !stopWatch() {
		if conn != nil {
			_ = conn.Close()
		}
		dialCancel()
		if reqErr := reqCtx.Err(); reqErr != nil {
			return nil, reqErr
		}
		if err != nil {
			return nil, err
		}
		return nil, context.Canceled
	}
	if err != nil {
		dialCancel()
		return nil, err
	}
	return &cancelOnCloseConn{Conn: conn, onClose: dialCancel}, nil
}

func (d *persistentHTTPSDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return d.upstream.ListenPacket(ctx, destination)
}

func (d *persistentHTTPSDialer) Upstream() any {
	return d.upstream
}

func (d *persistentHTTPSDialer) Close() {
	d.lifecycleStop()
}

type cancelOnCloseConn struct {
	net.Conn
	closeOnce sync.Once
	onClose   context.CancelFunc
}

func (c *cancelOnCloseConn) Close() error {
	err := c.Conn.Close()
	c.closeOnce.Do(func() {
		if c.onClose != nil {
			c.onClose()
		}
	})
	return err
}

func (c *cancelOnCloseConn) Upstream() any {
	return c.Conn
}
