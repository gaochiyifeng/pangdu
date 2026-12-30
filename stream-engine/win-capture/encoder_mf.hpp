// Copyright (c) 2026 Pangdu. Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
#pragma once
// PangduStream v1 — Microsoft Media Foundation H.264 Encoder MFT (Hardware + Inbox SW Fallback)
// Supports low-latency Annex-B streaming, SPS/PPS caching, dynamic bitrate/preset switch,
// forced IDR keyframes, and both Async (HW) & Sync (SW) MFT execution models.
// 100% clean-room C++17 / Win32.

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <d3d11.h>
#include <d3d10.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <strmif.h>
#include <codecapi.h>
#include <wmcodecdsp.h>
#include <wrl/client.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "pds1_proto.hpp"

namespace pds1 {

// Exact GUIDs from Windows SDK <codecapi.h>, instantiated inline to require zero extra GUID libs.
namespace mfguid {
    static constexpr GUID kAVLowLatencyMode =
        { 0x9c27891a, 0xed7a, 0x40e1, { 0x88, 0xe8, 0xb2, 0x27, 0x27, 0xa0, 0x24, 0xee } };
    static constexpr GUID kAVEncCommonRateControlMode =
        { 0x1c0608e9, 0x370c, 0x4710, { 0x8a, 0x58, 0xcb, 0x61, 0x81, 0xc4, 0x24, 0x23 } };
    static constexpr GUID kAVEncCommonMeanBitRate =
        { 0xf7222374, 0x2144, 0x4815, { 0xb5, 0x50, 0xa3, 0x7f, 0x8e, 0x12, 0xee, 0x52 } };
    static constexpr GUID kAVEncCommonQualityVsSpeed =
        { 0x98332df8, 0x03cd, 0x476b, { 0x89, 0xfa, 0x3f, 0x9e, 0x44, 0x2d, 0xec, 0x9f } };
    static constexpr GUID kAVEncMPVGOPSize =
        { 0x95f31b26, 0x95a4, 0x41aa, { 0x93, 0x03, 0x24, 0x6a, 0x7f, 0xc6, 0xee, 0xf1 } };
    static constexpr GUID kAVEncMPVDefaultBPictureCount =
        { 0x8d390aac, 0xdc5c, 0x4200, { 0xb5, 0x7f, 0x81, 0x4d, 0x04, 0xba, 0xba, 0xb2 } };
    static constexpr GUID kAVEncVideoForceKeyFrame =
        { 0x398c1b98, 0x8353, 0x475a, { 0x9e, 0xf2, 0x8f, 0x26, 0x5d, 0x26, 0x03, 0x45 } };
    static constexpr GUID kAVEncNumWorkerThreads =
        { 0xb0c8bf60, 0x16f7, 0x4951, { 0xa3, 0x0b, 0x1d, 0xb1, 0x60, 0x92, 0x93, 0xd6 } };
} // namespace mfguid

struct NalStats {
    bool hasSps = false;
    bool hasPps = false;
    bool hasIdr = false;
    bool allStartCodes4Byte = true;
    int nalCount = 0;
};

struct EncodedPacket {
    std::vector<uint8_t> data;
    bool isKeyframe = false;
    bool hasSps = false;
    bool hasPps = false;
    bool hasIdr = false;
};

inline NalStats inspectAnnexB(const uint8_t* data, size_t len) {
    NalStats st;
    if (!data || len < 4) {
        st.allStartCodes4Byte = false;
        return st;
    }
    size_t i = 0;
    while (i + 3 < len) {
        size_t scLen = 0;
        if (i + 4 <= len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
            scLen = 4;
        } else if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
            scLen = 3;
            st.allStartCodes4Byte = false;
        }
        if (scLen > 0) {
            size_t nalStart = i + scLen;
            if (nalStart < len) {
                uint8_t nalType = data[nalStart] & 0x1Fu;
                ++st.nalCount;
                if (nalType == 7) st.hasSps = true;
                else if (nalType == 8) st.hasPps = true;
                else if (nalType == 5) st.hasIdr = true;
            }
            i = nalStart;
        } else {
            ++i;
        }
    }
    return st;
}

