// Copyright (c) 2026 Pangdu. Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
#pragma once
// PangduStream v1 — WASAPI Loopback System Audio Capture + 48kHz Stereo IMA-ADPCM Codec
// Matches PROTOCOL.md FrameType AUDIO_ADPCM (0x11):
//   4B header: sampleRate (uint16 BE = 48000), channels (uint8 = 2), flags (uint8 = 0x00 ADPCM / 0x01 PCM16LE)
//   + Stereo IMA-ADPCM 256-sample block:
//     8B block state header: [predL int16 LE, idxL uint8, 0, predR int16 LE, idxR uint8, 0]
//     256B interleaved nibbles: byte[i] = (nibbleL & 0x0F) | ((nibbleR & 0x0F) << 4)
//   Total payload per 256-sample stereo block = 268 bytes (5.333ms @ 48kHz).
// 100% clean-room C++17 / Win32.

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <mmreg.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <avrt.h>
#include <wrl/client.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <functional>
#include <thread>
#include <vector>

#include "pds1_proto.hpp"

namespace pds1 {

// Standard IMA/DVI-ADPCM Step & Index Tables
static constexpr int kImaIndexTable[16] = {
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8
};

static constexpr int kImaStepTable[89] = {
        7,     8,     9,    10,    11,    12,    13,    14,    16,    17,
       19,    21,    23,    25,    28,    31,    34,    37,    41,    45,
       50,    55,    60,    66,    73,    80,    88,    97,   107,   118,
      130,   143,   157,   173,   190,   209,   230,   253,   279,   307,
      337,   371,   408,   449,   494,   544,   598,   658,   724,   796,
      876,   963,  1060,  1166,  1282,  1411,  1552,  1707,  1878,  2066,
     2272,  2499,  2749,  3024,  3327,  3660,  4026,  4428,  4871,  5358,
     5894,  6484,  7132,  7845,  8630,  9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
};

class ImaAdpcmCodec {
public:
    static constexpr uint16_t kSampleRate = 48000;
    static constexpr uint8_t  kChannels   = 2;
    static constexpr size_t   kBlockSamples = 256; // per channel

    struct ChannelState {
        int predictor = 0;
        int index = 0;
    };

    void reset() {
        stL_ = {};
        stR_ = {};
        initialized_ = false;
    }

    static inline uint8_t encodeNibble(int16_t sample, ChannelState& st) {
        int step = kImaStepTable[st.index];
        int diff = static_cast<int>(sample) - st.predictor;
        uint8_t code = 0;
        if (diff < 0) {
            code = 8;
            diff = -diff;
        }
        int vpdiff = step >> 3;
        if (diff >= step) { code |= 4; diff -= step; vpdiff += step; }
        step >>= 1;
        if (diff >= step) { code |= 2; diff -= step; vpdiff += step; }
        step >>= 1;
        if (diff >= step) { code |= 1; vpdiff += step; }

        if (code & 8) st.predictor -= vpdiff;
        else          st.predictor += vpdiff;

        st.predictor = std::clamp(st.predictor, -32768, 32767);
        st.index = std::clamp(st.index + kImaIndexTable[code], 0, 88);
        return code;
    }

    static inline int16_t decodeNibble(uint8_t code, ChannelState& st) {
        code &= 0x0Fu;
        int step = kImaStepTable[st.index];
        int vpdiff = step >> 3;
        if (code & 4) vpdiff += step;
        if (code & 2) vpdiff += step >> 1;
        if (code & 1) vpdiff += step >> 2;

        if (code & 8) st.predictor -= vpdiff;
        else          st.predictor += vpdiff;

        st.predictor = std::clamp(st.predictor, -32768, 32767);
        st.index = std::clamp(st.index + kImaIndexTable[code], 0, 88);
        return static_cast<int16_t>(st.predictor);
    }

