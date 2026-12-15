package main

import (
	"context"
	"flag"
	"fmt"
	"libcore"
	"os"
	"os/signal"
	"syscall"
)

func usage() {
	fmt.Fprintln(os.Stderr, "Usage: tunxbox-core <version|check|run|daemon|service> [flags]")
}

func main() {
	if len(os.Args) < 2 {
		usage()
		os.Exit(2)
	}
	cmd := os.Args[1]
	switch cmd {
	case "version", "--version", "-v":
		fmt.Println(libcore.VersionBox())
	case "check":
		fs := flag.NewFlagSet("check", flag.ExitOnError)
		cfgPath := fs.String("c", "config.json", "path to sing-box JSON config")
		_ = fs.Parse(os.Args[2:])
		raw, err := libcore.ReadConfigFile(*cfgPath)
		if err != nil {
			fmt.Fprintf(os.Stderr, "read config failed: %v\n", err)
			os.Exit(1)
		}
		if err := libcore.CheckDesktopConfig(raw); err != nil {
			fmt.Fprintf(os.Stderr, "config check failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Println("OK")
	case "run":
		fs := flag.NewFlagSet("run", flag.ExitOnError)
		cfgPath := fs.String("c", "config.json", "path to sing-box JSON config")
		_ = fs.Parse(os.Args[2:])
		raw, err := libcore.ReadConfigFile(*cfgPath)
		if err != nil {
			fmt.Fprintf(os.Stderr, "read config failed: %v\n", err)
			os.Exit(1)
		}
		box, err := libcore.NewDesktopBoxInstance(raw)
		if err != nil {
			fmt.Fprintf(os.Stderr, "init failed: %v\n", err)
			os.Exit(1)
		}
		if err := box.Start(); err != nil {
			_ = box.Close()
			fmt.Fprintf(os.Stderr, "start failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Fprintln(os.Stderr, "tunxbox-core started")
		sigCh := make(chan os.Signal, 2)
		signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
		<-sigCh
		fmt.Fprintln(os.Stderr, "tunxbox-core stopping")
		_ = box.Close()
	case "daemon":
		fs := flag.NewFlagSet("daemon", flag.ExitOnError)
		listenAddr := fs.String("listen", "127.0.0.1:8769", "daemon HTTP listen address")
		tokenFile := fs.String("token-file", defaultServiceTokenPath(), "path to bearer token file")
		_ = fs.Parse(os.Args[2:])
		token, err := loadOrCreateToken(*tokenFile)
		if err != nil {
			fmt.Fprintf(os.Stderr, "token init failed: %v\n", err)
			os.Exit(1)
		}
		ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer cancel()
		d := newCoreDaemon(token)
		fmt.Fprintf(os.Stderr, "tunxbox-core daemon listening on %s\n", *listenAddr)
		if err := d.serve(ctx, *listenAddr); err != nil {
			fmt.Fprintf(os.Stderr, "daemon error: %v\n", err)
			os.Exit(1)
		}
	case "service":
		fs := flag.NewFlagSet("service", flag.ExitOnError)
		listenAddr := fs.String("listen", "127.0.0.1:8769", "daemon HTTP listen address")
		tokenFile := fs.String("token-file", defaultServiceTokenPath(), "path to bearer token file")
		var subArgs []string
		if len(os.Args) > 2 {
			subArgs = append(subArgs, os.Args[2])
			_ = fs.Parse(os.Args[3:])
		}
		if err := handleServiceCommand(subArgs, *listenAddr, *tokenFile); err != nil {
			fmt.Fprintf(os.Stderr, "service command failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Println("OK")
	default:
		usage()
		os.Exit(2)
	}
}
