package libcore

import (
	"runtime"
	"testing"
)

func TestDesktopParseAndValidateSampleProfile(t *testing.T) {
	const sample = `{
  "dns": {
    "servers": [
      {"tag": "dns-remote", "address": "https://dns.google/dns-query", "detour": "proxy"},
      {"tag": "dns-direct", "address": "local", "detour": "direct"}
    ],
    "rules": [{"outbound": "any", "server": "dns-direct"}],
    "final": "dns-remote",
    "strategy": "ipv4_only"
  },
  "inbounds": [
    {"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 2080, "sniff": true}
  ],
  "outbounds": [
    {"type": "socks", "tag": "proxy", "server": "127.0.0.1", "server_port": 10808},
    {"type": "direct", "tag": "direct"}
  ],
  "route": {
    "auto_detect_interface": true,
    "rules": [
      {"action": "sniff"},
      {"protocol": "dns", "action": "hijack-dns"},
      {"ip_version": 6, "action": "reject"},
      {"ip_is_private": true, "outbound": "direct"}
    ],
    "final": "proxy"
  }
}`
	opts, err := ParseDesktopOptions(sample)
	if err != nil {
		t.Fatalf("ParseDesktopOptions failed: %v", err)
	}
	if opts.Route == nil || opts.Route.Final != "proxy" {
		t.Fatalf("unexpected route options: %+v", opts.Route)
	}
	if opts.DNS == nil || opts.DNS.Final != "dns-remote" {
		t.Fatalf("unexpected dns options: %+v", opts.DNS)
	}
	if runtime.GOOS != "android" {
		if err := CheckDesktopConfig(sample); err != nil {
			t.Fatalf("CheckDesktopConfig failed: %v", err)
		}
	}
}
