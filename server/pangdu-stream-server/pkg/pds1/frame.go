// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Clean-room PangduStream v1 (PDS1) binary wire framing and protocol schemas.

package pds1

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"time"
)

const (
	// HeaderSize is the fixed PDS1 binary frame header size in bytes.
	HeaderSize = 20

	// MaxPayloadLength is the strict upper bound on a single PDS1 payload (8 MiB).
	MaxPayloadLength = 8 * 1024 * 1024
)

// Magic bytes for every PDS1 frame header.
var Magic = [4]byte{'P', 'D', 'S', '1'}

// FrameType constants defined by PROTOCOL.md Section 1.
const (
	FrameHello        uint8 = 0x01
	FrameAuth         uint8 = 0x02
	FrameEncrypted    uint8 = 0x03
	FrameVideoH264    uint8 = 0x10
	FrameAudioADPCM   uint8 = 0x11
	FrameInputEvent   uint8 = 0x20
	FrameControlCmd   uint8 = 0x21
	FrameControlEvent uint8 = 0x22
	FramePing         uint8 = 0x30
	FramePong         uint8 = 0x31
)

// Frame flag bitmasks defined by PROTOCOL.md Section 1.
const (
	FlagVideoKeyframe uint8 = 0x01
	FlagAudioRawPCM16 uint8 = 0x01
)

// Protocol errors.
var (
	ErrInvalidMagic        = errors.New("pds1: invalid frame magic")
	ErrPayloadTooLarge     = errors.New("pds1: payload exceeds 8 MiB limit")
	ErrTruncatedFrame      = errors.New("pds1: truncated frame")
	ErrUnexpectedFrameType = errors.New("pds1: unexpected frame type")
	ErrInvalidHeaderSize   = errors.New("pds1: header buffer must be 20 bytes")
	ErrInvalidPingPayload  = errors.New("pds1: invalid ping/pong payload length")
)

var processStart = time.Now()

// MonotonicMicros returns monotonically increasing microseconds since process startup.
func MonotonicMicros() uint64 {
	d := time.Since(processStart)
	if d < 0 {
		return 0
	}
	return uint64(d.Microseconds())
}

// Frame represents a single PDS1 envelope frame.
type Frame struct {
	Type        uint8
	Flags       uint8
	Reserved    uint16
	TimestampUs uint64
	Payload     []byte
}

// FrameTypeName returns a human-readable label for a PDS1 FrameType.
func FrameTypeName(t uint8) string {
	switch t {
	case FrameHello:
		return "HELLO"
	case FrameAuth:
		return "AUTH"
	case FrameEncrypted:
		return "ENCRYPTED"
	case FrameVideoH264:
		return "VIDEO_H264"
	case FrameAudioADPCM:
		return "AUDIO_ADPCM"
	case FrameInputEvent:
		return "INPUT_EVENT"
	case FrameControlCmd:
		return "CONTROL_CMD"
	case FrameControlEvent:
		return "CONTROL_EVENT"
	case FramePing:
		return "PING"
	case FramePong:
		return "PONG"
	default:
		return fmt.Sprintf("UNKNOWN(0x%02x)", t)
	}
}

// EncodeHeader encodes a 20-byte Big-Endian PDS1 header for frame f.
func EncodeHeader(f Frame) ([HeaderSize]byte, error) {
	var hdr [HeaderSize]byte
	if len(f.Payload) > MaxPayloadLength {
		return hdr, ErrPayloadTooLarge
	}
	copy(hdr[0:4], Magic[:])
	hdr[4] = f.Type
	hdr[5] = f.Flags
	binary.BigEndian.PutUint16(hdr[6:8], f.Reserved)
	binary.BigEndian.PutUint32(hdr[8:12], uint32(len(f.Payload)))
	binary.BigEndian.PutUint64(hdr[12:20], f.TimestampUs)
	return hdr, nil
}