class EncoderMF {
public:
    EncoderMF() = default;
    ~EncoderMF() { shutdown(); }

    EncoderMF(const EncoderMF&) = delete;
    EncoderMF& operator=(const EncoderMF&) = delete;

    bool init(int width, int height, uint32_t fps, uint32_t bitrateBps, bool preferHardware = true) {
        shutdown();
        width_ = width & ~1;
        height_ = height & ~1;
        fps_ = std::max<uint32_t>(1, fps);
        bitrateBps_ = std::max<uint32_t>(100000u, bitrateBps);
        preferHardware_ = preferHardware;
        frameIndex_ = 0;
        forceIdr_.store(true, std::memory_order_relaxed);
        cachedSps_.clear();
        cachedPps_.clear();

        if (preferHardware_) {
            if (tryInitHardwareMft()) {
                return true;
            }
        }
        return tryInitSoftwareMft();
    }

    bool reconfigure(int width, int height, uint32_t fps, uint32_t bitrateBps) {
        width = width & ~1;
        height = height & ~1;
        fps = std::max<uint32_t>(1, fps);
        bitrateBps = std::max<uint32_t>(100000u, bitrateBps);

        if (mft_ && width == width_ && height == height_ && fps == fps_) {
            bitrateBps_ = bitrateBps;
            if (setBitrateLive(bitrateBps_)) {
                requestIdr();
                return true;
            }
        }
        return init(width, height, fps, bitrateBps, preferHardware_);
    }

    bool setBitrateLive(uint32_t bitrateBps) {
        bitrateBps_ = std::max<uint32_t>(100000u, bitrateBps);
        if (!codecApi_) return false;
        VARIANT v{};
        v.vt = VT_UI4;
        v.ulVal = bitrateBps_;
        HRESULT hr = codecApi_->SetValue(&mfguid::kAVEncCommonMeanBitRate, &v);
        return SUCCEEDED(hr);
    }

    void requestIdr() {
        forceIdr_.store(true, std::memory_order_relaxed);
    }

    void shutdown() {
        if (mft_) {
            mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
            mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        }
        eventGen_.Reset();
        codecApi_.Reset();
        mft_.Reset();
        dxgiMgr_.Reset();
        d3dDevice_.Reset();
        isAsync_ = false;
        pendingNeedInput_ = 0;
        streamStarted_ = false;
        inStreamId_ = 0;
        outStreamId_ = 0;
    }

    // Encodes one NV12 frame into Annex-B H.264.
    // Returns true on success (outPacket.data may be empty on frame 0 if a HW MFT has a 1-frame pipeline delay).
    bool encodeNv12(const uint8_t* nv12Data, size_t nv12Size, EncodedPacket& outPacket) {
        outPacket = EncodedPacket{};
        if (!mft_ || !nv12Data) return false;

        size_t expectedSize = static_cast<size_t>(width_) * static_cast<size_t>(height_) * 3u / 2u;
        if (nv12Size < expectedSize) return false;

        bool ok = encodeInternal(nv12Data, expectedSize, outPacket);
        if (!ok && isHardware_) {
            // Runtime hardware MFT error -> seamlessly fail over to Microsoft inbox SW H.264 MFT!
            std::fprintf(stderr, "[EncoderMF] Hardware MFT failed at runtime; falling back to inbox SW H.264 MFT\n");
            preferHardware_ = false;
            if (tryInitSoftwareMft()) {
                forceIdr_.store(true, std::memory_order_relaxed);
                ok = encodeInternal(nv12Data, expectedSize, outPacket);
            }
        }
        return ok;
    }

    bool isHardware() const { return isHardware_; }
    std::string encoderTag() const { return isHardware_ ? "hw-h264" : "sw-h264"; }
    std::string encoderName() const { return encoderName_; }
    int width() const { return width_; }
    int height() const { return height_; }
    uint32_t fps() const { return fps_; }
    uint32_t bitrateBps() const { return bitrateBps_; }

private:
    Microsoft::WRL::ComPtr<IMFTransform> mft_;
    Microsoft::WRL::ComPtr<ICodecAPI> codecApi_;
    Microsoft::WRL::ComPtr<IMFMediaEventGenerator> eventGen_;
    Microsoft::WRL::ComPtr<ID3D11Device> d3dDevice_;
    Microsoft::WRL::ComPtr<IMFDXGIDeviceManager> dxgiMgr_;

