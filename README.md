# Local Agent for Android

Version 0.4.0 builds on [MobiInfer Android v0.5.16.1](https://github.com/IPADS-SAI/Mobiinfer-Android/tree/v0.5.16.1). The project combines on-device Qwen4 inference with Qwen Code and an Alpine Linux ARM64 development environment. The Android package name is `dev.localagent.core`. The Java namespace remains unchanged for JNI compatibility.

## Working with the app

1. Open **Models** and choose a trusted folder containing `models/qwen4-les-hexagon.gguf` and `experts-htp-tiled/manifest.json`. The manifest must reference 40 matching `layer_NNN.bin` files. Import creates a private copy. File and header checks do not establish authenticity or weight compatibility.
2. Load the model on a compatible Qualcomm Hexagon device. The initial configuration uses a 4,096-token context and a 10,200 MB memory budget. Standalone GGUF files and draft weights are not supported by this importer.
3. Open **Agent** and enter a task. On the first request the app extracts the bundled Linux image. Web tools are optional for each session.
4. Use **Stop** to interrupt a task and close its session. **New chat** closes the current agent process and clears the on-screen conversation. Files in `/workspace` stay available. Close the session before unloading the model.

Only use projects you trust. Commands can modify other projects and access the network with the app's permissions. PRoot does not isolate privileges. Web settings only govern selected agent tools.

## Building the project

Keep the entire repository together. Open `Android-App/MobiInfer-Android` in Android Studio. CMake resolves engine sources from the repository root.

The build host needs JDK 17 or 21, Android SDK 36.1, NDK 27.0.12077973, CMake 4.1.2, Python 3.10+, and Docker Buildx with Linux ARM64 execution support. Configure `ANDROID_HOME`, `HEXAGON_SDK_ROOT` and `HEXAGON_TOOLS_ROOT`. See [Hexagon runtime notes](Android-App/HEXAGON_RUNTIME.md). A build without the Hexagon SDK cannot load the selected NPU model.

The first build needs network access to Gradle dependencies, KleidiAI, Alpine, Node.js, npm, pnpm and PyPI. The phone receives the runtime inside the APK. Model weights are imported separately.

From the repository root on Linux or macOS, the release command is

```sh
cd Android-App/MobiInfer-Android
sh gradlew :app:assembleRelease -PenableVulkan=false
```

Release output goes to `app/build/outputs/apk/release`. Sign it with your own Android key before installation. Keep signing credentials outside Git.

## Editable sources

The following sources are checked into `third_party` as ordinary files.

- [Qwen Code 0.35.0](https://github.com/QwenLM/qwen-code/tree/908bb6258c10274d065f6f9371fbfec7bbbf29e2) in `qwen-code`, including the agent loop, CLI, ACP, harness, build scripts and pnpm lockfile.
- [Termux PRoot 5.1.107.106](https://github.com/termux/proot/tree/v5.1.107.106) in `proot`. The NDK consumes `proot/src`.
- [talloc 2.4.3](https://www.samba.org/ftp/talloc/talloc-2.4.3.tar.gz) in `talloc`. The native build uses `talloc.c` and `talloc.h`.

The Android inference path uses `MobiInferContentGenerator` with Node.js fetch and a local Chat Completions endpoint. No external API key is required. Other provider implementations remain in the upstream source tree. The mobile profile limits tools and turns off CLI updates, telemetry initialization, MCP, hooks and delegation. See the [runtime guide](Android-App/MobiInfer-Android/tools/linux-shell/README.md) for package versions, networking and installation details.

## Development status

Build and device validation are pending. The Compose UI currently covers Agent and Models. Workspace browsing, editing, terminal UI, persistent conversation recovery, per-project trust and version rollback remain in development. Uninstalling or clearing app data removes local copies and workspace files.

Licenses and attribution are in LICENSE, THIRD_PARTY_NOTICES.md, licenses, Android-App/LICENSE and the individual dependency directories.