// EncodeHeaderWithLength encodes a 20-byte Big-Endian PDS1 header with an explicit payload length.
func EncodeHeaderWithLength(frameType, flags uint8, reserved uint16, payloadLen uint32, tsUs uint64) ([HeaderSize]byte, error) {
	var hdr [HeaderSize]byte
	if payloadLen > MaxPayloadLength {
		return hdr, ErrPayloadTooLarge
	}
	copy(hdr[0:4], Magic[:])
	hdr[4] = frameType
	hdr[5] = flags
	binary.BigEndian.PutUint16(hdr[6:8], reserved)
	binary.BigEndian.PutUint32(hdr[8:12], payloadLen)
	binary.BigEndian.PutUint64(hdr[12:20], tsUs)
	return hdr, nil
}

// DecodeHeader parses a 20-byte Big-Endian PDS1 header and returns the metadata and payload length.
func DecodeHeader(hdr []byte) (Frame, uint32, error) {
	if len(hdr) != HeaderSize {
		return Frame{}, 0, ErrInvalidHeaderSize
	}
	if hdr[0] != Magic[0] || hdr[1] != Magic[1] || hdr[2] != Magic[2] || hdr[3] != Magic[3] {
		return Frame{}, 0, ErrInvalidMagic
	}
	payloadLen := binary.BigEndian.Uint32(hdr[8:12])
	if payloadLen > MaxPayloadLength {
		return Frame{}, 0, ErrPayloadTooLarge
	}
	f := Frame{
		Type:        hdr[4],
		Flags:       hdr[5],
		Reserved:    binary.BigEndian.Uint16(hdr[6:8]),
		TimestampUs: binary.BigEndian.Uint64(hdr[12:20]),
	}
	return f, payloadLen, nil
}

// MarshalFrame serializes a complete PDS1 frame (20B header + payload).
func MarshalFrame(f Frame) ([]byte, error) {
	hdr, err := EncodeHeader(f)
	if err != nil {
		return nil, err
	}
	buf := make([]byte, HeaderSize+len(f.Payload))
	copy(buf[:HeaderSize], hdr[:])
	copy(buf[HeaderSize:], f.Payload)
	return buf, nil
}

// UnmarshalFrame deserializes a complete PDS1 frame from an exact byte slice.
func UnmarshalFrame(data []byte) (Frame, error) {
	if len(data) < HeaderSize {
		return Frame{}, ErrTruncatedFrame
	}
	f, payloadLen, err := DecodeHeader(data[:HeaderSize])
	if err != nil {
		return Frame{}, err
	}
	if uint64(len(data)-HeaderSize) != uint64(payloadLen) {
		return Frame{}, ErrTruncatedFrame
	}
	if payloadLen > 0 {
		f.Payload = make([]byte, payloadLen)
		copy(f.Payload, data[HeaderSize:])
	}
	return f, nil
}

// ReadFrameWithHeader reads one PDS1 frame from r and returns both the frame and its raw 20-byte wire header.
func ReadFrameWithHeader(r io.Reader) (Frame, [HeaderSize]byte, error) {
	var hdr [HeaderSize]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return Frame{}, hdr, err
	}
	f, payloadLen, err := DecodeHeader(hdr[:])
	if err != nil {
		return Frame{}, hdr, err
	}
	if payloadLen > 0 {
		f.Payload = make([]byte, payloadLen)
		if _, err := io.ReadFull(r, f.Payload); err != nil {
			return Frame{}, hdr, err
		}
	}
	return f, hdr, nil
}

// ReadFrame reads one PDS1 frame from r.
func ReadFrame(r io.Reader) (Frame, error) {
	f, _, err := ReadFrameWithHeader(r)
	return f, err
}

func writeAll(w io.Writer, data []byte) error {
	for len(data) > 0 {
		n, err := w.Write(data)
		if err != nil {
			return err
		}
		if n == 0 {
			return io.ErrShortWrite
		}
		data = data[n:]
	}
	return nil
}

