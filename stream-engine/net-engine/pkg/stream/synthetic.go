// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Synthetic Annex-B H.264 (SPS+PPS+IDR & P-slice) and IMA-ADPCM stream generator
// for headless integration testing and CI verification.

package stream

import (
	"math"

	"pangdu.local/stream/pkg/pds1"
)

// bitWriter encodes H.264 Exp-Golomb and raw bits into RBSP bytes with emulation-prevention (0x000003).
type bitWriter struct {
	raw     []byte
	cur     byte
	bitsSet uint8
}

func (bw *bitWriter) writeBit(b uint8) {
	bw.cur = (bw.cur << 1) | (b & 1)
	bw.bitsSet++
	if bw.bitsSet == 8 {
		bw.raw = append(bw.raw, bw.cur)
		bw.cur = 0
		bw.bitsSet = 0
	}
}

func (bw *bitWriter) writeBits(val uint32, n int) {
	for i := n - 1; i >= 0; i-- {
		bw.writeBit(uint8((val >> i) & 1))
	}
}

func (bw *bitWriter) writeUE(val uint32) {
	codeNum := val + 1
	bits := 0
	for tmp := codeNum; tmp > 0; tmp >>= 1 {
		bits++
	}
	leadingZeros := bits - 1
	for i := 0; i < leadingZeros; i++ {
		bw.writeBit(0)
	}
	bw.writeBits(codeNum, bits)
}

func (bw *bitWriter) writeSE(val int32) {
	var codeNum uint32
	if val <= 0 {
		codeNum = uint32(-2 * val)
	} else {
		codeNum = uint32(2*val - 1)
	}
	bw.writeUE(codeNum)
}

func (bw *bitWriter) finishRBSP() []byte {
	// rbsp_trailing_bits: 1 followed by zeros to byte boundary.
	bw.writeBit(1)
	for bw.bitsSet != 0 {
		bw.writeBit(0)
	}
	return addEmulationPrevention(bw.raw)
}

func addEmulationPrevention(rbsp []byte) []byte {
	out := make([]byte, 0, len(rbsp)+4)
	zeros := 0
	for _, b := range rbsp {
		if zeros == 2 && b <= 3 {
			out = append(out, 0x03)
			zeros = 0
		}
		out = append(out, b)
		if b == 0 {
			zeros++
		} else {
			zeros = 0
		}
	}
	return out
}

func appendAnnexBNAL(dst []byte, nalHeader byte, ebsp []byte) []byte {
	dst = append(dst, 0x00, 0x00, 0x00, 0x01, nalHeader)
	return append(dst, ebsp...)
}

// BuildSyntheticSPS builds a valid Baseline Profile H.264 SPS NAL unit (without start code).
func BuildSyntheticSPS(width, height int) []byte {
	if width < 16 {
		width = 1280
	}
	if height < 16 {
		height = 720
	}
	mbW := (width + 15) / 16
	mbH := (height + 15) / 16
	cropRight := (mbW*16 - width) / 2
	cropBottom := (mbH*16 - height) / 2

	levelIDC := uint32(31)
	if width > 1280 || height > 720 {
		levelIDC = 40
	}

	var bw bitWriter
	bw.writeBits(66, 8)         // profile_idc = 66 (Baseline)
	bw.writeBits(0xC0, 8)       // constraint_set0=1, constraint_set1=1
	bw.writeBits(levelIDC, 8)   // level_idc
	bw.writeUE(0)               // seq_parameter_set_id
	bw.writeUE(0)               // log2_max_frame_num_minus4 (frame_num = 4 bits)
	bw.writeUE(2)               // pic_order_cnt_type = 2
	bw.writeUE(1)               // max_num_ref_frames = 1
	bw.writeBit(0)              // gaps_in_frame_num_value_allowed_flag = 0
	bw.writeUE(uint32(mbW - 1)) // pic_width_in_mbs_minus1
	bw.writeUE(uint32(mbH - 1)) // pic_height_in_map_units_minus1
	bw.writeBit(1)              // frame_mbs_only_flag = 1
	bw.writeBit(1)              // direct_8x8_inference_flag = 1
	if cropRight > 0 || cropBottom > 0 {
		bw.writeBit(1) // frame_cropping_flag = 1
		bw.writeUE(0)  // left
		bw.writeUE(uint32(cropRight))
		bw.writeUE(0) // top
		bw.writeUE(uint32(cropBottom))
	} else {
		bw.writeBit(0) // frame_cropping_flag = 0
	}
	bw.writeBit(0) // vui_parameters_present_flag = 0
	return bw.finishRBSP()
}

// BuildSyntheticPPS builds a valid Baseline Profile H.264 PPS NAL unit (without start code).
func BuildSyntheticPPS() []byte {
	var bw bitWriter
	bw.writeUE(0)    // pic_parameter_set_id
	bw.writeUE(0)    // seq_parameter_set_id
	bw.writeBit(0)   // entropy_coding_mode_flag = 0 (CAVLC)
	bw.writeBit(0)   // bottom_field_pic_order_in_frame_present_flag = 0
	bw.writeUE(0)    // num_slice_groups_minus1 = 0
	bw.writeUE(0)    // num_ref_idx_l0_default_active_minus1 = 0
	bw.writeUE(0)    // num_ref_idx_l1_default_active_minus1 = 0
	bw.writeBit(0)   // weighted_pred_flag = 0
	bw.writeBits(0, 2) // weighted_bipred_idc = 0
	bw.writeSE(0)    // pic_init_qp_minus26 = 0
	bw.writeSE(0)    // pic_init_qs_minus26 = 0
	bw.writeSE(0)    // chroma_qp_index_offset = 0
	bw.writeBit(0)   // deblocking_filter_control_present_flag = 0
	bw.writeBit(0)   // constrained_intra_pred_flag = 0
	bw.writeBit(0)   // redundant_pic_cnt_present_flag = 0
	return bw.finishRBSP()
}

