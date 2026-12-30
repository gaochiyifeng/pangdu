// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Clean-room PangduStream v1 (PDS1) E2EE: X25519 + HKDF-SHA256 + AES-256-GCM + HMAC-SHA256 Auth.

package pds1

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"math"
	"strings"
	"sync"
)

const (
	// KeySaltPrefix is the domain separator for session salt derivation.
	KeySaltPrefix = "PDS1-KEY-V1|"

	// HKDFInfoC2H is the HKDF info string for Client -> Host AES-256-GCM key.
	HKDFInfoC2H = "pds1-c2h-aes256gcm"

	// HKDFInfoH2C is the HKDF info string for Host -> Client AES-256-GCM key.
	HKDFInfoH2C = "pds1-h2c-aes256gcm"

	// AuthProofPrefix is the domain separator for password HMAC-SHA256 authentication.
	AuthProofPrefix = "pds1-auth-v1|"

	// AESKeySize is 256 bits (32 bytes).
	AESKeySize = 32

	// NonceSize is 96 bits (12 bytes): 4B direction prefix + 8B big-endian sequence counter.
	NonceSize = 12
)

// Direction prefixes for strictly directional AES-256-GCM nonces.
var (
	DirPrefixC2H = [4]byte{'C', '2', 'H', 0x00}
	DirPrefixH2C = [4]byte{'H', '2', 'C', 0x00}
)

// Role indicates the local endpoint role in a PDS1 E2EE session.
type Role int

const (
	RoleClient Role = iota + 1
	RoleHost
)

// Crypto errors.
var (
	ErrInvalidPublicKey   = errors.New("pds1: invalid X25519 public key")
	ErrInvalidKeyLength   = errors.New("pds1: AES-256 key must be 32 bytes")
	ErrInvalidRole        = errors.New("pds1: invalid session role")
	ErrNonceExhausted     = errors.New("pds1: nonce sequence exhausted")
	ErrDirectionMismatch  = errors.New("pds1: encrypted frame nonce direction prefix mismatch")
	ErrReplayOrOutOfOrder = errors.New("pds1: encrypted frame nonce is replayed or out of order")
	ErrDecryptFailed      = errors.New("pds1: AES-256-GCM authentication/decryption failed")
	ErrTruncatedEncrypted = errors.New("pds1: encrypted payload too short")
)

// GenerateX25519Key generates a fresh ephemeral X25519 private key.
func GenerateX25519Key() (*ecdh.PrivateKey, error) {
	return ecdh.X25519().GenerateKey(rand.Reader)
}

// EncodePublicKeyBase64 encodes an X25519 public key (32 raw bytes) as standard base64.
func EncodePublicKeyBase64(pub *ecdh.PublicKey) string {
	return base64.StdEncoding.EncodeToString(pub.Bytes())
}

// DecodePublicKeyBase64 decodes a base64-encoded 32-byte X25519 public key.
func DecodePublicKeyBase64(encoded string) (*ecdh.PublicKey, []byte, error) {
	s := strings.TrimSpace(encoded)
	raw, err := base64.StdEncoding.DecodeString(s)
	if err != nil {
		raw, err = base64.RawStdEncoding.DecodeString(s)
		if err != nil {
			return nil, nil, fmt.Errorf("%w: %v", ErrInvalidPublicKey, err)
		}
	}
	if len(raw) != 32 {
		return nil, nil, fmt.Errorf("%w: got %d bytes", ErrInvalidPublicKey, len(raw))
	}
	pub, err := ecdh.X25519().NewPublicKey(raw)
	if err != nil {
		return nil, nil, fmt.Errorf("%w: %v", ErrInvalidPublicKey, err)
	}
	return pub, raw, nil
}

