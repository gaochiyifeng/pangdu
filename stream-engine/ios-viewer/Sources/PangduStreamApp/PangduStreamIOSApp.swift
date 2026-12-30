// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Native SwiftUI iOS / iPadOS 60FPS Remote Desktop App (Zero Flutter / Zero Third-Party Deps).
// Features: Fill-Screen / 16:9 toggle, 50%-400% GPU zoom with 0px click drift, 4-tier quality pills,
// Direct-Touch & Trackpad, Chinese IME text sender, PC virtual hotkeys, and bidirectional clipboard.

#if canImport(UIKit)
import SwiftUI
import UIKit

@main
struct PangduStreamIOSApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
                .preferredColorScheme(.dark)
        }
    }
}

struct ContentView: View {
    @StateObject private var model = PangduStreamSessionModel()
    @AppStorage("pd_code") private var deviceCode = ""
    @AppStorage("pd_lan") private var lanIp = ""
    @AppStorage("pd_mesh") private var meshIp = ""
    @AppStorage("pd_sig") private var signalServer = ""
    @AppStorage("pd_rel") private var relayServer = ""
    @State private var password = ""
    @State private var forceRelay = false
    @State private var fillScreen = true
    @State private var zoom: Double = 1.0
    @State private var panX: Double = 0.0
    @State private var panY: Double = 0.0
    @State private var showHud = false
    @State private var showIme = false
    @State private var imeText = ""

