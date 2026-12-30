// Copyright (c) 2026 Pangdu. Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
#pragma once
// PangduStream v1 (PDS1) — Clean-Room Wire Protocol, Binary Pipe IPC & Minimal JSON Codec
// Zero third-party dependencies. Standard C++17 + Win32.

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <fcntl.h>
#include <io.h>
#include <stdio.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iomanip>
#include <map>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

namespace pds1 {

static constexpr uint8_t kMagic[4] = { 0x50, 0x44, 0x53, 0x31 }; // "PDS1"
static constexpr size_t kHeaderSize = 20;
static constexpr uint32_t kMaxPayloadSize = 8u * 1024u * 1024u; // 8 MiB

static constexpr uint8_t kVideoFlagKeyframe = 0x01;
static constexpr uint8_t kAudioFlagAdpcm    = 0x00;
static constexpr uint8_t kAudioFlagPcm16Le  = 0x01;

enum class FrameType : uint8_t {
    HELLO         = 0x01,
    AUTH          = 0x02,
    ENCRYPTED     = 0x03,
    VIDEO_H264    = 0x10,
    AUDIO_ADPCM   = 0x11,
    INPUT_EVENT   = 0x20,
    CONTROL_CMD   = 0x21,
    CONTROL_EVENT = 0x22,
    PING          = 0x30,
    PONG          = 0x31
};

struct QualityPreset {
    std::string id;
    uint32_t bitrateBps;
    uint32_t fps;
    int maxLongEdge; // 0 = native
};

inline QualityPreset getQualityPreset(const std::string& id) {
    if (id == "ultra_smooth") return { "ultra_smooth",   620000u, 20u, 1280 };
    if (id == "eco")          return { "eco",           1500000u, 30u, 1600 };
    if (id == "original")     return { "original",     10000000u, 60u,    0 };
    return                           { "balanced",      4000000u, 60u, 1920 };
}

inline uint64_t nowUs() {
    using namespace std::chrono;
    return static_cast<uint64_t>(
        duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count());
}

inline void writeBe16(uint8_t* dst, uint16_t v) {
    dst[0] = static_cast<uint8_t>((v >> 8) & 0xFF);
    dst[1] = static_cast<uint8_t>(v & 0xFF);
}

inline void writeBe32(uint8_t* dst, uint32_t v) {
    dst[0] = static_cast<uint8_t>((v >> 24) & 0xFF);
    dst[1] = static_cast<uint8_t>((v >> 16) & 0xFF);
    dst[2] = static_cast<uint8_t>((v >> 8) & 0xFF);
    dst[3] = static_cast<uint8_t>(v & 0xFF);
}

inline void writeBe64(uint8_t* dst, uint64_t v) {
    dst[0] = static_cast<uint8_t>((v >> 56) & 0xFF);
    dst[1] = static_cast<uint8_t>((v >> 48) & 0xFF);
    dst[2] = static_cast<uint8_t>((v >> 40) & 0xFF);
    dst[3] = static_cast<uint8_t>((v >> 32) & 0xFF);
    dst[4] = static_cast<uint8_t>((v >> 24) & 0xFF);
    dst[5] = static_cast<uint8_t>((v >> 16) & 0xFF);
    dst[6] = static_cast<uint8_t>((v >> 8) & 0xFF);
    dst[7] = static_cast<uint8_t>(v & 0xFF);
}

inline uint16_t readBe16(const uint8_t* src) {
    return static_cast<uint16_t>((static_cast<uint16_t>(src[0]) << 8) | src[1]);
}

inline uint32_t readBe32(const uint8_t* src) {
    return (static_cast<uint32_t>(src[0]) << 24) |
           (static_cast<uint32_t>(src[1]) << 16) |
           (static_cast<uint32_t>(src[2]) << 8)  |
           static_cast<uint32_t>(src[3]);
}

inline uint64_t readBe64(const uint8_t* src) {
    return (static_cast<uint64_t>(src[0]) << 56) |
           (static_cast<uint64_t>(src[1]) << 48) |
           (static_cast<uint64_t>(src[2]) << 40) |
           (static_cast<uint64_t>(src[3]) << 32) |
           (static_cast<uint64_t>(src[4]) << 24) |
           (static_cast<uint64_t>(src[5]) << 16) |
           (static_cast<uint64_t>(src[6]) << 8)  |
           static_cast<uint64_t>(src[7]);
}

struct Frame {
    FrameType type = FrameType::CONTROL_EVENT;
    uint8_t flags = 0;
    uint64_t timestampUs = 0;
    std::vector<uint8_t> payload;
};

inline void initBinaryStdio() {
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
    setvbuf(stdin, nullptr, _IONBF, 0);
    setvbuf(stdout, nullptr, _IONBF, 0);
}

inline bool writeAllFd(int fd, const uint8_t* data, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        unsigned int chunk = static_cast<unsigned int>(
            std::min<size_t>(len - sent, 1u << 20));
        int n = _write(fd, data + sent, chunk);
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

inline bool readAllFd(int fd, uint8_t* data, size_t len) {
    size_t got = 0;
    while (got < len) {
        unsigned int chunk = static_cast<unsigned int>(
            std::min<size_t>(len - got, 1u << 20));
        int n = _read(fd, data + got, chunk);
        if (n <= 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

class PipeWriter {
public:
    explicit PipeWriter(int fd = -1) : fd_(fd >= 0 ? fd : _fileno(stdout)) {}

    bool writeFrame(FrameType type, uint8_t flags, uint64_t timestampUs,
                    const uint8_t* payload, size_t len) {
        if (len > kMaxPayloadSize) return false;
        std::lock_guard<std::mutex> lock(mu_);
        txBuf_.resize(kHeaderSize + len);
        txBuf_[0] = kMagic[0];
        txBuf_[1] = kMagic[1];
        txBuf_[2] = kMagic[2];
        txBuf_[3] = kMagic[3];
        txBuf_[4] = static_cast<uint8_t>(type);
        txBuf_[5] = flags;
        txBuf_[6] = 0x00;
        txBuf_[7] = 0x00;
        writeBe32(txBuf_.data() + 8, static_cast<uint32_t>(len));
        writeBe64(txBuf_.data() + 12, timestampUs);
        if (len > 0 && payload != nullptr) {
            std::memcpy(txBuf_.data() + kHeaderSize, payload, len);
        }
        return writeAllFd(fd_, txBuf_.data(), txBuf_.size());
    }

    bool writeJsonFrame(FrameType type, uint8_t flags, uint64_t timestampUs,
                        const std::string& json) {
        return writeFrame(type, flags, timestampUs,
                          reinterpret_cast<const uint8_t*>(json.data()), json.size());
    }

private:
    int fd_;
    std::mutex mu_;
    std::vector<uint8_t> txBuf_;
};

class PipeReader {
public:
    explicit PipeReader(int fd = -1) : fd_(fd >= 0 ? fd : _fileno(stdin)) {}

    bool readFrame(Frame& out) {
        uint8_t hdr[kHeaderSize];
        if (!readAllFd(fd_, hdr, kHeaderSize)) return false;
        if (hdr[0] != kMagic[0] || hdr[1] != kMagic[1] ||
            hdr[2] != kMagic[2] || hdr[3] != kMagic[3]) {
            return false;
        }
        uint32_t len = readBe32(hdr + 8);
        if (len > kMaxPayloadSize) return false;

        out.type = static_cast<FrameType>(hdr[4]);
        out.flags = hdr[5];
        out.timestampUs = readBe64(hdr + 12);
        out.payload.resize(len);
        if (len > 0) {
            if (!readAllFd(fd_, out.payload.data(), len)) return false;
        }
        return true;
    }

private:
    int fd_;
};

// ---------------- UTF-8 <-> UTF-16 helpers ----------------

inline std::string wideToUtf8(const wchar_t* ws, int len = -1) {
    if (!ws) return {};
    int srclen = (len < 0) ? static_cast<int>(wcslen(ws)) : len;
    if (srclen <= 0) return {};
    int needed = WideCharToMultiByte(CP_UTF8, 0, ws, srclen, nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, ws, srclen, out.data(), needed, nullptr, nullptr);
    return out;
}

inline std::wstring utf8ToWide(const std::string& s) {
    if (s.empty()) return {};
    int needed = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    if (needed <= 0) return {};
    std::wstring out(static_cast<size_t>(needed), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), needed);
    return out;
}

// ---------------- Minimal, Safe JSON Parser & Builder ----------------

inline std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b";  break;
            case '\f': out += "\\f";  break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
                break;
        }
    }
    return out;
}

struct JsonValue {
    enum class Type { Null, Bool, Number, String, Array, Object };