    // Encodes exactly 256 stereo sample frames (512 int16_t values: L0,R0,L1,R1,...)
    // into a complete AUDIO_ADPCM (0x11) payload (268 bytes).
    void encodeStereoBlock256(const int16_t* pcm512, std::vector<uint8_t>& outPayload) {
        if (!initialized_) {
            stL_.predictor = pcm512[0];
            stL_.index = 0;
            stR_.predictor = pcm512[1];
            stR_.index = 0;
            initialized_ = true;
        }

        outPayload.resize(4 + 8 + kBlockSamples);
        // 4B AUDIO_ADPCM header
        writeBe16(outPayload.data() + 0, kSampleRate);
        outPayload[2] = kChannels;
        outPayload[3] = kAudioFlagAdpcm;

        // 8B stereo block initial predictor/index header (self-contained for packet-loss resilience)
        int16_t predL = static_cast<int16_t>(stL_.predictor);
        int16_t predR = static_cast<int16_t>(stR_.predictor);
        outPayload[4]  = static_cast<uint8_t>(predL & 0xFF);
        outPayload[5]  = static_cast<uint8_t>((predL >> 8) & 0xFF);
        outPayload[6]  = static_cast<uint8_t>(stL_.index);
        outPayload[7]  = 0;
        outPayload[8]  = static_cast<uint8_t>(predR & 0xFF);
        outPayload[9]  = static_cast<uint8_t>((predR >> 8) & 0xFF);
        outPayload[10] = static_cast<uint8_t>(stR_.index);
        outPayload[11] = 0;

        // 256B interleaved nibbles (low nibble = Left, high nibble = Right)
        uint8_t* nibs = outPayload.data() + 12;
        for (size_t i = 0; i < kBlockSamples; ++i) {
            uint8_t nL = encodeNibble(pcm512[i * 2], stL_);
            uint8_t nR = encodeNibble(pcm512[i * 2 + 1], stR_);
            nibs[i] = static_cast<uint8_t>((nL & 0x0Fu) | ((nR & 0x0Fu) << 4));
        }
    }

    static bool decodeFramePayload(const uint8_t* payload, size_t len,
                                   std::vector<int16_t>& outPcm,
                                   uint16_t& outSampleRate,
                                   uint8_t& outChannels) {
        outPcm.clear();
        if (!payload || len < 4) return false;
        outSampleRate = readBe16(payload);
        outChannels = payload[2];
        uint8_t flags = payload[3];
        const uint8_t* body = payload + 4;
        size_t bodyLen = len - 4;

        if (flags == kAudioFlagPcm16Le) {
            size_t count = bodyLen / 2;
            outPcm.resize(count);
            for (size_t i = 0; i < count; ++i) {
                int16_t s = static_cast<int16_t>(
                    static_cast<uint16_t>(body[i * 2]) |
                    (static_cast<uint16_t>(body[i * 2 + 1]) << 8));
                outPcm[i] = s;
            }
            return true;
        }

        if (outChannels == 2) {
            constexpr size_t kStereoBlockBytes = 8 + kBlockSamples;
            if (bodyLen < kStereoBlockBytes) return false;
            size_t numBlocks = bodyLen / kStereoBlockBytes;
            outPcm.reserve(numBlocks * kBlockSamples * 2);
            for (size_t b = 0; b < numBlocks; ++b) {
                const uint8_t* blk = body + b * kStereoBlockBytes;
                ChannelState sL, sR;
                sL.predictor = static_cast<int16_t>(
                    static_cast<uint16_t>(blk[0]) | (static_cast<uint16_t>(blk[1]) << 8));
                sL.index = std::clamp<int>(blk[2], 0, 88);
                sR.predictor = static_cast<int16_t>(
                    static_cast<uint16_t>(blk[4]) | (static_cast<uint16_t>(blk[5]) << 8));
                sR.index = std::clamp<int>(blk[6], 0, 88);
                const uint8_t* nibs = blk + 8;
                for (size_t i = 0; i < kBlockSamples; ++i) {
                    outPcm.push_back(decodeNibble(nibs[i] & 0x0Fu, sL));
                    outPcm.push_back(decodeNibble((nibs[i] >> 4) & 0x0Fu, sR));
                }
            }
            return true;
        } else if (outChannels == 1) {
            constexpr size_t kMonoBlockBytes = 4 + (kBlockSamples / 2);
            if (bodyLen < kMonoBlockBytes) return false;
            size_t numBlocks = bodyLen / kMonoBlockBytes;
            outPcm.reserve(numBlocks * kBlockSamples);
            for (size_t b = 0; b < numBlocks; ++b) {
                const uint8_t* blk = body + b * kMonoBlockBytes;
                ChannelState st;
                st.predictor = static_cast<int16_t>(
                    static_cast<uint16_t>(blk[0]) | (static_cast<uint16_t>(blk[1]) << 8));
                st.index = std::clamp<int>(blk[2], 0, 88);
                const uint8_t* nibs = blk + 4;
                for (size_t i = 0; i < kBlockSamples / 2; ++i) {
                    outPcm.push_back(decodeNibble(nibs[i] & 0x0Fu, st));
                    outPcm.push_back(decodeNibble((nibs[i] >> 4) & 0x0Fu, st));
                }
            }
            return true;
        }
        return false;
    }

