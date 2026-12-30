// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Self-verifying HMAC-SHA256 short-lived relay ticket (pdt1.<payload_b64url>.<sig_b64url>).
// Wire-compatible with portal/pangdu_portal/relay_auth.py and portal/pangdu_relay/relay.py.

package pds1

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
)

const RelayTicketPrefix = "pdt1"

// RelayTicketClaims represents the verified claims of a pdt1 relay ticket.
type RelayTicketClaims struct {
	Version int    `json:"v"`
	UID     string `json:"uid"`
	Tier    string `json:"tier"`
	IAT     int64  `json:"iat"`
	EXP     int64  `json:"exp"`
	JTI     string `json:"jti"`
}

// SignRelayTicket signs a pdt1 HMAC-SHA256 relay ticket (used in tests and self-hosted tooling).
func SignRelayTicket(secret string, claims RelayTicketClaims) (string, error) {
	if len(strings.TrimSpace(secret)) < 16 {
		return "", errors.New("relay ticket secret too short")
	}
	if claims.Version == 0 {
		claims.Version = 1
	}
	rawPayload, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	payloadB64 := base64.RawURLEncoding.EncodeToString(rawPayload)
	signingInput := RelayTicketPrefix + "." + payloadB64
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = mac.Write([]byte(signingInput))
	sigB64 := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	return signingInput + "." + sigB64, nil
}

// VerifyRelayTicket verifies a pdt1 HMAC-SHA256 ticket in constant time.
func VerifyRelayTicket(secret, token string, nowUnix int64) (*RelayTicketClaims, error) {
	secret = strings.TrimSpace(secret)
	token = strings.TrimSpace(token)
	if secret == "" || token == "" {
		return nil, errors.New("missing ticket or secret")
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 || parts[0] != RelayTicketPrefix {
		return nil, errors.New("invalid ticket prefix")
	}
	signingInput := parts[0] + "." + parts[1]
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = mac.Write([]byte(signingInput))
	expectedSig := mac.Sum(nil)

	actualSig, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil || len(actualSig) != sha256.Size || !hmac.Equal(expectedSig, actualSig) {
		return nil, errors.New("invalid ticket signature")
	}
	rawPayload, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return nil, errors.New("invalid ticket payload encoding")
	}
	var claims RelayTicketClaims
	if err := json.Unmarshal(rawPayload, &claims); err != nil {
		return nil, errors.New("invalid ticket payload json")
	}
	if claims.Version != 1 || strings.TrimSpace(claims.UID) == "" {
		return nil, errors.New("invalid ticket claims")
	}
	switch claims.Tier {
	case "official", "beta", "admin":
	default:
		return nil, errors.New("invalid ticket tier")
	}
	if claims.IAT > nowUnix+60 || claims.EXP < nowUnix-30 {
		return nil, errors.New("ticket expired or not yet valid")
	}
	return &claims, nil
}
