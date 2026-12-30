// Copyright (c) 2026 Pangdu (胖嘟).
// Licensed under the GNU General Public License v3.0 (GPL-3.0) or a Pangdu Commercial License.
#pragma once
// PangduStream v1 — Native Windows 60FPS Graphical Remote Desktop Viewer (--view-pipe)
// - Microsoft Media Foundation H.264 Video Decoder MFT (CLSID_CMSH264DecoderMFT, low-latency NV12 -> BGRA)
// - WASAPI Shared-Mode 48kHz Stereo Audio Player (IMA-ADPCM via ImaAdpcmCodec)
// - Per-Monitor V2 DPI-aware Win32 window with crisp custom toolbar (zero focus-steal),
//   aspect-preserving 60FPS frame blitting, full mouse/keyboard/IME/clipboard forwarding,
//   and headless --view-self-test / --headless verification mode.
// Zero third-party DLLs. Standard C++17 + Win32.

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <windowsx.h>
#include <dwmapi.h>
#include <imm.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <codecapi.h>
#include <mmreg.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <wrl/client.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <functional>
#include <iomanip>
#include <mutex>
#include <set>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "pds1_proto.hpp"
#include "encoder_mf.hpp"
#include "audio_wasapi.hpp"
#include "input_win32.hpp"

namespace pds1 {

namespace mfdecguid {
    // CLSID_CMSH264DecoderMFT = {62CE7E72-4C71-4D20-B15D-452831A87D9D}
    static constexpr CLSID kClsidH264DecoderMft =
        { 0x62ce7e72, 0x4c71, 0x4d20, { 0xb1, 0x5d, 0x45, 0x28, 0x31, 0xa8, 0x7d, 0x9d } };
} // namespace mfdecguid

// ---------------- Fast BT.709/BT.601 NV12 -> Top-Down BGRA32 Converter ----------------

inline void nv12ToBgra32(const uint8_t* yPlane, int yStride,
                         const uint8_t* uvPlane, int uvStride,
                         int width, int height,
                         uint8_t* bgraOut) {
    if (!yPlane || !uvPlane || !bgraOut || width <= 0 || height <= 0) return;

    auto clampByte = [](int v) -> uint8_t {
        if (v < 0) return 0;
        if (v > 255) return 255;
        return static_cast<uint8_t>(v);
    };

    for (int y = 0; y < height; ++y) {
        const uint8_t* yRow = yPlane + static_cast<size_t>(y) * static_cast<size_t>(yStride);
        const uint8_t* uvRow = uvPlane + static_cast<size_t>(y >> 1) * static_cast<size_t>(uvStride);
        uint8_t* dstRow = bgraOut + static_cast<size_t>(y) * static_cast<size_t>(width) * 4u;

        for (int x = 0; x < width; ++x) {
            int Y = static_cast<int>(yRow[x]) - 16;
            if (Y < 0) Y = 0;
            int uvIdx = (x & ~1);
            int U = static_cast<int>(uvRow[uvIdx]) - 128;
            int V = static_cast<int>(uvRow[uvIdx + 1]) - 128;

            // Fixed-point BT.601 video range (matches bgraToNv12 in capture_dxgi.hpp cleanly)
            int C = 298 * Y + 128;
            int r = (C + 409 * V) >> 8;
            int g = (C - 100 * U - 208 * V) >> 8;
            int b = (C + 516 * U) >> 8;

            uint8_t* px = dstRow + static_cast<size_t>(x) * 4u;
            px[0] = clampByte(b);
            px[1] = clampByte(g);
            px[2] = clampByte(r);
            px[3] = 255;
        }
    }
}

// ---------------- Microsoft Media Foundation H.264 Decoder MFT ----------------

class DecoderMF {
public:
    using FrameCallback = std::function<void(const uint8_t* bgra, int width, int height)>;

    DecoderMF() = default;
    ~DecoderMF() { shutdown(); }

    DecoderMF(const DecoderMF&) = delete;
    DecoderMF& operator=(const DecoderMF&) = delete;

    bool init(int initialW = 1920, int initialH = 1080) {
        shutdown();
        codedW_ = std::max(16, initialW & ~1);
        codedH_ = std::max(16, initialH & ~1);
        displayW_ = codedW_;
        displayH_ = codedH_;
        defaultStride_ = codedW_;
        waitingForKeyframe_ = true;

        HRESULT hr = CoCreateInstance(
            mfdecguid::kClsidH264DecoderMft,
            nullptr,
            CLSCTX_INPROC_SERVER,
            IID_PPV_ARGS(&mft_));
        if (FAILED(hr) || !mft_) {
            std::fprintf(stderr, "[DecoderMF] CoCreateInstance(H264DecoderMFT) failed hr=0x%08lx\n",
                         static_cast<unsigned long>(hr));
            return false;
        }

        // Enable zero-reorder low-latency decoding (essential for interactive 60FPS remote desktop)
        Microsoft::WRL::ComPtr<IMFAttributes> attrs;
        if (SUCCEEDED(mft_->GetAttributes(&attrs)) && attrs) {
            attrs->SetUINT32(mfguid::kAVLowLatencyMode, TRUE);
        }
        Microsoft::WRL::ComPtr<ICodecAPI> codecApi;
        if (SUCCEEDED(mft_.As(&codecApi)) && codecApi) {
            VARIANT v{};
            v.vt = VT_BOOL;
            v.boolVal = VARIANT_TRUE;
            codecApi->SetValue(&mfguid::kAVLowLatencyMode, &v);
        }

        // Configure input type: Annex-B H.264 video
        Microsoft::WRL::ComPtr<IMFMediaType> inType;
        if (FAILED(MFCreateMediaType(&inType))) return false;
        inType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        inType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264);
        inType->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        MFSetAttributeSize(inType.Get(), MF_MT_FRAME_SIZE,
                           static_cast<UINT32>(codedW_), static_cast<UINT32>(codedH_));
        MFSetAttributeRatio(inType.Get(), MF_MT_FRAME_RATE, 60, 1);

        hr = mft_->SetInputType(0, inType.Get(), 0);
        if (FAILED(hr)) {
            std::fprintf(stderr, "[DecoderMF] SetInputType(H264) failed hr=0x%08lx\n",
                         static_cast<unsigned long>(hr));
            shutdown();
            return false;
        }

        if (!configureOutputType()) {
            shutdown();
            return false;
        }

        mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        return true;
    }

    void shutdown() {
        if (mft_) {
            mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
            mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        }
        mft_.Reset();
        bgraBuf_.clear();
        decodedCount_ = 0;
    }

    void resetForKeyframe() {
        waitingForKeyframe_ = true;
        if (mft_) {
            mft_->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        }
    }

    bool decodeAnnexB(const uint8_t* data, size_t len, uint64_t timestampUs,
                      const FrameCallback& onFrame) {
        if (!mft_ || !data || len < 4) return false;

        NalStats st = inspectAnnexB(data, len);
        if (waitingForKeyframe_) {
            if (!st.hasIdr && !st.hasSps) {
                return true; // Wait cleanly for first keyframe / SPS+PPS+IDR
            }
            waitingForKeyframe_ = false;
        }

        Microsoft::WRL::ComPtr<IMFSample> sample;
        Microsoft::WRL::ComPtr<IMFMediaBuffer> buf;
        if (FAILED(MFCreateSample(&sample)) ||
            FAILED(MFCreateMemoryBuffer(static_cast<DWORD>(len), &buf))) {
            return false;
        }

        BYTE* dst = nullptr;
        if (FAILED(buf->Lock(&dst, nullptr, nullptr)) || !dst) return false;
        std::memcpy(dst, data, len);
        buf->Unlock();
        buf->SetCurrentLength(static_cast<DWORD>(len));
        sample->AddBuffer(buf.Get());

        LONGLONG sampleTime = static_cast<LONGLONG>(timestampUs) * 10LL;
        if (sampleTime <= lastSampleTime_) {
            sampleTime = lastSampleTime_ + 166667LL; // monotonic 100ns progression
        }
        lastSampleTime_ = sampleTime;
        sample->SetSampleTime(sampleTime);
        sample->SetSampleDuration(166667LL);

        HRESULT hr = mft_->ProcessInput(0, sample.Get(), 0);
        if (hr == MF_E_NOTACCEPTING) {
            drainOutputs(onFrame);
            hr = mft_->ProcessInput(0, sample.Get(), 0);
        }
        if (FAILED(hr)) {
            return false;
        }

        drainOutputs(onFrame);
        return true;
    }

    void flush(const FrameCallback& onFrame) {
        if (!mft_) return;
        mft_->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0);
        drainOutputs(onFrame);
    }

    int displayWidth() const { return displayW_; }
    int displayHeight() const { return displayH_; }
    uint64_t decodedFrames() const { return decodedCount_; }