// GenerateChallengeHex generates a cryptographically random 32-byte hex-encoded challenge string.
func GenerateChallengeHex() (string, error) {
	var b [32]byte
	if _, err := io.ReadFull(rand.Reader, b[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(b[:]), nil
}

// SessionKeys holds the derived directional AES-256-GCM keys and salt.
type SessionKeys struct {
	Salt   []byte
	C2HKey []byte
	H2CKey []byte
}

// DeriveKeys computes salt, c2hKey, and h2cKey verbatim per PROTOCOL.md Section 2.3:
//
//	salt   = SHA256("PDS1-KEY-V1|" + clientPubRaw + hostPubRaw + challengeUtf8)
//	c2hKey = HKDF-SHA256(ikm=sharedSecret, salt=salt, info="pds1-c2h-aes256gcm", len=32)
//	h2cKey = HKDF-SHA256(ikm=sharedSecret, salt=salt, info="pds1-h2c-aes256gcm", len=32)
func DeriveKeys(sharedSecret, clientPubRaw, hostPubRaw []byte, challenge string) (SessionKeys, error) {
	if len(sharedSecret) != 32 {
		return SessionKeys{}, errors.New("pds1: shared secret must be 32 bytes")
	}
	if len(clientPubRaw) != 32 || len(hostPubRaw) != 32 {
		return SessionKeys{}, ErrInvalidPublicKey
	}

	h := sha256.New()
	h.Write([]byte(KeySaltPrefix))
	h.Write(clientPubRaw)
	h.Write(hostPubRaw)
	h.Write([]byte(challenge))
	salt := h.Sum(nil)

	c2hKey, err := hkdf.Key(sha256.New, sharedSecret, salt, HKDFInfoC2H, AESKeySize)
	if err != nil {
		return SessionKeys{}, err
	}
	h2cKey, err := hkdf.Key(sha256.New, sharedSecret, salt, HKDFInfoH2C, AESKeySize)
	if err != nil {
		return SessionKeys{}, err
	}
	return SessionKeys{
		Salt:   salt,
		C2HKey: c2hKey,
		H2CKey: h2cKey,
	}, nil
}

// DeriveSessionKeys runs X25519 ECDH and derives directional AES-256-GCM keys for the given role.
func DeriveSessionKeys(myPriv *ecdh.PrivateKey, peerPub *ecdh.PublicKey, clientPubRaw, hostPubRaw []byte, challenge string) (SessionKeys, error) {
	if myPriv == nil || peerPub == nil {
		return SessionKeys{}, ErrInvalidPublicKey
	}
	sharedSecret, err := myPriv.ECDH(peerPub)
	if err != nil {
		return SessionKeys{}, err
	}
	return DeriveKeys(sharedSecret, clientPubRaw, hostPubRaw, challenge)
}

// ComputeAuthProof computes the lowercase hex HMAC-SHA256 password authentication proof:
// HMAC-SHA256(key=utf8(accessPassword), msg="pds1-auth-v1|" + challenge + "|" + deviceCode)
func ComputeAuthProof(accessPassword, challenge, deviceCode string) string {
	mac := hmac.New(sha256.New, []byte(accessPassword))
	mac.Write([]byte(AuthProofPrefix))
	mac.Write([]byte(challenge))
	mac.Write([]byte("|"))
	mac.Write([]byte(deviceCode))
	return hex.EncodeToString(mac.Sum(nil))
}

// VerifyAuthProof verifies proofHex in constant time against accessPassword, challenge, and deviceCode.
func VerifyAuthProof(accessPassword, challenge, deviceCode, proofHex string) bool {
	provided, err := hex.DecodeString(strings.TrimSpace(proofHex))
	if err != nil || len(provided) != sha256.Size {
		return false
	}
	mac := hmac.New(sha256.New, []byte(accessPassword))
	mac.Write([]byte(AuthProofPrefix))
	mac.Write([]byte(challenge))
	mac.Write([]byte("|"))
	mac.Write([]byte(deviceCode))
	expected := mac.Sum(nil)
	return hmac.Equal(expected, provided)
}

// CipherSession encrypts and decrypts PDS1 frames inside ENCRYPTED (0x03) envelopes
// with directional strictly-monotonic 12-byte nonces and 20-byte outer header AAD.
type CipherSession struct {
	role       Role
	sendAEAD   cipher.AEAD
	recvAEAD   cipher.AEAD
	sendPrefix [4]byte
	recvPrefix [4]byte

	sendMu  sync.Mutex
	sendSeq uint64

	recvMu      sync.Mutex
	recvHasSeq  bool
	recvLastSeq uint64
}

// NewCipherSession creates a bidirectional AES-256-GCM CipherSession for RoleClient or RoleHost.
func NewCipherSession(role Role, keys SessionKeys) (*CipherSession, error) {
	if len(keys.C2HKey) != AESKeySize || len(keys.H2CKey) != AESKeySize {
		return nil, ErrInvalidKeyLength
	}
	c2hBlock, err := aes.NewCipher(keys.C2HKey)
	if err != nil {
		return nil, err
	}
	c2hAEAD, err := cipher.NewGCM(c2hBlock)
	if err != nil {
		return nil, err
	}
	h2cBlock, err := aes.NewCipher(keys.H2CKey)
	if err != nil {
		return nil, err
	}
	h2cAEAD, err := cipher.NewGCM(h2cBlock)
	if err != nil {
		return nil, err
	}

	s := &CipherSession{role: role}
	switch role {
	case RoleClient:
		s.sendAEAD = c2hAEAD
		s.sendPrefix = DirPrefixC2H
		s.recvAEAD = h2cAEAD
		s.recvPrefix = DirPrefixH2C
	case RoleHost:
		s.sendAEAD = h2cAEAD
		s.sendPrefix = DirPrefixH2C
		s.recvAEAD = c2hAEAD
		s.recvPrefix = DirPrefixC2H
	default:
		return nil, ErrInvalidRole
	}
	return s, nil
}

// SealFrame wraps an inner PDS1 frame inside an outer ENCRYPTED (0x03) frame.
// Returns the outer frame and the exact 20-byte outer header used as GCM AAD.
func (s *CipherSession) SealFrame(inner Frame) (Frame, [HeaderSize]byte, error) {
	var zeroHdr [HeaderSize]byte
	innerBytes, err := MarshalFrame(inner)
	if err != nil {
		return Frame{}, zeroHdr, err
	}
	outerPayloadLen := NonceSize + len(innerBytes) + s.sendAEAD.Overhead()
	if outerPayloadLen > MaxPayloadLength {
		return Frame{}, zeroHdr, ErrPayloadTooLarge
	}

	outerTs := inner.TimestampUs
	if outerTs == 0 {
		outerTs = MonotonicMicros()
	}
	outerHdr, err := EncodeHeaderWithLength(FrameEncrypted, 0, 0, uint32(outerPayloadLen), outerTs)
	if err != nil {
		return Frame{}, zeroHdr, err
	}

	s.sendMu.Lock()
	if s.sendSeq == math.MaxUint64 {
		s.sendMu.Unlock()
		return Frame{}, zeroHdr, ErrNonceExhausted
	}
	s.sendSeq++
	seq := s.sendSeq
	s.sendMu.Unlock()

	var nonce [NonceSize]byte
	copy(nonce[0:4], s.sendPrefix[:])
	binary.BigEndian.PutUint64(nonce[4:12], seq)

	payload := make([]byte, NonceSize, outerPayloadLen)
	copy(payload[:NonceSize], nonce[:])
	payload = s.sendAEAD.Seal(payload, nonce[:], innerBytes, outerHdr[:])

	outer := Frame{
		Type:        FrameEncrypted,
		Flags:       0,
		Reserved:    0,
		TimestampUs: outerTs,
		Payload:     payload,
	}
	return outer, outerHdr, nil
}

// OpenFrame authenticates and decrypts an outer ENCRYPTED (0x03) frame using outerHdr as AAD.
// Enforces directional nonce prefix and strictly monotonic sequence counter without replay.
func (s *CipherSession) OpenFrame(outer Frame, outerHdr [HeaderSize]byte) (Frame, error) {
	if outer.Type != FrameEncrypted {
		return Frame{}, fmt.Errorf("%w: expected ENCRYPTED(0x03), got %s", ErrUnexpectedFrameType, FrameTypeName(outer.Type))
	}
	minLen := NonceSize + s.recvAEAD.Overhead() + HeaderSize
	if len(outer.Payload) < minLen {
		return Frame{}, ErrTruncatedEncrypted
	}

	nonce := outer.Payload[:NonceSize]
	if nonce[0] != s.recvPrefix[0] || nonce[1] != s.recvPrefix[1] || nonce[2] != s.recvPrefix[2] || nonce[3] != s.recvPrefix[3] {
		return Frame{}, ErrDirectionMismatch
	}
	seq := binary.BigEndian.Uint64(nonce[4:12])
	ciphertext := outer.Payload[NonceSize:]

	s.recvMu.Lock()
	defer s.recvMu.Unlock()

	if s.recvHasSeq && seq <= s.recvLastSeq {
		return Frame{}, ErrReplayOrOutOfOrder
	}
	plaintext, err := s.recvAEAD.Open(nil, nonce, ciphertext, outerHdr[:])
	if err != nil {
		return Frame{}, fmt.Errorf("%w: %v", ErrDecryptFailed, err)
	}
	inner, err := UnmarshalFrame(plaintext)
	if err != nil {
		return Frame{}, err
	}
	s.recvHasSeq = true
	s.recvLastSeq = seq
	return inner, nil
}

// SecureConn wraps an io.ReadWriteCloser with thread-safe ordered PDS1 E2EE framing.
type SecureConn struct {
	rwc     io.ReadWriteCloser
	cipher  *CipherSession
	writeMu sync.Mutex
	readMu  sync.Mutex
}

// NewSecureConn wraps rwc with cipher for encrypted PDS1 frame I/O.
func NewSecureConn(rwc io.ReadWriteCloser, cipher *CipherSession) *SecureConn {
	return &SecureConn{
		rwc:    rwc,
		cipher: cipher,
	}
}

// WriteEncrypted encrypts inner and writes the outer ENCRYPTED frame while holding writeMu
// so monotonic nonce sequence order matches stream wire order even under concurrent writers.
func (sc *SecureConn) WriteEncrypted(inner Frame) error {
	sc.writeMu.Lock()
	defer sc.writeMu.Unlock()

	outer, _, err := sc.cipher.SealFrame(inner)
	if err != nil {
		return err
	}
	return WriteFrame(sc.rwc, outer)
}

// WriteEncryptedJSON marshals v as JSON inside an inner PDS1 frame and sends it encrypted.
func (sc *SecureConn) WriteEncryptedJSON(frameType, flags uint8, tsUs uint64, v any) error {
	inner, err := NewJSONFrame(frameType, flags, tsUs, v)
	if err != nil {
		return err
	}
	return sc.WriteEncrypted(inner)
}

// ReadEncrypted reads one outer ENCRYPTED (0x03) frame, authenticates and decrypts it, and returns the inner frame.
func (sc *SecureConn) ReadEncrypted() (Frame, error) {
	sc.readMu.Lock()
	defer sc.readMu.Unlock()

	outer, outerHdr, err := ReadFrameWithHeader(sc.rwc)
	if err != nil {
		return Frame{}, err
	}
	return sc.cipher.OpenFrame(outer, outerHdr)
}

// Close closes the underlying transport.
func (sc *SecureConn) Close() error {
	return sc.rwc.Close()
}
