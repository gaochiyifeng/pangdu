// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Clean-room stereo/mono IMA-ADPCM & raw PCM16LE payload codec for PDS1 AUDIO_ADPCM (0x11).

package pds1

import (
	"encoding/binary"
	"errors"
	"fmt"
)

const (
	// AudioHeaderSize is the 4-byte AUDIO_ADPCM payload prefix:
	// sampleRate (uint16 BE) + channels (uint8) + flags (uint8).
	AudioHeaderSize = 4

	// DefaultADPCMBlockSamples is the nominal samples-per-channel per block (PROTOCOL.md Section 1).
	DefaultADPCMBlockSamples = 256
)

var (
	ErrInvalidAudioPayload  = errors.New("pds1: invalid AUDIO_ADPCM payload")
	ErrUnsupportedChannels  = errors.New("pds1: only mono (1) and stereo (2) channels are supported")
	ErrInvalidPCMLength     = errors.New("pds1: PCM sample count must be non-empty and divisible by channels")
	ErrInvalidADPCMStateIdx = errors.New("pds1: IMA-ADPCM step index out of range")
)

// Standard IMA-ADPCM step-size lookup table (89 entries).
var imaStepTable = [89]int{
	7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
	19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
	50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
	130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
	337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
	876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
	2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
	5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
	15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
}

// Standard IMA-ADPCM index adjustment table (16 entries).
var imaIndexTable = [16]int{
	-1, -1, -1, -1, 2, 4, 6, 8,
	-1, -1, -1, -1, 2, 4, 6, 8,
}

func clampInt(v, lo, hi int) int {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}

// imaChannelState tracks predictor and step index for a single channel.
type imaChannelState struct {
	predictor int
	stepIndex int
}

func (st *imaChannelState) encodeSample(sample int16) uint8 {
	step := imaStepTable[st.stepIndex]
	diff := int(sample) - st.predictor

	var code uint8
	if diff < 0 {
		code = 8
		diff = -diff
	}

	diffq := step >> 3
	if diff >= step {
		code |= 4
		diff -= step
		diffq += step
	}
	step >>= 1
	if diff >= step {
		code |= 2
		diff -= step
		diffq += step
	}
	step >>= 1
	if diff >= step {
		code |= 1
		diffq += step
	}

	if code&8 != 0 {
		st.predictor -= diffq
	} else {
		st.predictor += diffq
	}
	st.predictor = clampInt(st.predictor, -32768, 32767)
	st.stepIndex = clampInt(st.stepIndex+imaIndexTable[code], 0, len(imaStepTable)-1)
	return code
}

func (st *imaChannelState) decodeNibble(code uint8) int16 {
	code &= 0x0F
	step := imaStepTable[st.stepIndex]
	diffq := step >> 3
	if code&4 != 0 {
		diffq += step
	}
	if code&2 != 0 {
		diffq += step >> 1
	}
	if code&1 != 0 {
		diffq += step >> 2
	}
	if code&8 != 0 {
		st.predictor -= diffq
	} else {
		st.predictor += diffq
	}
	st.predictor = clampInt(st.predictor, -32768, 32767)
	st.stepIndex = clampInt(st.stepIndex+imaIndexTable[code], 0, len(imaStepTable)-1)
	return int16(st.predictor)
}

// ADPCMBlockEncoder encodes consecutive mono or stereo PCM16 blocks into AUDIO_ADPCM (0x11) payloads
// while preserving stepIndex continuity across blocks.
type ADPCMBlockEncoder struct {
	sampleRate uint16
	channels   uint8
	stepIndex  [2]int
}

// NewADPCMBlockEncoder constructs a stateful IMA-ADPCM block encoder for mono (1) or stereo (2) audio.
func NewADPCMBlockEncoder(sampleRate uint16, channels uint8) (*ADPCMBlockEncoder, error) {
	if channels != 1 && channels != 2 {
		return nil, ErrUnsupportedChannels
	}
	return &ADPCMBlockEncoder{
		sampleRate: sampleRate,
		channels:   channels,
	}, nil
}

