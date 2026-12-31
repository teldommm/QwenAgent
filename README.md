# Local Agent for Android

Version 0.7.0 builds on [MobiInfer Android v0.5.16.1](https://github.com/IPADS-SAI/Mobiinfer-Android/tree/v0.5.16.1). The project combines on-device Qwen inference with Qwen Code and an Alpine Linux ARM64 development environment. The Android package name is `dev.localagent.core`. The Java namespace remains unchanged for JNI compatibility.

## Working with the app

1. Go to **Models → Импорт**. Select one GGUF file or the folder containing one complete model. For split GGUF select the folder with all numbered parts. For MobiInfer external-expert packages select the parent of `models/` (or `dense/`) and `experts-*/`. Include the manifest and all referenced layer files. Keep any supplied compatible draft beside the main GGUF.
2. Review the detected architecture, size and free space. Confirm the private copy. Importing another model leaves previous copies in place. Load one model on a compatible Qualcomm Hexagon device. The device and backend determine which weights can run. Unsupported weights may fail to load. There is no automatic cloud or CPU fallback.
3. Open **Agent** and enter a task. The app prepares the bundled Linux image at startup. Choose the working directory and grant trust for each request. Optional web tools include DuckDuckGo search, text retrieval and HTTPS downloads. See the [tool profile](Android-App/MobiInfer-Android/tools/linux-shell/README.md#android-tool-profile).
4. Use **Stop** to interrupt a task and close its session. **New chat** closes the current agent process and clears the on-screen conversation. Files in `/workspace` stay available. Select a saved session from **Files → Чаты** to reload it on the next request.

Only use projects you trust. Commands can modify other projects and access the network with the app's permissions. PRoot does not isolate privileges. Web settings only govern selected agent tools.

## App interface

The five destinations in section 10 of the plan share a Material 3 theme. The gear opens Appearance. Choose System, Light or Dark and a Tangerine, Forest, Ocean or Amber palette. Android 12 and newer also offer wallpaper colors. The design takes inspiration from [Local Dream](https://github.com/xororz/local-dream). Icons and Compose components are drawn locally.

- **Agent** shows the current project, streaming conversation and task controls. Tap the list icon or task strip to see the plan and up to 80 recent tool calls. The running task stays accessible across tabs. Suggestions fill the composer and still require explicit trust to run.
- **Files** opens the shared workspace. Create files and folders, move or rename a path relative to the workspace root, or delete an entry. The text editor accepts UTF-8 files up to 256 KiB. **Импорт проекта** accepts a folder or ZIP into a new directory. **Экспорт** writes a new folder or a ZIP. **Чаты** opens saved sessions. **История** shows recent changes and available restore points.
- **Editor** holds one draft across section changes and rotation. Save or discard before starting a task or shell. Diff compares the buffer to its base text, a retained original or the current disk copy. Large rewrites are displayed as one changed region. Basic keyword, string and comment highlighting is limited to 65,536 characters and 4,000 spans. Share exports the current buffer through the system document picker.
- **Terminal** opens a trusted Bash session in the selected chat directory. It supports line input, persistent variables, merged output and Stop. There is no PTY, job control or full-screen terminal emulation. The last 32,768 characters of output stay in memory. Do not enter secrets. Bash owns the workspace write lock until the launcher confirms process shutdown. Leaving the tab does not stop Bash.
- **Models** lists installed copies. The single import button is also available after installation. Stop a running task or terminal before switching. Loading a different model unloads the current one. A failed load leaves its predecessors on disk. Unload before deleting a local copy. The original source documents are never deleted.

## Shared workspace and recovery in 0.7.0

- Trust is granted for one task or terminal launch. The Android runtime checks the selected working directory and disables automatic Qwen Code hooks so they cannot write before the Shell checkpoint. Importing and viewing documents do not start a project. PRoot runs trusted commands with app permissions. They may change other projects or use the network.
- Folder imports and exports skip `.git`, `node_modules`, `.venv`, `__pycache__`, `.pytest_cache` and `.gradle`. Remove those entries before ZIP import. The importer validates paths and stages a new directory without replacing projects. Exports omit links and special files. Interrupted exports may leave partial output.
- A read-only chat creates a journal entry without a workspace scan. ACP saves an original once per edited path before replacement. The first foreground Shell command waits for Android to confirm an incremental checkpoint. A refusal blocks execution. A Bash session, import, move, deletion or undo also requests a checkpoint. Exclusions match folder import. The limits for a full checkpoint are 128 MiB of included files, 10,000 entries, 1 MiB of path names and a 32 MiB disk reserve.
- Shell checkpoints inspect metadata across the included tree. Unchanged files can reuse private copies by content hash. Reliable change timestamps, inode, device, file mode and size enable reuse without reading file contents. A cold scan or a filesystem lacking a reliable stamp requires reading contents. The index and original copies are private, outside the working tree. A restore verifies the original content and checks for later changes before replacement.
- **Files → История** retains up to three restore points for operations with changes across chats. A read-only turn leaves them intact. Undo preserves conflicting files, nonempty directories and Git metadata. Manual text saves and new folders use separate editor operations. Links, special files, generated directories listed above, Linux settings and external effects are outside undo coverage.
- The Room journal records intent before launch, then results after process shutdown. An unconfirmed writer blocks further writes until a reboot can be verified. Recovery compares the saved snapshot with disk and marks the result unknown without repeating the command. Inspect the history and diff before undo. Delegated text writes require a matching read version for existing files and are limited to 4 MiB.
- Chat transcripts and plans stay with Qwen Code. A history action invokes its SessionService without loading a model or starting an interactive project. Android displays up to 48 recent text messages in memory and requests the actual session through ACP on the next prompt. A failed load offers a draft for review. Deleting a chat preserves project files, checkpoints and journal entries. Independent memories and diagnostic data are outside chat deletion.

Device checks for section 6 should cover a cross-project read and write with different project instructions, a rejected trust prompt, a second launch while Bash is busy, Stop during generation and Shell, process death after a write, reboot recovery, an intervening manual edit, and deletion of one chat without affecting another. Verify folder and ZIP round trips with Android document providers.

## Inference settings

Open **Models → Настройки** on the selected copy. Each copy keeps its own values. The MobiInfer temperature scale has four labels, Greedy (0), Focused (0.1–0.5), Balanced (0.6, default) and Creative (0.7–1.5). These are temperature ranges. No benchmark ranking is implied.

- Choose a context preset from 4K to 1M subject to model and RAM limits or enter a token count in increments of 1024. The running engine can further reduce the window. The chat counter shows the most recent local request's input tokens and the actual window.
- Enter the response limit, seed (including zero), Top K, Top P, Min P, repetition penalty or Qwen Code compaction percentage (1–99). Leave an optional field blank for automatic behavior. Qwen Code owns history compression. A smaller tool or remaining-window budget still wins. The Android-only initial overhead estimate is 15% of the window capped at 20,000 tokens. The output margin is 5%. These estimates need device validation.
- **Deep Thinking** also appears beside the composer when supported. The importer inspects the GGUF tool-use or default template. Supported templates can expose reasoning effort, preservation of earlier reasoning and a thinking budget within the output limit. MobiInfer renders the template and enforces the budget when its parser identifies the closing tag.
- **Uncensored** is opt-in for recognized external-expert Qwen4 and Qwen3.5 35B-A3B bundles. Saving with it enabled downloads a missing residual projection from the MobiInfer mirrors (Hugging Face or ModelScope) independently of the agent web setting. Android checks its size and SHA-256 before installation and again before loading. Scales are 1.0 and 1.5 respectively. Disabling restores the base model. The adapter stays in private storage for reuse. Agent permissions are unchanged.
- For bundles with a companion draft, keep **Авто** for native draft detection and dynamic expert loading or choose **Выкл.** to disable speculation. Keep upstream filenames. The loaded card reports the active draft family. A different chat triggers a native context reset before its first prompt. Resuming a saved chat restores ACP history, and consecutive prompts in one session can reuse matching KV prefixes.
- Qwen3-Coder uses the same local Qwen Code tool registry, permissions and workspace. The adapter validates call IDs and JSON arguments and withholds streaming calls until the finish frame and final stream marker. Support for generating valid tool calls depends on the weights and template.

Context initially requests 4096 tokens. The agent receives the effective size reported by the running engine. For external experts select a manual memory budget or let the app estimate one from physical RAM with a reserve. Elastic expert cache resizing, DMA pacing, Thinking when detected in the template, KV precision and opt-in disk snapshots are passed to MobiInfer. Changes to load-time settings reload an active model. Device limits and native policies may override preferences. KV snapshot use depends on the inference path. Snapshots can contain private conversation data.

## Resources and diagnostics in 0.6.0

Open **Models → Ресурсы и диагностика**. The monitor samples available memory, app RSS, CPU time, battery level and temperature, Android thermal status and free space. During agent or terminal work it also looks for the app's Linux process tree. CPU is expressed per core and can exceed 100%. Summed RSS can double count shared pages. Android can hide process data. Missing measurements, including NPU utilization, show **н/д**. The active backend and token rates are reported separately. KV storage and draft tensors are sampled by the inference worker and can lag by one update. Tensor size is distinct from resident RAM.

- Task summaries record the first successful ACP write, the first recognized direct test command with a confirmed zero exit status, sampled RSS peaks and thermal status. Short tests can finish between samples. These measurements do not certify the entire test suite.
- A model operation, terminal, undo and agent task take turns. Critical memory pressure or overheating schedules unloading after the task checkpoint. If process shutdown or the checkpoint cannot be verified, new work stays blocked. Review the journal and recovery instructions. Losing KV does not delete saved ACP chats.
- **DMA pacing** can change without reloading. The foreground preference selects Off or Hybrid. Background, shared-window and non-top activity states request Hybrid automatically. The monitor displays the actual native mode, including any device override.
- **Benchmark** uses the MobiInfer prompt, greedy decoding, thinking off and up to 64 generated tokens per pass. Choose the active configuration, a baseline without Draft (temporary reload when needed), or Off followed by Hybrid. Run full screen and let the device cool between comparisons. The two passes share the same process, so cache warming, heating and the process lifetime RSS high-water mark affect interpretation. Leaving full screen, severe heat or low memory can cancel a run. The test clears working KV and restores settings. If a reload fails, load the model again.
- **Runtime logs** shows a bounded in-memory event log. **Экспорт диагностики** adds device and runtime information, settings, request counters and the latest startup, model, import, task and benchmark summaries. Summaries are retained privately across restarts. Clearing events only clears the in-memory ring. By default neither chat content nor tool payloads are added. Optional process Logcat can contain personal data even after redaction. Review the preview before saving a TXT file through the Android picker.

### Import and upgrade limits

- Install over the previous version with the same signing key and package ID. The previous private `qwen4` directory is read in place. An existing 0.4.0 temperature preference is used for that copy. Do not clear application data.
- The importer reads GGUF metadata and tensor layouts, split indices and manifest entries. It recognizes Qwen architectures from MobiInfer, including Qwen3, Qwen3.5, Qwen4 and VL language weights. This agent uses text input. A projector in the directory does not enable image input. There is no conversion from SafeTensors.
- Import checks cannot prove weight authenticity, draft compatibility, tokenization quality or tool-calling accuracy. Use trusted sources. A single import must contain one main model. A draft alone cannot be imported as a chat model.
- The original MobiInfer metadata, split-file and manifest helpers are adapted from v0.5.16.1. JNI passes the draft preference to the existing native runtime.

### Host checks

From the repository root, set `JSON_JAR` to an org.json JVM jar and use Kotlin 2.3.10, Java 21, Node.js 24 and Python 3.

```bash
app=Android-App/MobiInfer-Android
src=$app/app/src/main/java/com/mobiinfer/demo
tools=$app/tools/linux-shell
kotlinc -cp "$JSON_JAR" "$src"/{LocalModelImport,LocalGgufParts,MoePackageVerify,GgufMetadataReader,GenerationSettings,ResidualAdapter}.kt "$tools"/{GgufBuilder,ModelImportTest,GenerationTest}.kt -d /tmp/qwen-import-checks
kotlin -cp "/tmp/qwen-import-checks:$JSON_JAR" com.mobiinfer.demo.ModelImportTestKt
kotlin -cp "/tmp/qwen-import-checks:$JSON_JAR" com.mobiinfer.demo.GenerationTestKt
(cd "$tools" && node --test test_bridge.mjs test_mobile.mjs && python3 -m unittest test_prepare test_qdev)
```

For the resource and benchmark checks also set `ANDROID_JAR` to the SDK 36 platform jar and `COROUTINES_JAR` to kotlinx-coroutines-core-jvm. The stand-ins under `benchmark-test` run only on the host.

```bash
cp="$JSON_JAR:$COROUTINES_JAR:$ANDROID_JAR"
kotlinc -cp "$cp" "$src"/{LocalModelImport,LocalGgufParts,MoePackageVerify,GgufMetadataReader,GenerationSettings,ResidualAdapter,ResourceMonitor,RuntimeLogBuffer,LocalBenchmark,BenchmarkReport}.kt "$tools/ResourceTest.kt" "$tools"/benchmark-test/*.kt -d /tmp/qwen-monitor
kotlin -cp "/tmp/qwen-monitor:$cp" com.mobiinfer.demo.ResourceTestKt
kotlin -cp "/tmp/qwen-monitor:$cp" com.mobiinfer.demo.BenchmarkTestKt
```

For optional offline reference checks pass the Qwen4 Jinja template, Qwen4 adapter and Qwen3.5 adapter paths to GenerationTestKt in that order. After installing and building the pinned Qwen Code workspace, run `npx vitest run src/core/mobiInferContentGenerator.test.ts src/core/mobiInferBudget.test.ts src/core/tokenLimits.test.ts` in `third_party/qwen-code/packages/core`.

On a physical device compare the same coding task with thinking off and on, then with the compatible adapter enabled. Check a two-tool edit, test failure and retry, Stop, chat resume after unloading and an unrelated new chat. Record effective context, active draft, peak RAM, time to passing tests and solved tasks. Host checks cannot establish device throughput or agent quality.

On a physical device test upgrade, import cancellation, one standalone Qwen GGUF, one external MoE package, switching, low-storage failure and a tool-using task after relaunch. Check that the selected model and effective context are used, that both copies survive a restart and that deleting a copy leaves its source intact.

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

Full APK and device validation are pending. Uninstalling or clearing app data removes local copies and workspace files. Export important projects separately.

Licenses and attribution are in LICENSE, THIRD_PARTY_NOTICES.md, licenses, Android-App/LICENSE and the individual dependency directories.
