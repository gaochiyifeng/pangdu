// Copyright (c) 2026 Pangdu. Licensed under the Apache License, Version 2.0.
// PangduStream v1 — Native Windows 60FPS Capture, Hardware H.264, WASAPI Audio & SendInput Engine
// CLI Modes:
//   --list-monitors   : Print JSON array of active monitors and exit 0
//   --self-test       : Run 60-frame real benchmark + forced IDR + preset switch + IMA-ADPCM SNR test
//   --view-self-test  : Encode & hardware-decode 20 Annex-B H.264 frames via Media Foundation DecoderMF
//   --pipe            : Production binary PDS1 stdin/stdout IPC host capture engine
//   --view-pipe       : Native Windows 60FPS graphical remote desktop viewer (reads PDS1 from stdin)
// 100% clean-room original C++17 / Win32. Zero third-party DLLs.

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <mfapi.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <iomanip>
#include <iostream>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "pds1_proto.hpp"
#include "capture_dxgi.hpp"
#include "encoder_mf.hpp"
#include "audio_wasapi.hpp"
#include "input_win32.hpp"
#include "viewer_win32.hpp"

namespace {

struct ScopedComMf {
    bool comOk = false;
    bool mfOk = false;

    ScopedComMf() {
        HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        comOk = SUCCEEDED(hr);
        hr = MFStartup(MF_VERSION, MFSTARTUP_FULL);
        mfOk = SUCCEEDED(hr);
    }