    var body: some View {
        if model.isConnected {
            ZStack {
                Color.black.ignoresSafeArea()
                RemoteVideoCanvas(
                    model: model,
                    fillScreen: fillScreen,
                    zoom: $zoom,
                    panX: $panX,
                    panY: $panY
                )
                .ignoresSafeArea()

                // Compact Top Live Status Capsule + 4-Tier Quality Switcher
                VStack(spacing: 8) {
                    Button {
                        withAnimation(.easeInOut(duration: 0.16)) { showHud.toggle() }
                    } label: {
                        HStack(spacing: 6) {
                            Circle()
                                .fill(model.route.isDirect ? Color.green : Color.purple)
                                .frame(width: 7, height: 7)
                            Text("\(model.route.displayLabel) · \(model.rttMs >= 0 ? "\(model.rttMs)ms" : "--ms") · \(model.fps) FPS · \(String(format: "%.1f", model.mbps)) Mbps\(zoom != 1.0 ? " · \(Int(zoom * 100))%" : "")")
                                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                                .foregroundColor(.white)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .background(Color.black.opacity(0.68))
                        .clipShape(Capsule())
                    }

                    if showHud {
                        VStack(spacing: 8) {
                            HStack(spacing: 6) {
                                ForEach(Pds1QualityPreset.allCases) { p in
                                    Button(p.label) { model.setQuality(p) }
                                        .font(.caption.bold())
                                        .padding(.horizontal, 9).padding(.vertical, 5)
                                        .background(model.preset == p ? Color.purple : Color.white.opacity(0.14))
                                        .foregroundColor(.white)
                                        .clipShape(Capsule())
                                }
                            }
                            HStack(spacing: 8) {
                                Button(fillScreen ? "铺满无黑边" : "原比例16:9") { fillScreen.toggle() }
                                Button(model.audioMuted ? "🔇静音" : "🔊声音") { model.toggleMute() }
                                Button("📥读剪贴板") { model.sendControl(["cmd": "clipboard_get"]) }
                                Button("📤秒贴电脑") {
                                    if let s = UIPasteboard.general.string, !s.isEmpty {
                                        model.sendControl(["cmd": "clipboard_set", "text": s])
                                    }
                                }
                                Button("断开") { model.disconnect() }.foregroundColor(.red)
                            }
                            .font(.caption.bold())
                            .buttonStyle(.bordered)
                        }
                        .padding(10)
                        .background(Color(red: 0.1, green: 0.09, blue: 0.17).opacity(0.94))
                        .cornerRadius(14)
                    }
                    Spacer()
                }
                .padding(.top, 8)

                // Bottom-Right Quick Action Dock + Chinese IME Input Bar
                VStack {
                    Spacer()
                    if showIme {
                        HStack(spacing: 6) {
                            TextField("输入中文/英文发送给电脑…", text: $imeText)
                                .textFieldStyle(.roundedBorder)
                                .onSubmit {
                                    if !imeText.isEmpty {
                                        model.sendInput(["t": "txt", "s": imeText])
                                        imeText = ""
                                    } else {
                                        model.sendInput(["t": "vk", "code": "VK_RETURN", "d": true])
                                        model.sendInput(["t": "vk", "code": "VK_RETURN", "d": false])
                                    }
                                }
                            Button("发送") {
                                if !imeText.isEmpty {
                                    model.sendInput(["t": "txt", "s": imeText])
                                    imeText = ""
                                }
                            }.buttonStyle(.borderedProminent)
                            Button("⌫") {
                                model.sendInput(["t": "vk", "code": "VK_BACK", "d": true])
                                model.sendInput(["t": "vk", "code": "VK_BACK", "d": false])
                            }.buttonStyle(.bordered)
                            Button("收起") { showIme = false }.buttonStyle(.bordered)
                        }
                        .padding(8)
                        .background(Color.black.opacity(0.85))
                    } else {
                        HStack {
                            Spacer()
                            HStack(spacing: 6) {
                                Button("⌨键盘") { showIme = true }
                                Button(zoom > 1.05 ? "↩100%" : "200%") {
                                    zoom = zoom > 1.05 ? 1.0 : 2.0
                                    if zoom == 1.0 { panX = 0; panY = 0 }
                                }
                                Button("⊟缩屏") {
                                    zoom = zoom > 0.9 ? 0.8 : (zoom > 0.7 ? 0.6 : 1.0)
                                    panX = 0; panY = 0
                                }
                                Button("右键") {
                                    model.sendInput(["t": "mb", "b": "right", "d": true])
                                    model.sendInput(["t": "mb", "b": "right", "d": false])
                                }
                            }
                            .font(.caption.bold())
                            .padding(.horizontal, 10).padding(.vertical, 6)
                            .background(Color.black.opacity(0.75))
                            .foregroundColor(.white)
                            .clipShape(Capsule())
                        }
                        .padding(12)
                    }
                }
            }
            .statusBarHidden(true)
        } else {
            NavigationStack {
                Form {
                    Section("PangduStream v1 · 60FPS 原生端到端加密远控") {
                        TextField("局域网 IP（如 192.168.1.105）", text: $lanIp).keyboardType(.decimalPad)
                        TextField("Tailscale / Mesh IP（可选 100.64.x.x）", text: $meshIp).keyboardType(.decimalPad)
                        TextField("9 位设备码（跨网必填）", text: $deviceCode).keyboardType(.numberPad)
                        SecureField("电脑访问密码", text: $password)
                    }
                    Section("跨网自建信令与中继（可选）") {
                        TextField("信令地址（如 relay.example.com:21126）", text: $signalServer)
                        TextField("盲中继地址（如 relay.example.com:21127）", text: $relayServer)
                        Toggle("强制走加密中继", isOn: $forceRelay)
                    }
                    Section {
                        Button("立即 60FPS 全屏连接") {
                            model.connect(StreamConnectParams(
                                deviceCode: deviceCode, password: password,
                                lanIp: lanIp, meshIp: meshIp,
                                signalServer: signalServer, relayServer: relayServer,
                                forceRelay: forceRelay
                            ))
                        }
                        .disabled(password.count < 4 || (lanIp.isEmpty && meshIp.isEmpty && (deviceCode.isEmpty || signalServer.isEmpty)))
                        Text(model.statusText).font(.caption).foregroundColor(.secondary)
                    }
                }
                .navigationTitle("胖嘟远控 (iOS)")
            }
        }
    }
}

struct RemoteVideoCanvas: UIViewRepresentable {
    let model: PangduStreamSessionModel
    let fillScreen: Bool
    @Binding var zoom: Double
    @Binding var panX: Double
    @Binding var panY: Double