    Type type = Type::Null;
    bool boolVal = false;
    double numVal = 0.0;
    std::string strVal;
    std::vector<JsonValue> arrVal;
    std::map<std::string, JsonValue> objVal;

    bool isObject() const { return type == Type::Object; }
    bool isArray()  const { return type == Type::Array;  }
    bool isString() const { return type == Type::String; }
    bool isNumber() const { return type == Type::Number; }
    bool isBool()   const { return type == Type::Bool;   }

    bool has(const std::string& k) const {
        return type == Type::Object && objVal.find(k) != objVal.end();
    }

    std::string getString(const std::string& k, const std::string& def = "") const {
        if (type != Type::Object) return def;
        auto it = objVal.find(k);
        if (it == objVal.end() || it->second.type != Type::String) return def;
        return it->second.strVal;
    }

    bool getBool(const std::string& k, bool def = false) const {
        if (type != Type::Object) return def;
        auto it = objVal.find(k);
        if (it == objVal.end() || it->second.type != Type::Bool) return def;
        return it->second.boolVal;
    }

    double getDouble(const std::string& k, double def = 0.0) const {
        if (type != Type::Object) return def;
        auto it = objVal.find(k);
        if (it == objVal.end() || it->second.type != Type::Number) return def;
        return it->second.numVal;
    }