    int width_ = 1920;
    int height_ = 1080;
    uint32_t fps_ = 60;
    uint32_t bitrateBps_ = 4000000;
    bool preferHardware_ = true;
    bool isHardware_ = false;
    bool isAsync_ = false;
    bool streamStarted_ = false;
    int pendingNeedInput_ = 0;
    DWORD inStreamId_ = 0;
    DWORD outStreamId_ = 0;
    uint64_t frameIndex_ = 0;
    std::atomic<bool> forceIdr_{ true };

    std::string encoderName_ = "none";
    std::vector<uint8_t> cachedSps_;
    std::vector<uint8_t> cachedPps_;

    static void setCodecPropU32(ICodecAPI* api, const GUID& guid, UINT32 val) {
        if (!api) return;
        VARIANT v{};
        v.vt = VT_UI4;
        v.ulVal = val;
        api->SetValue(&guid, &v);
    }

    static void setCodecPropBool(ICodecAPI* api, const GUID& guid, bool val) {
        if (!api) return;
        VARIANT v{};
        v.vt = VT_BOOL;
        v.boolVal = val ? VARIANT_TRUE : VARIANT_FALSE;
        api->SetValue(&guid, &v);
    }

    void applyCodecSettings(bool isHw) {
        if (!codecApi_) return;
        setCodecPropBool(codecApi_.Get(), mfguid::kAVLowLatencyMode, true);
        setCodecPropU32(codecApi_.Get(), mfguid::kAVEncCommonRateControlMode, eAVEncCommonRateControlMode_CBR);
        setCodecPropU32(codecApi_.Get(), mfguid::kAVEncCommonMeanBitRate, bitrateBps_);
        setCodecPropU32(codecApi_.Get(), mfguid::kAVEncMPVDefaultBPictureCount, 0u);
        setCodecPropU32(codecApi_.Get(), mfguid::kAVEncMPVGOPSize, std::max<uint32_t>(30u, fps_ * 2u));
        // Favor speed for real-time 60fps streaming (0=fastest, 100=slowest/highest quality)
        setCodecPropU32(codecApi_.Get(), mfguid::kAVEncCommonQualityVsSpeed, isHw ? 40u : 25u);
        if (!isHw) {
            setCodecPropU32(codecApi_.Get(), mfguid::kAVEncNumWorkerThreads, 0u);
        }
    }