private:
    Microsoft::WRL::ComPtr<IMFTransform> mft_;
    int codedW_ = 1920;
    int codedH_ = 1080;
    int displayW_ = 1920;
    int displayH_ = 1080;
    int defaultStride_ = 1920;
    bool waitingForKeyframe_ = true;
    LONGLONG lastSampleTime_ = 0;
    uint64_t decodedCount_ = 0;
    std::vector<uint8_t> bgraBuf_;

    bool configureOutputType() {
        if (!mft_) return false;
        Microsoft::WRL::ComPtr<IMFMediaType> chosen;
        for (DWORD idx = 0; idx < 32; ++idx) {
            Microsoft::WRL::ComPtr<IMFMediaType> avail;
            HRESULT hr = mft_->GetOutputAvailableType(0, idx, &avail);
            if (hr == MF_E_NO_MORE_TYPES) break;
            if (FAILED(hr) || !avail) continue;
            GUID sub = GUID_NULL;
            if (SUCCEEDED(avail->GetGUID(MF_MT_SUBTYPE, &sub)) && sub == MFVideoFormat_NV12) {
                chosen = avail;
                break;
            }
        }
        if (!chosen) return false;

        HRESULT hr = mft_->SetOutputType(0, chosen.Get(), 0);
        if (FAILED(hr)) return false;

        Microsoft::WRL::ComPtr<IMFMediaType> cur;
        if (SUCCEEDED(mft_->GetOutputCurrentType(0, &cur)) && cur) {
            UINT32 w = 0, h = 0;
            if (SUCCEEDED(MFGetAttributeSize(cur.Get(), MF_MT_FRAME_SIZE, &w, &h)) && w > 0 && h > 0) {
                codedW_ = static_cast<int>(w);
                codedH_ = static_cast<int>(h);
                displayW_ = codedW_;
                displayH_ = codedH_;
            }
            MFVideoArea area{};
            UINT32 areaSize = 0;
            if (SUCCEEDED(cur->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE,
                                       reinterpret_cast<UINT8*>(&area), sizeof(area), &areaSize)) &&
                areaSize == sizeof(area) && area.Area.cx > 0 && area.Area.cy > 0) {
                displayW_ = std::min(codedW_, static_cast<int>(area.Area.cx));
                displayH_ = std::min(codedH_, static_cast<int>(area.Area.cy));
            } else if (SUCCEEDED(cur->GetBlob(MF_MT_GEOMETRIC_APERTURE,
                                              reinterpret_cast<UINT8*>(&area), sizeof(area), &areaSize)) &&
                       areaSize == sizeof(area) && area.Area.cx > 0 && area.Area.cy > 0) {
                displayW_ = std::min(codedW_, static_cast<int>(area.Area.cx));
                displayH_ = std::min(codedH_, static_cast<int>(area.Area.cy));
            }
            UINT32 strideU = 0;
            if (SUCCEEDED(cur->GetUINT32(MF_MT_DEFAULT_STRIDE, &strideU)) && strideU > 0) {
                LONG s = static_cast<LONG>(strideU);
                defaultStride_ = (s < 0) ? -s : s;
            } else {
                defaultStride_ = codedW_;
            }
        }
        return true;
    }

    void drainOutputs(const FrameCallback& onFrame) {
        if (!mft_) return;
        for (int iter = 0; iter < 16; ++iter) {
            MFT_OUTPUT_STREAM_INFO info{};
            if (FAILED(mft_->GetOutputStreamInfo(0, &info))) break;

            bool mftProvides = ((info.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES) != 0) ||
                               ((info.dwFlags & MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES) != 0);

            Microsoft::WRL::ComPtr<IMFSample> localSample;
            MFT_OUTPUT_DATA_BUFFER outBuf{};
            outBuf.dwStreamID = 0;
            if (!mftProvides) {
                DWORD cbNeeded = std::max<DWORD>(
                    info.cbSize,
                    static_cast<DWORD>(std::max(defaultStride_, codedW_) * codedH_ * 3 / 2 + 4096));
                Microsoft::WRL::ComPtr<IMFMediaBuffer> buf;
                if (FAILED(MFCreateSample(&localSample)) ||
                    FAILED(MFCreateMemoryBuffer(cbNeeded, &buf))) {
                    break;
                }
                localSample->AddBuffer(buf.Get());
                outBuf.pSample = localSample.Get();
            }

            DWORD status = 0;
            HRESULT hr = mft_->ProcessOutput(0, 1, &outBuf, &status);
            if (outBuf.pEvents) {
                outBuf.pEvents->Release();
                outBuf.pEvents = nullptr;
            }

            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                if (!configureOutputType()) break;
                continue;
            }
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
                break;
            }
            if (FAILED(hr)) {
                if (mftProvides && outBuf.pSample) outBuf.pSample->Release();
                break;
            }

            IMFSample* sample = outBuf.pSample;
            if (sample) {
                extractAndDeliverSample(sample, onFrame);
                if (mftProvides) {
                    sample->Release();
                }
            }
        }
    }

    void extractAndDeliverSample(IMFSample* sample, const FrameCallback& onFrame) {
        Microsoft::WRL::ComPtr<IMFMediaBuffer> buf;
        if (FAILED(sample->ConvertToContiguousBuffer(&buf)) || !buf) return;

        const uint8_t* basePtr = nullptr;
        int stride = defaultStride_;
        bool locked2d = false;
        Microsoft::WRL::ComPtr<IMF2DBuffer> buf2d;

        if (SUCCEEDED(buf.As(&buf2d)) && buf2d) {
            BYTE* scan0 = nullptr;
            LONG pitch = 0;
            if (SUCCEEDED(buf2d->Lock2D(&scan0, &pitch)) && scan0 && pitch > 0) {
                basePtr = scan0;
                stride = static_cast<int>(pitch);
                locked2d = true;
            }
        }

        DWORD curLen = 0;
        if (!locked2d) {
            BYTE* raw = nullptr;
            if (FAILED(buf->Lock(&raw, nullptr, &curLen)) || !raw) return;
            basePtr = raw;
            if (stride < codedW_) stride = codedW_;
        }

        if (displayW_ > 0 && displayH_ > 0 && codedH_ >= displayH_) {
            const uint8_t* yPlane = basePtr;
            const uint8_t* uvPlane = basePtr + static_cast<size_t>(stride) * static_cast<size_t>(codedH_);
            bool lenOk = true;
            if (!locked2d && curLen > 0) {
                size_t required = static_cast<size_t>(stride) * static_cast<size_t>(codedH_) +
                                  static_cast<size_t>(stride) * static_cast<size_t>(displayH_ / 2);
                if (curLen < required) lenOk = false;
            }
            if (lenOk) {
                bgraBuf_.resize(static_cast<size_t>(displayW_) * static_cast<size_t>(displayH_) * 4u);
                nv12ToBgra32(yPlane, stride, uvPlane, stride, displayW_, displayH_, bgraBuf_.data());
                ++decodedCount_;
                if (onFrame) {
                    onFrame(bgraBuf_.data(), displayW_, displayH_);
                }
            }
        }

        if (locked2d) {
            buf2d->Unlock2D();
        } else {
            buf->Unlock();
        }
    }
};

// ---------------- WASAPI Shared-Mode Stereo Audio Player ----------------

class AudioPlayerWasapi {
public:
    AudioPlayerWasapi() = default;
    ~AudioPlayerWasapi() { stop(); }

    void setMuted(bool m) {
        muted_.store(m, std::memory_order_release);
        if (m) {
            std::lock_guard<std::mutex> lock(mu_);
            fifo_.clear();
        }
    }
    bool isMuted() const { return muted_.load(std::memory_order_acquire); }

    bool start() {
        if (running_.exchange(true)) return true;
        thread_ = std::thread([this]() { renderLoop(); });
        return true;
    }

    void stop() {
        if (!running_.exchange(false)) return;
        if (thread_.joinable()) thread_.join();
        std::lock_guard<std::mutex> lock(mu_);
        fifo_.clear();
    }

    void pushEncodedPayload(const uint8_t* payload, size_t len) {
        if (!running_.load(std::memory_order_acquire) || muted_.load(std::memory_order_acquire)) return;
        uint16_t sr = 0;
        uint8_t ch = 0;
        std::vector<int16_t> pcm;
        if (!ImaAdpcmCodec::decodeFramePayload(payload, len, pcm, sr, ch) || pcm.empty()) return;

        std::lock_guard<std::mutex> lock(mu_);
        if (ch == 1) {
            for (int16_t s : pcm) {
                fifo_.push_back(s);
                fifo_.push_back(s);
            }
        } else {
            for (int16_t s : pcm) {
                fifo_.push_back(s);
            }
        }
        // Cap queued audio to ~120ms (48000 * 2 * 0.12 = 11520 int16 samples) so audio never lags behind video
        constexpr size_t kMaxSamples = 48000u * 2u * 120u / 1000u;
        while (fifo_.size() > kMaxSamples) {
            fifo_.pop_front();
        }
    }

private:
    std::atomic<bool> running_{ false };
    std::atomic<bool> muted_{ false };
    std::thread thread_;
    std::mutex mu_;
    std::deque<int16_t> fifo_;

