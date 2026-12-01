# The laboratory image: the WordPress bed, with everything it needs already in it.
#
# Built on the tesla host, exported with `docker export` and turned into an ext4 root filesystem. The build
# context is the repository root, not this directory, because the image carries the tooling:
#
#   docker build -t voucha-lab-bed -f wp/lab/Dockerfile .
#
# See wp/lab/README.md for the rest of the sequence.
#
# Three rules shape this file, and each comes from somewhere.
#
# Nothing is fetched during a run. Section 1 of Anthropic's guidance says tools, packages and dependencies
# are installed before the run starts. Every download is here, at a version named in versions.txt.
#
# No VOLUME is declared. `docker export` writes nothing from a declared volume, and the MariaDB data
# directory is 1.2 GB of the 3.3 GB bed: declaring it would produce an image that boots to an empty site.
#
# The guest mirrors the development layout, /src for the repository and /src/tmp/wpbed for the bed, so that
# wp/bed/env.sh and every stage gate run inside the laboratory without a change. A gate that needs editing
# to run in the laboratory is a gate measuring something else.

FROM debian:bookworm-20251117-slim

# What MariaDB, PostgreSQL and the static PHP need from the system, and nothing else. unzip and curl are
# build tools; they stay because the found-site import in V2 needs to unpack an archive inside the guest.
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      ca-certificates curl unzip xz-utils libaio1 libnuma1 libncurses6 libtinfo6 libreadline8 \
      libssl3 libicu72 iproute2 iputils-ping python3 python3-minimal procps less vim-tiny \
    && rm -rf /var/lib/apt/lists/*

ARG BED=/src/tmp/wpbed
COPY wp/lab/versions.txt /tmp/versions.txt

# --- the stack ------------------------------------------------------------------------------------------
# Read from versions.txt rather than repeated here, so the pinning has one home. A download that 404s
# fails the build, which is the behaviour wanted: a version that has been pulled from the archive should
# stop the build rather than quietly become a different version.
RUN set -eu; mkdir -p $BED/dl $BED/run $BED/data $BED/lib; cd $BED/dl; \
    url() { awk -v k="$1" '$1=="component" && $2==k {print $3}' /tmp/versions.txt; }; \
    curl -fsSL -o php.tar.gz      "$(url php)"; \
    curl -fsSL -o mariadb.tar.gz  "$(url mariadb)"; \
    curl -fsSL -o postgres.jar    "$(url postgres)"; \
    curl -fsSL -o wordpress.zip   "$(url wordpress)"; \
    curl -fsSL -o wp-cli.phar     "$(url wpcli)"; \
    mkdir -p $BED/php-bulk && tar -xzf php.tar.gz -C $BED/php-bulk && \
      find $BED/php-bulk -name php -type f -exec mv {} $BED/php-bulk/php \; ; \
    mkdir -p $BED/mariadb && tar -xzf mariadb.tar.gz -C $BED/mariadb --strip-components=1; \
    mkdir -p $BED/pg && cd $BED/pg && unzip -q -o $BED/dl/postgres.jar 'postgres-linux-x86_64.txz' && \
      tar -xJf postgres-linux-x86_64.txz && rm -f postgres-linux-x86_64.txz; \
    cd $BED/dl && cp wp-cli.phar $BED/wp-cli.phar; \
    $BED/php-bulk/php -v && $BED/mariadb/bin/mariadbd --version && $BED/pg/bin/postgres --version

# --- WordPress, its theme and its plugins --------------------------------------------------------------
RUN set -eu; cd $BED/dl; \
    mkdir -p $BED/www && unzip -q wordpress.zip -d /tmp/wp && cp -a /tmp/wp/wordpress/. $BED/www/ && rm -rf /tmp/wp; \
    mkdir -p $BED/www/wp-content/plugins $BED/www/wp-content/themes $BED/www/wp-content/mu-plugins; \
    awk '$1=="theme"  {print $2" "$3}' /tmp/versions.txt | while read -r slug ver; do \
      curl -fsSL -o "theme-$slug.zip" "https://downloads.wordpress.org/theme/$slug.$ver.zip"; \
      unzip -q -o "theme-$slug.zip" -d $BED/www/wp-content/themes; done; \
    awk '$1=="plugin" {print $2" "$3}' /tmp/versions.txt | while read -r slug ver; do \
      curl -fsSL -o "plugin-$slug.zip" "https://downloads.wordpress.org/plugin/$slug.$ver.zip"; \
      unzip -q -o "plugin-$slug.zip" -d $BED/www/wp-content/plugins; done; \
    mkdir -p $BED/sqlite-di && cp -a $BED/www/wp-content/plugins/sqlite-database-integration \
      $BED/sqlite-di/sqlite-database-integration

# --- the repository, and the site built from it ---------------------------------------------------------
# Copied rather than mounted, because a run mounts nothing. The image therefore carries one commit of the
# tooling, and a code change means a rebuild; README.md says why a second drive is the answer if that
# starts to hurt.
COPY wp   /src/wp
COPY docs /src/docs

# The site is installed during the build. An install needs MariaDB running and a visitor's request should
# not pay for work the image could have done, so this is the one place where the build starts a database.
RUN chmod +x /src/wp/lab/lab-build-site && /src/wp/lab/lab-build-site

# --- the users -----------------------------------------------------------------------------------------
# Two unprivileged users, and the separation between them is the one thing in this file that is a security
# control rather than a convenience. labproxy holds the model API key; lab is the uid the model work runs
# as and cannot read it. The key is never written to disk at all, so there is no file for lab to fail to
# read, but the split stands in case that ever changes.
RUN useradd --system --no-create-home --shell /usr/sbin/nologin labproxy \
    && useradd --create-home --shell /bin/bash lab \
    && chown -R lab:lab /src

COPY wp/lab/init /sbin/lab-init
COPY wp/lab/api-proxy.py /usr/local/sbin/lab-api-proxy
RUN chmod +x /sbin/lab-init /usr/local/sbin/lab-api-proxy

# Firecracker boots straight into init=, so this is never used by the laboratory. It is here so the image
# can be run under docker to check the site comes up, which is a faster loop than booting a microVM.
CMD ["/sbin/lab-init"]
