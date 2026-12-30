#!/usr/bin/env bash
# Grows the runner's swap before a native build.
#
# After the analysis 9,800 to 10,300 MB of the builder's objects stay in use, and the builder takes
# about 3 GB more outside its heap. So on a 16 GB runner the build's own settings belong to the swap:
#   native-image-xmx=13g             a larger heap leaves too little of the runner outside it.
#   -J-XX:MaxNewSize=2g              by default a third of the heap is the young generation. The old one
#                                    then holds 8,875 MB at 13g and 9,557 MB at 14g, which is less than
#                                    what is in use, so every collection is a full one. With a young
#                                    generation of 2 GB it holds 11,264 MB.
#   -J-XX:+UseCompactObjectHeaders   smaller objects.
#   -H:DeadlockWatchdogInterval=20   the watchdog stops a build that shows no progress for 10 minutes by
#                                    default. Building the universe shows none and took 1 to 5 minutes,
#                                    depending on the runner. 20 is still under every job's time limit.
# Swap takes the overflow outside the heap instead of the runner going down.
#
# Measured on 2026-12-30, full builds: at 14g without MaxNewSize arm64 ended when the build watchdog
# saw no progress for ten minutes. At 13g without it arm64 passed, with 34 percent of the time in GC.
# With these settings arm64 and amd64 passed, with 12 and 13 percent, at a peak RSS of 14.0 GiB of the
# runners' 15.6 and 15.3. The runners differ in speed: arm64 took 19 minutes, amd64 15.
#
# Best effort: it never fails the job. Usage: native-build-swap.sh [target-gib], default 8.
set -uo pipefail

target_gib="${1:-8}"
# The x64 runners mount a large temporary disk at /mnt; elsewhere the swap file goes on the root disk.
if [ -d /mnt ] && mountpoint -q /mnt; then
  swapfile=/mnt/native-build.swap
else
  swapfile=/native-build.swap
fi

current_kib=$(awk '/^SwapTotal:/ {print $2}' /proc/meminfo)
want_kib=$((target_gib * 1024 * 1024))
echo "Memory before: $(awk '/^MemTotal:/ {print $2}' /proc/meminfo) KiB RAM, ${current_kib} KiB swap"
if [ "${current_kib}" -ge "${want_kib}" ]; then
  echo "Swap already at least ${target_gib} GiB."
  exit 0
fi

# Keep 12 GiB of the disk for the build itself (Maven repository, native-image output, Docker).
dir=$(dirname "${swapfile}")
free_kib=$(df -Pk "${dir}" | awk 'NR == 2 {print $4}')
add_kib=$((want_kib - current_kib))
room_kib=$((free_kib - 12 * 1024 * 1024))
if [ "${room_kib}" -lt "${add_kib}" ]; then
  add_kib=${room_kib}
fi
if [ "${add_kib}" -lt $((1024 * 1024)) ]; then
  echo "::warning title=native build swap::Only ${free_kib} KiB free on ${dir}; swap left at ${current_kib} KiB."
  exit 0
fi

add_mib=$((add_kib / 1024))
if sudo fallocate -l "${add_mib}M" "${swapfile}" 2>/dev/null \
  || sudo dd if=/dev/zero of="${swapfile}" bs=1M count="${add_mib}" status=none; then
  sudo chmod 600 "${swapfile}" \
    && sudo mkswap "${swapfile}" >/dev/null \
    && sudo swapon "${swapfile}" \
    || echo "::warning title=native build swap::Could not enable ${swapfile}."
else
  echo "::warning title=native build swap::Could not create ${swapfile}."
fi
swapon --show || true
echo "Swap after: $(awk '/^SwapTotal:/ {print $2}' /proc/meminfo) KiB"
exit 0