    ~ScopedComMf() {
        if (mfOk) MFShutdown();
        if (comOk) CoUninitialize();
    }
};

class HighResPacer {
public:
    HighResPacer() {
        timer_ = CreateWaitableTimerExW(
            nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
    }
    ~HighResPacer() {
        if (timer_) CloseHandle(timer_);
    }

    void sleepUntil(std::chrono::steady_clock::time_point target) {
        auto now = std::chrono::steady_clock::now();
        if (target <= now) return;
        auto diffUs = std::chrono::duration_cast<std::chrono::microseconds>(target - now).count();
        if (timer_ && diffUs > 500) {
            // Negative relative time in 100-ns intervals; wake 300us early and spin-finish for crisp 60fps
            LARGE_INTEGER due{};
            due.QuadPart = -static_cast<LONGLONG>((diffUs - 300) * 10);
            if (SetWaitableTimer(timer_, &due, 0, nullptr, nullptr, FALSE)) {
                WaitForSingleObject(timer_, INFINITE);
            }
        } else if (diffUs > 2000) {
            std::this_thread::sleep_for(std::chrono::microseconds(diffUs - 1000));
        }
        while (std::chrono::steady_clock::now() < target) {
            YieldProcessor();
        }
    }

private:
    HANDLE timer_ = nullptr;
};

int runListMonitors() {
    auto mons = pds1::CaptureEngine::listMonitors();
    std::cout << pds1::monitorsToJson(mons) << "\n";
    return 0;
}

int runSelfTest() {
    ScopedComMf sys;
    if (!sys.mfOk) {
        std::cout << "{\"ok\":false,\"error\":\"MFStartup failed\"}\n";
        return 1;
    }

    auto mons = pds1::CaptureEngine::listMonitors();
    pds1::MonitorInfo mon = mons[0];
    pds1::QualityPreset balanced = pds1::getQualityPreset("balanced");

    pds1::CaptureEngine cap;
    cap.init(mon, balanced.maxLongEdge);

    int width = cap.targetWidth();
    int height = cap.targetHeight();

    // Test real desktop capture first; fall back to synthetic moving test pattern if headless
    std::vector<uint8_t> nv12;
    std::vector<uint8_t> synthBgra;
    bool useSynthetic = !cap.captureNv12(nv12, 40);
    std::string captureSource = useSynthetic ? "synthetic" : cap.lastSource();

    if (useSynthetic) {
        pds1::CaptureEngine::computeScaledSize(1920, 1080, balanced.maxLongEdge, width, height);
        nv12.resize(static_cast<size_t>(width) * static_cast<size_t>(height) * 3u / 2u);
        pds1::CaptureEngine::generateTestPatternBgra(synthBgra, width, height, 0);
        pds1::CaptureEngine::bgraToNv12(synthBgra.data(), width * 4, width, height, nv12.data(), width, height);
    }

    pds1::EncoderMF enc;
    if (!enc.init(width, height, balanced.fps, balanced.bitrateBps, true)) {
        std::cout << "{\"ok\":false,\"error\":\"EncoderMF init failed\"}\n";
        return 1;
    }

    constexpr int kBenchFrames = 60;
    int encodedFrames = 0;
    int keyframes = 0;
    bool seenSps = false;
    bool seenPps = false;
    bool seenIdr = false;
    bool forcedIdrOk = false;
    bool all4ByteStartCodes = true;
    uint64_t totalBytes = 0;
    double totalCaptureMs = 0.0;
    double totalEncodeMs = 0.0;

    auto benchStart = std::chrono::steady_clock::now();

    for (int i = 0; i < kBenchFrames; ++i) {
        if (i == 30) {
            enc.requestIdr();
        }

        auto tCap0 = std::chrono::steady_clock::now();
        if (useSynthetic) {
            pds1::CaptureEngine::generateTestPatternBgra(synthBgra, width, height, i);
            pds1::CaptureEngine::bgraToNv12(synthBgra.data(), width * 4, width, height, nv12.data(), width, height);
        } else {
            if (!cap.captureNv12(nv12, 0)) {
                // Keep previous nv12 if transiently unavailable
            } else {
                captureSource = cap.lastSource();
            }
        }
        auto tCap1 = std::chrono::steady_clock::now();
        totalCaptureMs += std::chrono::duration<double, std::milli>(tCap1 - tCap0).count();

        pds1::EncodedPacket pkt;
        auto tEnc0 = std::chrono::steady_clock::now();
        bool encOk = enc.encodeNv12(nv12.data(), nv12.size(), pkt);
        auto tEnc1 = std::chrono::steady_clock::now();
        totalEncodeMs += std::chrono::duration<double, std::milli>(tEnc1 - tEnc0).count();

        if (!encOk) {
            std::cout << "{\"ok\":false,\"error\":\"encodeNv12 failed at frame " << i << "\"}\n";
            return 1;
        }

        if (!pkt.data.empty()) {
            ++encodedFrames;
            totalBytes += pkt.data.size();
            pds1::NalStats st = pds1::inspectAnnexB(pkt.data.data(), pkt.data.size());
            if (st.hasSps) seenSps = true;
            if (st.hasPps) seenPps = true;
            if (st.hasIdr) seenIdr = true;
            if (!st.allStartCodes4Byte) all4ByteStartCodes = false;
            if (pkt.isKeyframe && st.hasIdr) {
                ++keyframes;
                if (i >= 30 && i <= 32 && st.hasSps && st.hasPps && st.hasIdr) {
                    forcedIdrOk = true;
                }
            }
        }
    }

    // If an async hardware MFT had a 1-frame pipeline delay, push 2 extra frames to reach >= 60 output frames
    for (int extra = 0; encodedFrames < kBenchFrames && extra < 5; ++extra) {
        pds1::EncodedPacket pkt;
        auto tEnc0 = std::chrono::steady_clock::now();
        if (enc.encodeNv12(nv12.data(), nv12.size(), pkt)) {
            auto tEnc1 = std::chrono::steady_clock::now();
            totalEncodeMs += std::chrono::duration<double, std::milli>(tEnc1 - tEnc0).count();
            if (!pkt.data.empty()) {
                ++encodedFrames;
                totalBytes += pkt.data.size();
                pds1::NalStats st = pds1::inspectAnnexB(pkt.data.data(), pkt.data.size());
                if (st.hasSps) seenSps = true;
                if (st.hasPps) seenPps = true;
                if (st.hasIdr) seenIdr = true;
                if (pkt.isKeyframe && st.hasIdr) ++keyframes;
            }
        }
    }

    auto benchEnd = std::chrono::steady_clock::now();
    double benchSec = std::chrono::duration<double>(benchEnd - benchStart).count();
    double effectiveFps = (benchSec > 1e-6) ? (static_cast<double>(encodedFrames) / benchSec) : 0.0;
    double avgEncodeMs = (encodedFrames > 0) ? (totalEncodeMs / static_cast<double>(encodedFrames)) : 0.0;
    double avgCaptureMs = (kBenchFrames > 0) ? (totalCaptureMs / static_cast<double>(kBenchFrames)) : 0.0;
    double avgBytesPerFrame = (encodedFrames > 0)
        ? (static_cast<double>(totalBytes) / static_cast<double>(encodedFrames)) : 0.0;

    // Test live preset switch (balanced -> ultra_smooth 620kbps/20F/1280)
    bool presetSwitchOk = false;
    {
        pds1::QualityPreset ultra = pds1::getQualityPreset("ultra_smooth");
        int swW = 0, swH = 0;
        pds1::CaptureEngine::computeScaledSize(mon.w, mon.h, ultra.maxLongEdge, swW, swH);
        if (cap.reconfigure(mon, ultra.maxLongEdge) &&
            enc.reconfigure(swW, swH, ultra.fps, ultra.bitrateBps)) {
            std::vector<uint8_t> nv12Sw;
            if (useSynthetic || !cap.captureNv12(nv12Sw, 0)) {
                nv12Sw.resize(static_cast<size_t>(swW) * static_cast<size_t>(swH) * 3u / 2u);
                pds1::CaptureEngine::generateTestPatternBgra(synthBgra, swW, swH, 99);
                pds1::CaptureEngine::bgraToNv12(synthBgra.data(), swW * 4, swW, swH, nv12Sw.data(), swW, swH);
            }
            for (int f = 0; f < 5; ++f) {
                pds1::EncodedPacket pkt;
                if (enc.encodeNv12(nv12Sw.data(), nv12Sw.size(), pkt) && !pkt.data.empty()) {
                    pds1::NalStats st = pds1::inspectAnnexB(pkt.data.data(), pkt.data.size());
                    if (st.hasSps && st.hasPps && st.hasIdr) {
                        presetSwitchOk = true;
                        break;
                    }
                }
            }
        }
    }

    // Test IMA-ADPCM encode/decode round-trip SNR
    double adpcmSnrDb = pds1::ImaAdpcmCodec::selfTestSnrDb();

    bool ok = (encodedFrames >= 60) &&
              seenSps && seenPps && seenIdr &&
              all4ByteStartCodes &&
              (keyframes >= 2) &&
              forcedIdrOk &&
              presetSwitchOk &&
              (adpcmSnrDb >= 25.0);

    std::ostringstream oss;
    oss << std::fixed << std::setprecision(2);
    oss << "{"
        << "\"ok\":" << (ok ? "true" : "false")
        << ",\"encoder\":\"" << pds1::jsonEscape(enc.encoderTag()) << "\""
        << ",\"encoderName\":\"" << pds1::jsonEscape(enc.encoderName()) << "\""
        << ",\"captureSource\":\"" << pds1::jsonEscape(captureSource) << "\""
        << ",\"width\":" << width
        << ",\"height\":" << height
        << ",\"frames\":" << encodedFrames
        << ",\"keyframes\":" << keyframes
        << ",\"hasSps\":" << (seenSps ? "true" : "false")
        << ",\"hasPps\":" << (seenPps ? "true" : "false")
        << ",\"hasIdr\":" << (seenIdr ? "true" : "false")
        << ",\"forcedIdrOk\":" << (forcedIdrOk ? "true" : "false")
        << ",\"presetSwitchOk\":" << (presetSwitchOk ? "true" : "false")
        << ",\"adpcmSnrDb\":" << adpcmSnrDb
        << ",\"avgCaptureMs\":" << avgCaptureMs
        << ",\"avgEncodeMs\":" << avgEncodeMs
        << ",\"effectiveFps\":" << effectiveFps
        << ",\"avgBytesPerFrame\":" << static_cast<uint64_t>(std::llround(avgBytesPerFrame))
        << "}\n";
    std::cout << oss.str();
    return ok ? 0 : 1;
}

int runPipeMode(int initialMonitorIdx, const std::string& initialPresetId, bool disableAudio) {
    pds1::initBinaryStdio();
    ScopedComMf sys;
    if (!sys.mfOk) {
        std::fprintf(stderr, "[pangdu-stream-cap] MFStartup failed\n");
        return 1;
    }

    pds1::PipeWriter writer;
    pds1::PipeReader reader;
    pds1::InputWin32 input;

    auto monitors = pds1::CaptureEngine::listMonitors();
    int activeMonIdx = std::clamp(initialMonitorIdx, 0, static_cast<int>(monitors.size()) - 1);
    pds1::MonitorInfo activeMon = monitors[static_cast<size_t>(activeMonIdx)];
    input.setActiveMonitor(activeMon);

    pds1::QualityPreset activePreset = pds1::getQualityPreset(initialPresetId);

    pds1::CaptureEngine cap;
    cap.init(activeMon, activePreset.maxLongEdge);

    pds1::EncoderMF enc;
    if (!enc.init(cap.targetWidth(), cap.targetHeight(), activePreset.fps, activePreset.bitrateBps, true)) {
        writer.writeJsonFrame(pds1::FrameType::CONTROL_EVENT, 0, pds1::nowUs(),
                              pds1::buildErrorEventJson("encoder_init_failed", "Failed to initialize H.264 encoder"));
        return 1;
    }

    // Emit initial CONTROL_EVENT: monitors & video_meta
    writer.writeJsonFrame(pds1::FrameType::CONTROL_EVENT, 0, pds1::nowUs(),
                          pds1::buildMonitorsEventJson(monitors));
    writer.writeJsonFrame(pds1::FrameType::CONTROL_EVENT, 0, pds1::nowUs(),
                          pds1::buildVideoMetaEventJson(enc.width(), enc.height(),
                                                        activeMonIdx, enc.encoderTag(), activePreset.id));

    std::atomic<bool> running{ true };
    std::atomic<uint32_t> measuredFpsX10{ activePreset.fps * 10u };
    std::atomic<uint32_t> currentBitrateKbps{ activePreset.bitrateBps / 1000u };

    // Pending reconfiguration state (written by stdin thread, applied by video thread)
    std::mutex cfgMu;
    bool pendingReconfig = false;
    std::string pendingPresetId = activePreset.id;
    int pendingMonIdx = activeMonIdx;
    uint32_t pendingLiveBitrateBps = 0;
    std::atomic<bool> forceNextFrame{ true };

    // Start WASAPI Loopback audio capture thread
    pds1::AudioWasapiLoopback audio;
    if (!disableAudio) {
        audio.start([&writer, &running](const uint8_t* payload, size_t len, uint64_t tsUs) {
            if (!running.load(std::memory_order_relaxed)) return;
            if (!writer.writeFrame(pds1::FrameType::AUDIO_ADPCM, 0, tsUs, payload, len)) {
                running.store(false, std::memory_order_release);
            }
        });
    }

    // Start binary stdin reader thread for INPUT_EVENT (0x20), CONTROL_CMD (0x21), PING (0x30)
    std::thread stdinThread([&]() {
        pds1::Frame frame;
        while (running.load(std::memory_order_acquire) && reader.readFrame(frame)) {
            if (frame.type == pds1::FrameType::INPUT_EVENT) {
                std::string jsonStr(reinterpret_cast<const char*>(frame.payload.data()),
                                    frame.payload.size());
                pds1::JsonValue ev;
                if (pds1::parseJson(jsonStr, ev)) {
                    input.handleInputEvent(ev);
                }
            } else if (frame.type == pds1::FrameType::CONTROL_CMD) {
                std::string jsonStr(reinterpret_cast<const char*>(frame.payload.data()),
                                    frame.payload.size());
                pds1::JsonValue cmdObj;
                if (!pds1::parseJson(jsonStr, cmdObj) || !cmdObj.isObject()) continue;
                std::string cmd = cmdObj.getString("cmd");

                if (cmd == "set_quality") {
                    std::string preset = cmdObj.getString("preset", "balanced");
                    std::lock_guard<std::mutex> lock(cfgMu);
                    pendingPresetId = preset;
                    pendingReconfig = true;
                    forceNextFrame.store(true, std::memory_order_release);
                } else if (cmd == "set_bitrate") {
                    int kbps = static_cast<int>(cmdObj.getInt("bitrateKbps", 0));
                    if (kbps >= 150 && kbps <= 25000) {
                        std::lock_guard<std::mutex> lock(cfgMu);
                        pendingLiveBitrateBps = static_cast<uint32_t>(kbps) * 1000u;
                    }
                } else if (cmd == "request_idr") {
                    enc.requestIdr();
                    forceNextFrame.store(true, std::memory_order_release);
                } else if (cmd == "list_monitors") {
                    auto curMons = pds1::CaptureEngine::listMonitors();
                    writer.writeJsonFrame(pds1::FrameType::CONTROL_EVENT, 0, pds1::nowUs(),
                                          pds1::buildMonitorsEventJson(curMons));
                } else if (cmd == "select_monitor") {
                    int idx = static_cast<int>(cmdObj.getInt("index", 0));
                    std::lock_guard<std::mutex> lock(cfgMu);
                    pendingMonIdx = idx;
                    pendingReconfig = true;
                } else if (cmd == "audio_mute") {
                    audio.setMuted(cmdObj.getBool("muted", false));
                } else if (cmd == "clipboard_get") {
                    std::string clip = pds1::InputWin32::getClipboardUtf8();
                    writer.writeJsonFrame(pds1::FrameType::CONTROL_EVENT, 0, pds1::nowUs(),
                                          pds1::buildClipboardEventJson(clip));
                } else if (cmd == "clipboard_set") {
                    pds1::InputWin32::setClipboardUtf8(cmdObj.getString("text", ""));
                }
            } else if (frame.type == pds1::FrameType::PING && frame.payload.size() >= 8) {
                uint8_t pong[16];
                std::memcpy(pong, frame.payload.data(), 8);
                pds1::writeBe32(pong + 8, measuredFpsX10.load(std::memory_order_relaxed));
                pds1::writeBe32(pong + 12, currentBitrateKbps.load(std::memory_order_relaxed));
                writer.writeFrame(pds1::FrameType::PONG, 0, pds1::nowUs(), pong, sizeof(pong));
            }
        }
        // Stdin closed (parent exited) -> shut down cleanly
        running.store(false, std::memory_order_release);
    });

    // Main video capture + encode loop with high-resolution frame pacer
    HighResPacer pacer;
    std::vector<uint8_t> nv12;
    auto nextFrameTick = std::chrono::steady_clock::now();
    auto fpsWindowStart = nextFrameTick;
    auto lastEncodedAt = nextFrameTick;
    int fpsWindowFrames = 0;
    int unchangedStreak = 0;

    while (running.load(std::memory_order_acquire)) {
        // Apply any pending quality preset, monitor switch, or live bitrate adjustment cleanly
        bool doReconfig = false;
        std::string newPresetId;
        int newMonIdx = activeMonIdx;
        uint32_t liveBitrate = 0;
        {
            std::lock_guard<std::mutex> lock(cfgMu);
            if (pendingReconfig) {
                doReconfig = true;
                newPresetId = pendingPresetId;
                newMonIdx = pendingMonIdx;
                pendingReconfig = false;
                pendingLiveBitrateBps = 0;
            } else if (pendingLiveBitrateBps > 0) {
                liveBitrate = pendingLiveBitrateBps;
                pendingLiveBitrateBps = 0;
            }
        }

        if (doReconfig) {
            monitors = pds1::CaptureEngine::listMonitors();
            activeMonIdx = std::clamp(newMonIdx, 0, static_cast<int>(monitors.size()) - 1);
            activeMon = monitors[static_cast<size_t>(activeMonIdx)];
            activePreset = pds1::getQualityPreset(newPresetId);
            input.setActiveMonitor(activeMon);

            cap.reconfigure(activeMon, activePreset.maxLongEdge);
            if (!enc.reconfigure(cap.targetWidth(), cap.targetHeight(),
                                 activePreset.fps, activePreset.bitrateBps)) {
                writer.writeJsonFrame(pds1::FrameType::CONTROL_EVENT, 0, pds1::nowUs(),
                                      pds1::buildErrorEventJson("reconfig_failed", "Failed to reconfigure encoder"));
            } else {
                currentBitrateKbps.store(activePreset.bitrateBps / 1000u, std::memory_order_relaxed);
                writer.writeJsonFrame(pds1::FrameType::CONTROL_EVENT, 0, pds1::nowUs(),
                                      pds1::buildVideoMetaEventJson(enc.width(), enc.height(),
                                                                    activeMonIdx, enc.encoderTag(), activePreset.id));
            }
            unchangedStreak = 0;
            forceNextFrame.store(true, std::memory_order_release);
            nextFrameTick = std::chrono::steady_clock::now();
        } else if (liveBitrate > 0) {
            if (enc.setBitrateLive(liveBitrate)) {
                currentBitrateKbps.store(liveBitrate / 1000u, std::memory_order_relaxed);
            }
        }

        bool frameChanged = true;
        if (cap.captureNv12(nv12, 16, &frameChanged)) {
            bool forced = forceNextFrame.exchange(false, std::memory_order_acq_rel);
            bool isWanPreset = (activePreset.id == "ultra_smooth" || activePreset.id == "eco");
            auto nowEnc = std::chrono::steady_clock::now();
            auto sinceLastMs = std::chrono::duration_cast<std::chrono::milliseconds>(nowEnc - lastEncodedAt).count();

            bool shouldEncode = true;
            if (frameChanged || forced) {
                unchangedStreak = 0;
            } else {
                ++unchangedStreak;
                // On WAN presets, skip duplicate static desktop frames after 2 settle frames
                // (keep 1 lightweight keepalive frame every 800ms) so TCP/UDP pipes stay empty
                // and respond instantaneously to the next click/scroll!
                if (isWanPreset && unchangedStreak > 2 && sinceLastMs < 800) {
                    shouldEncode = false;
                }
            }

            if (shouldEncode) {
                pds1::EncodedPacket pkt;
                uint64_t tsUs = pds1::nowUs();
                if (enc.encodeNv12(nv12.data(), nv12.size(), pkt) && !pkt.data.empty()) {
                    uint8_t flags = pkt.isKeyframe ? pds1::kVideoFlagKeyframe : 0x00;
                    if (!writer.writeFrame(pds1::FrameType::VIDEO_H264, flags, tsUs,
                                           pkt.data.data(), pkt.data.size())) {
                        running.store(false, std::memory_order_release);
                        break;
                    }
                    lastEncodedAt = nowEnc;
                    ++fpsWindowFrames;
                }
            }
        }

        auto now = std::chrono::steady_clock::now();
        double elapsedSec = std::chrono::duration<double>(now - fpsWindowStart).count();
        if (elapsedSec >= 1.0) {
            uint32_t fx10 = static_cast<uint32_t>(std::lround((fpsWindowFrames / elapsedSec) * 10.0));
            measuredFpsX10.store(fx10, std::memory_order_relaxed);
            fpsWindowFrames = 0;
            fpsWindowStart = now;
        }

        auto frameInterval = std::chrono::microseconds(1000000 / std::max<uint32_t>(1, activePreset.fps));
        nextFrameTick += frameInterval;
        if (nextFrameTick < now - frameInterval * 2) {
            nextFrameTick = now;
        }
        pacer.sleepUntil(nextFrameTick);
    }

    audio.stop();
    enc.shutdown();
    cap.shutdown();
    if (stdinThread.joinable()) {
        // Cancel blocking stdin read if stdout broke first
        CancelSynchronousIo(stdinThread.native_handle());
        stdinThread.join();
    }
    return 0;
}

int runViewSelfTest() {
    ScopedComMf sys;
    if (!sys.mfOk) {
        std::cout << "{\"ok\":false,\"error\":\"MFStartup failed\"}\n";
        return 1;
    }

    constexpr int kW = 1280;
    constexpr int kH = 720;
    constexpr int kFrames = 20;

    pds1::EncoderMF enc;
    if (!enc.init(kW, kH, 60, 2500000, true)) {
        std::cout << "{\"ok\":false,\"error\":\"EncoderMF init failed\"}\n";
        return 1;
    }
    pds1::DecoderMF dec;
    if (!dec.init(kW, kH)) {
        std::cout << "{\"ok\":false,\"error\":\"DecoderMF init failed\"}\n";
        return 1;
    }

    std::vector<uint8_t> bgra;
    std::vector<uint8_t> nv12(static_cast<size_t>(kW) * static_cast<size_t>(kH) * 3u / 2u);
    int encoded = 0;
    int decoded = 0;
    int nonBlack = 0;
    int decW = 0, decH = 0;

    auto onFrame = [&](const uint8_t* outBgra, int w, int h) {
        ++decoded;
        decW = w;
        decH = h;
        uint64_t sum = 0;
        size_t px = static_cast<size_t>(w) * static_cast<size_t>(h);
        size_t step = std::max<size_t>(1, px / 2048);
        size_t cnt = 0;
        for (size_t i = 0; i < px; i += step) {
            sum += outBgra[i * 4] + outBgra[i * 4 + 1] + outBgra[i * 4 + 2];
            ++cnt;
        }
        if (cnt > 0 && (sum / cnt) > 20) ++nonBlack;
    };

    for (int i = 0; i < kFrames + 3; ++i) {
        pds1::CaptureEngine::generateTestPatternBgra(bgra, kW, kH, i);
        pds1::CaptureEngine::bgraToNv12(bgra.data(), kW * 4, kW, kH, nv12.data(), kW, kH);
        pds1::EncodedPacket pkt;
        if (enc.encodeNv12(nv12.data(), nv12.size(), pkt) && !pkt.data.empty()) {
            ++encoded;
            dec.decodeAnnexB(pkt.data.data(), pkt.data.size(),
                             static_cast<uint64_t>(i + 1) * 16666u, onFrame);
        }
    }
    dec.flush(onFrame);

    bool ok = (encoded >= kFrames) && (decoded >= kFrames) &&
              (nonBlack >= kFrames) && (decW == kW) && (decH == kH);
    std::cout << "{\"ok\":" << (ok ? "true" : "false")
              << ",\"encoded\":" << encoded
              << ",\"decoded\":" << decoded
              << ",\"nonBlack\":" << nonBlack
              << ",\"width\":" << decW
              << ",\"height\":" << decH
              << "}\n";
    return ok ? 0 : 1;
}

} // namespace

int main(int argc, char** argv) {
    pds1::InputWin32::enablePerMonitorDpiV2();

    bool modeListMonitors = false;
    bool modeSelfTest = false;
    bool modeViewSelfTest = false;
    bool modePipe = false;
    bool modeViewPipe = false;
    bool disableAudio = false;
    bool headless = false;
    int maxFrames = 0;
    int initialMonitor = 0;
    std::string initialPreset = "balanced";
    std::string windowTitle;

    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg == "--list-monitors") {
            modeListMonitors = true;
        } else if (arg == "--self-test") {
            modeSelfTest = true;
        } else if (arg == "--view-self-test") {
            modeViewSelfTest = true;
        } else if (arg == "--pipe") {
            modePipe = true;
        } else if (arg == "--view-pipe") {
            modeViewPipe = true;
        } else if (arg == "--no-audio") {
            disableAudio = true;
        } else if (arg == "--headless") {
            headless = true;
        } else if (arg == "--max-frames" && i + 1 < argc) {
            maxFrames = std::atoi(argv[++i]);
        } else if (arg == "--title" && i + 1 < argc) {
            windowTitle = argv[++i];
        } else if (arg == "--monitor" && i + 1 < argc) {
            initialMonitor = std::atoi(argv[++i]);
        } else if (arg == "--preset" && i + 1 < argc) {
            initialPreset = argv[++i];
        }
    }

    if (modeListMonitors) return runListMonitors();
    if (modeSelfTest)     return runSelfTest();
    if (modeViewSelfTest) return runViewSelfTest();
    if (modePipe)         return runPipeMode(initialMonitor, initialPreset, disableAudio);
    if (modeViewPipe) {
        pds1::RemoteViewerApp viewer;
        return viewer.runPipe(windowTitle, disableAudio, headless, maxFrames);
    }

    std::cerr << "PangduStream v1 Native Windows Capture & Viewer Engine\n"
              << "Usage:\n"
              << "  pangdu-stream-cap.exe --list-monitors\n"
              << "  pangdu-stream-cap.exe --self-test\n"
              << "  pangdu-stream-cap.exe --view-self-test\n"
              << "  pangdu-stream-cap.exe --pipe [--monitor N] [--preset ultra_smooth|eco|balanced|original] [--no-audio]\n"
              << "  pangdu-stream-cap.exe --view-pipe [--title NAME] [--no-audio] [--headless --max-frames N]\n";
    return 0;
}