    // Round-trip self-test returning exact SNR (dB) over 16 blocks (4096 stereo samples).
    static double selfTestSnrDb() {
        constexpr int kBlocks = 16;
        constexpr double kPi = 3.14159265358979323846;
        ImaAdpcmCodec enc;
        double signalPower = 0.0;
        double noisePower = 0.0;

        std::vector<int16_t> inBlock(kBlockSamples * 2);
        std::vector<uint8_t> encoded;
        std::vector<int16_t> decoded;

        for (int b = 0; b < kBlocks; ++b) {
            for (size_t i = 0; i < kBlockSamples; ++i) {
                double t = static_cast<double>(b * kBlockSamples + i) / static_cast<double>(kSampleRate);
                inBlock[i * 2]     = static_cast<int16_t>(std::lround(20000.0 * std::sin(2.0 * kPi * 440.0 * t)));
                inBlock[i * 2 + 1] = static_cast<int16_t>(std::lround(18000.0 * std::sin(2.0 * kPi * 1000.0 * t)));
            }
            enc.encodeStereoBlock256(inBlock.data(), encoded);
            uint16_t sr = 0;
            uint8_t ch = 0;
            if (!decodeFramePayload(encoded.data(), encoded.size(), decoded, sr, ch)) return -1.0;
            if (sr != kSampleRate || ch != kChannels || decoded.size() != inBlock.size()) return -1.0;

            for (size_t k = 0; k < inBlock.size(); ++k) {
                double s = static_cast<double>(inBlock[k]);
                double e = s - static_cast<double>(decoded[k]);
                signalPower += s * s;
                noisePower  += e * e;
            }
        }
        if (noisePower <= 1e-9) return 99.0;
        return 10.0 * std::log10(signalPower / noisePower);
    }

private:
    ChannelState stL_{};
    ChannelState stR_{};
    bool initialized_ = false;
};

class AudioWasapiLoopback {
public:
    using AudioCallback = std::function<void(const uint8_t* payload, size_t len, uint64_t tsUs)>;

    AudioWasapiLoopback() = default;
    ~AudioWasapiLoopback() { stop(); }

    AudioWasapiLoopback(const AudioWasapiLoopback&) = delete;
    AudioWasapiLoopback& operator=(const AudioWasapiLoopback&) = delete;

    bool start(AudioCallback cb) {
        stop();
        callback_ = std::move(cb);
        running_.store(true, std::memory_order_release);
        thread_ = std::thread([this]() { workerLoop(); });
        return true;
    }

    void stop() {
        running_.store(false, std::memory_order_release);
        if (thread_.joinable()) {
            thread_.join();
        }
        active_.store(false, std::memory_order_relaxed);
    }

    void setMuted(bool muted) { muted_.store(muted, std::memory_order_relaxed); }
    bool isMuted() const { return muted_.load(std::memory_order_relaxed); }
    bool isActive() const { return active_.load(std::memory_order_relaxed); }

private:
    static constexpr GUID kSubFormatPcm =
        { 0x00000001, 0x0000, 0x0010, { 0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71 } };
    static constexpr GUID kSubFormatFloat =
        { 0x00000003, 0x0000, 0x0010, { 0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71 } };

    AudioCallback callback_;
    std::atomic<bool> running_{ false };
    std::atomic<bool> muted_{ false };
    std::atomic<bool> active_{ false };
    std::thread thread_;