// EncodeBlock encodes interleaved PCM16 samples into a PDS1 AUDIO_ADPCM (0x11) payload (flags = 0x00).
//
// Wire layout:
//   - Bytes 0..3: AudioHeader (sampleRate uint16 BE, channels uint8, flags=0x00)
//   - Per-channel 4B IMA header (channels * 4 bytes):
//       [predictor int16 LE, stepIndex uint8 (0..88), padFlag uint8]
//     where predictor equals sample[0] of that channel.
//     For mono, padFlag=1 indicates the final high nibble is unused padding when (samplesPerCh-1) is odd.
//   - Encoded nibbles for sample indices 1..samplesPerCh-1:
//     - Mono: 2 nibbles per byte (low nibble first, high nibble second).
//     - Stereo: 1 byte per stereo frame (low nibble = ch0, high nibble = ch1).
func (e *ADPCMBlockEncoder) EncodeBlock(pcm []int16) ([]byte, error) {
	ch := int(e.channels)
	if len(pcm) == 0 || len(pcm)%ch != 0 {
		return nil, ErrInvalidPCMLength
	}
	samplesPerCh := len(pcm) / ch
	rem := samplesPerCh - 1

	var dataLen int
	var monoPad uint8
	if ch == 1 {
		dataLen = (rem + 1) / 2
		if rem%2 == 1 {
			monoPad = 1
		}
	} else {
		dataLen = rem
	}

	out := make([]byte, AudioHeaderSize+ch*4+dataLen)
	binary.BigEndian.PutUint16(out[0:2], e.sampleRate)
	out[2] = e.channels
	out[3] = 0x00 // IMA-ADPCM

	var states [2]imaChannelState
	for c := 0; c < ch; c++ {
		states[c] = imaChannelState{
			predictor: int(pcm[c]),
			stepIndex: e.stepIndex[c],
		}
		off := AudioHeaderSize + c*4
		binary.LittleEndian.PutUint16(out[off:off+2], uint16(pcm[c]))
		out[off+2] = uint8(states[c].stepIndex)
		if c == 0 {
			out[off+3] = monoPad
		}
	}

	dataOff := AudioHeaderSize + ch*4
	if ch == 1 {
		for i := 1; i < samplesPerCh; i++ {
			nib := states[0].encodeSample(pcm[i])
			byteIdx := dataOff + (i-1)/2
			if (i-1)%2 == 0 {
				out[byteIdx] = nib
			} else {
				out[byteIdx] |= nib << 4
			}
		}
	} else {
		for i := 1; i < samplesPerCh; i++ {
			nibL := states[0].encodeSample(pcm[i*2])
			nibR := states[1].encodeSample(pcm[i*2+1])
			out[dataOff+(i-1)] = nibL | (nibR << 4)
		}
	}

	for c := 0; c < ch; c++ {
		e.stepIndex[c] = states[c].stepIndex
	}
	return out, nil
}

// EncodeADPCM encodes a single standalone mono/stereo PCM16 block into AUDIO_ADPCM (0x11) payload.
func EncodeADPCM(sampleRate uint16, channels uint8, pcm []int16) ([]byte, error) {
	enc, err := NewADPCMBlockEncoder(sampleRate, channels)
	if err != nil {
		return nil, err
	}
	return enc.EncodeBlock(pcm)
}

