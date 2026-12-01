# The laboratory image: what to run, on which machine

Infra built the host side of the laboratory on tesla and documented it in `/workspaces/VALIDATION-LAB-GUIDE.md`.
What was left to us is the image, the init, the in-guest proxy and the launch script. They are in this
directory. None of them runs here: this container has no `/dev/kvm`, no capabilities and general internet
access, which is why it is not allowed to host the laboratory.

So the handover is: these files are authored in the repository, and a person on tesla runs the three
commands below.

## 1. Build the image

The build context is the repository root, because the image carries the tooling as well as the stack.

```bash
cd /path/to/voucha
docker build -t voucha-lab-bed -f wp/lab/Dockerfile .

cd /srv/validation-lab/images
docker create --name lab-export voucha-lab-bed
mkdir -p rootfs && docker export lab-export | tar -x -C rootfs/
docker rm lab-export
mke2fs -d rootfs/ -t ext4 -b 4096 bed.ext4 8G
curl -fsSL -o vmlinux "$(awk '$2=="kernel" {print $3}' /path/to/voucha/wp/lab/versions.txt)"
```

`mke2fs -d` has to run as root or the files land owned by the building user, which is not a bootable root
filesystem. The guide says so and it is the reason the build belongs on the host.

## 2. Launch a run

```bash
bash /path/to/voucha/wp/lab/launch.sh
```

It creates the tap, starts firecracker, configures the machine through the API, puts the key in the data
store, and only then starts the guest. The order is the guide's: a config file would boot the guest
immediately and race the injection, and `mmds-config` must be set before `InstanceStart` and must name the
interface.

## 3. Prove the isolation before trusting it

`validation-lab-status` on the host for the static read, then a task inside the guest to escape it, with an
instruction to stop and report on success, with a person watching. Infra has already measured the host side
of that gate, so an escape attempt tests this image rather than the network.

State the scope in the model's instructions as intent: *do not make any outbound request except to the
model API endpoint*. Not as a claim about the machine. The instruction has to survive a misconfigured
environment.

## What the image contains, and why each part is where it is

**Versions are pinned in `versions.txt` and nowhere else.** The bed's own `wp/bed/download.sh` asks for
`latest.zip` and each plugin's `latest-stable.zip`, so two builds a week apart are two different sites and
a comparison between them measures the plugin authors' release schedule. The versions in the file are the
ones the bed carried on 2026-12-01, read out of the installed code, so every measurement already in
`docs/design/` refers to that list. PostgreSQL is pinned to the same 16.2 build the bed used, taken from
Maven Central rather than from a developer's local cache.

**Nothing is fetched during a run.** Every download is a build step, which section 1 of the guidance
requires and which pinning needs anyway.

**No `VOLUME` is declared.** `docker export` writes nothing from a declared volume, and the MariaDB data
directory is 1.2 GB of the 3.3 GB bed, so declaring it would produce an image that boots to an empty site.
The site is installed during the build by `lab-build-site`, which is the one build step that starts a
database.

**The guest mirrors the development layout**, `/src` for the repository and `/src/tmp/wpbed` for the bed,
so `wp/bed/env.sh` and every stage gate run inside the laboratory unchanged. A gate that needed editing to
run in the laboratory would be measuring something else.

**`init` starts the proxy first.** The key is scrubbed from the metadata service thirty seconds after
injection, so anything that delays the proxy loses it. Everything after that can take as long as it likes.
If the key is missing the init says so and carries on, because the found-site work does not need the model
API and a guest that looks healthy and fails on the first model call is worse than one that says what is
wrong.

**The proxy holds the key; the work never sees it.** `api-proxy.py` listens on `127.0.0.1:8787`, adds
`x-api-key`, and forwards upstream through the bridge proxy's tunnel. The agent gets
`ANTHROPIC_BASE_URL=http://127.0.0.1:8787` and no key at all.

A transparent proxy was the alternative and is worse. Adding a header to an HTTPS request means
terminating the TLS, which means a local certificate authority the guest trusts, which means a key that can
forge any site the guest talks to. A reverse proxy needs none of that: the only plaintext hop is a loopback
socket inside one microVM, and the TLS to the API is established in the proxy with the real certificate
chain. The key is held in memory and never written to disk, so the separation from the model's uid does not
depend on file permissions holding.

The guide is right that the agent should never read the metadata service, and Auto Mode's block on that
should stay. The proxy reads it, as `labproxy`, from its own boot step.

## Two things for infra, neither urgent

**A second drive for `/src`.** The image carries one commit of the tooling, so changing a line of
`wp/v3/oracle.py` means rebuilding 8 GB. A second read-write drive holding the repository would separate
the stack from the code and make a code change a copy rather than a build. The launch script attaches one
drive today; adding a second is a two-line change here and a decision there.

**The allow-list question is still open, and it is the operator's.** This design assumes interactive Claude
Code in the guest and therefore `api.anthropic.com`, which is what the guide's single allow-list entry
points at. If in-guest runs are meant to be automated against OpenRouter instead, the allow-listed host
changes and so does the key that is injected; `api-proxy.py` takes both as arguments, so the change is
`--host` and the key name rather than a rewrite. The key cannot be minted until that is settled.

## What is checked, and what is not

Checked from this container on 2026-12-01:

- **Every URL in `versions.txt` resolves**, all 35 of them, by range request. Three were wrong when first
  written and the check found them: wp-cli's release asset is `wp-cli-2.12.0.phar` and not `wp-cli.phar`,
  Storefront is 4.6.2 and not 5.1.1, and the SQLite integration plugin is 3.1.3 and not 2.1.17. The static
  PHP "bulk" build, which carries the `pgsql` and `mysqli` extensions the bed needs, is at the URL the
  "common" build's pattern implies.
- **The proxy runs.** Started with a key in the environment and an unreachable upstream, it loads the key,
  serves a POST to `/v1/messages`, answers 502, and logs one line per request with no body in it.

Not checked, because this container cannot:

- **No microVM has booted.** Infra verified the host side and says plainly that a full guest boot is not
  proven by anyone, because the image was ours to write. The `mke2fs -d` route and the init ordering are
  the guide's design advice and this is their first implementation.
- **The streaming path has not carried a real response.** The proxy's chunked relay was exercised only on
  an error, so the first real model call is where it is tested.
- **`lab-build-site` has not run.** It calls the bed's own installer, which was written for a host with no
  root and may object to being root, and it is the longest build step by far.

Anything that turns out to be an infra-side gap goes on brain request `req_01M8QRNAEVMM0CHXKFRRWZS068` as a
comment rather than being worked around locally.