    static inline int16_t floatToInt16(float f) {
        f = std::clamp(f, -1.0f, 1.0f);
        int v = static_cast<int>(std::lrintf(f * 32767.0f));
        return static_cast<int16_t>(std::clamp(v, -32768, 32767));
    }

    void workerLoop() {
        HRESULT hrCo = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        DWORD mmcssTask = 0;
        HANDLE hMmcss = AvSetMmThreadCharacteristicsW(L"Pro Audio", &mmcssTask);

        while (running_.load(std::memory_order_acquire)) {
            if (!runCaptureSession()) {
                active_.store(false, std::memory_order_relaxed);
                // Wait 500ms before retrying if audio device was unplugged or unavailable
                for (int i = 0; i < 25 && running_.load(std::memory_order_acquire); ++i) {
                    Sleep(20);
                }
            }
        }

        active_.store(false, std::memory_order_relaxed);
        if (hMmcss) AvRevertMmThreadCharacteristics(hMmcss);
        if (SUCCEEDED(hrCo)) CoUninitialize();
    }

    bool runCaptureSession() {
        Microsoft::WRL::ComPtr<IMMDeviceEnumerator> enumerator;
        HRESULT hr = CoCreateInstance(
            __uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
            IID_PPV_ARGS(&enumerator));
        if (FAILED(hr) || !enumerator) return false;

        Microsoft::WRL::ComPtr<IMMDevice> device;
        hr = enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device);
        if (FAILED(hr) || !device) return false;

        Microsoft::WRL::ComPtr<IAudioClient> audioClient;
        hr = device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr,
                              reinterpret_cast<void**>(audioClient.GetAddressOf()));
        if (FAILED(hr) || !audioClient) return false;

        WAVEFORMATEX* mixFmt = nullptr;
        hr = audioClient->GetMixFormat(&mixFmt);
        if (FAILED(hr) || !mixFmt) return false;

        struct MixFmtGuard {
            WAVEFORMATEX* p;
            ~MixFmtGuard() { if (p) CoTaskMemFree(p); }
        } fmtGuard{ mixFmt };

        // Determine sample format
        bool isFloat = false;
        int bitsPerSample = mixFmt->wBitsPerSample;
        int srcChannels = mixFmt->nChannels;
        uint32_t srcRate = mixFmt->nSamplesPerSec;

