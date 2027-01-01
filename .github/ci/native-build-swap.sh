#!/usr/bin/env bash
# Makes room on the runner for a native build: more swap, and a Maven that gives its memory back.
#
# During the build up to 10,470 MB of the builder's objects stay in use, and the builder takes about
# 1.5 GB more outside its heap. The runner has 16.7 GB, for its own processes too; twice a runner that
# ran out of it stood still, deaf to a cancel and without a log. So these settings belong together:
#   native-image-xmx=12g             a larger heap leaves too little of the runner outside it.
#   -J-XX:MaxNewSize=512m            by default a third of the heap is the young generation. The old one
#                                    then holds less than what is in use, and every collection is a full
#                                    one; with 2 GB of young generation too. With 512 MB it holds
#                                    11,776 MB.
#   -J-XX:+UseCompactObjectHeaders   smaller objects.
#   -H:DeadlockWatchdogInterval=20   the watchdog stops a build that shows no progress for 10 minutes by
#                                    default. Building the universe shows none and took 1 to 6 minutes,
#                                    depending on the runner. 20 is still under every job's time limit.
#   MAVEN_OPTS, set below            Maven compiles first, holds up to 3 GB then and only waits while the
#                                    builder runs. With these options it gives its free heap back and
#                                    keeps 0.9 GB.
# Swap takes the overflow instead of the runner going down.
#
# Measured on 2027-01-01, amd64, 4 CPUs, peak RSS of the builder and of Maven beside it:
#   quick build, 13g and 2g of young generation   14 min 20 s, 16.0 GB + 3.0 GB
#   quick build, 12g and 2g                       19 min 28 s, 14.5 GB, 25 percent of the time in GC
#   quick build, 12g and 512m                     13 min 13 s, 14.6 GB + 0.9 GB
#   full build,  12g and 512m                     14 min 37 s, 14.6 GB
#
# Best effort: it never fails the job. Usage: native-build-swap.sh [target-gib], default 8.
set -uo pipefail

target_gib="${1:-8}"

# For the job's later steps: an idle Maven collects every ten seconds and returns what it freed.
if [ -n "${GITHUB_ENV:-}" ]; then
  echo "MAVEN_OPTS=${MAVEN_OPTS:+${MAVEN_OPTS} }-XX:+UseG1GC -XX:G1PeriodicGCInterval=10000 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=10" >> "${GITHUB_ENV}"
fi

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
