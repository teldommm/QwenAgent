FROM scratch AS runtime
ADD alpine.tar.gz /
COPY qwen.tgz /tmp/qwen.tgz
COPY bridge.mjs /opt/bridge.mjs
RUN apk add --no-cache nodejs npm git ripgrep python3 bash coreutils diffutils patch curl ca-certificates make gcc g++ musl-dev linux-headers cmake ninja jq py3-pip && \
    node -e 'if (+process.versions.node.split(".")[0] < 22) process.exit(1)' && \
    mkdir -p /opt/qwen-code /home/agent/.qwen /usr/local/bin /proc /sys /dev /tmp && \
    tar -xzf /tmp/qwen.tgz -C /opt/qwen-code --strip-components=1 && \
    rm /tmp/qwen.tgz && \
    ln -s ../../../opt/qwen-code/cli-entry.js /usr/local/bin/qwen && \
    mkdir -p /opt/runtime && apk info -v > /opt/runtime/packages.txt
FROM scratch
COPY --from=runtime / /