        if (mixFmt->wFormatTag == WAVE_FORMAT_IEEE_FLOAT) {
            isFloat = true;
        } else if (mixFmt->wFormatTag == WAVE_FORMAT_PCM) {
            isFloat = false;
        } else if (mixFmt->wFormatTag == WAVE_FORMAT_EXTENSIBLE &&
                   mixFmt->cbSize >= sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX)) {
            const auto* ext = reinterpret_cast<const WAVEFORMATEXTENSIBLE*>(mixFmt);
            if (IsEqualGUID(ext->SubFormat, kSubFormatFloat)) {
                isFloat = true;
            } else if (IsEqualGUID(ext->SubFormat, kSubFormatPcm)) {
                isFloat = false;
            } else {
                return false;
            }
        } else {
            return false;
        }

        if (srcChannels <= 0 || srcRate == 0) return false;

        // 40ms shared-mode loopback buffer
        REFERENCE_TIME hnsBuffer = 400000;
        hr = audioClient->Initialize(
            AUDCLNT_SHAREMODE_SHARED,
            AUDCLNT_STREAMFLAGS_LOOPBACK,
            hnsBuffer,
            0,
            mixFmt,
            nullptr);
        if (FAILED(hr)) return false;

        Microsoft::WRL::ComPtr<IAudioCaptureClient> capClient;
        hr = audioClient->GetService(IID_PPV_ARGS(&capClient));
        if (FAILED(hr) || !capClient) return false;

        hr = audioClient->Start();
        if (FAILED(hr)) return false;

        active_.store(true, std::memory_order_relaxed);

        ImaAdpcmCodec codec;
        std::vector<float> stereoIn;
        std::vector<int16_t> pcmAccum;
        pcmAccum.reserve(ImaAdpcmCodec::kBlockSamples * 4);
        std::vector<uint8_t> encodedFrame;
        int silentBlocks = 0;
        bool inDtxSilence = false;

        // Linear resampler state (srcRate -> 48000 Hz)
        double step = static_cast<double>(srcRate) / static_cast<double>(ImaAdpcmCodec::kSampleRate);
        double fracPos = 0.0;
        float prevL = 0.0f, prevR = 0.0f;
        bool hasPrev = false;

        while (running_.load(std::memory_order_acquire)) {
            UINT32 packetFrames = 0;
            hr = capClient->GetNextPacketSize(&packetFrames);
            if (FAILED(hr)) {
                audioClient->Stop();
                return false; // Device invalidated -> trigger reconnect
            }
            if (packetFrames == 0) {
                Sleep(4);
                continue;
            }

            while (packetFrames > 0 && running_.load(std::memory_order_acquire)) {
                BYTE* data = nullptr;
                UINT32 numFrames = 0;
                DWORD flags = 0;
                hr = capClient->GetBuffer(&data, &numFrames, &flags, nullptr, nullptr);
                if (FAILED(hr)) {
                    audioClient->Stop();
                    return false;
                }

                bool muted = muted_.load(std::memory_order_relaxed);
                bool silent = (flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0 || !data;

                if (!muted && numFrames > 0) {
                    stereoIn.resize(static_cast<size_t>(numFrames) * 2u);
                    if (silent) {
                        std::fill(stereoIn.begin(), stereoIn.end(), 0.0f);
                    } else {
                        convertToStereoFloat(data, numFrames, srcChannels, isFloat, bitsPerSample, stereoIn.data());
                    }

                    if (srcRate == ImaAdpcmCodec::kSampleRate) {
                        for (UINT32 i = 0; i < numFrames; ++i) {
                            pcmAccum.push_back(floatToInt16(stereoIn[i * 2]));
                            pcmAccum.push_back(floatToInt16(stereoIn[i * 2 + 1]));
                        }
                    } else {
                        // Linear interpolation resampling to 48kHz stereo
                        if (!hasPrev) {
                            prevL = stereoIn[0];
                            prevR = stereoIn[1];
                            hasPrev = true;
                        }
                        double totalFrames = static_cast<double>(numFrames);
                        while (fracPos < totalFrames) {
                            int idx = static_cast<int>(std::floor(fracPos));
                            float alpha = static_cast<float>(fracPos - idx);
                            float l0 = (idx <= 0) ? prevL : stereoIn[(idx - 1) * 2];
                            float r0 = (idx <= 0) ? prevR : stereoIn[(idx - 1) * 2 + 1];
                            float l1 = stereoIn[std::min<int>(idx, static_cast<int>(numFrames) - 1) * 2];
                            float r1 = stereoIn[std::min<int>(idx, static_cast<int>(numFrames) - 1) * 2 + 1];
                            pcmAccum.push_back(floatToInt16(l0 + (l1 - l0) * alpha));
                            pcmAccum.push_back(floatToInt16(r0 + (r1 - r0) * alpha));
                            fracPos += step;
                        }
                        fracPos -= totalFrames;
                        prevL = stereoIn[(numFrames - 1) * 2];
                        prevR = stereoIn[(numFrames - 1) * 2 + 1];
                    }

                    // Emit full 256-sample stereo IMA-ADPCM blocks with DTX silence suppression
                    // (saves ~384 kbps of wasted zero audio packets when the PC is silent!).
                    constexpr size_t kStereoShorts = ImaAdpcmCodec::kBlockSamples * 2;
                    size_t offset = 0;
                    while (offset + kStereoShorts <= pcmAccum.size()) {
                        const int16_t* blk = pcmAccum.data() + offset;
                        int peak = 0;
                        if (!silent) {
                            for (size_t i = 0; i < kStereoShorts; ++i) {
                                int a = blk[i] < 0 ? -static_cast<int>(blk[i]) : static_cast<int>(blk[i]);
                                if (a > peak) peak = a;
                            }
                        }
                        if (peak < 16) {
                            ++silentBlocks;
                            if (silentBlocks > 24) {
                                inDtxSilence = true;
                                offset += kStereoShorts;
                                continue;
                            }
                        } else {
                            if (inDtxSilence) {
                                codec.reset();
                                inDtxSilence = false;
                            }
                            silentBlocks = 0;
                        }
                        codec.encodeStereoBlock256(blk, encodedFrame);
                        if (callback_) {
                            callback_(encodedFrame.data(), encodedFrame.size(), nowUs());
                        }
                        offset += kStereoShorts;
                    }
                    if (offset > 0) {
                        pcmAccum.erase(pcmAccum.begin(), pcmAccum.begin() + static_cast<ptrdiff_t>(offset));
                    }
                } else if (muted) {
                    pcmAccum.clear();
                    codec.reset();
                    silentBlocks = 0;
                    inDtxSilence = false;
                }

                capClient->ReleaseBuffer(numFrames);
                hr = capClient->GetNextPacketSize(&packetFrames);
                if (FAILED(hr)) {
                    audioClient->Stop();
                    return false;
                }
            }
        }

        audioClient->Stop();
        return true;
    }

    static void convertToStereoFloat(const BYTE* src, UINT32 numFrames, int channels,
                                     bool isFloat, int bitsPerSample, float* dstStereo) {
        if (isFloat && bitsPerSample == 32) {
            const float* f = reinterpret_cast<const float*>(src);
            if (channels == 1) {
                for (UINT32 i = 0; i < numFrames; ++i) {
                    dstStereo[i * 2] = f[i];
                    dstStereo[i * 2 + 1] = f[i];
                }
            } else {
                for (UINT32 i = 0; i < numFrames; ++i) {
                    const float* fr = f + static_cast<size_t>(i) * static_cast<size_t>(channels);
                    float l = fr[0];
                    float r = fr[1];
                    if (channels >= 6) {
                        // Gentle 5.1/7.1 downmix (FL/FR + 0.707*FC + 0.5*SL/SR)
                        float c = fr[2] * 0.707f;
                        l = std::clamp(l + c + fr[4] * 0.5f, -1.0f, 1.0f);
                        r = std::clamp(r + c + fr[5] * 0.5f, -1.0f, 1.0f);
                    }
                    dstStereo[i * 2] = l;
                    dstStereo[i * 2 + 1] = r;
                }
            }
        } else if (!isFloat && bitsPerSample == 16) {
            const int16_t* s = reinterpret_cast<const int16_t*>(src);
            constexpr float inv = 1.0f / 32768.0f;
            for (UINT32 i = 0; i < numFrames; ++i) {
                const int16_t* fr = s + static_cast<size_t>(i) * static_cast<size_t>(channels);
                float l = static_cast<float>(fr[0]) * inv;
                float r = (channels > 1) ? static_cast<float>(fr[1]) * inv : l;
                dstStereo[i * 2] = l;
                dstStereo[i * 2 + 1] = r;
            }
        } else if (!isFloat && bitsPerSample == 32) {
            const int32_t* s = reinterpret_cast<const int32_t*>(src);
            constexpr float inv = 1.0f / 2147483648.0f;
            for (UINT32 i = 0; i < numFrames; ++i) {
                const int32_t* fr = s + static_cast<size_t>(i) * static_cast<size_t>(channels);
                float l = static_cast<float>(fr[0]) * inv;
                float r = (channels > 1) ? static_cast<float>(fr[1]) * inv : l;
                dstStereo[i * 2] = l;
                dstStereo[i * 2 + 1] = r;
            }
        } else if (!isFloat && bitsPerSample == 24) {
            static constexpr float inv = 1.0f / 8388608.0f;
            for (UINT32 i = 0; i < numFrames; ++i) {
                const BYTE* fr = src + static_cast<size_t>(i) * static_cast<size_t>(channels) * 3u;
                auto read24 = [](const BYTE* p) -> float {
                    int32_t v = static_cast<int32_t>(p[0]) |
                                (static_cast<int32_t>(p[1]) << 8) |
                                (static_cast<int32_t>(static_cast<int8_t>(p[2])) << 16);
                    return static_cast<float>(v) * inv;
                };
                float l = read24(fr);
                float r = (channels > 1) ? read24(fr + 3) : l;
                dstStereo[i * 2] = l;
                dstStereo[i * 2 + 1] = r;
            }
        } else {
            std::fill(dstStereo, dstStereo + static_cast<size_t>(numFrames) * 2u, 0.0f);
        }
    }
};

} // namespace pds1
