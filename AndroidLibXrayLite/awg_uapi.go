package libv2ray

import (
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"net"
	"strings"
)

// JunkPacketConfig carries the AmneziaWG obfuscation parameters. All values are
// optional; zero values mean "not set" and are omitted from the UAPI config.
type JunkPacketConfig struct {
	Jc   int   `json:"jc,omitempty"`
	Jmin int   `json:"jmin,omitempty"`
	Jmax int   `json:"jmax,omitempty"`
	S1   int   `json:"s1,omitempty"`
	S2   int   `json:"s2,omitempty"`
	S3   int   `json:"s3,omitempty"`
	S4   int   `json:"s4,omitempty"`
	// H1..H4 are uint32 values or ranges ("lo-hi"); keep them as strings so
	// values above 2^31-1 and ranges survive the trip from Kotlin.
	H1 string `json:"h1,omitempty"`
	H2 string `json:"h2,omitempty"`
	H3 string `json:"h3,omitempty"`
	H4 string `json:"h4,omitempty"`

	// AmneziaWG 3.x
	I1                     string `json:"i1,omitempty"`
	I2                     string `json:"i2,omitempty"`
	I3                     string `json:"i3,omitempty"`
	I4                     string `json:"i4,omitempty"`
	I5                     string `json:"i5,omitempty"`
	HeaderProtectionKey    string `json:"headerProtectionKey,omitempty"`
	ContentPaddingAddition string `json:"contentPaddingAddition,omitempty"`
	RekeyAfterTime         string `json:"rekeyAfterTime,omitempty"`
	RekeyTimeout           string `json:"rekeyTimeout,omitempty"`
	RejectAfterTime        string `json:"rejectAfterTime,omitempty"`
	KeepaliveTimeout       string `json:"keepaliveTimeout,omitempty"`
	MaxHandshakeAttempts   string `json:"maxHandshakeAttempts,omitempty"`
	RandomTrailers         string `json:"randomTrailers,omitempty"`
	DisableCookies         string `json:"disableCookies,omitempty"`
}

// AwgPeer is one peer of the tunnel. Exactly one peer is expected in practice.
type AwgPeer struct {
	PublicKey           string   `json:"publicKey"`
	PreSharedKey        string   `json:"preSharedKey,omitempty"`
	Endpoint            string   `json:"endpoint"`
	AllowedIps          []string `json:"allowedIps"`
	PersistentKeepalive string   `json:"persistentKeepalive,omitempty"`
}

// AwgConfig is the JSON the Kotlin side passes to StartLoop.
type AwgConfig struct {
	PrivateKey string           `json:"privateKey"`
	Addresses  []string         `json:"addresses"`
	Junk       JunkPacketConfig `json:"junk"`
	Peers      []AwgPeer        `json:"peers"`
	ListenPort int              `json:"listenPort,omitempty"`
}

