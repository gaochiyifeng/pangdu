// swift-tools-version: 5.9
// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// 100% Native Apple Frameworks: ScreenCaptureKit + VideoToolbox + CoreGraphics + AppKit.
// Zero third-party dependencies. Speaks frozen PDS1 binary --pipe protocol.

import PackageDescription

let package = Package(
    name: "PangduStreamMacCap",
    platforms: [
        .macOS(.v13)
    ],
    products: [
        .executable(name: "pangdu-stream-cap", targets: ["PangduStreamMacCap"])
    ],
    targets: [
        .executableTarget(
            name: "PangduStreamMacCap",
            path: "Sources/PangduStreamMacCap",
            linkerSettings: [
                .linkedFramework("ScreenCaptureKit"),
                .linkedFramework("VideoToolbox"),
                .linkedFramework("CoreMedia"),
                .linkedFramework("CoreVideo"),
                .linkedFramework("CoreGraphics"),
                .linkedFramework("AppKit"),
                .linkedFramework("AudioToolbox")
            ]
        )
    ]
)
