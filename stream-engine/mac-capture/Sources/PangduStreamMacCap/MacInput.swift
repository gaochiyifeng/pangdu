// Copyright (c) 2026 Pangdu (胖嘟). Licensed under the Apache License, Version 2.0.
// macOS CoreGraphics CGEvent input injector + NSPasteboard bidirectional clipboard.
// Translates PangduStream v1 `INPUT_EVENT` (Windows VK_* codes & normalized 0..1 mouse) to native macOS events.

import AppKit
import CoreGraphics
import Foundation

struct MacMonitorInfo {
    let index: Int
    let displayID: CGDirectDisplayID
    let name: String
    let x: Int
    let y: Int
    let w: Int
    let h: Int
    let primary: Bool

    func toDict() -> [String: Any] {
        [
            "index": index,
            "name": name,
            "x": x,
            "y": y,
            "w": w,
            "h": h,
            "primary": primary
        ]
    }
}

final class MacInputInjector {
    private let lock = NSLock()
    private var monitor = MacMonitorInfo(index: 0, displayID: CGMainDisplayID(), name: "Display 1", x: 0, y: 0, w: 1920, h: 1080, primary: true)
    private var leftDown = false
    private var rightDown = false

    func setActiveMonitor(_ m: MacMonitorInfo) {
        lock.lock()
        monitor = m
        lock.unlock()
    }

    static func listMonitors() -> [MacMonitorInfo] {
        var count: UInt32 = 0
        CGGetActiveDisplayList(0, nil, &count)
        guard count > 0 else {
            let main = CGMainDisplayID()
            let b = CGDisplayBounds(main)
            return [MacMonitorInfo(index: 0, displayID: main, name: "Display 1", x: Int(b.origin.x), y: Int(b.origin.y), w: Int(b.size.width), h: Int(b.size.height), primary: true)]
        }
        var ids = [CGDirectDisplayID](repeating: 0, count: Int(count))
        CGGetActiveDisplayList(count, &ids, &count)
        let mainID = CGMainDisplayID()
        let raw = ids.prefix(Int(count)).map { id -> MacMonitorInfo in
            let b = CGDisplayBounds(id)
            return MacMonitorInfo(
                index: 0,
                displayID: id,
                name: id == mainID ? "Built-in / Main" : "Display \(id)",
                x: Int(b.origin.x),
                y: Int(b.origin.y),
                w: max(1, Int(b.size.width)),
                h: max(1, Int(b.size.height)),
                primary: id == mainID
            )
        }.sorted { a, b in
            if a.primary != b.primary { return a.primary && !b.primary }
            return a.x < b.x
        }
        return raw.enumerated().map { idx, m in
            MacMonitorInfo(index: idx, displayID: m.displayID, name: m.name, x: m.x, y: m.y, w: m.w, h: m.h, primary: m.primary)
        }
    }

    private func mapPoint(nx: Double, ny: Double) -> CGPoint {
        lock.lock()
        let m = monitor
        lock.unlock()
        let cx = max(0.0, min(1.0, nx))
        let cy = max(0.0, min(1.0, ny))
        return CGPoint(
            x: Double(m.x) + cx * Double(max(1, m.w - 1)),
            y: Double(m.y) + cy * Double(max(1, m.h - 1))
        )
    }

    private func currentCursorPoint() -> CGPoint {
        CGEvent(source: nil)?.location ?? CGPoint(x: 100, y: 100)
    }

    func handleInputEvent(_ obj: [String: Any]) {
        guard let t = obj["t"] as? String else { return }
        switch t {
        case "mm":
            let pt = mapPoint(nx: (obj["x"] as? Double) ?? 0.5, ny: (obj["y"] as? Double) ?? 0.5)
            let evType: CGEventType = leftDown ? .leftMouseDragged : (rightDown ? .rightMouseDragged : .mouseMoved)
            let btn: CGMouseButton = leftDown ? .left : (rightDown ? .right : .left)
            CGEvent(mouseEventSource: nil, mouseType: evType, mouseCursorPosition: pt, mouseButton: btn)?.post(tap: .cghidEventTap)

        case "mr":
            let dx = Double((obj["dx"] as? Int) ?? 0)
            let dy = Double((obj["dy"] as? Int) ?? 0)
            let cur = currentCursorPoint()
            let next = CGPoint(x: cur.x + dx, y: cur.y + dy)
            let evType: CGEventType = leftDown ? .leftMouseDragged : (rightDown ? .rightMouseDragged : .mouseMoved)
            CGEvent(mouseEventSource: nil, mouseType: evType, mouseCursorPosition: next, mouseButton: leftDown ? .left : .right)?.post(tap: .cghidEventTap)

        case "mb":
            let b = (obj["b"] as? String) ?? "left"
            let down = (obj["d"] as? Bool) ?? true
            let pt: CGPoint
            if let nx = obj["x"] as? Double, let ny = obj["y"] as? Double {
                pt = mapPoint(nx: nx, ny: ny)
            } else {
                pt = currentCursorPoint()
            }
            let (evType, cgBtn): (CGEventType, CGMouseButton) = {
                switch b {
                case "right":
                    rightDown = down
                    return (down ? .rightMouseDown : .rightMouseUp, .right)
                case "middle":
                    return (down ? .otherMouseDown : .otherMouseUp, .center)
                default:
                    leftDown = down
                    return (down ? .leftMouseDown : .leftMouseUp, .left)
                }
            }()
            CGEvent(mouseEventSource: nil, mouseType: evType, mouseCursorPosition: pt, mouseButton: cgBtn)?.post(tap: .cghidEventTap)

        case "mw":
            let dx = Int32((obj["dx"] as? Int) ?? 0)
            let dy = Int32((obj["dy"] as? Int) ?? 0)
            let linesY = dy / 40
            let linesX = dx / 40
            if let ev = CGEvent(scrollWheelEvent2Source: nil, units: .line, wheelCount: 2, wheel1: linesY, wheel2: linesX, wheel3: 0) {
                ev.post(tap: .cghidEventTap)
            }

        case "vk":
            let codeStr = (obj["code"] as? String) ?? ""
            let down = (obj["d"] as? Bool) ?? true
            guard let keyCode = Self.mapVkToMacKeyCode(codeStr) else { return }
            var flags = CGEventFlags()
            if (obj["ctrl"] as? Bool) == true  { flags.insert(.maskControl) }
            if (obj["alt"] as? Bool) == true   { flags.insert(.maskAlternate) }
            if (obj["shift"] as? Bool) == true { flags.insert(.maskShift) }
            if (obj["win"] as? Bool) == true   { flags.insert(.maskCommand) }
            if let ev = CGEvent(keyboardEventSource: nil, virtualKey: keyCode, keyDown: down) {
                ev.flags = flags
                ev.post(tap: .cghidEventTap)
            }

        case "txt":
            guard let text = obj["s"] as? String, !text.isEmpty else { return }
            let utf16 = Array(text.utf16)
            // Send in chunks of 16 UTF-16 code units for full Unicode / Chinese IME reliability on macOS.
            var i = 0
            while i < utf16.count {
                let end = min(i + 16, utf16.count)
                var slice = Array(utf16[i..<end])
                if let dn = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: true),
                   let up = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: false) {
                    dn.keyboardSetUnicodeString(stringLength: slice.count, unicodeString: &slice)
                    up.keyboardSetUnicodeString(stringLength: slice.count, unicodeString: &slice)
                    dn.post(tap: .cghidEventTap)
                    up.post(tap: .cghidEventTap)
                }
                i = end
            }

