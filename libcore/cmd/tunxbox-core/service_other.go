//go:build !windows

package main

import (
	"fmt"
	"os"
	"path/filepath"
)

func defaultServiceTokenPath() string {
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".config", "tunxbox", "daemon-token")
}

func handleServiceCommand(args []string, listenAddr, tokenFile string) error {
	return fmt.Errorf("Windows Service management is only supported on Windows (use 'tunxbox-core daemon' on this OS)")
}
