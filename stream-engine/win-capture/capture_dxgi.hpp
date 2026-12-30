// Copyright (c) 2026 Pangdu. Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
#pragma once
// PangduStream v1 — Native Windows DXGI Desktop Duplication + Seamless GDI BitBlt Fallback
// Plus SSE2-accelerated BGRA -> NV12 converter & downscaler.
// 100% clean-room C++17 / Win32.

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <d3d11.h>
#include <dxgi1_2.h>
#include <emmintrin.h>
#include <wrl/client.h>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "pds1_proto.hpp"

namespace pds1 {

class CaptureEngine {
public:
    CaptureEngine() = default;
    ~CaptureEngine() { shutdown(); }

    CaptureEngine(const CaptureEngine&) = delete;
    CaptureEngine& operator=(const CaptureEngine&) = delete;

    static std::vector<MonitorInfo> listMonitors() {
        std::vector<MonitorInfo> mons;
        EnumDisplayMonitors(
            nullptr, nullptr,
            [](HMONITOR hMon, HDC, LPRECT, LPARAM lParam) -> BOOL {
                auto* out = reinterpret_cast<std::vector<MonitorInfo>*>(lParam);
                MONITORINFOEXW mi{};
                mi.cbSize = sizeof(mi);
                if (GetMonitorInfoW(hMon, &mi)) {
                    MonitorInfo info;
                    info.deviceName = wideToUtf8(mi.szDevice);
                    info.name = info.deviceName;
                    const std::string prefix = "\\\\.\\";
                    if (info.name.rfind(prefix, 0) == 0) {
                        info.name = info.name.substr(prefix.size());
                    }
                    info.x = mi.rcMonitor.left;
                    info.y = mi.rcMonitor.top;
                    info.w = mi.rcMonitor.right - mi.rcMonitor.left;
                    info.h = mi.rcMonitor.bottom - mi.rcMonitor.top;
                    info.primary = (mi.dwFlags & MONITORINFOF_PRIMARY) != 0;
                    if (info.w > 0 && info.h > 0) {
                        out->push_back(std::move(info));
                    }
                }
                return TRUE;
            },
            reinterpret_cast<LPARAM>(&mons));

        // Sort primary first, then left-to-right, top-to-bottom.
        std::sort(mons.begin(), mons.end(), [](const MonitorInfo& a, const MonitorInfo& b) {
            if (a.primary != b.primary) return a.primary > b.primary;
            if (a.x != b.x) return a.x < b.x;
            return a.y < b.y;
        });

        for (size_t i = 0; i < mons.size(); ++i) {
            mons[i].index = static_cast<int>(i);
        }

        if (mons.empty()) {
            int w = GetSystemMetrics(SM_CXSCREEN);
            int h = GetSystemMetrics(SM_CYSCREEN);
            if (w <= 0) w = 1920;
            if (h <= 0) h = 1080;
            MonitorInfo fallback;
            fallback.index = 0;
            fallback.name = "DISPLAY1";
            fallback.deviceName = "\\\\.\\DISPLAY1";
            fallback.x = 0;
            fallback.y = 0;
            fallback.w = w;
            fallback.h = h;
            fallback.primary = true;
            mons.push_back(std::move(fallback));
        }
        return mons;
    }

    static void computeScaledSize(int srcW, int srcH, int maxLongEdge, int& dstW, int& dstH) {
        if (srcW < 64) srcW = 64;
        if (srcH < 64) srcH = 64;
        int longEdge = std::max(srcW, srcH);
        if (maxLongEdge > 0 && longEdge > maxLongEdge) {
            double scale = static_cast<double>(maxLongEdge) / static_cast<double>(longEdge);
            dstW = static_cast<int>(srcW * scale) & ~1;
            dstH = static_cast<int>(srcH * scale) & ~1;
        } else {
            dstW = srcW & ~1;
            dstH = srcH & ~1;
        }
        if (dstW < 64) dstW = 64;
        if (dstH < 64) dstH = 64;
    }

