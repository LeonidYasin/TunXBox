//go:build windows

package libcore

func goServeProtect(start bool) {}

func sendFdToProtect(fd int, path string) error {
	return nil
}
