# Local Agent for Android

Version 0.4.0 builds on [MobiInfer Android v0.5.16.1](https://github.com/IPADS-SAI/Mobiinfer-Android/tree/v0.5.16.1). The project combines on-device Qwen4 inference with Qwen Code and an Alpine Linux ARM64 development environment. The Android package name is `dev.localagent.core`. The Java namespace remains unchanged for JNI compatibility.

## Working with the app

1. Open **Models** and choose a trusted folder containing `models/qwen4-les-hexagon.gguf` and `experts-htp-tiled/manifest.json`. The manifest must reference 40 matching `layer_NNN.bin` files. Import creates a private copy. File and header checks do not establish authenticity or weight compatibility.
2. Load the model on a compatible Qualcomm Hexagon device. The initial configuration uses a 4,096-token context and a 10,200 MB memory budget. Standalone GGUF files and draft weights are not supported by this importer.
3. Open **Agent** and enter a task. The app prepares the bundled Linux image at startup. Choose the working directory and grant trust for each request. Optional web tools include DuckDuckGo search, text retrieval and HTTPS downloads. See the [tool profile](Android-App/MobiInfer-Android/tools/linux-shell/README.md#android-tool-profile).
4. Use **Stop** to interrupt a task and close its session. **New chat** closes the current agent process and clears the on-screen conversation. Files in `/workspace` stay available. Select a saved session from **Files → Chats** to reload it on the next request.

Only use projects you trust. Commands can modify other projects and access the network with the app's permissions. PRoot does not isolate privileges. Web settings only govern selected agent tools.

## App interface

The five destinations in section 10 of the plan share a Material 3 theme. The gear opens Appearance. Choose System, Light or Dark and a Tangerine, Forest, Ocean or Amber palette. Android 12 and newer also offer wallpaper colors. The design takes inspiration from [Local Dream](https://github.com/xororz/local-dream). Icons and Compose components are drawn locally.

- **Agent** shows the current project, streaming conversation and task controls. Tap the list icon or task strip to see the plan and up to 80 recent tool calls. The running task stays accessible across tabs. Suggestions fill the composer and still require explicit trust to run.
- **Files** opens Workspace. Create a folder or open a relative filename in the current directory. Import a single UTF-8 document up to 256 KiB without overwriting an existing file. **History** lists up to 20 recent operations with recorded file paths. Only the latest available checkpoint retains originals.
- **Editor** holds one draft across section changes and rotation. Save or discard before starting a task or shell. Diff compares the buffer to its base text, a retained original or the current disk copy. Large rewrites are displayed as one changed region. Basic keyword, string and comment highlighting is limited to 65,536 characters and 4,000 spans. Share exports the current buffer through the system document picker.
- **Terminal** opens a trusted Bash session in the selected chat directory. It supports line input, persistent variables, merged output and Stop. There is no PTY, job control or full-screen terminal emulation. The last 32,768 characters of output stay in memory. Do not enter secrets. Bash owns the workspace write lock until the launcher confirms process shutdown. Leaving the tab does not stop Bash.
- **Models** imports, loads and unloads Qwen4. The temperature control applies to the next task. The monitor reports local API activity, available system RAM and last generation speed when measured. Hardware utilization and NPU temperature are unavailable.

## Building the project

Keep the entire repository together. Open `Android-App/MobiInfer-Android` in Android Studio. CMake resolves engine sources from the repository root.

The build host needs JDK 17 or 21, Android SDK 36.1, NDK 27.0.12077973, CMake 4.1.2, Python 3.10+, and Docker Buildx with Linux ARM64 execution support. Configure `ANDROID_HOME`, `HEXAGON_SDK_ROOT` and `HEXAGON_TOOLS_ROOT`. See [Hexagon runtime notes](Android-App/HEXAGON_RUNTIME.md). A build without the Hexagon SDK cannot load the selected NPU model.

The first build needs network access to Gradle dependencies, KleidiAI, Alpine, Node.js, npm, pnpm and PyPI. The phone receives the runtime inside the APK. Model weights are imported separately.

The default Alpine profile is full. Gradle also accepts `-PlinuxProfile=minimal` or `-PlinuxProfile=compiler`.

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

Full APK and device validation are pending. Use **Files** to browse the workspace and edit UTF-8 files up to 256 KiB. Undo covers the last task with delegated UTF-8 edits across all chats. The app saves the original of each affected file once, outside the workspace. A read-only turn keeps the previous undo point. There is no workspace size or entry count limit for undo. Unchanged new files are removed on rollback. Files changed afterwards are skipped. Shell commands, direct writes outside ACP, created directories and Git metadata are outside undo coverage. Session recovery uses ACP session/load. A pending operation after app death blocks writes until the device restarts. Uninstalling or clearing app data removes local copies and workspace files.

Licenses and attribution are in LICENSE, THIRD_PARTY_NOTICES.md, licenses, Android-App/LICENSE and the individual dependency directories.
