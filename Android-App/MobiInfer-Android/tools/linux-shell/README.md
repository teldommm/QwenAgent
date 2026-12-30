# Embedded Android development environment

## Packaging

Gradle runs `prepare.py` to build the ARM64 launcher, PRoot and loader with the NDK. Docker Buildx compiles Qwen Code from the local `qwen_src` context on Node.js 24 and copies the resulting distribution into the ARM64 Alpine 3.25.1 image. The build host must support execution of Linux ARM64 containers.

The image cache is under `caches/mobi-linux-shell` in the Gradle user home. Changes to Qwen Code sources, Dockerfile, bridge or runtime manifests affect its key. The first preparation needs network access. The runtime installer checks the compressed image digest and available space before extracting indexed entries into a staging directory. A new image version replaces the old root after extraction. Leave enough room for both versions during upgrades. The 128 MiB reserve is an estimate.

## Runtime inventory

| Purpose | Included tools |
| --- | --- |
| Shell and files | BusyBox, Bash, GNU core utilities, Git, ripgrep, fd, diff, patch |
| Python | CPython, pip, virtualenv, pytest, Ruff, Black |
| JavaScript | Node.js, npm, TypeScript, ESLint, Prettier |
| Native builds | GCC, G++, musl headers, Make, CMake, Ninja |
| Data and transfer | SQLite, jq, curl, wget, zip, unzip, tar, gzip |
| Analysis and plotting | NumPy, pandas, Matplotlib, Pillow, SymPy |
| HTTP and web applications | Requests, HTTPX, Beautiful Soup, lxml, Pydantic, FastAPI, Uvicorn, Flask |
| Documents and configuration | openpyxl, python-docx, pypdf, ReportLab, PyYAML |

The Python packages above include pytest. Matplotlib uses the headless Agg backend. OpenBLAS and OpenMP default to one thread. Use the system Python for bundled libraries or create a project environment with access to them.

```sh
cd /workspace/projects
virtualenv --no-download --system-site-packages .venv
. .venv/bin/activate
```

The Python wheel directory is `/opt/offline-packages`. For additional compatible local wheels use `python -m pip install --no-index --find-links=/workspace/downloads PACKAGE` inside a virtual environment. Alpine uses musl. Wheels built only for glibc may be incompatible. The image does not include a complete offline mirror.

## Version management

- `runtime/alpine.lock` pins direct aarch64 packages from the Alpine 3.25 main and community repositories. Transitive Alpine dependencies are resolved when the image is built. Mirrors can retire old revisions. Update the tracked pins together when upgrading.
- `runtime/package-lock.json` locks ESLint and its npm dependency tree. The build uses npm ci with lifecycle scripts disabled.
- `runtime/requirements.txt` pins the python-docx wheel by version and SHA-256. Alpine supplies lxml and typing extensions.
- The image stores installed inventories under `/opt/runtime/packages.txt` and `/opt/runtime/python-packages.txt`. Preserve the source archives, license notices and build instructions for the actual shipped versions before public distribution.

## Execution and permissions

The application binds persistent private directories to `/workspace` and `/home/agent`. All chats share project files. The image also provides `/opt/skills` and `/opt/templates`. The model is loaded separately by MobiInfer.

Before ACP startup, `bridge.mjs` reads a per-session bearer from stdin. The CLI uses a placeholder environment value for provider selection. The Android generator uses a dedicated fetch function restricted to POST requests to the local IPv4 loopback endpoint at `/v1/chat/completions`. Redirects are rejected. The generator expects a finish reason and a final SSE completion marker. Requests accept cancellation and have a ten-minute deadline. The V8 old-space budget is 768 MiB. It does not cap total process memory.

Web search and page retrieval are optional per session and depend on network availability and provider configuration. Disabling them does not prevent sockets, external programs or other HTTP clients from accessing the network. PRoot does not sandbox commands against the Android app's own data. Only open trusted projects.
