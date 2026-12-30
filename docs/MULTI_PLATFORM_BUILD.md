# Multi-Platform Build & Release Guide (100% Clean-Room GNU GPL-3.0 + Commercial)

## 1. Windows 60FPS Native Engine (`stream-engine/`)
- **C++17 Capture & Hardware H.264 (`stream-engine/win-capture/`)**:
  ```powershell
  powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\stream-engine\win-capture\build.ps1
  .\stream-engine\win-capture\bin\pangdu-stream-cap.exe --self-test
  ```
  Requires MSVC C++17 + Windows SDK 10/11 only — **zero third-party DLLs**!
- **Go 1.26 E2EE Network, P2P & Server (`stream-engine/net-engine/`)**:
  ```powershell
  cd stream-engine\net-engine
  go test -v -count=1 ./...
  go build -o bin\pangdu-stream-host.exe ./cmd/pangdu-stream-host
  go build -o bin\pangdu-stream-server.exe ./cmd/pangdu-stream-server
  ```
  100% Go standard library — **zero external modules**!

## 2. Windows Single-File Companion (`desktop-windows/`)
```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\desktop-windows\build.ps1 -OpenSource
```

## 3. Android Native `MediaCodec` 60FPS App (`android/`)
- **Zero Flutter, zero third-party native `.so` required!**
```bash
cd android
./gradlew :app:testDebugUnitTest -Ppangdu.openSource=true --tests "cn.pocket.assistant.OpenSourceFrameworkTest" --tests "cn.pocket.assistant.stream.*"
./gradlew :app:assembleDebug -Ppangdu.openSource=true -Ppangdu.debugAbi=arm64-v8a
```

## 4. Linux Self-Hosted Server (`server/`)
```bash
cd server
chmod +x install.sh
./install.sh --name="My-Node" --region="SELF" --domain="relay.example.com"
```

## 5. macOS, iOS & Linux Platforms
- **macOS Desktop (`stream-engine/mac-capture/`)**: Implemented in native Swift (`ScreenCaptureKit` + `VideoToolbox` H.264 + `CGEvent` input) paired with Go `pangdu-stream-host` (see [APPLE_BUILD_GUIDE.md](APPLE_BUILD_GUIDE.md)).
- **iOS / iPadOS (`stream-engine/ios-viewer/`)**: Implemented in native SwiftUI (`CryptoKit` X25519/AES-256-GCM + `AVSampleBufferDisplayLayer` 60FPS decode + `AVAudioEngine` stereo ADPCM); builds automatically via `.github/workflows/apple-build.yml`.
- **Linux Desktop (Roadmap)**: Reuse `stream-engine/net-engine/` Go transport verbatim + PipeWire/VAAPI capture worker speaking the exact `PDS1` stdio pipe.