    // Fast SSE2 + BT.601 studio-range BGRA -> NV12 converter with optional fused downscaling.
    static void bgraToNv12(const uint8_t* srcBgra, int srcStride, int srcW, int srcH,
                           uint8_t* dstNv12, int dstW, int dstH) {
        if (!srcBgra || !dstNv12 || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return;

        uint8_t* dstY  = dstNv12;
        uint8_t* dstUV = dstNv12 + static_cast<size_t>(dstW) * static_cast<size_t>(dstH);

        if (srcW == dstW && srcH == dstH) {
            bgraToNv12Sse2Exact(srcBgra, srcStride, dstW, dstH, dstY, dstUV);
            return;
        }

        // Precompute integer lookup maps for fused downscale + NV12.
        std::vector<int> xMap(static_cast<size_t>(dstW));
        for (int x = 0; x < dstW; ++x) {
            int sx = static_cast<int>((static_cast<int64_t>(x) * srcW) / dstW);
            xMap[static_cast<size_t>(x)] = std::min(sx, srcW - 1) * 4;
        }

        for (int y = 0; y < dstH; y += 2) {
            int sy0 = std::min(static_cast<int>((static_cast<int64_t>(y) * srcH) / dstH), srcH - 1);
            int sy1 = std::min(static_cast<int>((static_cast<int64_t>(y + 1) * srcH) / dstH), srcH - 1);
            const uint8_t* sRow0 = srcBgra + static_cast<size_t>(sy0) * static_cast<size_t>(srcStride);
            const uint8_t* sRow1 = srcBgra + static_cast<size_t>(sy1) * static_cast<size_t>(srcStride);
            uint8_t* yRow0 = dstY + static_cast<size_t>(y) * static_cast<size_t>(dstW);
            uint8_t* yRow1 = dstY + static_cast<size_t>(y + 1) * static_cast<size_t>(dstW);
            uint8_t* uvRow = dstUV + static_cast<size_t>(y / 2) * static_cast<size_t>(dstW);

            for (int x = 0; x < dstW; x += 2) {
                const uint8_t* p00 = sRow0 + xMap[static_cast<size_t>(x)];
                const uint8_t* p01 = sRow0 + xMap[static_cast<size_t>(x + 1)];
                const uint8_t* p10 = sRow1 + xMap[static_cast<size_t>(x)];
                const uint8_t* p11 = sRow1 + xMap[static_cast<size_t>(x + 1)];

                yRow0[x]     = static_cast<uint8_t>(((66 * p00[2] + 129 * p00[1] + 25 * p00[0] + 128) >> 8) + 16);
                yRow0[x + 1] = static_cast<uint8_t>(((66 * p01[2] + 129 * p01[1] + 25 * p01[0] + 128) >> 8) + 16);
                yRow1[x]     = static_cast<uint8_t>(((66 * p10[2] + 129 * p10[1] + 25 * p10[0] + 128) >> 8) + 16);
                yRow1[x + 1] = static_cast<uint8_t>(((66 * p11[2] + 129 * p11[1] + 25 * p11[0] + 128) >> 8) + 16);

                int b = (static_cast<int>(p00[0]) + p01[0] + p10[0] + p11[0] + 2) >> 2;
                int g = (static_cast<int>(p00[1]) + p01[1] + p10[1] + p11[1] + 2) >> 2;
                int r = (static_cast<int>(p00[2]) + p01[2] + p10[2] + p11[2] + 2) >> 2;

                uvRow[x]     = static_cast<uint8_t>(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                uvRow[x + 1] = static_cast<uint8_t>(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
            }
        }
    }

    // Animated BGRA test pattern (for headless fallback in --self-test only).
    static void generateTestPatternBgra(std::vector<uint8_t>& bgra, int w, int h, int frameIndex) {
        bgra.resize(static_cast<size_t>(w) * static_cast<size_t>(h) * 4u);
        int shift = (frameIndex * 11) % std::max(1, w);
        int boxX = (frameIndex * 17) % std::max(1, w - 160);
        int boxY = (frameIndex * 9)  % std::max(1, h - 120);

        for (int y = 0; y < h; ++y) {
            uint8_t* row = bgra.data() + static_cast<size_t>(y) * static_cast<size_t>(w) * 4u;
            bool inBoxY = (y >= boxY && y < boxY + 120);
            uint8_t gBase = static_cast<uint8_t>((y * 255) / std::max(1, h));
            for (int x = 0; x < w; ++x) {
                uint8_t* px = row + static_cast<size_t>(x) * 4u;
                if (inBoxY && x >= boxX && x < boxX + 160) {
                    px[0] = 40;
                    px[1] = 220;
                    px[2] = 245;
                    px[3] = 255;
                } else {
                    int sx = (x + shift) % std::max(1, w);
                    uint8_t r = static_cast<uint8_t>((sx * 255) / std::max(1, w));
                    uint8_t b = static_cast<uint8_t>(255 - r);
                    px[0] = b;
                    px[1] = gBase;
                    px[2] = r;
                    px[3] = 255;
                }
            }
        }
    }

    bool init(const MonitorInfo& monitor, int maxLongEdge) {
        shutdown();
        monitor_ = monitor;
        maxLongEdge_ = maxLongEdge;
        computeScaledSize(monitor_.w, monitor_.h, maxLongEdge_, dstW_, dstH_);
        cachedNv12_.clear();
        hasCachedFrame_ = false;
        nextDxgiRetry_ = std::chrono::steady_clock::now();

        // Try DXGI Desktop Duplication first; if unavailable, GDI BitBlt works immediately.
        if (initDxgi()) {
            lastSource_ = "dxgi";
        } else {
            initGdi();
            lastSource_ = "gdi";
        }
        return true;
    }

    bool reconfigure(const MonitorInfo& monitor, int maxLongEdge) {
        bool sameMon = (monitor.deviceName == monitor_.deviceName &&
                        monitor.x == monitor_.x && monitor.y == monitor_.y &&
                        monitor.w == monitor_.w && monitor.h == monitor_.h);
        if (sameMon) {
            maxLongEdge_ = maxLongEdge;
            int newW = 0, newH = 0;
            computeScaledSize(monitor_.w, monitor_.h, maxLongEdge_, newW, newH);
            if (newW != dstW_ || newH != dstH_) {
                dstW_ = newW;
                dstH_ = newH;
                cachedNv12_.clear();
                hasCachedFrame_ = false;
            }
            return true;
        }
        return init(monitor, maxLongEdge);
    }

    void shutdown() {
        releaseDxgi();
        releaseGdi();
        cachedNv12_.clear();
        hasCachedFrame_ = false;
    }

    // Captures current desktop frame into NV12 buffer (size = dstW * dstH * 3 / 2).
    // waitFirstMs: non-zero wait on very first frame so DXGI delivers initial desktop.
    // outChanged: optional output flag set to true when pixels actually updated, false on static DXGI timeout.
    bool captureNv12(std::vector<uint8_t>& outNv12, UINT waitFirstMs = 30, bool* outChanged = nullptr) {
        size_t nv12Bytes = static_cast<size_t>(dstW_) * static_cast<size_t>(dstH_) * 3u / 2u;
        outNv12.resize(nv12Bytes);
        if (outChanged) *outChanged = true;

        // Periodically try recovering DXGI if we previously fell back to GDI.
        if (!duplication_) {
            auto now = std::chrono::steady_clock::now();
            if (now >= nextDxgiRetry_) {
                if (!initDxgi()) {
                    nextDxgiRetry_ = now + std::chrono::seconds(3);
                }
            }
        }

        if (duplication_) {
            UINT timeout = hasCachedFrame_ ? 0u : waitFirstMs;
            int dxgiRes = captureViaDxgi(outNv12, timeout);
            if (dxgiRes == 1) {
                lastSource_ = "dxgi";
                cachedNv12_ = outNv12;
                hasCachedFrame_ = true;
                if (outChanged) *outChanged = true;
                return true;
            }
            if (dxgiRes == 0) {
                // DXGI_ERROR_WAIT_TIMEOUT: screen unchanged.
                if (hasCachedFrame_ && cachedNv12_.size() == nv12Bytes) {
                    std::memcpy(outNv12.data(), cachedNv12_.data(), nv12Bytes);
                    lastSource_ = "dxgi";
                    if (outChanged) *outChanged = false;
                    return true;
                }
                // First frame timed out on static screen -> grab once via GDI so we never emit black!
                if (captureViaGdi(outNv12)) {
                    lastSource_ = "gdi";
                    cachedNv12_ = outNv12;
                    hasCachedFrame_ = true;
                    if (outChanged) *outChanged = true;
                    return true;
                }
                return false;
            }
            // dxgiRes < 0 -> DXGI_ERROR_ACCESS_LOST or device error: release and fall back to GDI immediately!
            releaseDxgi();
            nextDxgiRetry_ = std::chrono::steady_clock::now() + std::chrono::seconds(2);
        }

        // Seamless GDI BitBlt fallback.
        if (captureViaGdi(outNv12)) {
            bool changed = !hasCachedFrame_ || cachedNv12_.size() != nv12Bytes ||
                           std::memcmp(cachedNv12_.data(), outNv12.data(), nv12Bytes) != 0;
            lastSource_ = "gdi";
            cachedNv12_ = outNv12;
            hasCachedFrame_ = true;
            if (outChanged) *outChanged = changed;
            return true;
        }

        // If GDI temporarily failed (e.g. UAC secure desktop transition) and we have a cached frame, return it.
        if (hasCachedFrame_ && cachedNv12_.size() == nv12Bytes) {
            std::memcpy(outNv12.data(), cachedNv12_.data(), nv12Bytes);
            if (outChanged) *outChanged = false;
            return true;
        }
        return false;
    }

    int targetWidth() const { return dstW_; }
    int targetHeight() const { return dstH_; }
    int srcWidth() const { return monitor_.w; }
    int srcHeight() const { return monitor_.h; }
    std::string lastSource() const { return lastSource_; }
    MonitorInfo currentMonitor() const { return monitor_; }

private:
    MonitorInfo monitor_{};
    int maxLongEdge_ = 1920;
    int dstW_ = 1920;
    int dstH_ = 1080;
    std::string lastSource_ = "dxgi";

    // DXGI / D3D11 state
    Microsoft::WRL::ComPtr<ID3D11Device> d3dDevice_;
    Microsoft::WRL::ComPtr<ID3D11DeviceContext> d3dContext_;
    Microsoft::WRL::ComPtr<IDXGIOutputDuplication> duplication_;
    Microsoft::WRL::ComPtr<ID3D11Texture2D> stagingTex_;
    int stagingW_ = 0;
    int stagingH_ = 0;
    std::chrono::steady_clock::time_point nextDxgiRetry_{};

    // GDI fallback state
    HDC screenDc_ = nullptr;
    HDC memDc_ = nullptr;
    HBITMAP dibBmp_ = nullptr;
    HGDIOBJ oldBmp_ = nullptr;
    uint8_t* dibBits_ = nullptr;
    int gdiW_ = 0;
    int gdiH_ = 0;

    // Last good NV12 frame cache (prevents black frames on static screen)
    std::vector<uint8_t> cachedNv12_;
    bool hasCachedFrame_ = false;

    static void bgraToNv12Sse2Exact(const uint8_t* src, int srcStride, int w, int h,
                                    uint8_t* dstY, uint8_t* dstUV) {
        const __m128i zero  = _mm_setzero_si128();
        // [B, G, R, A, B, G, R, A] -> weights [25, 129, 66, 0, 25, 129, 66, 0]
        const __m128i yCoeff = _mm_setr_epi16(25, 129, 66, 0, 25, 129, 66, 0);
        const __m128i round128 = _mm_set1_epi32(128);
        const __m128i yBias = _mm_set1_epi16(16);

        // Compute Y plane (4 pixels per SSE2 iteration, 2 rows per pass)
        for (int y = 0; y < h; ++y) {
            const uint8_t* sRow = src + static_cast<size_t>(y) * static_cast<size_t>(srcStride);
            uint8_t* yRow = dstY + static_cast<size_t>(y) * static_cast<size_t>(w);
            int x = 0;
            for (; x + 7 < w; x += 8) {
                // 8 pixels = 32 bytes
                __m128i p03 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(sRow + x * 4));
                __m128i p47 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(sRow + (x + 4) * 4));

                __m128i p01 = _mm_unpacklo_epi8(p03, zero); // B0,G0,R0,A0, B1,G1,R1,A1
                __m128i p23 = _mm_unpackhi_epi8(p03, zero);
                __m128i p45 = _mm_unpacklo_epi8(p47, zero);
                __m128i p67 = _mm_unpackhi_epi8(p47, zero);

                __m128i m01 = _mm_madd_epi16(p01, yCoeff); // [25B0+129G0, 66R0, 25B1+129G1, 66R1]
                __m128i m23 = _mm_madd_epi16(p23, yCoeff);
                __m128i m45 = _mm_madd_epi16(p45, yCoeff);
                __m128i m67 = _mm_madd_epi16(p67, yCoeff);

                // Pairwise horizontal add into 4 int32s for pixels 0..3:
                __m128i ev03 = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(m01), _mm_castsi128_ps(m23), _MM_SHUFFLE(2, 0, 2, 0)));
                __m128i od03 = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(m01), _mm_castsi128_ps(m23), _MM_SHUFFLE(3, 1, 3, 1)));
                __m128i sum03 = _mm_srai_epi32(_mm_add_epi32(_mm_add_epi32(ev03, od03), round128), 8);

