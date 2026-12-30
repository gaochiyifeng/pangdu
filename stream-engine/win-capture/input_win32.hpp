// Copyright (c) 2026 Pangdu. Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
#pragma once
// PangduStream v1 — Per-Monitor V2 DPI-Aware Win32 SendInput & Bidirectional Clipboard
// 100% clean-room C++17 / Win32.

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "pds1_proto.hpp"

namespace pds1 {

class InputWin32 {
public:
    static void enablePerMonitorDpiV2() {
        HMODULE user32 = GetModuleHandleW(L"user32.dll");
        if (user32) {
            using SetDpiCtxFn = BOOL(WINAPI*)(DPI_AWARENESS_CONTEXT);
            auto fn = reinterpret_cast<SetDpiCtxFn>(
                GetProcAddress(user32, "SetProcessDpiAwarenessContext"));
            if (fn) {
                fn(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
                return;
            }
        }
        SetProcessDPIAware();
    }

    void setActiveMonitor(const MonitorInfo& mon) {
        std::lock_guard<std::mutex> lock(mu_);
        monitor_ = mon;
    }

    void handleInputEvent(const JsonValue& ev) {
        if (!ev.isObject()) return;
        std::string t = ev.getString("t");
        if (t == "mm") {
            handleMouseMoveAbs(ev.getDouble("x", 0.0), ev.getDouble("y", 0.0));
        } else if (t == "mr") {
            handleMouseMoveRel(static_cast<LONG>(ev.getInt("dx", 0)),
                               static_cast<LONG>(ev.getInt("dy", 0)));
        } else if (t == "mb") {
            bool hasPos = ev.has("x") && ev.has("y");
            handleMouseButton(ev.getString("b", "left"),
                              ev.getBool("d", true),
                              hasPos,
                              ev.getDouble("x", 0.0),
                              ev.getDouble("y", 0.0));
        } else if (t == "mw") {
            handleMouseWheel(static_cast<int32_t>(ev.getInt("dx", 0)),
                             static_cast<int32_t>(ev.getInt("dy", 0)));
        } else if (t == "vk") {
            handleVirtualKey(ev.getString("code"),
                             ev.getBool("d", true),
                             ev.getBool("ctrl", false),
                             ev.getBool("alt", false),
                             ev.getBool("shift", false),
                             ev.getBool("win", false));
        } else if (t == "txt") {
            handleUnicodeText(ev.getString("s"));
        }
    }

    static std::string getClipboardUtf8() {
        for (int attempt = 0; attempt < 5; ++attempt) {
            if (OpenClipboard(nullptr)) {
                std::string result;
                HANDLE hData = GetClipboardData(CF_UNICODETEXT);
                if (hData) {
                    const wchar_t* wstr = static_cast<const wchar_t*>(GlobalLock(hData));
                    if (wstr) {
                        result = wideToUtf8(wstr);
                        GlobalUnlock(hData);
                    }
                }
                CloseClipboard();
                return result;
            }
            Sleep(5);
        }
        return {};
    }

    static bool setClipboardUtf8(const std::string& utf8) {
        std::wstring ws = utf8ToWide(utf8);
        size_t bytes = (ws.size() + 1) * sizeof(wchar_t);
        HGLOBAL hMem = GlobalAlloc(GMEM_MOVEABLE, bytes);
        if (!hMem) return false;
        void* ptr = GlobalLock(hMem);
        if (!ptr) {
            GlobalFree(hMem);
            return false;
        }
        std::memcpy(ptr, ws.c_str(), bytes);
        GlobalUnlock(hMem);

        for (int attempt = 0; attempt < 5; ++attempt) {
            if (OpenClipboard(nullptr)) {
                EmptyClipboard();
                if (SetClipboardData(CF_UNICODETEXT, hMem) != nullptr) {
                    CloseClipboard();
                    return true;
                }
                CloseClipboard();
                GlobalFree(hMem);
                return false;
            }
            Sleep(5);
        }
        GlobalFree(hMem);
        return false;
    }

private:
    std::mutex mu_;
    MonitorInfo monitor_{ 0, "DISPLAY1", "\\\\.\\DISPLAY1", 0, 0, 1920, 1080, true };

    // Tracks chord modifiers we auto-pressed on keydown so we never leave a modifier stuck.
    bool chordCtrl_  = false;
    bool chordAlt_   = false;
    bool chordShift_ = false;
    bool chordWin_   = false;

    void mapNormalizedToVirtualDesktop(double x, double y, LONG& outNx, LONG& outNy) {
        MonitorInfo mon;
        {
            std::lock_guard<std::mutex> lock(mu_);
            mon = monitor_;
        }
        x = std::clamp(x, 0.0, 1.0);
        y = std::clamp(y, 0.0, 1.0);

        double px = static_cast<double>(mon.x) + x * static_cast<double>(std::max(1, mon.w - 1));
        double py = static_cast<double>(mon.y) + y * static_cast<double>(std::max(1, mon.h - 1));

        int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
        int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
        int vw = GetSystemMetrics(SM_CXVIRTUALSCREEN);
        int vh = GetSystemMetrics(SM_CYVIRTUALSCREEN);
        if (vw <= 1) vw = std::max(2, mon.w);
        if (vh <= 1) vh = std::max(2, mon.h);

        LONG nx = static_cast<LONG>(std::lround(((px - vx) * 65535.0) / static_cast<double>(vw - 1)));
        LONG ny = static_cast<LONG>(std::lround(((py - vy) * 65535.0) / static_cast<double>(vh - 1)));
        outNx = std::clamp<LONG>(nx, 0, 65535);
        outNy = std::clamp<LONG>(ny, 0, 65535);
    }

    void handleMouseMoveAbs(double x, double y) {
        LONG nx = 0, ny = 0;
        mapNormalizedToVirtualDesktop(x, y, nx, ny);
        INPUT inp{};
        inp.type = INPUT_MOUSE;
        inp.mi.dx = nx;
        inp.mi.dy = ny;
        inp.mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
        SendInput(1, &inp, sizeof(INPUT));
    }

    void handleMouseMoveRel(LONG dx, LONG dy) {
        if (dx == 0 && dy == 0) return;
        INPUT inp{};
        inp.type = INPUT_MOUSE;
        inp.mi.dx = dx;
        inp.mi.dy = dy;
        inp.mi.dwFlags = MOUSEEVENTF_MOVE;
        SendInput(1, &inp, sizeof(INPUT));
    }

    void handleMouseButton(const std::string& button, bool down, bool hasPos, double x, double y) {
        DWORD btnFlag = 0;
        if (button == "left")        btnFlag = down ? MOUSEEVENTF_LEFTDOWN   : MOUSEEVENTF_LEFTUP;
        else if (button == "right")  btnFlag = down ? MOUSEEVENTF_RIGHTDOWN  : MOUSEEVENTF_RIGHTUP;
        else if (button == "middle") btnFlag = down ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP;
        else return;

        INPUT inputs[2]{};
        UINT count = 0;
        if (hasPos) {
            LONG nx = 0, ny = 0;
            mapNormalizedToVirtualDesktop(x, y, nx, ny);
            inputs[count].type = INPUT_MOUSE;
            inputs[count].mi.dx = nx;
            inputs[count].mi.dy = ny;
            inputs[count].mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
            ++count;
        }
        inputs[count].type = INPUT_MOUSE;
        inputs[count].mi.dwFlags = btnFlag;
        ++count;
        SendInput(count, inputs, sizeof(INPUT));
    }

    void handleMouseWheel(int32_t dx, int32_t dy) {
        INPUT inputs[2]{};
        UINT count = 0;
        if (dy != 0) {
            inputs[count].type = INPUT_MOUSE;
            inputs[count].mi.mouseData = static_cast<DWORD>(dy);
            inputs[count].mi.dwFlags = MOUSEEVENTF_WHEEL;
            ++count;
        }
        if (dx != 0) {
            inputs[count].type = INPUT_MOUSE;
            inputs[count].mi.mouseData = static_cast<DWORD>(dx);
            inputs[count].mi.dwFlags = MOUSEEVENTF_HWHEEL;
            ++count;
        }
        if (count > 0) {
            SendInput(count, inputs, sizeof(INPUT));
        }
    }

    static bool isExtendedVk(WORD vk) {
        switch (vk) {
            case VK_LEFT: case VK_RIGHT: case VK_UP: case VK_DOWN:
            case VK_HOME: case VK_END: case VK_PRIOR: case VK_NEXT:
            case VK_INSERT: case VK_DELETE:
            case VK_LWIN: case VK_RWIN: case VK_APPS:
            case VK_RCONTROL: case VK_RMENU:
            case VK_DIVIDE: case VK_NUMLOCK: case VK_SNAPSHOT:
                return true;
            default:
                return false;
        }
    }

    static INPUT makeKeyInput(WORD vk, bool down) {
        INPUT inp{};
        inp.type = INPUT_KEYBOARD;
        inp.ki.wVk = vk;
        inp.ki.wScan = static_cast<WORD>(MapVirtualKeyW(vk, MAPVK_VK_TO_VSC));
        inp.ki.dwFlags = (isExtendedVk(vk) ? KEYEVENTF_EXTENDEDKEY : 0u) |
                         (down ? 0u : KEYEVENTF_KEYUP);
        return inp;
    }

    static WORD resolveVirtualKey(const std::string& raw) {
        if (raw.empty()) return 0;
        std::string s;
        s.reserve(raw.size());
        for (unsigned char c : raw) s.push_back(static_cast<char>(std::toupper(c)));

        static const std::unordered_map<std::string, WORD> kMap = {
            {"VK_RETURN", VK_RETURN}, {"RETURN", VK_RETURN}, {"ENTER", VK_RETURN},
            {"VK_ESCAPE", VK_ESCAPE}, {"ESCAPE", VK_ESCAPE}, {"ESC", VK_ESCAPE},
            {"VK_TAB", VK_TAB}, {"TAB", VK_TAB},
            {"VK_BACK", VK_BACK}, {"BACK", VK_BACK}, {"BACKSPACE", VK_BACK},
            {"VK_DELETE", VK_DELETE}, {"DELETE", VK_DELETE}, {"DEL", VK_DELETE},
            {"VK_INSERT", VK_INSERT}, {"INSERT", VK_INSERT}, {"INS", VK_INSERT},
            {"VK_SPACE", VK_SPACE}, {"SPACE", VK_SPACE},
            {"VK_LWIN", VK_LWIN}, {"VK_WIN", VK_LWIN}, {"WIN", VK_LWIN}, {"META", VK_LWIN},
            {"VK_RWIN", VK_RWIN}, {"VK_APPS", VK_APPS},
            {"VK_SHIFT", VK_SHIFT}, {"SHIFT", VK_SHIFT}, {"VK_LSHIFT", VK_LSHIFT}, {"VK_RSHIFT", VK_RSHIFT},
            {"VK_CONTROL", VK_CONTROL}, {"CTRL", VK_CONTROL}, {"CONTROL", VK_CONTROL},
            {"VK_LCONTROL", VK_LCONTROL}, {"VK_RCONTROL", VK_RCONTROL},
            {"VK_MENU", VK_MENU}, {"VK_ALT", VK_MENU}, {"ALT", VK_MENU},
            {"VK_LMENU", VK_LMENU}, {"VK_RMENU", VK_RMENU},
            {"VK_CAPITAL", VK_CAPITAL}, {"CAPSLOCK", VK_CAPITAL},
            {"VK_NUMLOCK", VK_NUMLOCK}, {"VK_SCROLL", VK_SCROLL},
            {"VK_SNAPSHOT", VK_SNAPSHOT}, {"PRINTSCREEN", VK_SNAPSHOT}, {"PRTSC", VK_SNAPSHOT},
            {"VK_PAUSE", VK_PAUSE},
            {"VK_LEFT", VK_LEFT}, {"LEFT", VK_LEFT}, {"ARROWLEFT", VK_LEFT},
            {"VK_RIGHT", VK_RIGHT}, {"RIGHT", VK_RIGHT}, {"ARROWRIGHT", VK_RIGHT},
            {"VK_UP", VK_UP}, {"UP", VK_UP}, {"ARROWUP", VK_UP},
            {"VK_DOWN", VK_DOWN}, {"DOWN", VK_DOWN}, {"ARROWDOWN", VK_DOWN},
            {"VK_HOME", VK_HOME}, {"HOME", VK_HOME},
            {"VK_END", VK_END}, {"END", VK_END},
            {"VK_PRIOR", VK_PRIOR}, {"PGUP", VK_PRIOR}, {"PAGEUP", VK_PRIOR},
            {"VK_NEXT", VK_NEXT}, {"PGDN", VK_NEXT}, {"PAGEDOWN", VK_NEXT},
            {"VK_F1", VK_F1}, {"F1", VK_F1}, {"VK_F2", VK_F2}, {"F2", VK_F2},
            {"VK_F3", VK_F3}, {"F3", VK_F3}, {"VK_F4", VK_F4}, {"F4", VK_F4},
            {"VK_F5", VK_F5}, {"F5", VK_F5}, {"VK_F6", VK_F6}, {"F6", VK_F6},
            {"VK_F7", VK_F7}, {"F7", VK_F7}, {"VK_F8", VK_F8}, {"F8", VK_F8},
            {"VK_F9", VK_F9}, {"F9", VK_F9}, {"VK_F10", VK_F10}, {"F10", VK_F10},
            {"VK_F11", VK_F11}, {"F11", VK_F11}, {"VK_F12", VK_F12}, {"F12", VK_F12},
            {"VK_OEM_PLUS", VK_OEM_PLUS}, {"VK_OEM_MINUS", VK_OEM_MINUS},
            {"VK_OEM_COMMA", VK_OEM_COMMA}, {"VK_OEM_PERIOD", VK_OEM_PERIOD},
            {"VK_OEM_1", VK_OEM_1}, {"VK_OEM_2", VK_OEM_2}, {"VK_OEM_3", VK_OEM_3},
            {"VK_OEM_4", VK_OEM_4}, {"VK_OEM_5", VK_OEM_5}, {"VK_OEM_6", VK_OEM_6},
            {"VK_OEM_7", VK_OEM_7},
            {"VK_VOLUME_MUTE", VK_VOLUME_MUTE}, {"VK_VOLUME_DOWN", VK_VOLUME_DOWN},
            {"VK_VOLUME_UP", VK_VOLUME_UP}, {"VK_MEDIA_PLAY_PAUSE", VK_MEDIA_PLAY_PAUSE},
            {"VK_MEDIA_NEXT_TRACK", VK_MEDIA_NEXT_TRACK}, {"VK_MEDIA_PREV_TRACK", VK_MEDIA_PREV_TRACK}
        };

        auto it = kMap.find(s);
        if (it != kMap.end()) return it->second;

        // "VK_A" .. "VK_Z", "VK_0" .. "VK_9"
        if (s.size() == 4 && s.rfind("VK_", 0) == 0) {
            char ch = s[3];
            if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
                return static_cast<WORD>(ch);
            }
        }

        // Single ASCII character
        if (raw.size() == 1) {
            unsigned char ch = static_cast<unsigned char>(raw[0]);
            if (ch >= 'a' && ch <= 'z') return static_cast<WORD>(ch - 'a' + 'A');
            if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) return static_cast<WORD>(ch);
            SHORT vkScan = VkKeyScanA(static_cast<CHAR>(ch));
            if (vkScan != -1) return static_cast<WORD>(vkScan & 0xFF);
        }

