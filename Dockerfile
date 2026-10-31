# Telamon-generated Dockerfile for voucha
# Stages: base → claude (development with Claude Code)

ARG JAVA_VERSION=21
ARG UID=1000
ARG GID=1000

# ==============================================================================
# BASE - Clojure (JVM) development environment
# ==============================================================================
FROM eclipse-temurin:${JAVA_VERSION}-jdk-jammy AS base

ARG UID=1000
ARG GID=1000

SHELL ["/bin/bash", "-o", "pipefail", "-c"]

ENV DEBIAN_FRONTEND=noninteractive

# System packages
# rlwrap gives the `clj` REPL line editing; the rest are the telamon base utils.
RUN apt-get update && apt-get install --no-install-recommends -y \
    curl \
    ca-certificates \
    git \
    openssh-client \
    vim \
    less \
    unzip \
    zip \
    rlwrap \
    && rm -rf /var/lib/apt/lists/*

# ---- dev/Dockerfile.base.local (project-owned, spliced in by telamon: runs as
# ---- root, after the system packages, before the dev user exists) ----
# Graphviz, for `bin/render-diagrams`: the state diagrams in docs/diagrams/ and the
# site, rendered with PlantUML over `dot`.
RUN apt-get update && apt-get install --no-install-recommends -y graphviz \
    && rm -rf /var/lib/apt/lists/*

# The P language toolchain (https://p-org.github.io/P/), for checking the
# models `voucha export-model` writes: `p compile`, `p check`. P is a .NET
# global tool pinned to the .NET 8 SDK, from Microsoft's Ubuntu 22.04 feed; its
# compiler also needs a Java 11+ runtime, which the Temurin base provides.
# The tool itself is installed per user below, since dotnet puts global tools
# under the installing user's home.
RUN curl -fsSL -o /tmp/packages-microsoft-prod.deb \
        https://packages.microsoft.com/config/ubuntu/22.04/packages-microsoft-prod.deb \
    && dpkg -i /tmp/packages-microsoft-prod.deb \
    && rm /tmp/packages-microsoft-prod.deb \
    && apt-get update && apt-get install --no-install-recommends -y dotnet-sdk-8.0 \
    && rm -rf /var/lib/apt/lists/*
ENV DOTNET_CLI_TELEMETRY_OPTOUT=1 \
    DOTNET_NOLOGO=1
# ---- end dev/Dockerfile.base.local ----



# sops + age — decrypt the project-scoped secrets store (secrets.sops.json)
# for the `secret` CLI the private-cli layer installs. The per-project age key
# is mounted at ~/.config/sops/age/keys.txt (see compose). Same leg as the
# django-app template; jammy ships `age` in universe.
ARG SOPS_VERSION=3.9.4
RUN apt-get update && apt-get install --no-install-recommends -y age \
    && ARCH=$(dpkg --print-architecture) \
    && curl -fsSLo /usr/local/bin/sops \
        "https://github.com/getsops/sops/releases/download/v${SOPS_VERSION}/sops-v${SOPS_VERSION}.linux.${ARCH}" \
    && chmod 0755 /usr/local/bin/sops \
    && rm -rf /var/lib/apt/lists/*


# Official Clojure CLI (deps.edn / tools.build tooling). Installs `clojure`
# and `clj` into /usr/local/bin. Pinned via CLOJURE_VERSION for reproducible
# builds; bump the ARG to upgrade.
ARG CLOJURE_VERSION=1.12.0.1530
RUN curl -fsSL -O https://github.com/clojure/brew-install/releases/download/${CLOJURE_VERSION}/linux-install.sh \
    && chmod +x linux-install.sh \
    && ./linux-install.sh \
    && rm linux-install.sh \
    && clojure --version

# Create non-root user
RUN groupadd -g ${GID} dev \
    && useradd -m -u ${UID} -g ${GID} -s /bin/bash dev \
    && echo 'dev ALL=(ALL) NOPASSWD: ALL' >> /etc/sudoers

USER dev
WORKDIR /home/dev

# Shell environment setup
ENV BASH_ENV=/home/dev/.bash_env
RUN touch "$BASH_ENV" && echo '. "$BASH_ENV"' >> "$HOME/.bashrc"

# Warm the Clojure dep cache location; deps resolve on first `clojure` run.
ENV CLJ_CONFIG=/home/dev/.clojure

WORKDIR /src

CMD ["bash"]

# ==============================================================================
# CLAUDE - Development + Claude Code for LLM-assisted work
# ==============================================================================
FROM base AS claude

# ---- dev/Dockerfile.claude.local (project-owned, spliced in by telamon: runs
# ---- as the dev user at the start of the claude stage, HOME=/home/dev) ----
# The TLA+ tools (TLC, the exhaustive model checker), for `voucha prove`: one jar.
RUN mkdir -p "$HOME/.local/opt/tla" \
    && curl -fsSL -o "$HOME/.local/opt/tla/tla2tools.jar" \
        https://github.com/tlaplus/tlaplus/releases/latest/download/tla2tools.jar \
    && echo 'export TLA2TOOLS_JAR="$HOME/.local/opt/tla/tla2tools.jar"' >> "$BASH_ENV" \
    && java -cp "$HOME/.local/opt/tla/tla2tools.jar" tlc2.TLC -h >/dev/null 2>&1 || true

# Apalache (the symbolic checker and the induction check behind `voucha prove --inductive`):
# a Scala distribution with Z3 bundled, needing a JDK 17 or later, which the base provides.
ARG APALACHE_VERSION=0.62.4
RUN mkdir -p "$HOME/.local/opt/apalache" \
    && curl -fsSL -o /tmp/apalache.tgz \
        "https://github.com/apalache-mc/apalache/releases/download/v${APALACHE_VERSION}/apalache-${APALACHE_VERSION}.tgz" \
    && tar xzf /tmp/apalache.tgz -C "$HOME/.local/opt/apalache" \
    && rm /tmp/apalache.tgz \
    && echo "export APALACHE_MC=\"$HOME/.local/opt/apalache/apalache-${APALACHE_VERSION}/bin/apalache-mc\"" >> "$BASH_ENV" \
    && "$HOME/.local/opt/apalache/apalache-${APALACHE_VERSION}/bin/apalache-mc" version

# The P tool, for the dev user: `p` lands in ~/.dotnet/tools.
RUN dotnet tool install --global P \
    && echo 'export PATH="$HOME/.dotnet/tools:$PATH"' >> "$BASH_ENV" \
    && "$HOME/.dotnet/tools/p" --version
# ---- end dev/Dockerfile.claude.local ----


# Node.js via nvm (for Claude Code)
ENV NODE_VERSION=24.11.1
ENV NVM_DIR=/home/dev/.nvm

RUN curl -o- https://raw.githubusercontent.com/nvm-sh/nvm/v0.40.3/install.sh | bash \
    && . $NVM_DIR/nvm.sh \
    && nvm install $NODE_VERSION \
    && nvm alias default $NODE_VERSION

RUN echo 'export NVM_DIR="$HOME/.nvm"' >> "$BASH_ENV" \
    && echo '[ -s "$NVM_DIR/nvm.sh" ] && . "$NVM_DIR/nvm.sh"' >> "$BASH_ENV"

# Install Claude Code natively
RUN curl -fsSL https://claude.ai/install.sh | bash \
    && echo 'export PATH="$HOME/.local/bin:$PATH"' >> "$BASH_ENV"

# Git configuration
# Guarded on the key existing: $BASH_ENV is sourced by every non-interactive
# bash, including `RUN` steps. The key is bind-mounted at RUNTIME, so at build
# time an unguarded hint makes ssh warn "Identity file ... not accessible" on
# every git+ssh install before falling back to the forwarded build agent --
# which is what should authenticate the build. `if` rather than `&&` so a
# missing key still leaves the sourced file's exit status 0.
RUN echo 'if [ -f /home/dev/.ssh/id_ed25519 ]; then git config --global core.sshCommand "ssh -i /home/dev/.ssh/id_ed25519"; fi' >> "$BASH_ENV" \
    && echo 'git config --global --add safe.directory /src' >> "$BASH_ENV"

# ------------------------------------------------------------------------------
# tulisalama platform toolbelt (shared include: templates/_shared/private-cli.j2)
#
# Installs the tulisalama-tools meta-package — `secret`, `brain-cli` and the
# forge-generic `issues` CLI — over git+ssh from the tulisalama Gitea. The
# compose file forwards the build key (build.ssh); see the compose template.
#
# Two legs, because base images differ in Python:
#  * python >= 3.12 present (python:* bases): plain pip install; entry points
#    land on the image's PATH (venv or /usr/local/bin).
#    PIP_BREAK_SYSTEM_PACKAGES is for PEP-668 guards; older pips ignore it.
#  * anything older (bookworm 3.11, jammy 3.10 aptts): uv with a MANAGED
#    CPython 3.12 — brain-cli's floor is >=3.12, and jammy's pip 22 even
#    builds PEP-621 projects as metadata-less "UNKNOWN", silently. Each tool
#    is installed separately because uv exposes only the primary package's
#    entry points. Tool venvs + the interpreter live under /opt so the
#    non-root dev user can execute them (not under /root, mode 700).
#
# PRIVATE_CLI_BUST busts only this layer, so the @main installs refresh on
# rebuild rather than caching forever; `tl build` sets it to the day's UTC
# date. Include this at the END of a claude stage whose runtime user is `dev`.
# ------------------------------------------------------------------------------
USER root
ARG PRIVATE_CLI_BUST=static
RUN --mount=type=ssh set -eux \
    && echo "private-cli cache: ${PRIVATE_CLI_BUST}" \
    && { command -v git && command -v ssh-keyscan && command -v curl; } >/dev/null 2>&1 \
       || { apt-get update \
            && apt-get install --no-install-recommends -y \
                 git openssh-client ca-certificates curl \
            && rm -rf /var/lib/apt/lists/*; } \
    && mkdir -p /root/.ssh \
    && ssh-keyscan -p 2222 git.tulisalama.com >> /root/.ssh/known_hosts 2>/dev/null \
    && if python3 -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 12) else 1)' 2>/dev/null; then \
         PIP_BREAK_SYSTEM_PACKAGES=1 python3 -m pip install --no-cache-dir \
             "git+ssh://git@git.tulisalama.com:2222/tulisalama-tools/tulisalama-tools.git@main"; \
       else \
         curl -LsSf https://astral.sh/uv/install.sh | env UV_INSTALL_DIR=/usr/local/bin sh \
         && for repo in tulisalama-tools/tulisalama-tools secret/secret brain/brain-cli; do \
              env UV_TOOL_DIR=/opt/uv-tools \
                  UV_PYTHON_INSTALL_DIR=/opt/uv-python \
                  UV_TOOL_BIN_DIR=/usr/local/bin \
                  uv tool install --python 3.12 \
                  "git+ssh://git@git.tulisalama.com:2222/${repo}.git@main"; \
            done; \
       fi \
    && printf '#!/bin/sh\n# secret finds its store relative to cwd; the project is always at /src\nexport SECRETS_FILE="${SECRETS_FILE:-/src/secrets.sops.json}"\nexec secret exec BRAIN_API_TOKEN -- brain-cli "$@"\n' \
        > /usr/local/bin/brain \
    && chmod 0755 /usr/local/bin/brain
USER dev
CMD ["bash"]