                // Pairwise horizontal add for pixels 4..7:
                __m128i ev47 = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(m45), _mm_castsi128_ps(m67), _MM_SHUFFLE(2, 0, 2, 0)));
                __m128i od47 = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(m45), _mm_castsi128_ps(m67), _MM_SHUFFLE(3, 1, 3, 1)));
                __m128i sum47 = _mm_srai_epi32(_mm_add_epi32(_mm_add_epi32(ev47, od47), round128), 8);

                __m128i y8_16 = _mm_add_epi16(_mm_packs_epi32(sum03, sum47), yBias);
                __m128i y8_u8 = _mm_packus_epi16(y8_16, zero);
                _mm_storel_epi64(reinterpret_cast<__m128i*>(yRow + x), y8_u8);
            }
            for (; x < w; ++x) {
                const uint8_t* p = sRow + x * 4;
                yRow[x] = static_cast<uint8_t>(((66 * p[2] + 129 * p[1] + 25 * p[0] + 128) >> 8) + 16);
            }
        }

        // Compute UV plane (2x2 box average with SSE2 _mm_avg_epu8)
        const __m128i uCoeff = _mm_setr_epi16(112, -74, -38, 0, 112, -74, -38, 0);
        const __m128i vCoeff = _mm_setr_epi16(-18, -94, 112, 0, -18, -94, 112, 0);
        const __m128i uvBias = _mm_set1_epi16(128);

        for (int y = 0; y < h; y += 2) {
            const uint8_t* sRow0 = src + static_cast<size_t>(y) * static_cast<size_t>(srcStride);
            const uint8_t* sRow1 = src + static_cast<size_t>(y + 1) * static_cast<size_t>(srcStride);
            uint8_t* uvRow = dstUV + static_cast<size_t>(y / 2) * static_cast<size_t>(w);
            int x = 0;
            for (; x + 7 < w; x += 8) {
                // Vertical average of 8 pixels from row0 and row1
                __m128i a03 = _mm_avg_epu8(
                    _mm_loadu_si128(reinterpret_cast<const __m128i*>(sRow0 + x * 4)),
                    _mm_loadu_si128(reinterpret_cast<const __m128i*>(sRow1 + x * 4)));
                __m128i a47 = _mm_avg_epu8(
                    _mm_loadu_si128(reinterpret_cast<const __m128i*>(sRow0 + (x + 4) * 4)),
                    _mm_loadu_si128(reinterpret_cast<const __m128i*>(sRow1 + (x + 4) * 4)));

                // Horizontal average of adjacent pixel pairs -> 4 averaged BGRA pixels
                __m128i evenPx = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(a03), _mm_castsi128_ps(a47), _MM_SHUFFLE(2, 0, 2, 0)));
                __m128i oddPx  = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(a03), _mm_castsi128_ps(a47), _MM_SHUFFLE(3, 1, 3, 1)));
                __m128i avg4   = _mm_avg_epu8(evenPx, oddPx); // 4 averaged BGRA pixels (for 4 UV pairs)

                __m128i q01 = _mm_unpacklo_epi8(avg4, zero);
                __m128i q23 = _mm_unpackhi_epi8(avg4, zero);

                // U for 4 chroma samples
                __m128i u01 = _mm_madd_epi16(q01, uCoeff);
                __m128i u23 = _mm_madd_epi16(q23, uCoeff);
                __m128i uEv = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(u01), _mm_castsi128_ps(u23), _MM_SHUFFLE(2, 0, 2, 0)));
                __m128i uOd = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(u01), _mm_castsi128_ps(u23), _MM_SHUFFLE(3, 1, 3, 1)));
                __m128i uSum = _mm_srai_epi32(_mm_add_epi32(_mm_add_epi32(uEv, uOd), round128), 8);

                // V for 4 chroma samples
                __m128i v01 = _mm_madd_epi16(q01, vCoeff);
                __m128i v23 = _mm_madd_epi16(q23, vCoeff);
                __m128i vEv = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(v01), _mm_castsi128_ps(v23), _MM_SHUFFLE(2, 0, 2, 0)));
                __m128i vOd = _mm_castps_si128(_mm_shuffle_ps(_mm_castsi128_ps(v01), _mm_castsi128_ps(v23), _MM_SHUFFLE(3, 1, 3, 1)));
                __m128i vSum = _mm_srai_epi32(_mm_add_epi32(_mm_add_epi32(vEv, vOd), round128), 8);

                // Pack U and V, add 128, interleave [U0, V0, U1, V1, U2, V2, U3, V3]
                __m128i u16 = _mm_add_epi16(_mm_packs_epi32(uSum, zero), uvBias);
                __m128i v16 = _mm_add_epi16(_mm_packs_epi32(vSum, zero), uvBias);
                __m128i u8  = _mm_packus_epi16(u16, zero); // U0,U1,U2,U3,...
                __m128i v8  = _mm_packus_epi16(v16, zero); // V0,V1,V2,V3,...
                __m128i uv8 = _mm_unpacklo_epi8(u8, v8);   // U0,V0,U1,V1,U2,V2,U3,V3
                _mm_storel_epi64(reinterpret_cast<__m128i*>(uvRow + x), uv8);
            }
            for (; x < w; x += 2) {
                const uint8_t* p00 = sRow0 + x * 4;
                const uint8_t* p01 = sRow0 + (x + 1) * 4;
                const uint8_t* p10 = sRow1 + x * 4;
                const uint8_t* p11 = sRow1 + (x + 1) * 4;
                int b = (static_cast<int>(p00[0]) + p01[0] + p10[0] + p11[0] + 2) >> 2;
                int g = (static_cast<int>(p00[1]) + p01[1] + p10[1] + p11[1] + 2) >> 2;
                int r = (static_cast<int>(p00[2]) + p01[2] + p10[2] + p11[2] + 2) >> 2;
                uvRow[x]     = static_cast<uint8_t>(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                uvRow[x + 1] = static_cast<uint8_t>(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
            }
        }
    }

    bool initDxgi() {
        releaseDxgi();

        Microsoft::WRL::ComPtr<IDXGIFactory1> factory;
        HRESULT hr = CreateDXGIFactory1(IID_PPV_ARGS(&factory));
        if (FAILED(hr) || !factory) return false;

        std::wstring targetDev = utf8ToWide(monitor_.deviceName);
        Microsoft::WRL::ComPtr<IDXGIAdapter1> matchedAdapter;
        Microsoft::WRL::ComPtr<IDXGIOutput> matchedOutput;

        for (UINT ai = 0; ; ++ai) {
            Microsoft::WRL::ComPtr<IDXGIAdapter1> adapter;
            if (factory->EnumAdapters1(ai, &adapter) == DXGI_ERROR_NOT_FOUND) break;

            for (UINT oi = 0; ; ++oi) {
                Microsoft::WRL::ComPtr<IDXGIOutput> output;
                if (adapter->EnumOutputs(oi, &output) == DXGI_ERROR_NOT_FOUND) break;

                DXGI_OUTPUT_DESC desc{};
                if (SUCCEEDED(output->GetDesc(&desc)) && desc.AttachedToDesktop) {
                    bool nameMatch = (!targetDev.empty() && _wcsicmp(desc.DeviceName, targetDev.c_str()) == 0);
                    bool rectMatch = (desc.DesktopCoordinates.left == monitor_.x &&
                                      desc.DesktopCoordinates.top == monitor_.y &&
                                      (desc.DesktopCoordinates.right - desc.DesktopCoordinates.left) == monitor_.w &&
                                      (desc.DesktopCoordinates.bottom - desc.DesktopCoordinates.top) == monitor_.h);
                    if (nameMatch || rectMatch) {
                        matchedAdapter = adapter;
                        matchedOutput = output;
                        break;
                    }
                    if (!matchedOutput && monitor_.index == 0) {
                        matchedAdapter = adapter;
                        matchedOutput = output;
                    }
                }
            }
            if (matchedOutput && !targetDev.empty()) {
                DXGI_OUTPUT_DESC desc{};
                if (SUCCEEDED(matchedOutput->GetDesc(&desc)) &&
                    _wcsicmp(desc.DeviceName, targetDev.c_str()) == 0) {
                    break;
                }
            }
        }

        if (!matchedAdapter || !matchedOutput) return false;

        D3D_FEATURE_LEVEL featureLevels[] = {
            D3D_FEATURE_LEVEL_11_1,
            D3D_FEATURE_LEVEL_11_0,
            D3D_FEATURE_LEVEL_10_1,
            D3D_FEATURE_LEVEL_10_0
        };
        D3D_FEATURE_LEVEL createdLevel{};
        hr = D3D11CreateDevice(
            matchedAdapter.Get(),
            D3D_DRIVER_TYPE_UNKNOWN,
            nullptr,
            D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            featureLevels,
            ARRAYSIZE(featureLevels),
            D3D11_SDK_VERSION,
            &d3dDevice_,
            &createdLevel,
            &d3dContext_);
        if (FAILED(hr) || !d3dDevice_ || !d3dContext_) {
            releaseDxgi();
            return false;
        }

        Microsoft::WRL::ComPtr<IDXGIOutput1> output1;
        hr = matchedOutput.As(&output1);
        if (FAILED(hr) || !output1) {
            releaseDxgi();
            return false;
        }

        hr = output1->DuplicateOutput(d3dDevice_.Get(), &duplication_);
        if (FAILED(hr) || !duplication_) {
            releaseDxgi();
            return false;
        }
        return true;
    }

    void releaseDxgi() {
        stagingTex_.Reset();
        duplication_.Reset();
        d3dContext_.Reset();
        d3dDevice_.Reset();
        stagingW_ = 0;
        stagingH_ = 0;
    }

    // Returns: 1 = captured new frame, 0 = timeout (unchanged), -1 = error / access lost
    int captureViaDxgi(std::vector<uint8_t>& outNv12, UINT timeoutMs) {
        if (!duplication_ || !d3dContext_ || !d3dDevice_) return -1;

        DXGI_OUTDUPL_FRAME_INFO frameInfo{};
        Microsoft::WRL::ComPtr<IDXGIResource> desktopRes;
        HRESULT hr = duplication_->AcquireNextFrame(timeoutMs, &frameInfo, &desktopRes);
        if (hr == DXGI_ERROR_WAIT_TIMEOUT) {
            return 0;
        }
        if (FAILED(hr)) {
            return -1;
        }

        struct FrameGuard {
            IDXGIOutputDuplication* dup;
            ~FrameGuard() { if (dup) dup->ReleaseFrame(); }
        } guard{ duplication_.Get() };

        // Pointer-only update when we already have a cached frame -> treat as unchanged
        if (frameInfo.LastPresentTime.QuadPart == 0 && hasCachedFrame_) {
            return 0;
        }

        Microsoft::WRL::ComPtr<ID3D11Texture2D> gpuTex;
        hr = desktopRes.As(&gpuTex);
        if (FAILED(hr) || !gpuTex) return -1;

        D3D11_TEXTURE2D_DESC desc{};
        gpuTex->GetDesc(&desc);

        if (!stagingTex_ || stagingW_ != static_cast<int>(desc.Width) ||
            stagingH_ != static_cast<int>(desc.Height)) {
            stagingTex_.Reset();
            D3D11_TEXTURE2D_DESC sdesc = desc;
            sdesc.Usage = D3D11_USAGE_STAGING;
            sdesc.BindFlags = 0;
            sdesc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
            sdesc.MiscFlags = 0;
            sdesc.MipLevels = 1;
            sdesc.ArraySize = 1;
            sdesc.SampleDesc.Count = 1;
            sdesc.SampleDesc.Quality = 0;
            hr = d3dDevice_->CreateTexture2D(&sdesc, nullptr, &stagingTex_);
            if (FAILED(hr) || !stagingTex_) return -1;
            stagingW_ = static_cast<int>(desc.Width);
            stagingH_ = static_cast<int>(desc.Height);
        }

        d3dContext_->CopyResource(stagingTex_.Get(), gpuTex.Get());

        D3D11_MAPPED_SUBRESOURCE mapped{};
        hr = d3dContext_->Map(stagingTex_.Get(), 0, D3D11_MAP_READ, 0, &mapped);
        if (FAILED(hr) || !mapped.pData) return -1;

        bgraToNv12(static_cast<const uint8_t*>(mapped.pData),
                   static_cast<int>(mapped.RowPitch),
                   stagingW_, stagingH_,
                   outNv12.data(), dstW_, dstH_);

        d3dContext_->Unmap(stagingTex_.Get(), 0);
        return 1;
    }

    bool initGdi() {
        if (memDc_ && dibBmp_ && dibBits_ && gdiW_ == monitor_.w && gdiH_ == monitor_.h) {
            return true;
        }
        releaseGdi();
        screenDc_ = GetDC(nullptr);
        if (!screenDc_) return false;
        memDc_ = CreateCompatibleDC(screenDc_);
        if (!memDc_) { releaseGdi(); return false; }

        BITMAPINFO bmi{};
        bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
        bmi.bmiHeader.biWidth = monitor_.w;
        bmi.bmiHeader.biHeight = -monitor_.h; // top-down DIB
        bmi.bmiHeader.biPlanes = 1;
        bmi.bmiHeader.biBitCount = 32;
        bmi.bmiHeader.biCompression = BI_RGB;

        void* bits = nullptr;
        dibBmp_ = CreateDIBSection(memDc_, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
        if (!dibBmp_ || !bits) { releaseGdi(); return false; }
        oldBmp_ = SelectObject(memDc_, dibBmp_);
        dibBits_ = static_cast<uint8_t*>(bits);
        gdiW_ = monitor_.w;
        gdiH_ = monitor_.h;
        return true;
    }

    void releaseGdi() {
        if (memDc_ && oldBmp_) {
            SelectObject(memDc_, oldBmp_);
            oldBmp_ = nullptr;
        }
        if (dibBmp_) { DeleteObject(dibBmp_); dibBmp_ = nullptr; }
        if (memDc_)  { DeleteDC(memDc_); memDc_ = nullptr; }
        if (screenDc_) { ReleaseDC(nullptr, screenDc_); screenDc_ = nullptr; }
        dibBits_ = nullptr;
        gdiW_ = 0;
        gdiH_ = 0;
    }

    bool captureViaGdi(std::vector<uint8_t>& outNv12) {
        if (!initGdi()) return false;
        BOOL ok = BitBlt(memDc_, 0, 0, gdiW_, gdiH_,
                         screenDc_, monitor_.x, monitor_.y, SRCCOPY | CAPTUREBLT);
        if (!ok) {
            ok = BitBlt(memDc_, 0, 0, gdiW_, gdiH_,
                        screenDc_, monitor_.x, monitor_.y, SRCCOPY);
        }
        if (!ok) return false;

        // Draw cursor onto GDI bitmap so remote user sees pointer during fallback
        CURSORINFO ci{};
        ci.cbSize = sizeof(ci);
        if (GetCursorInfo(&ci) && (ci.flags & CURSOR_SHOWING) && ci.hCursor) {
            ICONINFO ii{};
            int cx = ci.ptScreenPos.x - monitor_.x;
            int cy = ci.ptScreenPos.y - monitor_.y;
            if (GetIconInfo(ci.hCursor, &ii)) {
                cx -= static_cast<int>(ii.xHotspot);
                cy -= static_cast<int>(ii.yHotspot);
                if (ii.hbmColor) DeleteObject(ii.hbmColor);
                if (ii.hbmMask)  DeleteObject(ii.hbmMask);
            }
            if (cx >= -64 && cx < gdiW_ && cy >= -64 && cy < gdiH_) {
                DrawIconEx(memDc_, cx, cy, ci.hCursor, 0, 0, 0, nullptr, DI_NORMAL);
            }
        }

        bgraToNv12(dibBits_, gdiW_ * 4, gdiW_, gdiH_, outNv12.data(), dstW_, dstH_);
        return true;
    }
};

} // namespace pds1
