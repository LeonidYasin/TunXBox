package main

import (
	"flag"
	"fmt"
	"libcore"
	"os"
	"os/signal"
	"syscall"
)

func usage() {
	fmt.Fprintln(os.Stderr, "Usage: tunxbox-core <version|check|run> [-c config.json]")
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
	default:
		usage()
		os.Exit(2)
	}
}
