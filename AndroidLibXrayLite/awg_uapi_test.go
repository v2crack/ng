package libv2ray

import (
	"encoding/base64"
	"encoding/hex"
	"strings"
	"testing"
)

func testKey() string {
	raw := make([]byte, 32)
	for i := range raw {
		raw[i] = byte(i)
	}
	return base64.StdEncoding.EncodeToString(raw)
}

func testKeyHex() string {
	raw := make([]byte, 32)
	for i := range raw {
		raw[i] = byte(i)
	}
	return hex.EncodeToString(raw)
}

func TestBuildUapiConfigFull(t *testing.T) {
	cfg := &AwgConfig{
		PrivateKey: testKey(),
		Addresses:  []string{"10.8.1.2/32"},
		Junk: JunkPacketConfig{
			Jc: 4, Jmin: 40, Jmax: 70, S1: 15, S2: 30,
			H1: "1234567891", H2: "1234567892", H3: "1234567893", H4: "1234567894",
		},
		Peers: []AwgPeer{{
			PublicKey:           testKey(),
			Endpoint:            "127.0.0.1:51820",
			AllowedIps:          []string{"0.0.0.0/0", "::/0"},
			PersistentKeepalive: "25",
		}},
	}

	out, err := buildUapiConfig(cfg)
	if err != nil {
		t.Fatalf("buildUapiConfig: %v", err)
	}

	wantHex := testKeyHex()
	for _, want := range []string{
		"private_key=" + wantHex,
		"jc=4", "jmin=40", "jmax=70", "s1=15", "s2=30",
		"h1=1234567891", "h4=1234567894",
		"public_key=" + wantHex,
		"endpoint=127.0.0.1:51820",
		"persistent_keepalive_interval=25",
		"allowed_ip=0.0.0.0/0", "allowed_ip=::/0",
	} {
		if !strings.Contains(out, want+"\n") {
			t.Errorf("UAPI output missing %q:\n%s", want, out)
		}
	}
}

func TestBuildUapiConfigAwg31(t *testing.T) {
	cfg := &AwgConfig{
		PrivateKey: testKey(),
		Junk: JunkPacketConfig{
			Jc: 5, Jmin: 10, Jmax: 80, S1: 331, S2: 664, S3: 925, S4: 12,
			H1: "1", H2: "2", H3: "3", H4: "4",
			I1:                     "<b 0x00><rd 9>",
			HeaderProtectionKey:    testKey(),
			ContentPaddingAddition: "10-100",
			RekeyAfterTime:         "100-120",
			RekeyTimeout:           "3-8",
			RejectAfterTime:        "150-180",
			KeepaliveTimeout:       "7-13",
			MaxHandshakeAttempts:   "15-20",
			RandomTrailers:         "on",
			DisableCookies:         "off",
		},
		Peers: []AwgPeer{{
			PublicKey:           testKey(),
			Endpoint:            "127.0.0.1:51820",
			PersistentKeepalive: "25-35",
		}},
	}

	out, err := buildUapiConfig(cfg)
	if err != nil {
		t.Fatalf("buildUapiConfig: %v", err)
	}
	for _, want := range []string{
		"s3=925", "s4=12", "i1=<b 0x00><rd 9>",
		"header_protection_key=" + testKeyHex(),
		"content_padding_addition=10-100", "rekey_after_time=100-120",
		"rekey_timeout=3-8", "reject_after_time=150-180",
		"keepalive_timeout=7-13", "max_handshake_attempts=15-20",
		"random_trailers=true", "disable_cookies=false",
		"persistent_keepalive_interval=25-35",
	} {
		if !strings.Contains(out, want+"\n") {
			t.Errorf("UAPI output missing %q:\n%s", want, out)
		}
	}
}

func TestBuildUapiConfigMinimalNoObfuscation(t *testing.T) {
	cfg := &AwgConfig{
		PrivateKey: testKey(),
		Peers: []AwgPeer{{
			PublicKey:  testKey(),
			Endpoint:   "192.0.2.1:443",
			AllowedIps: nil, // must default to catch-all
		}},
	}
	out, err := buildUapiConfig(cfg)
	if err != nil {
		t.Fatalf("buildUapiConfig: %v", err)
	}
	for _, banned := range []string{"jc=", "jmin=", "s1=", "h1=", "preshared_key=", "persistent_keepalive"} {
		if strings.Contains(out, banned) {
			t.Errorf("unexpected %q in minimal config:\n%s", banned, out)
		}
	}
	if !strings.Contains(out, "allowed_ip=0.0.0.0/0") || !strings.Contains(out, "allowed_ip=::/0") {
		t.Errorf("default allowed ips missing:\n%s", out)
	}
}

func TestBase64ToHexRejectsShortKey(t *testing.T) {
	if _, err := base64ToHex(base64.StdEncoding.EncodeToString(make([]byte, 16))); err == nil {
		t.Fatal("16-byte key must be rejected")
	}
	if _, err := base64ToHex("not base64!"); err == nil {
		t.Fatal("garbage must be rejected")
	}
	if _, err := base64ToHex(testKey()); err != nil {
		t.Fatalf("valid key rejected: %v", err)
	}
}