// EncodeRawPCM16 builds a PDS1 AUDIO_ADPCM (0x11) payload using raw PCM16LE fallback (flags = 0x01).
func EncodeRawPCM16(sampleRate uint16, channels uint8, pcm []int16) ([]byte, error) {
	if channels != 1 && channels != 2 {
		return nil, ErrUnsupportedChannels
	}
	if len(pcm) == 0 || len(pcm)%int(channels) != 0 {
		return nil, ErrInvalidPCMLength
	}
	out := make([]byte, AudioHeaderSize+len(pcm)*2)
	binary.BigEndian.PutUint16(out[0:2], sampleRate)
	out[2] = channels
	out[3] = FlagAudioRawPCM16
	for i, s := range pcm {
		binary.LittleEndian.PutUint16(out[AudioHeaderSize+i*2:], uint16(s))
	}
	return out, nil
}

// AudioPacket represents a decoded PDS1 AUDIO_ADPCM (0x11) packet.
type AudioPacket struct {
	SampleRate uint16
	Channels   uint8
	Flags      uint8
	PCM        []int16 // Interleaved PCM16 samples
}

// DecodeAudioPayload decodes an AUDIO_ADPCM (0x11) payload (both IMA-ADPCM and raw PCM16LE fallback).
func DecodeAudioPayload(payload []byte) (AudioPacket, error) {
	if len(payload) < AudioHeaderSize {
		return AudioPacket{}, ErrInvalidAudioPayload
	}
	sampleRate := binary.BigEndian.Uint16(payload[0:2])
	channels := payload[2]
	flags := payload[3]
	if channels != 1 && channels != 2 {
		return AudioPacket{}, ErrUnsupportedChannels
	}

	body := payload[AudioHeaderSize:]
	if flags&FlagAudioRawPCM16 != 0 {
		if len(body) == 0 || len(body)%(int(channels)*2) != 0 {
			return AudioPacket{}, ErrInvalidAudioPayload
		}
		pcm := make([]int16, len(body)/2)
		for i := range pcm {
			pcm[i] = int16(binary.LittleEndian.Uint16(body[i*2:]))
		}
		return AudioPacket{
			SampleRate: sampleRate,
			Channels:   channels,
			Flags:      flags,
			PCM:        pcm,
		}, nil
	}

	ch := int(channels)
	if len(body) < ch*4 {
		return AudioPacket{}, ErrInvalidAudioPayload
	}
	var states [2]imaChannelState
	for c := 0; c < ch; c++ {
		off := c * 4
		pred := int16(binary.LittleEndian.Uint16(body[off : off+2]))
		idx := int(body[off+2])
		if idx >= len(imaStepTable) {
			return AudioPacket{}, fmt.Errorf("%w: %d", ErrInvalidADPCMStateIdx, idx)
		}
		states[c] = imaChannelState{
			predictor: int(pred),
			stepIndex: idx,
		}
	}
	data := body[ch*4:]

	if ch == 1 {
		pad := int(body[3] & 0x01)
		rem := len(data)*2 - pad
		if rem < 0 {
			return AudioPacket{}, ErrInvalidAudioPayload
		}
		pcm := make([]int16, 1+rem)
		pcm[0] = int16(states[0].predictor)
		for i := 0; i < rem; i++ {
			b := data[i/2]
			var nib uint8
			if i%2 == 0 {
				nib = b & 0x0F
			} else {
				nib = b >> 4
			}
			pcm[1+i] = states[0].decodeNibble(nib)
		}
		return AudioPacket{
			SampleRate: sampleRate,
			Channels:   channels,
			Flags:      flags,
			PCM:        pcm,
		}, nil
	}

	// Stereo: 1 byte per stereo sample frame (low nibble = ch0, high nibble = ch1).
	samplesPerCh := 1 + len(data)
	pcm := make([]int16, samplesPerCh*2)
	pcm[0] = int16(states[0].predictor)
	pcm[1] = int16(states[1].predictor)
	for i, b := range data {
		pcm[(i+1)*2] = states[0].decodeNibble(b & 0x0F)
		pcm[(i+1)*2+1] = states[1].decodeNibble(b >> 4)
	}
	return AudioPacket{
		SampleRate: sampleRate,
		Channels:   channels,
		Flags:      flags,
		PCM:        pcm,
	}, nil
}
