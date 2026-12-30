FROM --platform=$BUILDPLATFORM node:24-bookworm AS compiler
WORKDIR /src
ENV QWEN_SKIP_PREPARE=1 CI=true HUSKY=0
COPY --from=qwen_src / ./
RUN corepack enable && corepack pnpm install --frozen-lockfile && \
    npm run build && npm run bundle && \
    cp scripts/cli-entry.js LICENSE package.json dist/ && chmod 755 dist/cli-entry.js

FROM scratch AS base
ADD alpine.tar.gz /
COPY --from=compiler /src/dist/ /opt/qwen-code/
COPY bridge.mjs /opt/bridge.mjs
COPY runtime/ /opt/runtime/
WORKDIR /opt/runtime
ARG PROFILE=full
RUN printf '%s\n' https://dl-cdn.alpinelinux.org/alpine/v3.25/main https://dl-cdn.alpinelinux.org/alpine/v3.25/community > /etc/apk/repositories && \
    case "$PROFILE" in \
      minimal) packages='bash|busybox|nodejs|git|ripgrep|curl|ca-certificates|python3' ;; \
      compiler) packages='bash|busybox|nodejs|git|ripgrep|curl|ca-certificates|python3|gcc|musl-dev|linux-headers' ;; \
      full) packages='.*' ;; *) exit 2 ;; esac && \
    apk add --no-cache $(grep -E "^($packages)=" alpine.lock) && \
    mkdir -p /opt/skills /opt/templates /opt/offline-packages /home/agent/.qwen /usr/local/bin /proc /sys /dev /tmp && \
    ln -s ../../../opt/qwen-code/cli-entry.js /usr/local/bin/qwen && \
    chmod 755 /opt/runtime/qdev && ln -s ../../../opt/runtime/qdev /usr/local/bin/qdev && \
    echo "$PROFILE" > profile && apk info -v > packages.txt
RUN if [ "$PROFILE" = full ]; then \
    npm ci --omit=dev --ignore-scripts --no-audit --no-fund --cache=/tmp/npm-cache && \
    rm -rf /tmp/npm-cache && \
    ln -s ../../../opt/runtime/node_modules/eslint/bin/eslint.js /usr/local/bin/eslint && \
    python3 -m pip download --only-binary=:all: --no-cache-dir --no-deps --require-hashes -r requirements.txt -d /opt/offline-packages && \
    python3 -m pip install --no-index --no-cache-dir --no-deps --require-hashes --no-compile \
        --find-links=/opt/offline-packages --target="$(python3 -c 'import sysconfig; print(sysconfig.get_path("purelib"))')" -r requirements.txt && \
    python3 -m pip freeze --all > python-packages.txt || exit 1; fi
FROM scratch
COPY --from=base / /
