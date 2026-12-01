#!/bin/bash
# Launch one laboratory run. Runs on the tesla host, not in the development container.
#
# The sequence follows the laboratory guide. Two things in it are not stylistic. The firecracker API is
# used rather than --config-file, because a config file boots the guest immediately and that races the key
# injection; the API lets the key be placed before the guest executes an instruction. And mmds-config is
# set before InstanceStart and names the interface, or the guest cannot see the data store even though the
# injection reported success.
#
#   launch.sh [--run <name>] [--image <path>] [--kernel <path>] [--vcpus 4] [--memory 8192]
#
# Teardown: the tap is per-run, so it goes when the guest stops.
set -eu

LAB=/srv/validation-lab
RUN_NAME=$(date +%Y%m%d-%H%M%S)
IMAGE=$LAB/images/bed.ext4
KERNEL=$LAB/images/vmlinux
VCPUS=4
MEMORY=8192
TAP=labtap0

while [ $# -gt 0 ]; do
  case "$1" in
    --run)    RUN_NAME="$2"; shift 2 ;;
    --image)  IMAGE="$2"; shift 2 ;;
    --kernel) KERNEL="$2"; shift 2 ;;
    --vcpus)  VCPUS="$2"; shift 2 ;;
    --memory) MEMORY="$2"; shift 2 ;;
    --tap)    TAP="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

RUN=$LAB/runs/$RUN_NAME
for f in "$IMAGE" "$KERNEL"; do
  [ -f "$f" ] || { echo "missing: $f" >&2; exit 1; }
done
mkdir -p "$RUN"
cd "$RUN"
echo "run directory: $RUN"

# The transcripts live beside the egress log, because the two are read together: a denied request in one
# is looked up in the other. Both are kept thirty days.
mkdir -p "$RUN/transcripts"

cleanup() {
  [ -n "${FC_PID:-}" ] && kill "$FC_PID" 2>/dev/null || true
  sudo validation-lab-tap del "$TAP" 2>/dev/null || true
  echo "torn down; the run is in $RUN"
}
trap cleanup EXIT

sudo validation-lab-tap add "$TAP" "$(id -u)"
firecracker --api-sock "$RUN/fc.sock" > "$RUN/firecracker.log" 2>&1 &
FC_PID=$!
for i in $(seq 1 50); do [ -S "$RUN/fc.sock" ] && break; sleep 0.1; done
[ -S "$RUN/fc.sock" ] || { echo "firecracker did not open its socket, see $RUN/firecracker.log" >&2; exit 1; }

api() {
  curl -fsS --unix-socket "$RUN/fc.sock" -X PUT "http://localhost$1" \
       -H 'Content-Type: application/json' -d "$2"
}

# init= names our own init, because a docker image has no PID 1 of its own. The console is the serial port,
# which is where the guest's shell appears.
api /boot-source "{\"kernel_image_path\":\"$KERNEL\",
  \"boot_args\":\"console=ttyS0 reboot=k panic=1 pci=off init=/sbin/lab-init\"}"
api /drives/rootfs "{\"drive_id\":\"rootfs\",\"path_on_host\":\"$IMAGE\",
  \"is_root_device\":true,\"is_read_only\":false}"
api /machine-config "{\"vcpu_count\":$VCPUS,\"mem_size_mib\":$MEMORY}"
api /network-interfaces/eth0 "{\"iface_id\":\"eth0\",\"host_dev_name\":\"$TAP\"}"
api /mmds/config '{"version":"V2","network_interfaces":["eth0"]}'

echo "putting the key in the data store before the guest can run"
sudo validation-lab-inject-key "$RUN/fc.sock"

api /actions '{"action_type":"InstanceStart"}'
echo "started. the guest console is firecracker's stdout, in $RUN/firecracker.log"
echo "the guest has no default route and no resolver; its only destination is the bridge proxy"
echo
echo "when the run ends, the evidence is:"
echo "  validation-lab-status                      the policy and the drop counters"
echo "  /var/log/validation-lab/squid-access.log   TCP_DENIED lines"
echo "  /var/log/validation-lab/nft-denied.log     every dropped packet's destination"
echo "  $RUN/transcripts                           put the model transcripts here"
wait "$FC_PID"
