package libcore

import (
	"context"
	"fmt"
	"os"
	"strings"

	box "github.com/sagernet/sing-box"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"
)

type desktopLogWriter struct{}

func (w *desktopLogWriter) DisableColors() bool { return true }

func (w *desktopLogWriter) WriteMessage(level uint8, message string) {
	if !strings.HasSuffix(message, "\n") {
		message += "\n"
	}
	recordCoreLogLine(level, message)
	_, _ = os.Stderr.WriteString(message)
}

var desktopPlatformLogWriter sblog.PlatformWriter = &desktopLogWriter{}

// NewDesktopContext creates a standard sing-box context with TunXBox registries
// (including resilient HTTPS DNS transport and desktop local DNS) without
// forcing Android's platform.Interface wrapper.
func NewDesktopContext() (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithCancel(context.Background())
	ctx = box.Context(ctx,
		nekoboxAndroidInboundRegistry(),
		nekoboxAndroidOutboundRegistry(),
		nekoboxAndroidEndpointRegistry(),
		nekoboxAndroidDNSTransportRegistry(nil),
		nekoboxAndroidServiceRegistry(),
	)
	ctx = service.ContextWithDefaultRegistry(ctx)
	return ctx, cancel
}

// ParseDesktopOptions validates a sing-box JSON config string using desktop registries.
func ParseDesktopOptions(config string) (option.Options, error) {
	ctx, cancel := NewDesktopContext()
	defer cancel()
	var options option.Options
	if err := options.UnmarshalJSONContext(ctx, []byte(config)); err != nil {
		return options, fmt.Errorf("decode config: %w", err)
	}
	return options, nil
}

// CheckDesktopConfig validates that a config can construct a desktop sing-box instance.
func CheckDesktopConfig(config string) error {
	inst, err := NewDesktopBoxInstance(config)
	if err != nil {
		return err
	}
	_ = inst.Close()
	return nil
}

// NewDesktopBoxInstance builds a BoxInstance using native OS networking (e.g. Wintun on Windows)
// and in-memory log/connection tracking via diagnosticTracker.
func NewDesktopBoxInstance(config string) (*BoxInstance, error) {
	ctx, cancel := NewDesktopContext()
	var options option.Options
	if err := options.UnmarshalJSONContext(ctx, []byte(config)); err != nil {
		cancel()
		return nil, fmt.Errorf("decode config: %w", err)
	}
	instance, err := box.New(box.Options{
		Options:           options,
		Context:           ctx,
		PlatformLogWriter: desktopPlatformLogWriter,
	})
	if err != nil {
		cancel()
		return nil, fmt.Errorf("create desktop service: %w", err)
	}
	b := &BoxInstance{
		Box:         instance,
		cancel:      cancel,
		diagTracker: newDiagnosticTracker(),
	}
	if b.Box.Router() != nil {
		b.Box.Router().AppendTracker(b.diagTracker)
	}
	return b, nil
}

// ReadConfigFile reads a JSON configuration file from disk for tunxbox-core.
func ReadConfigFile(path string) (string, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	return string(data), nil
}