    void renderLoop() {
        HRESULT hrCom = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        bool comOk = SUCCEEDED(hrCom);

        Microsoft::WRL::ComPtr<IMMDeviceEnumerator> enumerator;
        Microsoft::WRL::ComPtr<IMMDevice> device;
        Microsoft::WRL::ComPtr<IAudioClient> client;
        Microsoft::WRL::ComPtr<IAudioRenderClient> render;

        bool ready = false;
        UINT32 bufferFrames = 0;

        if (SUCCEEDED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                       IID_PPV_ARGS(&enumerator))) &&
            SUCCEEDED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device)) &&
            SUCCEEDED(device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr,
                                       reinterpret_cast<void**>(client.GetAddressOf())))) {
            WAVEFORMATEX wfx{};
            wfx.wFormatTag = WAVE_FORMAT_PCM;
            wfx.nChannels = 2;
            wfx.nSamplesPerSec = 48000;
            wfx.wBitsPerSample = 16;
            wfx.nBlockAlign = 4;
            wfx.nAvgBytesPerSec = 48000 * 4;
            wfx.cbSize = 0;

            DWORD flags = AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
            REFERENCE_TIME bufDur = 450000; // 45 ms
            if (SUCCEEDED(client->Initialize(AUDCLNT_SHAREMODE_SHARED, flags, bufDur, 0, &wfx, nullptr)) &&
                SUCCEEDED(client->GetBufferSize(&bufferFrames)) &&
                SUCCEEDED(client->GetService(IID_PPV_ARGS(&render))) &&
                SUCCEEDED(client->Start())) {
                ready = true;
            }
        }

        while (running_.load(std::memory_order_acquire)) {
            if (!ready) {
                Sleep(40);
                continue;
            }
            UINT32 padding = 0;
            if (FAILED(client->GetCurrentPadding(&padding)) || padding >= bufferFrames) {
                Sleep(5);
                continue;
            }
            UINT32 availFrames = bufferFrames - padding;
            if (availFrames < 128) {
                Sleep(4);
                continue;
            }

            BYTE* outBytes = nullptr;
            if (SUCCEEDED(render->GetBuffer(availFrames, &outBytes)) && outBytes) {
                int16_t* dst = reinterpret_cast<int16_t*>(outBytes);
                size_t neededSamples = static_cast<size_t>(availFrames) * 2u;
                size_t copied = 0;
                if (!muted_.load(std::memory_order_acquire)) {
                    std::lock_guard<std::mutex> lock(mu_);
                    size_t take = std::min(neededSamples, fifo_.size());
                    for (size_t i = 0; i < take; ++i) {
                        dst[i] = fifo_.front();
                        fifo_.pop_front();
                    }
                    copied = take;
                }
                if (copied < neededSamples) {
                    std::memset(dst + copied, 0, (neededSamples - copied) * sizeof(int16_t));
                }
                render->ReleaseBuffer(availFrames, 0);
            }
            Sleep(5);
        }

        if (ready && client) {
            client->Stop();
        }
        render.Reset();
        client.Reset();
        device.Reset();
        enumerator.Reset();
        if (comOk) CoUninitialize();
    }
};

// ---------------- Win32 VK -> Canonical PDS1 Key Name (Windows + macOS Compatible) ----------------

inline std::string winVkToCanonicalCode(UINT vk, LPARAM lParam) {
    bool isExtended = ((lParam & (1L << 24)) != 0);
    UINT scan = static_cast<UINT>((lParam >> 16) & 0xFF);
    if (vk == VK_SHIFT) {
        vk = MapVirtualKeyW(scan, MAPVK_VSC_TO_VK_EX);
    } else if (vk == VK_CONTROL) {
        vk = isExtended ? VK_RCONTROL : VK_LCONTROL;
    } else if (vk == VK_MENU) {
        vk = isExtended ? VK_RMENU : VK_LMENU;
    }

    if (vk >= 'A' && vk <= 'Z') {
        return std::string("VK_") + static_cast<char>(vk);
    }
    if (vk >= '0' && vk <= '9') {
        return std::string("VK_") + static_cast<char>(vk);
    }
    switch (vk) {
        case VK_RETURN: return "VK_RETURN";
        case VK_ESCAPE: return "VK_ESCAPE";
        case VK_TAB: return "VK_TAB";
        case VK_BACK: return "VK_BACK";
        case VK_DELETE: return "VK_DELETE";
        case VK_INSERT: return "VK_INSERT";
        case VK_SPACE: return "VK_SPACE";
        case VK_LWIN: return "VK_LWIN";
        case VK_RWIN: return "VK_RWIN";
        case VK_APPS: return "VK_APPS";
        case VK_LSHIFT: return "VK_LSHIFT";
        case VK_RSHIFT: return "VK_RSHIFT";
        case VK_SHIFT: return "VK_SHIFT";
        case VK_LCONTROL: return "VK_LCONTROL";
        case VK_RCONTROL: return "VK_RCONTROL";
        case VK_CONTROL: return "VK_CONTROL";
        case VK_LMENU: return "VK_LMENU";
        case VK_RMENU: return "VK_RMENU";
        case VK_MENU: return "VK_MENU";
        case VK_CAPITAL: return "VK_CAPITAL";
        case VK_NUMLOCK: return "VK_NUMLOCK";
        case VK_SCROLL: return "VK_SCROLL";
        case VK_SNAPSHOT: return "VK_SNAPSHOT";
        case VK_PAUSE: return "VK_PAUSE";
        case VK_LEFT: return "VK_LEFT";
        case VK_RIGHT: return "VK_RIGHT";
        case VK_UP: return "VK_UP";
        case VK_DOWN: return "VK_DOWN";
        case VK_HOME: return "VK_HOME";
        case VK_END: return "VK_END";
        case VK_PRIOR: return "VK_PRIOR";
        case VK_NEXT: return "VK_NEXT";
        case VK_F1: return "VK_F1";
        case VK_F2: return "VK_F2";
        case VK_F3: return "VK_F3";
        case VK_F4: return "VK_F4";
        case VK_F5: return "VK_F5";
        case VK_F6: return "VK_F6";
        case VK_F7: return "VK_F7";
        case VK_F8: return "VK_F8";
        case VK_F9: return "VK_F9";
        case VK_F10: return "VK_F10";
        case VK_F11: return "VK_F11";
        case VK_F12: return "VK_F12";
        case VK_OEM_PLUS: return "VK_OEM_PLUS";
        case VK_OEM_MINUS: return "VK_OEM_MINUS";
        case VK_OEM_COMMA: return "VK_OEM_COMMA";
        case VK_OEM_PERIOD: return "VK_OEM_PERIOD";
        case VK_OEM_1: return "VK_OEM_1";
        case VK_OEM_2: return "VK_OEM_2";
        case VK_OEM_3: return "VK_OEM_3";
        case VK_OEM_4: return "VK_OEM_4";
        case VK_OEM_5: return "VK_OEM_5";
        case VK_OEM_6: return "VK_OEM_6";
        case VK_OEM_7: return "VK_OEM_7";
        case VK_VOLUME_MUTE: return "VK_VOLUME_MUTE";
        case VK_VOLUME_DOWN: return "VK_VOLUME_DOWN";
        case VK_VOLUME_UP: return "VK_VOLUME_UP";
        case VK_MEDIA_PLAY_PAUSE: return "VK_MEDIA_PLAY_PAUSE";
        case VK_MEDIA_NEXT_TRACK: return "VK_MEDIA_NEXT_TRACK";
        case VK_MEDIA_PREV_TRACK: return "VK_MEDIA_PREV_TRACK";
        default: {
            if (vk > 0 && vk < 256) {
                char buf[16];
                std::snprintf(buf, sizeof(buf), "0x%02X", vk);
                return std::string(buf);
            }
            return {};
        }
    }
}

// ---------------- Native Win32 60FPS Graphical Remote Desktop Viewer ----------------

class RemoteViewerApp {
public:
    static constexpr UINT WM_APP_FRAME_READY  = WM_APP + 1;
    static constexpr UINT WM_APP_STATE_UPDATE = WM_APP + 2;
    static constexpr UINT WM_APP_DISCONNECTED = WM_APP + 3;

    enum ToolbarBtnId {
        BTN_QUALITY = 0,
        BTN_MONITOR = 1,
        BTN_AUDIO   = 2,
        BTN_TOOLS   = 3,
        BTN_FULLSCR = 4,
        BTN_COUNT   = 5
    };

    enum MenuCmdId : UINT {
        CMD_QUALITY_ULTRA    = 1001,
        CMD_QUALITY_ECO      = 1002,
        CMD_QUALITY_BALANCED = 1003,
        CMD_QUALITY_ORIGINAL = 1004,
        CMD_CLIP_PUSH        = 1101,
        CMD_CLIP_PULL        = 1102,
        CMD_SEND_WIN         = 1103,
        CMD_REQ_IDR          = 1104,
        CMD_MON_BASE         = 1200
    };

    struct ViewerMonitor {
        int index = 0;
        std::string name;
        int w = 0;
        int h = 0;
    };