    void trySetupD3dManagerForMft(IMFTransform* mft) {
        Microsoft::WRL::ComPtr<IMFAttributes> attrs;
        if (FAILED(mft->GetAttributes(&attrs)) || !attrs) return;
        UINT32 d3d11Aware = 0;
        if (FAILED(attrs->GetUINT32(MF_SA_D3D11_AWARE, &d3d11Aware)) || d3d11Aware == 0) {
            return;
        }

        D3D_FEATURE_LEVEL fls[] = { D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0 };
        D3D_FEATURE_LEVEL fl{};
        Microsoft::WRL::ComPtr<ID3D11Device> dev;
        Microsoft::WRL::ComPtr<ID3D11DeviceContext> ctx;
        HRESULT hr = D3D11CreateDevice(
            nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr,
            D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            fls, ARRAYSIZE(fls), D3D11_SDK_VERSION, &dev, &fl, &ctx);
        if (FAILED(hr) || !dev) return;

        Microsoft::WRL::ComPtr<ID3D10Multithread> mt;
        if (SUCCEEDED(dev.As(&mt)) && mt) {
            mt->SetMultithreadProtected(TRUE);
        }

        UINT resetToken = 0;
        Microsoft::WRL::ComPtr<IMFDXGIDeviceManager> mgr;
        if (FAILED(MFCreateDXGIDeviceManager(&resetToken, &mgr)) || !mgr) return;
        if (FAILED(mgr->ResetDevice(dev.Get(), resetToken))) return;

        if (SUCCEEDED(mft->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER,
                                          reinterpret_cast<ULONG_PTR>(mgr.Get())))) {
            d3dDevice_ = dev;
            dxgiMgr_ = mgr;
        }
    }

    bool configureActivatedMft(Microsoft::WRL::ComPtr<IMFTransform> mft,
                               bool isHw, const std::string& friendlyName) {
        if (!mft) return false;

        // Check async MFT attribute and unlock if required (standard for HW MFTs).
        bool asyncMft = false;
        Microsoft::WRL::ComPtr<IMFAttributes> attrs;
        if (SUCCEEDED(mft->GetAttributes(&attrs)) && attrs) {
            UINT32 isAsyncVal = 0;
            if (SUCCEEDED(attrs->GetUINT32(MF_TRANSFORM_ASYNC, &isAsyncVal)) && isAsyncVal != 0) {
                if (FAILED(attrs->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE))) {
                    return false;
                }
                asyncMft = true;
            }
        }

        if (isHw) {
            trySetupD3dManagerForMft(mft.Get());
        }

        DWORD inId = 0, outId = 0;
        HRESULT hr = mft->GetStreamIDs(1, &inId, 1, &outId);
        if (hr == E_NOTIMPL) {
            inId = 0;
            outId = 0;
        } else if (FAILED(hr)) {
            return false;
        }

        Microsoft::WRL::ComPtr<ICodecAPI> api;
        mft.As(&api);

        mft_ = mft;
        codecApi_ = api;
        inStreamId_ = inId;
        outStreamId_ = outId;
        isAsync_ = asyncMft;
        isHardware_ = isHw;
        encoderName_ = friendlyName;

        // Pre-configure ICodecAPI before SetOutputType (required by some HW MFTs).
        applyCodecSettings(isHw);

        // 1. Configure Output Media Type (H.264 Annex-B) FIRST.
        bool outOk = false;
        const UINT32 profiles[] = { eAVEncH264VProfile_Main, eAVEncH264VProfile_Base, 0u };
        for (UINT32 prof : profiles) {
            Microsoft::WRL::ComPtr<IMFMediaType> outType;
            if (FAILED(MFCreateMediaType(&outType)) || !outType) continue;
            outType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
            outType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264);
            outType->SetUINT32(MF_MT_AVG_BITRATE, bitrateBps_);
            outType->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
            MFSetAttributeSize(outType.Get(), MF_MT_FRAME_SIZE,
                               static_cast<UINT32>(width_), static_cast<UINT32>(height_));
            MFSetAttributeRatio(outType.Get(), MF_MT_FRAME_RATE, fps_, 1u);
            MFSetAttributeRatio(outType.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1u, 1u);
            if (prof != 0u) {
                outType->SetUINT32(MF_MT_MPEG2_PROFILE, prof);
            }
            if (SUCCEEDED(mft_->SetOutputType(outStreamId_, outType.Get(), 0))) {
                outOk = true;
                break;
            }
        }
        if (!outOk) {
            shutdown();
            return false;
        }

        // 2. Configure Input Media Type (NV12).
        bool inOk = false;
        {
            Microsoft::WRL::ComPtr<IMFMediaType> inType;
            if (SUCCEEDED(MFCreateMediaType(&inType)) && inType) {
                inType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
                inType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_NV12);
                inType->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
                MFSetAttributeSize(inType.Get(), MF_MT_FRAME_SIZE,
                                   static_cast<UINT32>(width_), static_cast<UINT32>(height_));
                MFSetAttributeRatio(inType.Get(), MF_MT_FRAME_RATE, fps_, 1u);
                MFSetAttributeRatio(inType.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1u, 1u);
                inType->SetUINT32(MF_MT_DEFAULT_STRIDE, static_cast<UINT32>(width_));
                inType->SetUINT32(MF_MT_SAMPLE_SIZE,
                                  static_cast<UINT32>(width_ * height_ * 3 / 2));
                if (SUCCEEDED(mft_->SetInputType(inStreamId_, inType.Get(), 0))) {
                    inOk = true;
                }
            }
        }
        if (!inOk) {
            // Try matching offered NV12 input type from MFT.
            for (DWORD idx = 0; ; ++idx) {
                Microsoft::WRL::ComPtr<IMFMediaType> avail;
                hr = mft_->GetInputAvailableType(inStreamId_, idx, &avail);
                if (FAILED(hr) || !avail) break;
                GUID sub{};
                if (SUCCEEDED(avail->GetGUID(MF_MT_SUBTYPE, &sub)) && sub == MFVideoFormat_NV12) {
                    MFSetAttributeSize(avail.Get(), MF_MT_FRAME_SIZE,
                                       static_cast<UINT32>(width_), static_cast<UINT32>(height_));
                    MFSetAttributeRatio(avail.Get(), MF_MT_FRAME_RATE, fps_, 1u);
                    avail->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
                    if (SUCCEEDED(mft_->SetInputType(inStreamId_, avail.Get(), 0))) {
                        inOk = true;
                        break;
                    }
                }
            }
        }
        if (!inOk) {
            shutdown();
            return false;
        }

        // Re-apply ICodecAPI after setting types (required by inbox SW MFT for bitrate/speed).
        applyCodecSettings(isHw);

        if (isAsync_) {
            if (FAILED(mft_.As(&eventGen_)) || !eventGen_) {
                shutdown();
                return false;
            }
        }

        // Start streaming
        mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        streamStarted_ = true;
        pendingNeedInput_ = 0;

        // Extract cached SPS/PPS from MF_MT_MPEG_SEQUENCE_HEADER if provided upfront.
        extractSequenceHeaderFromOutputType();
        return true;
    }

    bool tryInitHardwareMft() {
        MFT_REGISTER_TYPE_INFO outInfo = { MFMediaType_Video, MFVideoFormat_H264 };
        IMFActivate** ppActivate = nullptr;
        UINT32 count = 0;
        HRESULT hr = MFTEnumEx(
            MFT_CATEGORY_VIDEO_ENCODER,
            MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER,
            nullptr,
            &outInfo,
            &ppActivate,
            &count);
        if (FAILED(hr) || count == 0 || !ppActivate) {
            return false;
        }

        bool ok = false;
        for (UINT32 i = 0; i < count; ++i) {
            if (!ok && ppActivate[i]) {
                std::string name = "Hardware H.264 MFT";
                wchar_t* wname = nullptr;
                UINT32 wlen = 0;
                if (SUCCEEDED(ppActivate[i]->GetAllocatedString(MFT_FRIENDLY_NAME_Attribute, &wname, &wlen)) && wname) {
                    name = wideToUtf8(wname, static_cast<int>(wlen));
                    CoTaskMemFree(wname);
                }
                Microsoft::WRL::ComPtr<IMFTransform> candidate;
                if (SUCCEEDED(ppActivate[i]->ActivateObject(IID_PPV_ARGS(&candidate))) && candidate) {
                    if (configureActivatedMft(candidate, true, name)) {
                        ok = true;
                    } else {
                        ppActivate[i]->ShutdownObject();
                    }
                }
            }
            if (ppActivate[i]) ppActivate[i]->Release();
        }
        CoTaskMemFree(ppActivate);
        return ok;
    }

    bool tryInitSoftwareMft() {
        // Direct instantiation of Microsoft inbox software H.264 Encoder MFT (CLSID_CMSH264EncoderMFT).
        Microsoft::WRL::ComPtr<IMFTransform> swMft;
        HRESULT hr = CoCreateInstance(
            __uuidof(CMSH264EncoderMFT),
            nullptr,
            CLSCTX_INPROC_SERVER,
            IID_PPV_ARGS(&swMft));
        if (SUCCEEDED(hr) && swMft) {
            if (configureActivatedMft(swMft, false, "Microsoft H264 Video Encoder MFT (SW)")) {
                return true;
            }
        }

        // Fallback enumeration for any synchronous software H.264 MFT.
        MFT_REGISTER_TYPE_INFO outInfo = { MFMediaType_Video, MFVideoFormat_H264 };
        IMFActivate** ppActivate = nullptr;
        UINT32 count = 0;
        hr = MFTEnumEx(
            MFT_CATEGORY_VIDEO_ENCODER,
            MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_SORTANDFILTER,
            nullptr,
            &outInfo,
            &ppActivate,
            &count);
        if (FAILED(hr) || count == 0 || !ppActivate) return false;

        bool ok = false;
        for (UINT32 i = 0; i < count; ++i) {
            if (!ok && ppActivate[i]) {
                std::string name = "Software H.264 MFT";
                wchar_t* wname = nullptr;
                UINT32 wlen = 0;
                if (SUCCEEDED(ppActivate[i]->GetAllocatedString(MFT_FRIENDLY_NAME_Attribute, &wname, &wlen)) && wname) {
                    name = wideToUtf8(wname, static_cast<int>(wlen));
                    CoTaskMemFree(wname);
                }
                Microsoft::WRL::ComPtr<IMFTransform> candidate;
                if (SUCCEEDED(ppActivate[i]->ActivateObject(IID_PPV_ARGS(&candidate))) && candidate) {
                    if (configureActivatedMft(candidate, false, name)) {
                        ok = true;
                    } else {
                        ppActivate[i]->ShutdownObject();
                    }
                }
            }
            if (ppActivate[i]) ppActivate[i]->Release();
        }
        CoTaskMemFree(ppActivate);
        return ok;
    }

    void extractSequenceHeaderFromOutputType() {
        if (!mft_) return;
        Microsoft::WRL::ComPtr<IMFMediaType> curType;
        if (FAILED(mft_->GetOutputCurrentType(outStreamId_, &curType)) || !curType) return;
        UINT32 blobSize = 0;
        if (FAILED(curType->GetBlobSize(MF_MT_MPEG_SEQUENCE_HEADER, &blobSize)) || blobSize < 4) return;
        std::vector<uint8_t> blob(blobSize);
        if (SUCCEEDED(curType->GetBlob(MF_MT_MPEG_SEQUENCE_HEADER, blob.data(), blobSize, &blobSize))) {
            EncodedPacket dummy;
            normalizeAndCacheAnnexB(blob.data(), blobSize, dummy, true);
        }
    }

    Microsoft::WRL::ComPtr<IMFSample> createInputSample(const uint8_t* nv12Data, size_t nv12Size) {
        Microsoft::WRL::ComPtr<IMFSample> sample;
        if (FAILED(MFCreateSample(&sample)) || !sample) return nullptr;

        Microsoft::WRL::ComPtr<IMFMediaBuffer> buf;
        if (FAILED(MFCreateMemoryBuffer(static_cast<DWORD>(nv12Size), &buf)) || !buf) return nullptr;

        BYTE* dst = nullptr;
        DWORD maxLen = 0;
        if (FAILED(buf->Lock(&dst, &maxLen, nullptr)) || !dst || maxLen < nv12Size) {
            return nullptr;
        }
        std::memcpy(dst, nv12Data, nv12Size);
        buf->Unlock();
        buf->SetCurrentLength(static_cast<DWORD>(nv12Size));

        sample->AddBuffer(buf.Get());

        LONGLONG dur = 10000000LL / static_cast<LONGLONG>(fps_);
        LONGLONG pts = static_cast<LONGLONG>(frameIndex_) * dur;
        sample->SetSampleTime(pts);
        sample->SetSampleDuration(dur);
        ++frameIndex_;
        return sample;
    }

    bool pullOneOutputSample(std::vector<uint8_t>& rawOut, bool& needMoreInput) {
        needMoreInput = false;
        MFT_OUTPUT_STREAM_INFO osi{};
        HRESULT hr = mft_->GetOutputStreamInfo(outStreamId_, &osi);
        if (FAILED(hr)) return false;

        bool mftProvides = (osi.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES |
                                           MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;

        MFT_OUTPUT_DATA_BUFFER odb{};
        odb.dwStreamID = outStreamId_;
        Microsoft::WRL::ComPtr<IMFSample> allocSample;

        if (!mftProvides) {
            if (FAILED(MFCreateSample(&allocSample)) || !allocSample) return false;
            DWORD cb = std::max<DWORD>(osi.cbSize, 512u * 1024u);
            Microsoft::WRL::ComPtr<IMFMediaBuffer> buf;
            if (FAILED(MFCreateMemoryBuffer(cb, &buf)) || !buf) return false;
            allocSample->AddBuffer(buf.Get());
            odb.pSample = allocSample.Get();
        }

        DWORD status = 0;
        hr = mft_->ProcessOutput(0, 1, &odb, &status);
        if (odb.pEvents) {
            odb.pEvents->Release();
            odb.pEvents = nullptr;
        }

        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
            needMoreInput = true;
            return true;
        }
        if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
            Microsoft::WRL::ComPtr<IMFMediaType> newType;
            if (SUCCEEDED(mft_->GetOutputAvailableType(outStreamId_, 0, &newType)) && newType) {
                mft_->SetOutputType(outStreamId_, newType.Get(), 0);
                extractSequenceHeaderFromOutputType();
            }
            return pullOneOutputSample(rawOut, needMoreInput);
        }
        if (FAILED(hr)) {
            if (mftProvides && odb.pSample) odb.pSample->Release();
            return false;
        }

        IMFSample* outSample = odb.pSample;
        if (outSample) {
            Microsoft::WRL::ComPtr<IMFMediaBuffer> contig;
            if (SUCCEEDED(outSample->ConvertToContiguousBuffer(&contig)) && contig) {
                BYTE* ptr = nullptr;
                DWORD curLen = 0;
                if (SUCCEEDED(contig->Lock(&ptr, nullptr, &curLen)) && ptr && curLen > 0) {
                    size_t oldSz = rawOut.size();
                    rawOut.resize(oldSz + curLen);
                    std::memcpy(rawOut.data() + oldSz, ptr, curLen);
                    contig->Unlock();
                }
            }
            if (mftProvides) {
                outSample->Release();
            }
        }
        return true;
    }

    bool encodeInternal(const uint8_t* nv12Data, size_t nv12Size, EncodedPacket& outPacket) {
        auto sample = createInputSample(nv12Data, nv12Size);
        if (!sample) return false;

        bool doForceIdr = forceIdr_.exchange(false, std::memory_order_relaxed);
        std::vector<uint8_t> rawAnnexB;

        if (!isAsync_) {
            if (doForceIdr && codecApi_) {
                setCodecPropU32(codecApi_.Get(), mfguid::kAVEncVideoForceKeyFrame, 1u);
            }
            HRESULT hr = mft_->ProcessInput(inStreamId_, sample.Get(), 0);
            if (hr == MF_E_NOTACCEPTING) {
                // Drain pending output then retry input
                bool nmi = false;
                while (!nmi) {
                    if (!pullOneOutputSample(rawAnnexB, nmi)) return false;
                }
                if (doForceIdr && codecApi_) {
                    setCodecPropU32(codecApi_.Get(), mfguid::kAVEncVideoForceKeyFrame, 1u);
                }
                hr = mft_->ProcessInput(inStreamId_, sample.Get(), 0);
            }
            if (FAILED(hr)) return false;

            bool nmi = false;
            while (!nmi) {
                if (!pullOneOutputSample(rawAnnexB, nmi)) return false;
            }
        } else {
            // Asynchronous MFT event loop (NVIDIA / Intel / AMD hardware MFTs)
            if (!eventGen_) return false;
            bool submitted = false;
            int guardEvents = 0;
            while (!submitted && guardEvents++ < 64) {
                if (pendingNeedInput_ > 0) {
                    if (doForceIdr && codecApi_) {
                        setCodecPropU32(codecApi_.Get(), mfguid::kAVEncVideoForceKeyFrame, 1u);
                    }
                    HRESULT hr = mft_->ProcessInput(inStreamId_, sample.Get(), 0);
                    if (FAILED(hr)) return false;
                    --pendingNeedInput_;
                    submitted = true;
                    break;
                }
                Microsoft::WRL::ComPtr<IMFMediaEvent> ev;
                HRESULT hr = eventGen_->GetEvent(0, &ev);
                if (FAILED(hr) || !ev) return false;
                MediaEventType met = MEUnknown;
                ev->GetType(&met);
                if (met == METransformNeedInput) {
                    ++pendingNeedInput_;
                } else if (met == METransformHaveOutput) {
                    bool nmi = false;
                    if (!pullOneOutputSample(rawAnnexB, nmi)) return false;
                }
            }
            if (!submitted) return false;

            // Collect output for this frame (break immediately if encoder requests another input to avoid deadlock)
            guardEvents = 0;
            while (rawAnnexB.empty() && guardEvents++ < 32) {
                Microsoft::WRL::ComPtr<IMFMediaEvent> ev;
                HRESULT hr = eventGen_->GetEvent(0, &ev);
                if (FAILED(hr) || !ev) return false;
                MediaEventType met = MEUnknown;
                ev->GetType(&met);
                if (met == METransformHaveOutput) {
                    bool nmi = false;
                    if (!pullOneOutputSample(rawAnnexB, nmi)) return false;
                    break;
                } else if (met == METransformNeedInput) {
                    ++pendingNeedInput_;
                    break;
                }
            }
        }

        if (!rawAnnexB.empty()) {
            normalizeAndCacheAnnexB(rawAnnexB.data(), rawAnnexB.size(), outPacket, false);
        }
        return true;
    }

    // Normalizes Annex-B start codes to 4-byte (00 00 00 01), caches SPS/PPS,
    // and guarantees every IDR keyframe begins with SPS + PPS + IDR and Flags=0x01.
    void normalizeAndCacheAnnexB(const uint8_t* data, size_t len,
                                 EncodedPacket& out, bool cacheOnly) {
        struct NalSlice { const uint8_t* ptr; size_t len; uint8_t type; };
        std::vector<NalSlice> nals;

        // Locate all Annex-B NAL start positions
        std::vector<std::pair<size_t, size_t>> starts; // (scPos, nalPos)
        for (size_t i = 0; i + 3 < len; ) {
            if (i + 4 <= len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                starts.emplace_back(i, i + 4);
                i += 4;
            } else if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                starts.emplace_back(i, i + 3);
                i += 3;
            } else {
                ++i;
            }
        }

        for (size_t k = 0; k < starts.size(); ++k) {
            size_t nalStart = starts[k].second;
            size_t nalEnd = (k + 1 < starts.size()) ? starts[k + 1].first : len;
            // Trim trailing zero padding bytes before next start code if any
            while (nalEnd > nalStart && data[nalEnd - 1] == 0) {
                --nalEnd;
            }
            if (nalEnd > nalStart) {
                uint8_t nalType = data[nalStart] & 0x1Fu;
                nals.push_back({ data + nalStart, nalEnd - nalStart, nalType });
            }
        }

        bool hasSps = false;
        bool hasPps = false;
        bool hasIdr = false;

        for (const auto& n : nals) {
            if (n.type == 7) {
                cachedSps_.resize(4 + n.len);
                cachedSps_[0] = 0; cachedSps_[1] = 0; cachedSps_[2] = 0; cachedSps_[3] = 1;
                std::memcpy(cachedSps_.data() + 4, n.ptr, n.len);
                hasSps = true;
            } else if (n.type == 8) {
                cachedPps_.resize(4 + n.len);
                cachedPps_[0] = 0; cachedPps_[1] = 0; cachedPps_[2] = 0; cachedPps_[3] = 1;
                std::memcpy(cachedPps_.data() + 4, n.ptr, n.len);
                hasPps = true;
            } else if (n.type == 5) {
                hasIdr = true;
            }
        }

        if (cacheOnly) return;

        out.data.clear();
        out.data.reserve(len + cachedSps_.size() + cachedPps_.size() + 32);

        if (hasIdr) {
            out.isKeyframe = true;
            if (!hasSps && !cachedSps_.empty()) {
                out.data.insert(out.data.end(), cachedSps_.begin(), cachedSps_.end());
                hasSps = true;
            }
            if (!hasPps && !cachedPps_.empty()) {
                out.data.insert(out.data.end(), cachedPps_.begin(), cachedPps_.end());
                hasPps = true;
            }
        }

        for (const auto& n : nals) {
            out.data.push_back(0x00);
            out.data.push_back(0x00);
            out.data.push_back(0x00);
            out.data.push_back(0x01);
            out.data.insert(out.data.end(), n.ptr, n.ptr + n.len);
        }

        out.hasSps = hasSps;
        out.hasPps = hasPps;
        out.hasIdr = hasIdr;
    }
};

} // namespace pds1