// WriteFrame writes a complete PDS1 frame to w.
func WriteFrame(w io.Writer, f Frame) error {
	hdr, err := EncodeHeader(f)
	if err != nil {
		return err
	}
	// Coalesce small/medium frames into a single Write call to reduce TCP fragmentation and syscall overhead.
	if len(f.Payload) <= 64*1024 {
		buf := make([]byte, HeaderSize+len(f.Payload))
		copy(buf[:HeaderSize], hdr[:])
		copy(buf[HeaderSize:], f.Payload)
		return writeAll(w, buf)
	}
	if err := writeAll(w, hdr[:]); err != nil {
		return err
	}
	return writeAll(w, f.Payload)
}

// NewJSONFrame constructs a PDS1 frame whose payload is the compact JSON encoding of v.
func NewJSONFrame(frameType, flags uint8, tsUs uint64, v any) (Frame, error) {
	payload, err := json.Marshal(v)
	if err != nil {
		return Frame{}, err
	}
	if len(payload) > MaxPayloadLength {
		return Frame{}, ErrPayloadTooLarge
	}
	return Frame{
		Type:        frameType,
		Flags:       flags,
		TimestampUs: tsUs,
		Payload:     payload,
	}, nil
}

// DecodeJSONPayload unmarshals a PDS1 frame's JSON payload into dst.
func DecodeJSONPayload(f Frame, dst any) error {
	return json.Unmarshal(f.Payload, dst)
}

// WriteJSONFrame marshals v as JSON and writes it as a PDS1 frame.
func WriteJSONFrame(w io.Writer, frameType, flags uint8, tsUs uint64, v any) error {
	f, err := NewJSONFrame(frameType, flags, tsUs, v)
	if err != nil {
		return err
	}
	return WriteFrame(w, f)
}

// EncodePingPayload builds the 8-byte Big-Endian PING payload.
func EncodePingPayload(sendTimeUs uint64) []byte {
	buf := make([]byte, 8)
	binary.BigEndian.PutUint64(buf, sendTimeUs)
	return buf
}

// DecodePingPayload parses the 8-byte Big-Endian PING payload.
func DecodePingPayload(b []byte) (uint64, error) {
	if len(b) != 8 {
		return 0, ErrInvalidPingPayload
	}
	return binary.BigEndian.Uint64(b), nil
}

// EncodePongPayload builds the 16-byte Big-Endian PONG payload.
func EncodePongPayload(sendTimeUs uint64, fpsX10, bitrateKbps uint32) []byte {
	buf := make([]byte, 16)
	binary.BigEndian.PutUint64(buf[0:8], sendTimeUs)
	binary.BigEndian.PutUint32(buf[8:12], fpsX10)
	binary.BigEndian.PutUint32(buf[12:16], bitrateKbps)
	return buf
}

// DecodePongPayload parses the 16-byte Big-Endian PONG payload.
func DecodePongPayload(b []byte) (sendTimeUs uint64, fpsX10 uint32, bitrateKbps uint32, err error) {
	if len(b) != 16 {
		return 0, 0, 0, ErrInvalidPingPayload
	}
	return binary.BigEndian.Uint64(b[0:8]),
		binary.BigEndian.Uint32(b[8:12]),
		binary.BigEndian.Uint32(b[12:16]),
		nil
}

// QualityPreset defines the encoding parameters from PROTOCOL.md Section 3.
type QualityPreset struct {
	ID          string
	Label       string
	BitrateKbps int
	FPS         int
	MaxLongEdge int
}

// QualityPresets maps preset IDs to their protocol-defined parameters.
var QualityPresets = map[string]QualityPreset{
	"ultra_smooth": {ID: "ultra_smooth", Label: "极速抗卡", BitrateKbps: 620, FPS: 20, MaxLongEdge: 1280},
	"eco":          {ID: "eco", Label: "省流 30F", BitrateKbps: 1500, FPS: 30, MaxLongEdge: 1600},
	"balanced":     {ID: "balanced", Label: "均衡 60F", BitrateKbps: 4000, FPS: 60, MaxLongEdge: 1920},
	"original":     {ID: "original", Label: "原画 60F", BitrateKbps: 10000, FPS: 60, MaxLongEdge: 0},
}