    func makeCoordinator() -> Coordinator { Coordinator(parent: self) }

    func makeUIView(context: Context) -> UIView {
        let container = UIView()
        container.backgroundColor = .black
        container.clipsToBounds = true
        let display = AppleH264DisplayView()
        container.addSubview(display)
        context.coordinator.container = container
        context.coordinator.display = display
        model.displayView = display

        let tap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.onTap(_:)))
        let longPress = UILongPressGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.onLongPress(_:)))
        let pinch = UIPinchGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.onPinch(_:)))
        let pan = UIPanGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.onPan(_:)))
        container.addGestureRecognizer(tap)
        container.addGestureRecognizer(longPress)
        container.addGestureRecognizer(pinch)
        container.addGestureRecognizer(pan)
        return container
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        context.coordinator.parent = self
        let geom = Pds1ViewportGeometry.compute(
            containerW: Double(uiView.bounds.width),
            containerH: Double(uiView.bounds.height),
            videoW: Double(model.videoWidth),
            videoH: Double(model.videoHeight),
            zoom: zoom, panX: panX, panY: panY,
            fillScreen: fillScreen
        )
        context.coordinator.lastGeom = geom
        // Exact frame match between displayed video rect and screenToNormalized -> 0px click drift!
        context.coordinator.display?.frame = CGRect(x: geom.left, y: geom.top, width: geom.width, height: geom.height)
    }

    final class Coordinator: NSObject {
        var parent: RemoteVideoCanvas
        weak var container: UIView?
        weak var display: AppleH264DisplayView?
        var lastGeom: Pds1ViewportGeometry?
        private var startZoom: Double = 1.0

        init(parent: RemoteVideoCanvas) { self.parent = parent }

        @objc func onTap(_ g: UITapGestureRecognizer) {
            guard let c = container, let geom = lastGeom else { return }
            let pt = g.location(in: c)
            guard let norm = geom.screenToNormalized(sx: Double(pt.x), sy: Double(pt.y)) else { return }
            parent.model.sendInput(["t": "mm", "x": norm.nx, "y": norm.ny])
            parent.model.sendInput(["t": "mb", "b": "left", "d": true, "x": norm.nx, "y": norm.ny])
            parent.model.sendInput(["t": "mb", "b": "left", "d": false, "x": norm.nx, "y": norm.ny])
        }

        @objc func onLongPress(_ g: UILongPressGestureRecognizer) {
            guard g.state == .began, let c = container, let geom = lastGeom else { return }
            let pt = g.location(in: c)
            guard let norm = geom.screenToNormalized(sx: Double(pt.x), sy: Double(pt.y)) else { return }
            parent.model.sendInput(["t": "mb", "b": "right", "d": true, "x": norm.nx, "y": norm.ny])
            parent.model.sendInput(["t": "mb", "b": "right", "d": false, "x": norm.nx, "y": norm.ny])
        }

        @objc func onPinch(_ g: UIPinchGestureRecognizer) {
            if g.state == .began { startZoom = parent.zoom }
            let next = max(0.5, min(4.0, startZoom * Double(g.scale)))
            parent.zoom = next
            if next <= 1.01 { parent.panX = 0; parent.panY = 0 }
        }

        @objc func onPan(_ g: UIPanGestureRecognizer) {
            guard let c = container else { return }
            let tr = g.translation(in: c)
            g.setTranslation(.zero, in: c)
            if parent.zoom > 1.03 {
                parent.panX += Double(tr.x)
                parent.panY += Double(tr.y)
            } else {
                let dy = Int(tr.y * 4)
                if abs(dy) >= 20 {
                    parent.model.sendInput(["t": "mw", "dx": 0, "dy": dy])
                }
            }
        }
    }
}
#endif
