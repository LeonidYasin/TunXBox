//go:build windows

package main

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"golang.org/x/sys/windows/svc"
	"golang.org/x/sys/windows/svc/mgr"
)

const serviceName = "TunXBoxService"

type tunxboxWindowsService struct {
	listenAddr string
	tokenFile  string
}

func (s *tunxboxWindowsService) Execute(args []string, r <-chan svc.ChangeRequest, changes chan<- svc.Status) (bool, uint32) {
	const cmdsAccepted = svc.AcceptStop | svc.AcceptShutdown
	changes <- svc.Status{State: svc.StartPending}

	token, err := loadOrCreateToken(s.tokenFile)
	if err != nil {
		changes <- svc.Status{State: svc.Stopped}
		return false, 1
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	daemon := newCoreDaemon(token)
	errCh := make(chan error, 1)
	go func() {
		errCh <- daemon.serve(ctx, s.listenAddr)
	}()

	changes <- svc.Status{State: svc.Running, Accepts: cmdsAccepted}
	for {
		select {
		case err := <-errCh:
			if err != nil {
				return false, 2
			}
			changes <- svc.Status{State: svc.Stopped}
			return false, 0
		case c := <-r:
			switch c.Cmd {
			case svc.Interrogate:
				changes <- c.CurrentStatus
			case svc.Stop, svc.Shutdown:
				changes <- svc.Status{State: svc.StopPending}
				cancel()
				<-errCh
				changes <- svc.Status{State: svc.Stopped}
				return false, 0
			}
		}
	}
}

func defaultServiceTokenPath() string {
	progData := os.Getenv("ProgramData")
	if progData == "" {
		progData = `C:\ProgramData`
	}
	return filepath.Join(progData, "TunXBox", "daemon-token")
}

func handleServiceCommand(args []string, listenAddr, tokenFile string) error {
	if len(args) == 0 {
		return fmt.Errorf("usage: tunxbox-core service <install|uninstall|start|stop|run>")
	}
	if tokenFile == "" {
		tokenFile = defaultServiceTokenPath()
	}
	sub := args[0]
	switch sub {
	case "run":
		return svc.Run(serviceName, &tunxboxWindowsService{
			listenAddr: listenAddr,
			tokenFile:  tokenFile,
		})
	case "install":
		exePath, err := os.Executable()
		if err != nil {
			return err
		}
		exePath, _ = filepath.Abs(exePath)
		m, err := mgr.Connect()
		if err != nil {
			return fmt.Errorf("connect SCM (run as Administrator): %w", err)
		}
		defer m.Disconnect()

		if existing, err := m.OpenService(serviceName); err == nil {
			_ = existing.Close()
		} else {
			s, err := m.CreateService(serviceName, exePath, mgr.Config{
				DisplayName: "TunXBox Wintun Core Service",
				Description: "Manages the TunXBox Wintun adapter and sing-box routing core for unprivileged desktop clients.",
				StartType:   mgr.StartAutomatic,
			}, "service", "run", "--listen", listenAddr, "--token-file", tokenFile)
			if err != nil {
				return err
			}
			_ = s.Close()
		}
		s, err := m.OpenService(serviceName)
		if err != nil {
			return err
		}
		defer s.Close()
		_ = s.Start()
		return nil
	case "uninstall":
		m, err := mgr.Connect()
		if err != nil {
			return err
		}
		defer m.Disconnect()
		s, err := m.OpenService(serviceName)
		if err != nil {
			return nil
		}
		defer s.Close()
		_, _ = s.Control(svc.Stop)
		for i := 0; i < 10; i++ {
			st, err := s.Query()
			if err != nil || st.State == svc.Stopped {
				break
			}
			time.Sleep(300 * time.Millisecond)
		}
		return s.Delete()
	case "start":
		m, err := mgr.Connect()
		if err != nil {
			return err
		}
		defer m.Disconnect()
		s, err := m.OpenService(serviceName)
		if err != nil {
			return err
		}
		defer s.Close()
		return s.Start()
	case "stop":
		m, err := mgr.Connect()
		if err != nil {
			return err
		}
		defer m.Disconnect()
		s, err := m.OpenService(serviceName)
		if err != nil {
			return err
		}
		defer s.Close()
		_, err = s.Control(svc.Stop)
		return err
	default:
		return fmt.Errorf("unknown service subcommand: %s", sub)
	}
}