    int runPipe(const std::string& initialTitle, bool disableAudio, bool headless, int maxFrames) {
        initBinaryStdio();
        PipeReader reader;
        PipeWriter writer;
        writer_ = &writer;
        audioDisabled_ = disableAudio;
        headless_ = headless;
        maxFrames_ = maxFrames;
        hostName_ = initialTitle.empty() ? "Remote PC" : initialTitle;

        if (headless_) {
            return runHeadlessLoop(reader);
        }

        if (!audioDisabled_) {
            audio_.start();
        }

        // Register Win32 window class
        HINSTANCE hInst = GetModuleHandleW(nullptr);
        WNDCLASSEXW wc{};
        wc.cbSize = sizeof(wc);
        wc.style = CS_HREDRAW | CS_VREDRAW | CS_DBLCLKS;
        wc.lpfnWndProc = &RemoteViewerApp::wndProcStatic;
        wc.hInstance = hInst;
        wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
        wc.hIcon = LoadIconW(nullptr, IDI_APPLICATION);
        wc.hbrBackground = nullptr; // Custom double-buffered paint
        wc.lpszClassName = L"PangduStreamViewerWnd";
        RegisterClassExW(&wc);

        // Size window gracefully to 82% of primary work area (capped at 1360x820)
        RECT workArea{};
        SystemParametersInfoW(SPI_GETWORKAREA, 0, &workArea, 0);
        int workW = workArea.right - workArea.left;
        int workH = workArea.bottom - workArea.top;
        int initW = std::min(1360, std::max(900, workW * 82 / 100));
        int initH = std::min(820, std::max(580, workH * 82 / 100));
        int posX = workArea.left + (workW - initW) / 2;
        int posY = workArea.top + (workH - initH) / 2;

        std::wstring wTitle = buildWindowTitle();
        hwnd_ = CreateWindowExW(
            WS_EX_APPWINDOW,
            wc.lpszClassName,
            wTitle.c_str(),
            WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN,
            posX, posY, initW, initH,
            nullptr, nullptr, hInst, this);
        if (!hwnd_) {
            audio_.stop();
            return 1;
        }

        // Apply crisp Win11 light titlebar
        BOOL useDark = FALSE;
        DwmSetWindowAttribute(hwnd_, 20, &useDark, sizeof(useDark));

        ShowWindow(hwnd_, SW_SHOW);
        UpdateWindow(hwnd_);
        SetForegroundWindow(hwnd_);

        // Start background reader + hardware H.264 decoder thread
        running_.store(true, std::memory_order_release);
        std::thread rxThread([this, &reader]() {
            HRESULT hrCom = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
            bool comOk = SUCCEEDED(hrCom);
            bool mfOk = SUCCEEDED(MFStartup(MF_VERSION, MFSTARTUP_FULL));

            DecoderMF decoder;
            bool decReady = mfOk && decoder.init(1920, 1080);

            Frame frame;
            auto fpsWinStart = std::chrono::steady_clock::now();
            int fpsWinCount = 0;

            while (running_.load(std::memory_order_acquire) && reader.readFrame(frame)) {
                if (frame.type == FrameType::VIDEO_H264) {
                    if (decReady) {
                        decoder.decodeAnnexB(
                            frame.payload.data(), frame.payload.size(), frame.timestampUs,
                            [&](const uint8_t* bgra, int w, int h) {
                                {
                                    std::lock_guard<std::mutex> lock(frameMu_);
                                    frameW_ = w;
                                    frameH_ = h;
                                    frameBgra_.assign(bgra, bgra + static_cast<size_t>(w) * static_cast<size_t>(h) * 4u);
                                    ++frameSeq_;
                                }
                                ++fpsWinCount;
                                auto now = std::chrono::steady_clock::now();
                                double elapsed = std::chrono::duration<double>(now - fpsWinStart).count();
                                if (elapsed >= 0.8) {
                                    localFps_.store(static_cast<int>(std::lround(fpsWinCount / elapsed)),
                                                    std::memory_order_relaxed);
                                    fpsWinCount = 0;
                                    fpsWinStart = now;
                                    if (hwnd_) PostMessageW(hwnd_, WM_APP_STATE_UPDATE, 0, 0);
                                }
                                if (hwnd_ && !paintPending_.exchange(true, std::memory_order_acq_rel)) {
                                    PostMessageW(hwnd_, WM_APP_FRAME_READY, 0, 0);
                                }
                            });
                    }
                } else if (frame.type == FrameType::AUDIO_ADPCM) {
                    if (!audioDisabled_) {
                        audio_.pushEncodedPayload(frame.payload.data(), frame.payload.size());
                    }
                } else if (frame.type == FrameType::CONTROL_EVENT) {
                    handleControlEvent(frame.payload);
                }
            }

            decoder.shutdown();
            if (mfOk) MFShutdown();
            if (comOk) CoUninitialize();

            if (running_.load(std::memory_order_acquire) && hwnd_) {
                {
                    std::lock_guard<std::mutex> lock(metaMu_);
                    disconnected_ = true;
                    if (disconnectMsg_.empty()) disconnectMsg_ = "远程连接已断开";
                }
                PostMessageW(hwnd_, WM_APP_DISCONNECTED, 0, 0);
            }
        });

        MSG msg{};
        while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }

        running_.store(false, std::memory_order_release);
        audio_.stop();
        if (rxThread.joinable()) {
            CancelSynchronousIo(rxThread.native_handle());
            rxThread.join();
        }
        return 0;
    }

