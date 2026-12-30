// swift-tools-version: 5.9
// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Pure Apple-framework Swift Package for PangduStreamCore (shared by iOS / iPadOS / macOS tests).
// Zero external dependencies.

import PackageDescription

let package = Package(
    name: "PangduStreamIOS",
    platforms: [
        .iOS(.v16),
        .macOS(.v13)
    ],
    products: [
        .library(name: "PangduStreamCore", targets: ["PangduStreamCore"])
    ],
    targets: [
        .target(
            name: "PangduStreamCore",
            path: "Sources/PangduStreamCore"
        ),
        .testTarget(
            name: "PangduStreamCoreTests",
            dependencies: ["PangduStreamCore"],
            path: "Tests/PangduStreamCoreTests"
        )
    ]
)
