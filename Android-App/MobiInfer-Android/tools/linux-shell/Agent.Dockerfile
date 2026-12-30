FROM --platform=$BUILDPLATFORM node:24-bookworm AS compiler
WORKDIR /src
ENV QWEN_SKIP_PREPARE=1 CI=true HUSKY=0
COPY --from=qwen_src / ./
RUN corepack enable && corepack pnpm install --frozen-lockfile && \
    npm run build && npm run bundle && \
    cp scripts/cli-entry.js LICENSE package.json dist/ && chmod 755 dist/cli-entry.js

FROM scratch AS runtime
ADD alpine.tar.gz /
COPY --from=compiler /src/dist/ /opt/qwen-code/
COPY bridge.mjs /opt/bridge.mjs
RUN apk add --no-cache nodejs npm git ripgrep python3 bash coreutils diffutils patch curl ca-certificates make gcc g++ musl-dev linux-headers cmake ninja jq py3-pip && \
    node -e 'if (+process.versions.node.split(".")[0] < 22) process.exit(1)' && \
    mkdir -p /opt/qwen-code /home/agent/.qwen /usr/local/bin /proc /sys /dev /tmp && \
    ln -s ../../../opt/qwen-code/cli-entry.js /usr/local/bin/qwen && \
    mkdir -p /opt/runtime && apk info -v > /opt/runtime/packages.txt
FROM scratch
COPY --from=runtime / /