// buildUapiConfig renders the AwgConfig into the amneziawg-go UAPI text.
// Keys are hex-encoded; junk numbers and headers stay decimal.
func buildUapiConfig(cfg *AwgConfig) (string, error) {
	var b strings.Builder

	priv, err := base64ToHex(cfg.PrivateKey)
	if err != nil {
		return "", fmt.Errorf("private key: %w", err)
	}
	fmt.Fprintf(&b, "private_key=%s\n", priv)

	if cfg.ListenPort > 0 {
		fmt.Fprintf(&b, "listen_port=%d\n", cfg.ListenPort)
	}

	j := cfg.Junk
	if j.Jc > 0 {
		fmt.Fprintf(&b, "jc=%d\n", j.Jc)
	}
	if j.Jmin > 0 {
		fmt.Fprintf(&b, "jmin=%d\n", j.Jmin)
	}
	if j.Jmax > 0 {
		fmt.Fprintf(&b, "jmax=%d\n", j.Jmax)
	}
	if j.S1 > 0 {
		fmt.Fprintf(&b, "s1=%d\n", j.S1)
	}
	if j.S2 > 0 {
		fmt.Fprintf(&b, "s2=%d\n", j.S2)
	}
	if j.S3 > 0 {
		fmt.Fprintf(&b, "s3=%d\n", j.S3)
	}
	if j.S4 > 0 {
		fmt.Fprintf(&b, "s4=%d\n", j.S4)
	}
	for i, h := range []string{j.H1, j.H2, j.H3, j.H4} {
		if h = strings.TrimSpace(h); h != "" {
			fmt.Fprintf(&b, "h%d=%s\n", i+1, h)
		}
	}
	for i, packet := range []string{j.I1, j.I2, j.I3, j.I4, j.I5} {
		if strings.TrimSpace(packet) != "" {
			fmt.Fprintf(&b, "i%d=%s\n", i+1, packet)
		}
	}
	if j.HeaderProtectionKey != "" {
		key, err := base64ToHex(j.HeaderProtectionKey)
		if err != nil {
			return "", fmt.Errorf("header protection key: %w", err)
		}
		fmt.Fprintf(&b, "header_protection_key=%s\n", key)
	}
	for key, value := range map[string]string{
		"content_padding_addition": j.ContentPaddingAddition,
		"rekey_after_time":         j.RekeyAfterTime,
		"rekey_timeout":            j.RekeyTimeout,
		"reject_after_time":        j.RejectAfterTime,
		"keepalive_timeout":        j.KeepaliveTimeout,
		"max_handshake_attempts":   j.MaxHandshakeAttempts,
	} {
		if strings.TrimSpace(value) != "" {
			fmt.Fprintf(&b, "%s=%s\n", key, value)
		}
	}
	for key, value := range map[string]string{
		"random_trailers": j.RandomTrailers,
		"disable_cookies": j.DisableCookies,
	} {
		if strings.TrimSpace(value) == "" {
			continue
		}
		enabled, err := parseToggle(value)
		if err != nil {
			return "", fmt.Errorf("%s: %w", key, err)
		}
		fmt.Fprintf(&b, "%s=%t\n", key, enabled)
	}

	for i, peer := range cfg.Peers {
		pub, err := base64ToHex(peer.PublicKey)
		if err != nil {
			return "", fmt.Errorf("peer %d public key: %w", i, err)
		}
		fmt.Fprintf(&b, "public_key=%s\n", pub)

		if peer.PreSharedKey != "" {
			psk, err := base64ToHex(peer.PreSharedKey)
			if err != nil {
				return "", fmt.Errorf("peer %d preshared key: %w", i, err)
			}
			fmt.Fprintf(&b, "preshared_key=%s\n", psk)
		}

		// StdNetBind resolves endpoints with netip.ParseAddrPort, which cannot
		// handle hostnames - resolve here and hand the engine a literal.
		endpoint := peer.Endpoint
		if net.ParseIP(endpointHost(endpoint)) == nil {
			ips, err := net.LookupIP(endpointHost(endpoint))
			if err != nil || len(ips) == 0 {
				return "", fmt.Errorf("peer %d: cannot resolve endpoint %q", i, peer.Endpoint)
			}
			endpoint = net.JoinHostPort(ips[0].String(), endpointPort(endpoint))
		}
		fmt.Fprintf(&b, "endpoint=%s\n", endpoint)

		if strings.TrimSpace(peer.PersistentKeepalive) != "" {
			fmt.Fprintf(&b, "persistent_keepalive_interval=%s\n", peer.PersistentKeepalive)
		}

		if len(peer.AllowedIps) == 0 {
			b.WriteString("allowed_ip=0.0.0.0/0\nallowed_ip=::/0\n")
		} else {
			for _, ip := range peer.AllowedIps {
				fmt.Fprintf(&b, "allowed_ip=%s\n", ip)
			}
		}
	}
	return b.String(), nil
}

// parseToggle accepts the values used by AmneziaWG config files.
func parseToggle(value string) (bool, error) {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "1", "true", "on", "yes", "enabled":
		return true, nil
	case "0", "false", "off", "no", "disabled":
		return false, nil
	}
	return false, fmt.Errorf("invalid boolean %q", value)
}

// base64ToHex converts the base64 keys used by configs and share links into the
// hex encoding the UAPI expects.
func base64ToHex(b64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(b64))
	if err != nil {
		return "", err
	}
	if len(raw) != 32 {
		return "", fmt.Errorf("key must be 32 bytes, got %d", len(raw))
	}
	return hex.EncodeToString(raw), nil
}

func endpointHost(endpoint string) string {
	if host, _, err := net.SplitHostPort(endpoint); err == nil {
		return host
	}
	return endpoint
}

func endpointPort(endpoint string) string {
	if _, port, err := net.SplitHostPort(endpoint); err == nil {
		return port
	}
	return "51820"
}