        // Hex or decimal numeric VK code fallback
        if (s.size() > 2 && s[0] == '0' && s[1] == 'X') {
            unsigned long v = std::strtoul(s.c_str() + 2, nullptr, 16);
            if (v > 0 && v < 256) return static_cast<WORD>(v);
        }
        if (std::all_of(s.begin(), s.end(), [](unsigned char c) { return std::isdigit(c) != 0; })) {
            unsigned long v = std::strtoul(s.c_str(), nullptr, 10);
            if (v > 0 && v < 256) return static_cast<WORD>(v);
        }
        return 0;
    }

    void handleVirtualKey(const std::string& code, bool down,
                          bool ctrl, bool alt, bool shift, bool win) {
        WORD vk = resolveVirtualKey(code);
        if (vk == 0) return;

        bool isCtrlVk  = (vk == VK_CONTROL || vk == VK_LCONTROL || vk == VK_RCONTROL);
        bool isAltVk   = (vk == VK_MENU    || vk == VK_LMENU    || vk == VK_RMENU);
        bool isShiftVk = (vk == VK_SHIFT   || vk == VK_LSHIFT   || vk == VK_RSHIFT);
        bool isWinVk   = (vk == VK_LWIN    || vk == VK_RWIN);

        std::vector<INPUT> seq;
        seq.reserve(10);

        if (down) {
            if (ctrl  && !isCtrlVk  && !chordCtrl_)  { seq.push_back(makeKeyInput(VK_CONTROL, true)); chordCtrl_  = true; }
            if (alt   && !isAltVk   && !chordAlt_)   { seq.push_back(makeKeyInput(VK_MENU,    true)); chordAlt_   = true; }
            if (shift && !isShiftVk && !chordShift_) { seq.push_back(makeKeyInput(VK_SHIFT,   true)); chordShift_ = true; }
            if (win   && !isWinVk   && !chordWin_)   { seq.push_back(makeKeyInput(VK_LWIN,    true)); chordWin_   = true; }
            seq.push_back(makeKeyInput(vk, true));
        } else {
            seq.push_back(makeKeyInput(vk, false));
            if (chordWin_   && !isWinVk)   { seq.push_back(makeKeyInput(VK_LWIN,    false)); chordWin_   = false; }
            if (chordShift_ && !isShiftVk) { seq.push_back(makeKeyInput(VK_SHIFT,   false)); chordShift_ = false; }
            if (chordAlt_   && !isAltVk)   { seq.push_back(makeKeyInput(VK_MENU,    false)); chordAlt_   = false; }
            if (chordCtrl_  && !isCtrlVk)  { seq.push_back(makeKeyInput(VK_CONTROL, false)); chordCtrl_  = false; }
        }

        if (!seq.empty()) {
            SendInput(static_cast<UINT>(seq.size()), seq.data(), sizeof(INPUT));
        }
    }

    void handleUnicodeText(const std::string& utf8) {
        if (utf8.empty()) return;
        std::wstring ws = utf8ToWide(utf8);
        if (ws.empty()) return;

        std::vector<INPUT> seq;
        seq.reserve(ws.size() * 2);

        for (size_t i = 0; i < ws.size(); ++i) {
            wchar_t ch = ws[i];
            if (ch == L'\r') continue;
            if (ch == L'\n') {
                seq.push_back(makeKeyInput(VK_RETURN, true));
                seq.push_back(makeKeyInput(VK_RETURN, false));
                continue;
            }
            INPUT dn{};
            dn.type = INPUT_KEYBOARD;
            dn.ki.wVk = 0;
            dn.ki.wScan = static_cast<WORD>(ch);
            dn.ki.dwFlags = KEYEVENTF_UNICODE;

            INPUT up = dn;
            up.ki.dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP;

            seq.push_back(dn);
            seq.push_back(up);
        }

        if (!seq.empty()) {
            SendInput(static_cast<UINT>(seq.size()), seq.data(), sizeof(INPUT));
        }
    }
};

} // namespace pds1