// LookupPreset returns the preset spec, defaulting to "balanced" if unknown.
func LookupPreset(id string) QualityPreset {
	if p, ok := QualityPresets[id]; ok {
		return p
	}
	return QualityPresets["balanced"]
}

// ClientHello is the cleartext HELLO (0x01) payload sent by Client -> Host.
type ClientHello struct {
	Version       int    `json:"v"`
	ClientPub     string `json:"clientPub"`
	ClientName    string `json:"clientName"`
	WantAudio     bool   `json:"wantAudio"`
	InitialPreset string `json:"initialPreset"`
}

// MonitorInfo describes a single display on the Host.
type MonitorInfo struct {
	Index   int    `json:"index"`
	Name    string `json:"name"`
	X       int    `json:"x"`
	Y       int    `json:"y"`
	W       int    `json:"w"`
	H       int    `json:"h"`
	Primary bool   `json:"primary"`
}

// HostHello is the cleartext HELLO (0x01) payload sent by Host -> Client.
type HostHello struct {
	Version    int           `json:"v"`
	HostPub    string        `json:"hostPub"`
	HostName   string        `json:"hostName"`
	DeviceCode string        `json:"deviceCode"`
	Challenge  string        `json:"challenge"`
	Monitors   []MonitorInfo `json:"monitors"`
}

// AuthRequest is the encrypted AUTH (0x02) payload sent by Client -> Host.
type AuthRequest struct {
	Mode  string `json:"mode"`
	Proof string `json:"proof"`
}

// AuthResponse is the encrypted AUTH (0x02) payload sent by Host -> Client.
type AuthResponse struct {
	OK      bool   `json:"ok"`
	Route   string `json:"route,omitempty"`
	Width   int    `json:"width,omitempty"`
	Height  int    `json:"height,omitempty"`
	FPS     int    `json:"fps,omitempty"`
	Code    string `json:"code,omitempty"`
	Message string `json:"message,omitempty"`
}

// InputEvent is the encrypted INPUT_EVENT (0x20) payload sent by Client -> Host.
type InputEvent struct {
	T     string   `json:"t"`
	X     *float64 `json:"x,omitempty"`
	Y     *float64 `json:"y,omitempty"`
	DX    int      `json:"dx,omitempty"`
	DY    int      `json:"dy,omitempty"`
	B     string   `json:"b,omitempty"`
	D     *bool    `json:"d,omitempty"`
	Code  string   `json:"code,omitempty"`
	Ctrl  bool     `json:"ctrl,omitempty"`
	Alt   bool     `json:"alt,omitempty"`
	Shift bool     `json:"shift,omitempty"`
	Win   bool     `json:"win,omitempty"`
	S     string   `json:"s,omitempty"`
}

// ControlCmd is the encrypted CONTROL_CMD (0x21) payload sent by Client -> Host.
type ControlCmd struct {
	Cmd         string `json:"cmd"`
	Preset      string `json:"preset,omitempty"`
	BitrateKbps int    `json:"bitrateKbps,omitempty"`
	Index       *int   `json:"index,omitempty"`
	Muted       *bool  `json:"muted,omitempty"`
	Text        string `json:"text,omitempty"`
}

// ControlEvent is the encrypted CONTROL_EVENT (0x22) payload sent by Host -> Client.
type ControlEvent struct {
	Ev       string        `json:"ev"`
	W        int           `json:"w,omitempty"`
	H        int           `json:"h,omitempty"`
	Monitor  int           `json:"monitor,omitempty"`
	Encoder  string        `json:"encoder,omitempty"`
	Preset   string        `json:"preset,omitempty"`
	List     []MonitorInfo `json:"list,omitempty"`
	Text     string        `json:"text,omitempty"`
	Route    string        `json:"route,omitempty"`
	Endpoint string        `json:"endpoint,omitempty"`
	Code     string        `json:"code,omitempty"`
	Message  string        `json:"message,omitempty"`
}