// SyntheticH264Generator produces valid Annex-B H.264 frames (SPS+PPS+IDR keyframes and P-slices).
type SyntheticH264Generator struct {
	width       int
	height      int
	sps         []byte
	pps         []byte
	frameNum    uint32
	idrPicID    uint32
	gopInterval uint32
}

// NewSyntheticH264Generator creates an Annex-B H.264 generator for width x height.
func NewSyntheticH264Generator(width, height int, gopInterval uint32) *SyntheticH264Generator {
	if gopInterval == 0 {
		gopInterval = 30
	}
	return &SyntheticH264Generator{
		width:       width,
		height:      height,
		sps:         BuildSyntheticSPS(width, height),
		pps:         BuildSyntheticPPS(),
		gopInterval: gopInterval,
	}
}

// Resize updates SPS parameters and resets the next frame to a keyframe.
func (g *SyntheticH264Generator) Resize(width, height int) {
	if width == g.width && height == g.height {
		return
	}
	g.width = width
	g.height = height
	g.sps = BuildSyntheticSPS(width, height)
	g.frameNum = 0
}

// NextFrame returns the next Annex-B H.264 access unit and whether it is an IDR keyframe.
func (g *SyntheticH264Generator) NextFrame(forceIDR bool) (annexB []byte, isKeyframe bool) {
	if forceIDR || g.frameNum%g.gopInterval == 0 {
		isKeyframe = true
		g.frameNum = 0
	}

	var bw bitWriter
	bw.writeUE(0) // first_mb_in_slice = 0
	if isKeyframe {
		bw.writeUE(7)                    // slice_type = 7 (I slice)
		bw.writeUE(0)                    // pic_parameter_set_id = 0
		bw.writeBits(0, 4)               // frame_num = 0
		bw.writeUE(g.idrPicID & 0xFFFF)  // idr_pic_id
		bw.writeBit(0)                   // no_output_of_prior_pics_flag
		bw.writeBit(0)                   // long_term_reference_flag
		bw.writeSE(0)                    // slice_qp_delta
		// Synthetic deterministic slice body marker (safe CAVLC padding bytes).
		bw.writeBits(0x15A5, 16)
		bw.writeBits(g.idrPicID, 16)
		g.idrPicID++
	} else {
		bw.writeUE(5)                     // slice_type = 5 (P slice)
		bw.writeUE(0)                     // pic_parameter_set_id = 0
		bw.writeBits(g.frameNum&0x0F, 4)  // frame_num (4 bits)
		bw.writeBit(0)                    // num_ref_idx_active_override_flag
		bw.writeBit(0)                    // ref_pic_list_modification_flag_l0
		bw.writeBit(0)                    // adaptive_ref_pic_marking_mode_flag
		bw.writeSE(0)                     // slice_qp_delta
		// P-skip run across macroblocks (valid minimal P-slice structure).
		mbTotal := uint32(((g.width + 15) / 16) * ((g.height + 15) / 16))
		bw.writeUE(mbTotal)
	}
	sliceEBSP := bw.finishRBSP()

	g.frameNum++

	if isKeyframe {
		out := make([]byte, 0, len(g.sps)+len(g.pps)+len(sliceEBSP)+15)
		out = appendAnnexBNAL(out, 0x67, g.sps) // SPS
		out = appendAnnexBNAL(out, 0x68, g.pps) // PPS
		out = appendAnnexBNAL(out, 0x65, sliceEBSP) // IDR slice
		return out, true
	}

	out := make([]byte, 0, len(sliceEBSP)+5)
	out = appendAnnexBNAL(out, 0x41, sliceEBSP) // Non-IDR P-slice
	return out, false
}

// SyntheticAudioGenerator generates 48kHz stereo IMA-ADPCM 256-sample blocks of a gentle 440Hz test tone.
type SyntheticAudioGenerator struct {
	sampleRate uint16
	channels   uint8
	enc        *pds1.ADPCMBlockEncoder
	phase      float64
}

// NewSyntheticAudioGenerator creates a 48kHz stereo IMA-ADPCM generator.
func NewSyntheticAudioGenerator() *SyntheticAudioGenerator {
	enc, _ := pds1.NewADPCMBlockEncoder(48000, 2)
	return &SyntheticAudioGenerator{
		sampleRate: 48000,
		channels:   2,
		enc:        enc,
	}
}

// NextBlock encodes one 256-sample stereo IMA-ADPCM payload ready for AUDIO_ADPCM (0x11).
func (a *SyntheticAudioGenerator) NextBlock() ([]byte, error) {
	const samples = pds1.DefaultADPCMBlockSamples
	pcm := make([]int16, samples*int(a.channels))
	step := 2 * math.Pi * 440.0 / float64(a.sampleRate)
	for i := 0; i < samples; i++ {
		val := int16(4000.0 * math.Sin(a.phase))
		pcm[i*2] = val
		pcm[i*2+1] = val
		a.phase += step
		if a.phase >= 2*math.Pi {
			a.phase -= 2 * math.Pi
		}
	}
	return a.enc.EncodeBlock(pcm)
}