    int64_t getInt(const std::string& k, int64_t def = 0) const {
        if (type != Type::Object) return def;
        auto it = objVal.find(k);
        if (it == objVal.end() || it->second.type != Type::Number) return def;
        return static_cast<int64_t>(std::llround(it->second.numVal));
    }
};

namespace detail {

inline void appendCodepointUtf8(std::string& out, uint32_t cp) {
    if (cp <= 0x7Fu) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FFu) {
        out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0xFFFFu) {
        out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0x10FFFFu) {
        out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    }
}

class JsonParser {
public:
    explicit JsonParser(const std::string& s) : s_(s) {}

    bool parse(JsonValue& out) {
        skipWs();
        if (!parseValue(out, 0)) return false;
        skipWs();
        return pos_ == s_.size();
    }

private:
    const std::string& s_;
    size_t pos_ = 0;

    void skipWs() {
        while (pos_ < s_.size()) {
            char c = s_[pos_];
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') ++pos_;
            else break;
        }
    }

    bool parseHex4(uint16_t& val) {
        if (pos_ + 4 > s_.size()) return false;
        uint16_t acc = 0;
        for (int i = 0; i < 4; ++i) {
            char c = s_[pos_++];
            acc <<= 4;
            if (c >= '0' && c <= '9') acc |= static_cast<uint16_t>(c - '0');
            else if (c >= 'a' && c <= 'f') acc |= static_cast<uint16_t>(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') acc |= static_cast<uint16_t>(c - 'A' + 10);
            else return false;
        }
        val = acc;
        return true;
    }

    bool parseString(std::string& out) {
        if (pos_ >= s_.size() || s_[pos_] != '"') return false;
        ++pos_;
        out.clear();
        while (pos_ < s_.size()) {
            char c = s_[pos_++];
            if (c == '"') return true;
            if (c == '\\') {
                if (pos_ >= s_.size()) return false;
                char e = s_[pos_++];
                switch (e) {
                    case '"':  out.push_back('"');  break;
                    case '\\': out.push_back('\\'); break;
                    case '/':  out.push_back('/');  break;
                    case 'b':  out.push_back('\b'); break;
                    case 'f':  out.push_back('\f'); break;
                    case 'n':  out.push_back('\n'); break;
                    case 'r':  out.push_back('\r'); break;
                    case 't':  out.push_back('\t'); break;
                    case 'u': {
                        uint16_t u1 = 0;
                        if (!parseHex4(u1)) return false;
                        uint32_t cp = u1;
                        if (u1 >= 0xD800u && u1 <= 0xDBFFu &&
                            pos_ + 2 <= s_.size() && s_[pos_] == '\\' && s_[pos_ + 1] == 'u') {
                            size_t saved = pos_;
                            pos_ += 2;
                            uint16_t u2 = 0;
                            if (parseHex4(u2) && u2 >= 0xDC00u && u2 <= 0xDFFFu) {
                                cp = 0x10000u + ((static_cast<uint32_t>(u1 - 0xD800u) << 10) |
                                                 static_cast<uint32_t>(u2 - 0xDC00u));
                            } else {
                                pos_ = saved;
                            }
                        }
                        appendCodepointUtf8(out, cp);
                        break;
                    }
                    default: return false;
                }
            } else {
                out.push_back(c);
            }
        }
        return false;
    }

    bool parseNumber(double& out) {
        size_t start = pos_;
        if (pos_ < s_.size() && s_[pos_] == '-') ++pos_;
        bool anyDigit = false;
        while (pos_ < s_.size() && s_[pos_] >= '0' && s_[pos_] <= '9') {
            ++pos_;
            anyDigit = true;
        }
        if (pos_ < s_.size() && s_[pos_] == '.') {
            ++pos_;
            while (pos_ < s_.size() && s_[pos_] >= '0' && s_[pos_] <= '9') {
                ++pos_;
                anyDigit = true;
            }
        }
        if (!anyDigit) return false;
        if (pos_ < s_.size() && (s_[pos_] == 'e' || s_[pos_] == 'E')) {
            ++pos_;
            if (pos_ < s_.size() && (s_[pos_] == '+' || s_[pos_] == '-')) ++pos_;
            bool expDigit = false;
            while (pos_ < s_.size() && s_[pos_] >= '0' && s_[pos_] <= '9') {
                ++pos_;
                expDigit = true;
            }
            if (!expDigit) return false;
        }
        std::string sub = s_.substr(start, pos_ - start);
        char* endPtr = nullptr;
        out = std::strtod(sub.c_str(), &endPtr);
        return endPtr != sub.c_str();
    }

    bool parseValue(JsonValue& out, int depth) {
        if (depth > 32) return false;
        skipWs();
        if (pos_ >= s_.size()) return false;
        char c = s_[pos_];
        if (c == '"') {
            out = JsonValue();
            out.type = JsonValue::Type::String;
            return parseString(out.strVal);
        }
        if (c == '{') {
            ++pos_;
            out = JsonValue();
            out.type = JsonValue::Type::Object;
            skipWs();
            if (pos_ < s_.size() && s_[pos_] == '}') { ++pos_; return true; }
            while (pos_ < s_.size()) {
                skipWs();
                std::string key;
                if (!parseString(key)) return false;
                skipWs();
                if (pos_ >= s_.size() || s_[pos_] != ':') return false;
                ++pos_;
                JsonValue val;
                if (!parseValue(val, depth + 1)) return false;
                out.objVal[std::move(key)] = std::move(val);
                skipWs();
                if (pos_ < s_.size() && s_[pos_] == ',') { ++pos_; continue; }
                if (pos_ < s_.size() && s_[pos_] == '}') { ++pos_; return true; }
                return false;
            }
            return false;
        }
        if (c == '[') {
            ++pos_;
            out = JsonValue();
            out.type = JsonValue::Type::Array;
            skipWs();
            if (pos_ < s_.size() && s_[pos_] == ']') { ++pos_; return true; }
            while (pos_ < s_.size()) {
                JsonValue val;
                if (!parseValue(val, depth + 1)) return false;
                out.arrVal.push_back(std::move(val));
                skipWs();
                if (pos_ < s_.size() && s_[pos_] == ',') { ++pos_; continue; }
                if (pos_ < s_.size() && s_[pos_] == ']') { ++pos_; return true; }
                return false;
            }
            return false;
        }
        if (s_.compare(pos_, 4, "true") == 0) {
            pos_ += 4;
            out = JsonValue();
            out.type = JsonValue::Type::Bool;
            out.boolVal = true;
            return true;
        }
        if (s_.compare(pos_, 5, "false") == 0) {
            pos_ += 5;
            out = JsonValue();
            out.type = JsonValue::Type::Bool;
            out.boolVal = false;
            return true;
        }
        if (s_.compare(pos_, 4, "null") == 0) {
            pos_ += 4;
            out = JsonValue();
            out.type = JsonValue::Type::Null;
            return true;
        }
        if (c == '-' || (c >= '0' && c <= '9')) {
            out = JsonValue();
            out.type = JsonValue::Type::Number;
            return parseNumber(out.numVal);
        }
        return false;
    }
};

} // namespace detail

inline bool parseJson(const std::string& text, JsonValue& out) {
    detail::JsonParser p(text);
    return p.parse(out);
}

// ---------------- Shared Monitor Schema ----------------

struct MonitorInfo {
    int index = 0;
    std::string name;       // e.g. "DISPLAY1"
    std::string deviceName; // e.g. "\\\\.\\DISPLAY1"
    int x = 0;
    int y = 0;
    int w = 0;
    int h = 0;
    bool primary = false;
};

inline std::string monitorsToJson(const std::vector<MonitorInfo>& mons) {
    std::ostringstream oss;
    oss << "[";
    for (size_t i = 0; i < mons.size(); ++i) {
        if (i > 0) oss << ",";
        const auto& m = mons[i];
        oss << "{\"index\":" << m.index
            << ",\"name\":\"" << jsonEscape(m.name) << "\""
            << ",\"x\":" << m.x
            << ",\"y\":" << m.y
            << ",\"w\":" << m.w
            << ",\"h\":" << m.h
            << ",\"primary\":" << (m.primary ? "true" : "false")
            << "}";
    }
    oss << "]";
    return oss.str();
}

inline std::string buildVideoMetaEventJson(int w, int h, int monitor,
                                           const std::string& encoderTag,
                                           const std::string& preset) {
    std::ostringstream oss;
    oss << "{\"ev\":\"video_meta\""
        << ",\"w\":" << w
        << ",\"h\":" << h
        << ",\"monitor\":" << monitor
        << ",\"encoder\":\"" << jsonEscape(encoderTag) << "\""
        << ",\"preset\":\"" << jsonEscape(preset) << "\"}";
    return oss.str();
}

inline std::string buildMonitorsEventJson(const std::vector<MonitorInfo>& mons) {
    return "{\"ev\":\"monitors\",\"list\":" + monitorsToJson(mons) + "}";
}

inline std::string buildClipboardEventJson(const std::string& text) {
    return "{\"ev\":\"clipboard_data\",\"text\":\"" + jsonEscape(text) + "\"}";
}

inline std::string buildErrorEventJson(const std::string& code, const std::string& message) {
    return "{\"ev\":\"error\",\"code\":\"" + jsonEscape(code) +
           "\",\"message\":\"" + jsonEscape(message) + "\"}";
}

} // namespace pds1
