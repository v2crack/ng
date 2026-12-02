// Package libv2ray also carries a thin gomobile-friendly wrapper around the
// Amnezia gateway client (github.com/amnezia-vpn/libagw). The heavy lifting
// (RSA/AES envelope, proxy failover, retries) stays in the upstream Go code.
package libv2ray

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/amnezia-vpn/libagw/gateway"
	"golang.org/x/crypto/curve25519"
)

// GatewayConfigJSON is the JSON accepted by GatewayPost.
type GatewayConfigJSON struct {
	GatewayEndpoint     string   `json:"gateway_endpoint"`
	PublicKeyPEM        string   `json:"public_key_pem"`
	S3PrimaryEndpoints  []string `json:"s3_primary_endpoints"`
	S3FallbackEndpoints []string `json:"s3_fallback_endpoints"`
	IsDevEnvironment    bool     `json:"is_dev_environment"`
}

// GatewayOptionsJSON is the optional failover context for GatewayPost.
type GatewayOptionsJSON struct {
	ServiceType     string `json:"service_type"`
	UserCountryCode string `json:"user_country_code"`
}

// GatewayPost performs one encrypted Amnezia gateway request.
//
// configJSON: GatewayConfigJSON
// optionsJSON: GatewayOptionsJSON (may be empty)
// Returns the decrypted response body. Errors are plain strings so gomobile
// can map them to a Java exception.
func GatewayPost(configJSON, endpoint, payloadJSON, optionsJSON string) (string, error) {
	var cfgData GatewayConfigJSON
	if err := json.Unmarshal([]byte(configJSON), &cfgData); err != nil {
		return "", fmt.Errorf("gateway config: %w", err)
	}
	if cfgData.GatewayEndpoint == "" || cfgData.PublicKeyPEM == "" {
		return "", errors.New("gateway endpoint or public key is empty")
	}
	if endpoint == "" {
		return "", errors.New("gateway endpoint path is empty")
	}

	var optsData GatewayOptionsJSON
	if optionsJSON != "" {
		if err := json.Unmarshal([]byte(optionsJSON), &optsData); err != nil {
			return "", fmt.Errorf("gateway options: %w", err)
		}
	}

	cfg := gateway.Config{
		GatewayEndpoint:     cfgData.GatewayEndpoint,
		PublicKeyPEM:        []byte(cfgData.PublicKeyPEM),
		S3PrimaryEndpoints:  cfgData.S3PrimaryEndpoints,
		S3FallbackEndpoints: cfgData.S3FallbackEndpoints,
		IsDevEnvironment:    cfgData.IsDevEnvironment,
		RequestTimeout:      10 * time.Second,
	}
	client := gateway.New(cfg)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	resp, err := client.Post(ctx, endpoint, []byte(payloadJSON), gateway.PostOptions{
		ServiceType:     optsData.ServiceType,
		UserCountryCode: optsData.UserCountryCode,
	})
	if err != nil {
		return "", err
	}
	return string(resp.Body), nil
}

// GenerateWireGuardKeyPair returns JSON {"privateKey":"...","publicKey":"..."}
// in the base64 form expected by WireGuard/AmneziaWG configs.
func GenerateWireGuardKeyPair() string {
	var privateKey [32]byte
	if _, err := rand.Read(privateKey[:]); err != nil {
		return ""
	}
	// WireGuard clamping: https://www.wireguard.com/protocol/
	privateKey[0] &= 248
	privateKey[31] &= 127
	privateKey[31] |= 64

	publicKey, err := curve25519.X25519(privateKey[:], curve25519.Basepoint)
	if err != nil {
		return ""
	}
	out, err := json.Marshal(map[string]string{
		"privateKey": base64.StdEncoding.EncodeToString(privateKey[:]),
		"publicKey":  base64.StdEncoding.EncodeToString(publicKey),
	})
	if err != nil {
		return ""
	}
	return string(out)
}