        default:
            break
        }
    }

    static func getClipboard() -> String {
        NSPasteboard.general.string(forType: .string) ?? ""
    }

    static func setClipboard(_ text: String) {
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(text, forType: .string)
    }

    private static let keyMap: [String: CGKeyCode] = [
        "VK_RETURN": 36, "RETURN": 36, "ENTER": 36,
        "VK_TAB": 48, "TAB": 48,
        "VK_SPACE": 49, "SPACE": 49,
        "VK_BACK": 51, "BACK": 51, "BACKSPACE": 51,
        "VK_ESCAPE": 53, "ESCAPE": 53, "ESC": 53,
        "VK_DELETE": 117, "DELETE": 117, "DEL": 117,
        "VK_LWIN": 55, "VK_WIN": 55, "WIN": 55, "META": 55,
        "VK_SHIFT": 56, "SHIFT": 56, "VK_LSHIFT": 56, "VK_RSHIFT": 60,
        "VK_CONTROL": 59, "CTRL": 59, "VK_LCONTROL": 59, "VK_RCONTROL": 62,
        "VK_MENU": 58, "ALT": 58, "VK_ALT": 58, "VK_LMENU": 58, "VK_RMENU": 61,
        "VK_LEFT": 123, "LEFT": 123, "VK_RIGHT": 124, "RIGHT": 124,
        "VK_DOWN": 125, "DOWN": 125, "VK_UP": 126, "UP": 126,
        "VK_HOME": 115, "HOME": 115, "VK_END": 119, "END": 119,
        "VK_PRIOR": 116, "PGUP": 116, "VK_NEXT": 121, "PGDN": 121,
        "VK_F1": 122, "F1": 122, "VK_F2": 120, "F2": 120, "VK_F3": 99, "F3": 99,
        "VK_F4": 118, "F4": 118, "VK_F5": 96, "F5": 96, "VK_F6": 97, "F6": 97,
        "VK_F7": 98, "F7": 98, "VK_F8": 100, "F8": 100, "VK_F9": 101, "F9": 101,
        "VK_F10": 109, "F10": 109, "VK_F11": 103, "F11": 103, "VK_F12": 111, "F12": 111,
        "A": 0, "S": 1, "D": 2, "F": 3, "H": 4, "G": 5, "Z": 6, "X": 7, "C": 8, "V": 9,
        "B": 11, "Q": 12, "W": 13, "E": 14, "R": 15, "Y": 16, "T": 17,
        "1": 18, "2": 19, "3": 20, "4": 21, "6": 22, "5": 23, "=": 24, "9": 25, "7": 26,
        "-": 27, "8": 28, "0": 29, "]": 30, "O": 31, "U": 32, "[": 33, "I": 34, "P": 35,
        "L": 37, "J": 38, "'": 39, "K": 40, ";": 41, "\\": 42, ",": 43, "/": 44, "N": 45, "M": 46, ".": 47, "`": 50,
        "VK_OEM_PLUS": 24, "VK_OEM_MINUS": 27, "VK_OEM_COMMA": 43, "VK_OEM_PERIOD": 47,
        "VK_OEM_1": 41, "VK_OEM_2": 44, "VK_OEM_3": 50, "VK_OEM_4": 33, "VK_OEM_5": 42, "VK_OEM_6": 30, "VK_OEM_7": 39
    ]

    static func mapVkToMacKeyCode(_ raw: String) -> CGKeyCode? {
        let upper = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        if let hit = keyMap[upper] { return hit }
        if upper.hasPrefix("VK_"), upper.count == 4 {
            let ch = String(upper.dropFirst(3))
            return keyMap[ch]
        }
        return nil
    }
}