private:
    PipeWriter* writer_ = nullptr;
    AudioPlayerWasapi audio_;
    bool audioDisabled_ = false;
    bool headless_ = false;
    int maxFrames_ = 0;

    HWND hwnd_ = nullptr;
    std::atomic<bool> running_{ false };
    std::atomic<bool> paintPending_{ false };
    std::atomic<int> localFps_{ 0 };

    // Latest decoded BGRA frame
    std::mutex frameMu_;
    std::vector<uint8_t> frameBgra_;
    int frameW_ = 0;
    int frameH_ = 0;
    uint64_t frameSeq_ = 0;

    // Session metadata
    std::mutex metaMu_;
    std::string hostName_;
    std::string route_ = "connecting";
    std::string preset_ = "balanced";
    int rttMs_ = -1;
    int hostBitrateKbps_ = 0;
    int activeMonitor_ = 0;
    std::vector<ViewerMonitor> monitors_;
    bool disconnected_ = false;
    std::string disconnectMsg_;

    // UI layout & interaction state (UI thread only)
    bool fullscreen_ = false;
    WINDOWPLACEMENT savedPlacement_{ sizeof(WINDOWPLACEMENT) };
    DWORD savedStyle_ = 0;
    RECT videoRect_{ 0, 0, 0, 0 };
    RECT btnRects_[BTN_COUNT]{};
    int hoveredBtn_ = -1;
    int pressedMouseButtons_ = 0;
    std::chrono::steady_clock::time_point lastMouseMoveSent_{};
    std::set<std::string> pressedKeys_;
    std::string lastSyncedClip_;

    int runHeadlessLoop(PipeReader& reader) {
        HRESULT hrCom = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        bool comOk = SUCCEEDED(hrCom);
        bool mfOk = SUCCEEDED(MFStartup(MF_VERSION, MFSTARTUP_FULL));

        DecoderMF decoder;
        bool decReady = mfOk && decoder.init(1920, 1080);

        int target = (maxFrames_ > 0) ? maxFrames_ : 10;
        int videoPackets = 0;
        int decodedFrames = 0;
        int nonBlackFrames = 0;
        int audioPackets = 0;
        int controlEvents = 0;
        int lastW = 0, lastH = 0;

        Frame frame;
        while (decodedFrames < target && reader.readFrame(frame)) {
            if (frame.type == FrameType::VIDEO_H264) {
                ++videoPackets;
                if (decReady) {
                    decoder.decodeAnnexB(
                        frame.payload.data(), frame.payload.size(), frame.timestampUs,
                        [&](const uint8_t* bgra, int w, int h) {
                            ++decodedFrames;
                            lastW = w;
                            lastH = h;
                            uint64_t lumaSum = 0;
                            size_t pxCount = static_cast<size_t>(w) * static_cast<size_t>(h);
                            size_t step = std::max<size_t>(1, pxCount / 4096);
                            size_t sampled = 0;
                            for (size_t i = 0; i < pxCount; i += step) {
                                lumaSum += bgra[i * 4] + bgra[i * 4 + 1] + bgra[i * 4 + 2];
                                ++sampled;
                            }
                            if (sampled > 0 && (lumaSum / sampled) > 12) {
                                ++nonBlackFrames;
                            }
                        });
                }
            } else if (frame.type == FrameType::AUDIO_ADPCM) {
                ++audioPackets;
            } else if (frame.type == FrameType::CONTROL_EVENT) {
                ++controlEvents;
            }
        }
        if (decReady && decodedFrames < target) {
            decoder.flush([&](const uint8_t* bgra, int w, int h) {
                ++decodedFrames;
                lastW = w;
                lastH = h;
                uint64_t lumaSum = 0;
                size_t pxCount = static_cast<size_t>(w) * static_cast<size_t>(h);
                size_t step = std::max<size_t>(1, pxCount / 4096);
                size_t sampled = 0;
                for (size_t i = 0; i < pxCount; i += step) {
                    lumaSum += bgra[i * 4] + bgra[i * 4 + 1] + bgra[i * 4 + 2];
                    ++sampled;
                }
                if (sampled > 0 && (lumaSum / sampled) > 12) {
                    ++nonBlackFrames;
                }
            });
        }

        decoder.shutdown();
        if (mfOk) MFShutdown();
        if (comOk) CoUninitialize();

        bool ok = decReady && (decodedFrames >= target) && (lastW > 0) && (lastH > 0);
        std::fprintf(stderr,
            "{\"ok\":%s,\"videoPackets\":%d,\"decodedFrames\":%d,\"nonBlackFrames\":%d,"
            "\"audioPackets\":%d,\"controlEvents\":%d,\"width\":%d,\"height\":%d}\n",
            ok ? "true" : "false", videoPackets, decodedFrames, nonBlackFrames,
            audioPackets, controlEvents, lastW, lastH);
        return ok ? 0 : 1;
    }

    static std::string routeLabelZh(const std::string& r) {
        if (r == "lan" || r == "loopback") return "局域网直连";
        if (r == "mesh")      return "Mesh 直连";
        if (r == "p2p_v6")    return "IPv6 直连";
        if (r == "p2p_udp")   return "P2P 直连";
        if (r == "relay_udp") return "UDP 加速中继";
        if (r == "relay")     return "加密中继";
        return "已连接";
    }

    static std::string presetLabelZh(const std::string& p) {
        if (p == "ultra_smooth") return "极速抗卡";
        if (p == "eco")          return "省流 30F";
        if (p == "original")     return "原画 60F";
        return "均衡 60F";
    }

    void handleControlEvent(const std::vector<uint8_t>& payload) {
        std::string jsonStr(reinterpret_cast<const char*>(payload.data()), payload.size());
        JsonValue ev;
        if (!parseJson(jsonStr, ev) || !ev.isObject()) return;
        std::string kind = ev.getString("ev");

        if (kind == "session_ready") {
            std::lock_guard<std::mutex> lock(metaMu_);
            std::string hn = ev.getString("hostName");
            if (!hn.empty()) hostName_ = hn;
            std::string r = ev.getString("route");
            if (!r.empty()) route_ = r;
            std::string p = ev.getString("preset");
            if (!p.empty()) preset_ = p;
            parseMonitorListLocked(ev);
        } else if (kind == "monitors") {
            std::lock_guard<std::mutex> lock(metaMu_);
            parseMonitorListLocked(ev);
        } else if (kind == "video_meta") {
            std::lock_guard<std::mutex> lock(metaMu_);
            std::string p = ev.getString("preset");
            if (!p.empty()) preset_ = p;
            if (ev.has("monitor")) activeMonitor_ = static_cast<int>(ev.getInt("monitor", 0));
        } else if (kind == "stats") {
            std::lock_guard<std::mutex> lock(metaMu_);
            rttMs_ = static_cast<int>(ev.getInt("rttMs", -1));
            hostBitrateKbps_ = static_cast<int>(ev.getInt("bitrateKbps", 0));
        } else if (kind == "clipboard_data") {
            std::string text = ev.getString("text");
            if (!text.empty()) {
                InputWin32::setClipboardUtf8(text);
                lastSyncedClip_ = text;
            }
        } else if (kind == "disconnected") {
            std::lock_guard<std::mutex> lock(metaMu_);
            disconnected_ = true;
            std::string m = ev.getString("message");
            disconnectMsg_ = m.empty() ? "远程连接已断开" : ("远程连接已断开：" + m);
            if (hwnd_) PostMessageW(hwnd_, WM_APP_DISCONNECTED, 0, 0);
            return;
        }

        if (hwnd_) PostMessageW(hwnd_, WM_APP_STATE_UPDATE, 0, 0);
    }

    void parseMonitorListLocked(const JsonValue& ev) {
        auto it = ev.objVal.find("list");
        if (it == ev.objVal.end() || !it->second.isArray()) return;
        monitors_.clear();
        for (const auto& item : it->second.arrVal) {
            if (!item.isObject()) continue;
            ViewerMonitor vm;
            vm.index = static_cast<int>(item.getInt("index", static_cast<int64_t>(monitors_.size())));
            vm.name = item.getString("name", "Display");
            vm.w = static_cast<int>(item.getInt("w", 0));
            vm.h = static_cast<int>(item.getInt("h", 0));
            monitors_.push_back(vm);
        }
    }

    std::wstring buildWindowTitle() {
        std::string hn, r;
        int rtt = -1, w = 0, h = 0;
        {
            std::lock_guard<std::mutex> lock(metaMu_);
            hn = hostName_;
            r = route_;
            rtt = rttMs_;
        }
        {
            std::lock_guard<std::mutex> lock(frameMu_);
            w = frameW_;
            h = frameH_;
        }
        int fps = localFps_.load(std::memory_order_relaxed);
        std::ostringstream oss;
        oss << "胖嘟 60FPS 远程桌面 — " << hn << " · " << routeLabelZh(r);
        if (w > 0 && h > 0) oss << " · " << w << "×" << h;
        if (fps > 0) oss << " · " << fps << " FPS";
        if (rtt >= 0) oss << " · " << rtt << " ms";
        return utf8ToWide(oss.str());
    }

    int toolbarHeightPx() const {
        if (fullscreen_) return 0;
        UINT dpi = hwnd_ ? GetDpiForWindow(hwnd_) : 96;
        return static_cast<int>(std::lround(38.0 * dpi / 96.0));
    }

    int scalePx(int px) const {
        UINT dpi = hwnd_ ? GetDpiForWindow(hwnd_) : 96;
        return static_cast<int>(std::lround(px * dpi / 96.0));
    }

    void sendControlCmd(const std::string& json) {
        if (!writer_ || !running_.load(std::memory_order_acquire)) return;
        writer_->writeJsonFrame(FrameType::CONTROL_CMD, 0, nowUs(), json);
    }

    void sendInputEvent(const std::string& json) {
        if (!writer_ || !running_.load(std::memory_order_acquire)) return;
        writer_->writeJsonFrame(FrameType::INPUT_EVENT, 0, nowUs(), json);
    }

    void sendMouseMove(int clientX, int clientY) {
        double nx = 0.0, ny = 0.0;
        if (!mapClientToNormalized(clientX, clientY, nx, ny)) return;
        auto now = std::chrono::steady_clock::now();
        if (pressedMouseButtons_ == 0 &&
            std::chrono::duration_cast<std::chrono::milliseconds>(now - lastMouseMoveSent_).count() < 6) {
            return;
        }
        lastMouseMoveSent_ = now;
        char buf[96];
        std::snprintf(buf, sizeof(buf), "{\"t\":\"mm\",\"x\":%.5f,\"y\":%.5f}", nx, ny);
        sendInputEvent(buf);
    }

    void sendMouseButton(const char* btn, bool down, int clientX, int clientY) {
        double nx = 0.0, ny = 0.0;
        if (!mapClientToNormalized(clientX, clientY, nx, ny)) return;
        char buf[128];
        std::snprintf(buf, sizeof(buf), "{\"t\":\"mb\",\"b\":\"%s\",\"d\":%s,\"x\":%.5f,\"y\":%.5f}",
                      btn, down ? "true" : "false", nx, ny);
        sendInputEvent(buf);
    }

    void sendMouseWheel(int dx, int dy) {
        char buf[96];
        std::snprintf(buf, sizeof(buf), "{\"t\":\"mw\",\"dx\":%d,\"dy\":%d}", dx, dy);
        sendInputEvent(buf);
    }

    void sendVirtualKey(const std::string& code, bool down, bool ctrl, bool alt, bool shift, bool win) {
        if (code.empty()) return;
        std::ostringstream oss;
        oss << "{\"t\":\"vk\",\"code\":\"" << jsonEscape(code)
            << "\",\"d\":" << (down ? "true" : "false")
            << ",\"ctrl\":" << (ctrl ? "true" : "false")
            << ",\"alt\":" << (alt ? "true" : "false")
            << ",\"shift\":" << (shift ? "true" : "false")
            << ",\"win\":" << (win ? "true" : "false") << "}";
        sendInputEvent(oss.str());
    }

    void sendUnicodeText(const std::string& utf8) {
        if (utf8.empty()) return;
        sendInputEvent("{\"t\":\"txt\",\"s\":\"" + jsonEscape(utf8) + "\"}");
    }

    void pushLocalClipboardIfChanged(bool force) {
        std::string cur = InputWin32::getClipboardUtf8();
        if (cur.empty()) return;
        if (!force && cur == lastSyncedClip_) return;
        lastSyncedClip_ = cur;
        sendControlCmd("{\"cmd\":\"clipboard_set\",\"text\":\"" + jsonEscape(cur) + "\"}");
    }

    void releaseAllPressedKeys() {
        if (pressedKeys_.empty()) return;
        std::vector<std::string> copy(pressedKeys_.begin(), pressedKeys_.end());
        pressedKeys_.clear();
        for (const auto& code : copy) {
            sendVirtualKey(code, false, false, false, false, false);
        }
    }

    bool mapClientToNormalized(int cx, int cy, double& nx, double& ny) const {
        int vw = videoRect_.right - videoRect_.left;
        int vh = videoRect_.bottom - videoRect_.top;
        if (vw <= 1 || vh <= 1) return false;
        if (cx < videoRect_.left || cx > videoRect_.right ||
            cy < videoRect_.top  || cy > videoRect_.bottom) {
            if (pressedMouseButtons_ == 0) return false;
        }
        nx = std::clamp(static_cast<double>(cx - videoRect_.left) / static_cast<double>(vw - 1), 0.0, 1.0);
        ny = std::clamp(static_cast<double>(cy - videoRect_.top)  / static_cast<double>(vh - 1), 0.0, 1.0);
        return true;
    }

    void toggleFullscreen() {
        if (!hwnd_) return;
        if (!fullscreen_) {
            savedStyle_ = static_cast<DWORD>(GetWindowLongW(hwnd_, GWL_STYLE));
            savedPlacement_.length = sizeof(WINDOWPLACEMENT);
            GetWindowPlacement(hwnd_, &savedPlacement_);

            HMONITOR hMon = MonitorFromWindow(hwnd_, MONITOR_DEFAULTTONEAREST);
            MONITORINFO mi{ sizeof(mi) };
            GetMonitorInfoW(hMon, &mi);

            fullscreen_ = true;
            SetWindowLongW(hwnd_, GWL_STYLE, savedStyle_ & ~WS_OVERLAPPEDWINDOW);
            SetWindowPos(hwnd_, HWND_TOP,
                         mi.rcMonitor.left, mi.rcMonitor.top,
                         mi.rcMonitor.right - mi.rcMonitor.left,
                         mi.rcMonitor.bottom - mi.rcMonitor.top,
                         SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
        } else {
            fullscreen_ = false;
            SetWindowLongW(hwnd_, GWL_STYLE, savedStyle_ ? savedStyle_ : WS_OVERLAPPEDWINDOW);
            SetWindowPlacement(hwnd_, &savedPlacement_);
            SetWindowPos(hwnd_, nullptr, 0, 0, 0, 0,
                         SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
        }
        InvalidateRect(hwnd_, nullptr, FALSE);
    }

    void openQualityMenu(const RECT& anchor) {
        HMENU menu = CreatePopupMenu();
        if (!menu) return;
        std::string curPreset;
        {
            std::lock_guard<std::mutex> lock(metaMu_);
            curPreset = preset_;
        }
        auto addItem = [&](UINT id, const wchar_t* label, const char* key) {
            UINT fl = MF_STRING | (curPreset == key ? MF_CHECKED : 0);
            AppendMenuW(menu, fl, id, label);
        };
        addItem(CMD_QUALITY_ULTRA,    L"极速抗卡 (20 FPS · 1280p)", "ultra_smooth");
        addItem(CMD_QUALITY_ECO,      L"省流清晰 (30 FPS · 1600p)", "eco");
        addItem(CMD_QUALITY_BALANCED, L"均衡高清 (60 FPS · 1080p)", "balanced");
        addItem(CMD_QUALITY_ORIGINAL, L"原画无损 (60 FPS · 原分辨率)", "original");

        POINT pt{ anchor.left, anchor.bottom + 2 };
        ClientToScreen(hwnd_, &pt);
        UINT cmd = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_LEFTALIGN | TPM_TOPALIGN,
                                  pt.x, pt.y, 0, hwnd_, nullptr);
        DestroyMenu(menu);
        std::string nextPreset;
        if (cmd == CMD_QUALITY_ULTRA)         nextPreset = "ultra_smooth";
        else if (cmd == CMD_QUALITY_ECO)      nextPreset = "eco";
        else if (cmd == CMD_QUALITY_BALANCED) nextPreset = "balanced";
        else if (cmd == CMD_QUALITY_ORIGINAL) nextPreset = "original";
        if (!nextPreset.empty()) {
            {
                std::lock_guard<std::mutex> lock(metaMu_);
                preset_ = nextPreset;
            }
            sendControlCmd("{\"cmd\":\"set_quality\",\"preset\":\"" + nextPreset + "\"}");
            InvalidateRect(hwnd_, nullptr, FALSE);
        }
    }

    void openMonitorMenu(const RECT& anchor) {
        std::vector<ViewerMonitor> mons;
        int active = 0;
        {
            std::lock_guard<std::mutex> lock(metaMu_);
            mons = monitors_;
            active = activeMonitor_;
        }
        if (mons.size() <= 1) {
            sendControlCmd("{\"cmd\":\"list_monitors\"}");
            return;
        }
        HMENU menu = CreatePopupMenu();
        if (!menu) return;
        for (size_t i = 0; i < mons.size() && i < 16; ++i) {
            std::ostringstream oss;
            oss << "显示器 " << (mons[i].index + 1);
            if (!mons[i].name.empty()) oss << " (" << mons[i].name << ")";
            if (mons[i].w > 0 && mons[i].h > 0) oss << " " << mons[i].w << "x" << mons[i].h;
            UINT fl = MF_STRING | (mons[i].index == active ? MF_CHECKED : 0);
            AppendMenuW(menu, fl, CMD_MON_BASE + static_cast<UINT>(i), utf8ToWide(oss.str()).c_str());
        }
        POINT pt{ anchor.left, anchor.bottom + 2 };
        ClientToScreen(hwnd_, &pt);
        UINT cmd = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_LEFTALIGN | TPM_TOPALIGN,
                                  pt.x, pt.y, 0, hwnd_, nullptr);
        DestroyMenu(menu);
        if (cmd >= CMD_MON_BASE && cmd < CMD_MON_BASE + mons.size()) {
            int chosenIdx = mons[cmd - CMD_MON_BASE].index;
            {
                std::lock_guard<std::mutex> lock(metaMu_);
                activeMonitor_ = chosenIdx;
            }
            sendControlCmd("{\"cmd\":\"select_monitor\",\"index\":" + std::to_string(chosenIdx) + "}");
            InvalidateRect(hwnd_, nullptr, FALSE);
        }
    }

    void openToolsMenu(const RECT& anchor) {
        HMENU menu = CreatePopupMenu();
        if (!menu) return;
        AppendMenuW(menu, MF_STRING, CMD_CLIP_PUSH, L"推送本机剪贴板到对方");
        AppendMenuW(menu, MF_STRING, CMD_CLIP_PULL, L"拉取对方剪贴板到本机");
        AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
        AppendMenuW(menu, MF_STRING, CMD_SEND_WIN,  L"发送 Win / Command 键");
        AppendMenuW(menu, MF_STRING, CMD_REQ_IDR,   L"刷新画面（请求关键帧）");

        POINT pt{ anchor.left, anchor.bottom + 2 };
        ClientToScreen(hwnd_, &pt);
        UINT cmd = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_LEFTALIGN | TPM_TOPALIGN,
                                  pt.x, pt.y, 0, hwnd_, nullptr);
        DestroyMenu(menu);
        if (cmd == CMD_CLIP_PUSH) {
            pushLocalClipboardIfChanged(true);
        } else if (cmd == CMD_CLIP_PULL) {
            sendControlCmd("{\"cmd\":\"clipboard_get\"}");
        } else if (cmd == CMD_SEND_WIN) {
            sendVirtualKey("VK_LWIN", true, false, false, false, false);
            sendVirtualKey("VK_LWIN", false, false, false, false, false);
        } else if (cmd == CMD_REQ_IDR) {
            sendControlCmd("{\"cmd\":\"request_idr\"}");
        }
    }

    void handleToolbarClick(int btnId) {
        if (btnId == BTN_QUALITY) {
            openQualityMenu(btnRects_[BTN_QUALITY]);
        } else if (btnId == BTN_MONITOR) {
            openMonitorMenu(btnRects_[BTN_MONITOR]);
        } else if (btnId == BTN_AUDIO) {
            if (!audioDisabled_) {
                bool nextMuted = !audio_.isMuted();
                audio_.setMuted(nextMuted);
                sendControlCmd(std::string("{\"cmd\":\"audio_mute\",\"muted\":") +
                               (nextMuted ? "true}" : "false}"));
                InvalidateRect(hwnd_, nullptr, FALSE);
            }
        } else if (btnId == BTN_TOOLS) {
            openToolsMenu(btnRects_[BTN_TOOLS]);
        } else if (btnId == BTN_FULLSCR) {
            toggleFullscreen();
        }
    }

    void paintWindow(HDC hdc) {
        RECT client{};
        GetClientRect(hwnd_, &client);
        int cw = client.right - client.left;
        int ch = client.bottom - client.top;
        if (cw <= 0 || ch <= 0) return;

        int tbH = toolbarHeightPx();
        if (tbH > 0) {
            paintToolbar(hdc, cw, tbH);
        }

        // Video canvas area
        RECT canvas{ 0, tbH, cw, ch };
        int canvasW = canvas.right - canvas.left;
        int canvasH = canvas.bottom - canvas.top;

        std::vector<uint8_t> frameCopy;
        int fw = 0, fh = 0;
        {
            std::lock_guard<std::mutex> lock(frameMu_);
            if (frameW_ > 0 && frameH_ > 0 && !frameBgra_.empty()) {
                fw = frameW_;
                fh = frameH_;
                frameCopy = frameBgra_;
            }
        }

        bool isDisc = false;
        std::string discMsg;
        {
            std::lock_guard<std::mutex> lock(metaMu_);
            isDisc = disconnected_;
            discMsg = disconnectMsg_;
        }

        HBRUSH bgBrush = CreateSolidBrush(RGB(17, 19, 26));
        if (fw > 0 && fh > 0 && canvasW > 0 && canvasH > 0) {
            double scaleX = static_cast<double>(canvasW) / static_cast<double>(fw);
            double scaleY = static_cast<double>(canvasH) / static_cast<double>(fh);
            double sc = std::min(scaleX, scaleY);
            int dstW = std::max(1, static_cast<int>(std::lround(fw * sc)));
            int dstH = std::max(1, static_cast<int>(std::lround(fh * sc)));
            int dstX = canvas.left + (canvasW - dstW) / 2;
            int dstY = canvas.top + (canvasH - dstH) / 2;
            videoRect_ = { dstX, dstY, dstX + dstW, dstY + dstH };

            // Fill letterbox margins only (zero full-canvas flicker!)
            if (dstY > canvas.top) {
                RECT r{ canvas.left, canvas.top, canvas.right, dstY };
                FillRect(hdc, &r, bgBrush);
            }
            if (dstY + dstH < canvas.bottom) {
                RECT r{ canvas.left, dstY + dstH, canvas.right, canvas.bottom };
                FillRect(hdc, &r, bgBrush);
            }
            if (dstX > canvas.left) {
                RECT r{ canvas.left, dstY, dstX, dstY + dstH };
                FillRect(hdc, &r, bgBrush);
            }
            if (dstX + dstW < canvas.right) {
                RECT r{ dstX + dstW, dstY, canvas.right, dstY + dstH };
                FillRect(hdc, &r, bgBrush);
            }

            BITMAPINFO bmi{};
            bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
            bmi.bmiHeader.biWidth = fw;
            bmi.bmiHeader.biHeight = -fh; // top-down BGRA
            bmi.bmiHeader.biPlanes = 1;
            bmi.bmiHeader.biBitCount = 32;
            bmi.bmiHeader.biCompression = BI_RGB;

            int oldMode = SetStretchBltMode(hdc, (dstW == fw && dstH == fh) ? COLORONCOLOR : HALFTONE);
            if (dstW != fw || dstH != fh) {
                SetBrushOrgEx(hdc, 0, 0, nullptr);
            }
            StretchDIBits(
                hdc,
                dstX, dstY, dstW, dstH,
                0, 0, fw, fh,
                frameCopy.data(), &bmi, DIB_RGB_COLORS, SRCCOPY);
            SetStretchBltMode(hdc, oldMode);
        } else {
            videoRect_ = canvas;
            FillRect(hdc, &canvas, bgBrush);
            SetBkMode(hdc, TRANSPARENT);
            SetTextColor(hdc, RGB(214, 220, 235));
            HFONT font = CreateFontW(-scalePx(15), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                                     DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                     CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Microsoft YaHei UI");
            HFONT oldF = static_cast<HFONT>(SelectObject(hdc, font));
            std::wstring waitTxt = isDisc ? utf8ToWide(discMsg) : L"已加密连接，正在接收远程桌面首帧…";
            DrawTextW(hdc, waitTxt.c_str(), -1, &canvas, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
            SelectObject(hdc, oldF);
            DeleteObject(font);
        }

        // Overlay slim status banner if remote disconnected after frames were shown
        if (isDisc && fw > 0 && fh > 0) {
            int barH = scalePx(34);
            RECT banner{ canvas.left, canvas.bottom - barH, canvas.right, canvas.bottom };
            HBRUSH redBr = CreateSolidBrush(RGB(185, 28, 28));
            FillRect(hdc, &banner, redBr);
            DeleteObject(redBr);
            SetBkMode(hdc, TRANSPARENT);
            SetTextColor(hdc, RGB(255, 255, 255));
            HFONT font = CreateFontW(-scalePx(13), 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
                                     DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                     CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Microsoft YaHei UI");
            HFONT oldF = static_cast<HFONT>(SelectObject(hdc, font));
            std::wstring msgW = utf8ToWide(discMsg);
            DrawTextW(hdc, msgW.c_str(), -1, &banner, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
            SelectObject(hdc, oldF);
            DeleteObject(font);
        }

        DeleteObject(bgBrush);
    }

    void paintToolbar(HDC hdc, int cw, int tbH) {
        HDC mem = CreateCompatibleDC(hdc);
        HBITMAP bmp = CreateCompatibleBitmap(hdc, cw, tbH);
        HBITMAP oldBmp = static_cast<HBITMAP>(SelectObject(mem, bmp));

        RECT bar{ 0, 0, cw, tbH };
        HBRUSH bg = CreateSolidBrush(RGB(248, 249, 252));
        FillRect(mem, &bar, bg);
        DeleteObject(bg);

        // 1px crisp bottom divider
        HPEN divPen = CreatePen(PS_SOLID, 1, RGB(224, 228, 238));
        HPEN oldPen = static_cast<HPEN>(SelectObject(mem, divPen));
        MoveToEx(mem, 0, tbH - 1, nullptr);
        LineTo(mem, cw, tbH - 1);
        SelectObject(mem, oldPen);
        DeleteObject(divPen);

        HFONT font = CreateFontW(-scalePx(12), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                                 DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                 CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Microsoft YaHei UI");
        HFONT fontBold = CreateFontW(-scalePx(12), 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
                                     DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                     CLEARTYPE_QUALITY, DEFAULT_PITCH | FF_SWISS, L"Microsoft YaHei UI");
        HFONT oldFont = static_cast<HFONT>(SelectObject(mem, font));
        SetBkMode(mem, TRANSPARENT);

        std::string hn, r, pres;
        int rtt = -1, monCount = 1, activeMon = 0;
        bool isDisc = false;
        {
            std::lock_guard<std::mutex> lock(metaMu_);
            hn = hostName_;
            r = route_;
            pres = preset_;
            rtt = rttMs_;
            monCount = std::max(1, static_cast<int>(monitors_.size()));
            activeMon = activeMonitor_;
            isDisc = disconnected_;
        }
        int fw = 0, fh = 0;
        {
            std::lock_guard<std::mutex> lock(frameMu_);
            fw = frameW_;
            fh = frameH_;
        }
        int fps = localFps_.load(std::memory_order_relaxed);

        // Right-aligned buttons
        std::wstring labels[BTN_COUNT];
        labels[BTN_QUALITY] = utf8ToWide("画质: " + presetLabelZh(pres) + " ▾");
        labels[BTN_MONITOR] = utf8ToWide("屏幕 " + std::to_string(activeMon + 1) + "/" + std::to_string(monCount));
        labels[BTN_AUDIO]   = audioDisabled_ ? L"无音频" : (audio_.isMuted() ? L"静音" : L"声音: 开");
        labels[BTN_TOOLS]   = L"工具 ▾";
        labels[BTN_FULLSCR] = L"全屏";

        int rightX = cw - scalePx(10);
        int gap = scalePx(6);
        int btnPadX = scalePx(11);
        int btnTop = scalePx(5);
        int btnBot = tbH - scalePx(6);

        for (int i = BTN_COUNT - 1; i >= 0; --i) {
            SIZE sz{};
            GetTextExtentPoint32W(mem, labels[i].c_str(), static_cast<int>(labels[i].size()), &sz);
            int bw = sz.cx + btnPadX * 2;
            RECT br{ rightX - bw, btnTop, rightX, btnBot };
            btnRects_[i] = br;
            rightX = br.left - gap;

            bool isHov = (hoveredBtn_ == i);
            bool isPrimary = (i == BTN_FULLSCR);
            COLORREF fillCol = isPrimary
                ? (isHov ? RGB(76, 65, 212) : RGB(91, 79, 233))
                : (isHov ? RGB(235, 238, 248) : RGB(255, 255, 255));
            COLORREF borderCol = isPrimary ? fillCol : RGB(214, 219, 232);
            COLORREF textCol = isPrimary ? RGB(255, 255, 255) : RGB(31, 36, 48);

            HBRUSH brFill = CreateSolidBrush(fillCol);
            HPEN brPen = CreatePen(PS_SOLID, 1, borderCol);
            HGDIOBJ prevB = SelectObject(mem, brFill);
            HGDIOBJ prevP = SelectObject(mem, brPen);
            RoundRect(mem, br.left, br.top, br.right, br.bottom, scalePx(7), scalePx(7));
            SelectObject(mem, prevB);
            SelectObject(mem, prevP);
            DeleteObject(brFill);
            DeleteObject(brPen);

            SetTextColor(mem, textCol);
            DrawTextW(mem, labels[i].c_str(), -1, &br, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
        }

        // Left status indicator dot + host/route/FPS/RTT summary
        int dotD = scalePx(8);
        int dotX = scalePx(14);
        int dotY = (tbH - dotD) / 2;
        HBRUSH dotBr = CreateSolidBrush(isDisc ? RGB(220, 38, 38) : RGB(16, 185, 129));
        HPEN dotPen = CreatePen(PS_SOLID, 1, isDisc ? RGB(220, 38, 38) : RGB(16, 185, 129));
        HGDIOBJ ob = SelectObject(mem, dotBr);
        HGDIOBJ op = SelectObject(mem, dotPen);
        Ellipse(mem, dotX, dotY, dotX + dotD, dotY + dotD);
        SelectObject(mem, ob);
        SelectObject(mem, op);
        DeleteObject(dotBr);
        DeleteObject(dotPen);

        std::ostringstream status;
        status << hn << "  ·  " << routeLabelZh(r);
        if (fw > 0 && fh > 0) status << "  ·  " << fw << "×" << fh;
        if (fps > 0) status << "  ·  " << fps << " FPS";
        if (rtt >= 0) status << "  ·  " << rtt << " ms";
        status << "  (Ctrl+Alt+F 全屏)";

        RECT textRect{ dotX + dotD + scalePx(8), 0, std::max(dotX + dotD + scalePx(20), rightX), tbH - 1 };
        SelectObject(mem, fontBold);
        SetTextColor(mem, RGB(31, 36, 48));
        std::wstring statusW = utf8ToWide(status.str());
        DrawTextW(mem, statusW.c_str(), -1, &textRect, DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);

        SelectObject(mem, oldFont);
        DeleteObject(font);
        DeleteObject(fontBold);

        BitBlt(hdc, 0, 0, cw, tbH, mem, 0, 0, SRCCOPY);
        SelectObject(mem, oldBmp);
        DeleteObject(bmp);
        DeleteDC(mem);
    }

    int hitTestToolbar(int x, int y) const {
        if (fullscreen_ || y >= toolbarHeightPx()) return -1;
        POINT pt{ x, y };
        for (int i = 0; i < BTN_COUNT; ++i) {
            if (PtInRect(&btnRects_[i], pt)) return i;
        }
        return -1;
    }

    static LRESULT CALLBACK wndProcStatic(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
        RemoteViewerApp* self = nullptr;
        if (msg == WM_NCCREATE) {
            auto* cs = reinterpret_cast<CREATESTRUCTW*>(lParam);
            self = reinterpret_cast<RemoteViewerApp*>(cs->lpCreateParams);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(self));
            self->hwnd_ = hwnd;
        } else {
            self = reinterpret_cast<RemoteViewerApp*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
        }
        if (self) return self->wndProc(hwnd, msg, wParam, lParam);
        return DefWindowProcW(hwnd, msg, wParam, lParam);
    }

    LRESULT wndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
        switch (msg) {
        case WM_ERASEBKGND:
            return 1; // Custom paint avoids flicker

        case WM_PAINT: {
            PAINTSTRUCT ps{};
            HDC hdc = BeginPaint(hwnd, &ps);
            paintWindow(hdc);
            EndPaint(hwnd, &ps);
            return 0;
        }

        case WM_APP_FRAME_READY:
            paintPending_.store(false, std::memory_order_release);
            InvalidateRect(hwnd, nullptr, FALSE);
            return 0;

        case WM_APP_STATE_UPDATE:
        case WM_APP_DISCONNECTED: {
            std::wstring title = buildWindowTitle();
            SetWindowTextW(hwnd, title.c_str());
            InvalidateRect(hwnd, nullptr, FALSE);
            return 0;
        }

        case WM_MOUSEMOVE: {
            int x = GET_X_LPARAM(lParam);
            int y = GET_Y_LPARAM(lParam);
            int hit = hitTestToolbar(x, y);
            if (hit != hoveredBtn_) {
                hoveredBtn_ = hit;
                RECT tb{ 0, 0, 4096, toolbarHeightPx() };
                InvalidateRect(hwnd, &tb, FALSE);
            }
            if (y >= toolbarHeightPx() || pressedMouseButtons_ > 0) {
                sendMouseMove(x, y);
            }
            return 0;
        }

        case WM_LBUTTONDOWN: {
            int x = GET_X_LPARAM(lParam);
            int y = GET_Y_LPARAM(lParam);
            int hit = hitTestToolbar(x, y);
            if (hit >= 0) {
                handleToolbarClick(hit);
                return 0;
            }
            if (y < toolbarHeightPx()) return 0;
            SetFocus(hwnd);
            if (pressedMouseButtons_ == 0) SetCapture(hwnd);
            pressedMouseButtons_ |= 1;
            sendMouseButton("left", true, x, y);
            return 0;
        }
        case WM_LBUTTONUP: {
            int x = GET_X_LPARAM(lParam);
            int y = GET_Y_LPARAM(lParam);
            if (pressedMouseButtons_ & 1) {
                pressedMouseButtons_ &= ~1;
                if (pressedMouseButtons_ == 0) ReleaseCapture();
                sendMouseButton("left", false, x, y);
            }
            return 0;
        }
        case WM_LBUTTONDBLCLK: {
            int x = GET_X_LPARAM(lParam);
            int y = GET_Y_LPARAM(lParam);
            if (y < toolbarHeightPx()) return 0;
            sendMouseButton("left", true, x, y);
            return 0;
        }
        case WM_RBUTTONDOWN: {
            int x = GET_X_LPARAM(lParam);
            int y = GET_Y_LPARAM(lParam);
            if (y < toolbarHeightPx()) return 0;
            SetFocus(hwnd);
            if (pressedMouseButtons_ == 0) SetCapture(hwnd);
            pressedMouseButtons_ |= 2;
            sendMouseButton("right", true, x, y);
            return 0;
        }
        case WM_RBUTTONUP: {
            int x = GET_X_LPARAM(lParam);
            int y = GET_Y_LPARAM(lParam);
            if (pressedMouseButtons_ & 2) {
                pressedMouseButtons_ &= ~2;
                if (pressedMouseButtons_ == 0) ReleaseCapture();
                sendMouseButton("right", false, x, y);
            }
            return 0;
        }
        case WM_MBUTTONDOWN: {
            int x = GET_X_LPARAM(lParam);
            int y = GET_Y_LPARAM(lParam);
            if (y < toolbarHeightPx()) return 0;
            SetFocus(hwnd);
            if (pressedMouseButtons_ == 0) SetCapture(hwnd);
            pressedMouseButtons_ |= 4;
            sendMouseButton("middle", true, x, y);
            return 0;
        }
        case WM_MBUTTONUP: {
            int x = GET_X_LPARAM(lParam);
            int y = GET_Y_LPARAM(lParam);
            if (pressedMouseButtons_ & 4) {
                pressedMouseButtons_ &= ~4;
                if (pressedMouseButtons_ == 0) ReleaseCapture();
                sendMouseButton("middle", false, x, y);
            }
            return 0;
        }
        case WM_MOUSEWHEEL: {
            int dy = GET_WHEEL_DELTA_WPARAM(wParam);
            sendMouseWheel(0, dy);
            return 0;
        }
        case WM_MOUSEHWHEEL: {
            int dx = GET_WHEEL_DELTA_WPARAM(wParam);
            sendMouseWheel(dx, 0);
            return 0;
        }

        case WM_KEYDOWN:
        case WM_SYSKEYDOWN: {
            UINT vk = static_cast<UINT>(wParam);
            if (vk == VK_PROCESSKEY) {
                return DefWindowProcW(hwnd, msg, wParam, lParam); // Let IME process Chinese/CJK
            }
            bool ctrl  = (GetKeyState(VK_CONTROL) & 0x8000) != 0;
            bool alt   = (GetKeyState(VK_MENU)    & 0x8000) != 0;
            bool shift = (GetKeyState(VK_SHIFT)   & 0x8000) != 0;
            bool win   = ((GetKeyState(VK_LWIN) & 0x8000) != 0) || ((GetKeyState(VK_RWIN) & 0x8000) != 0);

            // Local viewer hotkey: Ctrl+Alt+F toggles fullscreen; Ctrl+Alt+Shift+V pushes clipboard
            if (ctrl && alt && vk == 'F') {
                toggleFullscreen();
                return 0;
            }
            if (fullscreen_ && ctrl && alt && vk == VK_ESCAPE) {
                toggleFullscreen();
                return 0;
            }
            // Auto-push local clipboard right before Ctrl+V so copy-paste across PCs just works!
            if (ctrl && !alt && vk == 'V') {
                pushLocalClipboardIfChanged(false);
            }

            std::string code = winVkToCanonicalCode(vk, lParam);
            if (!code.empty()) {
                pressedKeys_.insert(code);
                sendVirtualKey(code, true, ctrl, alt, shift, win);
            }
            return 0;
        }

        case WM_KEYUP:
        case WM_SYSKEYUP: {
            UINT vk = static_cast<UINT>(wParam);
            if (vk == VK_PROCESSKEY) {
                return DefWindowProcW(hwnd, msg, wParam, lParam);
            }
            bool ctrl  = (GetKeyState(VK_CONTROL) & 0x8000) != 0;
            bool alt   = (GetKeyState(VK_MENU)    & 0x8000) != 0;
            bool shift = (GetKeyState(VK_SHIFT)   & 0x8000) != 0;
            bool win   = ((GetKeyState(VK_LWIN) & 0x8000) != 0) || ((GetKeyState(VK_RWIN) & 0x8000) != 0);
            std::string code = winVkToCanonicalCode(vk, lParam);
            if (!code.empty()) {
                pressedKeys_.erase(code);
                sendVirtualKey(code, false, ctrl, alt, shift, win);
            }
            return 0;
        }

        case WM_IME_COMPOSITION: {
            if (lParam & GCS_RESULTSTR) {
                HIMC himc = ImmGetContext(hwnd);
                if (himc) {
                    LONG bytes = ImmGetCompositionStringW(himc, GCS_RESULTSTR, nullptr, 0);
                    if (bytes > 0) {
                        std::wstring buf(static_cast<size_t>(bytes) / sizeof(wchar_t), L'\0');
                        ImmGetCompositionStringW(himc, GCS_RESULTSTR, buf.data(), static_cast<DWORD>(bytes));
                        std::string utf8 = wideToUtf8(buf.c_str(), static_cast<int>(buf.size()));
                        sendUnicodeText(utf8);
                    }
                    ImmReleaseContext(hwnd, himc);
                    return 0;
                }
            }
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }

        case WM_KILLFOCUS:
            releaseAllPressedKeys();
            if (pressedMouseButtons_ != 0) {
                pressedMouseButtons_ = 0;
                ReleaseCapture();
            }
            return 0;

        case WM_CLOSE:
            releaseAllPressedKeys();
            running_.store(false, std::memory_order_release);
            DestroyWindow(hwnd);
            return 0;

        case WM_DESTROY:
            running_.store(false, std::memory_order_release);
            PostQuitMessage(0);
            return 0;

        default:
            return DefWindowProcW(hwnd, msg, wParam, lParam);
        }
    }
};

} // namespace pds1
