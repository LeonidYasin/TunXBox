package libcore

import (
	"testing"

	"github.com/matsuridayo/libneko/neko_log"
)

func TestSetLogEnabledTogglesLogWriterDisable(t *testing.T) {
	prev := neko_log.LogWriterDisable
	defer func() {
		neko_log.LogWriterDisable = prev
	}()

	SetLogEnabled(true)
	if neko_log.LogWriterDisable {
		t.Fatalf("expected LogWriterDisable=false after SetLogEnabled(true)")
	}

	SetLogEnabled(false)
	if !neko_log.LogWriterDisable {
		t.Fatalf("expected LogWriterDisable=true after SetLogEnabled(false)")
	}
}
