// Package awg embeds AmneziaWG (amneziawg-go) as a standalone tunnel engine for
// Android. The Kotlin side owns the VpnService TUN; this package moves IP packets
// between that TUN (by file descriptor) and the AWG server over UDP.
//
// It deliberately mirrors the shape of the libv2ray CoreController so the service
// layer can treat both engines the same way: StartLoop/StopLoop/QueryStats/IsRunning.
//
// The controller itself only builds where the engine's Linux TUN exists; the UAPI
// rendering in awg_uapi.go is host-testable and carries no build tag.
//go:build android || linux

package libv2ray

import (
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"sync"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
)

// AwgCallbackHandler is implemented on the Java/Kotlin side (gomobile binds it
// the same way as libv2ray's CoreCallbackHandler). All methods are optional in
// spirit - the controller tolerates a nil handler.
type AwgCallbackHandler interface {
	// OnEmitStatus receives engine log lines: 0 = info, 1 = error.
	OnEmitStatus(level int32, msg string) int
}

// AwgController runs one AmneziaWG device. StartLoop may be called again after
// StopLoop; the struct holds no global state, so several controllers can exist,
// though only one tunnel should run per process (the TUN is exclusive anyway).
type AwgController struct {
	handler AwgCallbackHandler

	mu      sync.Mutex
	device  *device.Device
	tunDev  tun.Device
	running bool
}

// NewAwgController creates a controller. The handler may be nil.
func NewAwgController(handler AwgCallbackHandler) *AwgController {
	return &AwgController{handler: handler}
}

// IsRunning reports whether a tunnel has been started and not yet stopped.
func (c *AwgController) IsRunning() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.running
}

func (c *AwgController) log(level int32, format string, args ...interface{}) {
	if c.handler == nil {
		return
	}
	c.handler.OnEmitStatus(level, fmt.Sprintf(format, args...))
}

// StartLoop brings the tunnel up on the given TUN file descriptor. The config is
// the JSON encoding of AwgConfig. It returns once the device is configured and
// running; failure of the first handshake is not detected here.
func (c *AwgController) StartLoop(configJson string, tunFd int32) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.running {
		return errors.New("awg tunnel is already running")
	}
	if tunFd <= 0 {
		return errors.New("awg requires a valid TUN file descriptor")
	}

	var cfg AwgConfig
	if err := json.Unmarshal([]byte(configJson), &cfg); err != nil {
		return fmt.Errorf("invalid awg config: %w", err)
	}
	if cfg.PrivateKey == "" {
		return errors.New("awg config has no private key")
	}
	if len(cfg.Peers) == 0 {
		return errors.New("awg config has no peers")
	}

	tunDev, tunName, err := tun.CreateUnmonitoredTUNFromFD(int(tunFd))
	if err != nil {
		return fmt.Errorf("cannot wrap TUN fd %d: %w", tunFd, err)
	}

	logger := device.NewLogger(device.LogLevelVerbose, "Awg: ")
	// Route the engine's log lines to the app instead of stdout, which goes
	// nowhere visible inside an Android process.
	logger.Verbosef = func(format string, args ...interface{}) {
		c.log(0, format, args...)
	}
	logger.Errorf = func(format string, args ...interface{}) {
		c.log(1, format, args...)
	}

	// NewDevice takes ownership of tunDev (and therefore of the TUN fd).
	dev := device.NewDevice(tunDev, conn.NewStdNetBind(), logger)
	committed := false
	defer func() {
		// A single Close on the device closes the TUN it owns. Closing tunDev
		// separately would close the same fd twice.
		if !committed {
			dev.Close()
		}
	}()

	uapi, err := buildUapiConfig(&cfg)
	if err != nil {
		return err
	}
	if err = dev.IpcSet(uapi); err != nil {
		return fmt.Errorf("awg IpcSet failed: %w", err)
	}
	// IpcSet only configures the device; without Up the peer is never started
	// and no handshake is sent. The desktop CLI does this after its setconf.
	if err = dev.Up(); err != nil {
		return fmt.Errorf("awg interface up failed: %w", err)
	}

	c.device = dev
	c.tunDev = tunDev
	c.running = true
	committed = true

	c.log(0, "tunnel %s started, %d peer(s)", tunName, len(cfg.Peers))
	return nil
}

// StopLoop shuts the tunnel down. Stopping an idle controller is a no-op.
func (c *AwgController) StopLoop() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.running {
		return nil
	}
	var firstErr error
	if c.device != nil {
		// amneziawg-go's Device.Close returns no value. It also closes the TUN
		// device it was created with, so the fd is closed exactly once.
		c.device.Close()
		c.device = nil
		c.tunDev = nil
	} else if c.tunDev != nil {
		if err := c.tunDev.Close(); err != nil && firstErr == nil {
			firstErr = err
		}
		c.tunDev = nil
	}
	c.running = false
	c.log(0, "tunnel stopped")
	return firstErr
}

// QueryStats returns cumulative transferred bytes for all peers: "uplink" for
// tx, "downlink" for rx. The Kotlin side converts cumulative counters into a
// per-second rate, matching how it treats the xray counters.
func (c *AwgController) QueryStats(direction string) int64 {
	c.mu.Lock()
	dev := c.device
	c.mu.Unlock()
	if dev == nil {
		return 0
	}
	dump, err := dev.IpcGet()
	if err != nil {
		return 0
	}
	want := "rx_bytes"
	if direction == "uplink" {
		want = "tx_bytes"
	}
	var total int64
	for _, line := range strings.Split(dump, "\n") {
		if v, ok := strings.CutPrefix(strings.TrimSpace(line), want+"="); ok {
			if n, err := strconv.ParseInt(v, 10, 64); err == nil {
				total += n
			}
		}
	}
	return total
}
