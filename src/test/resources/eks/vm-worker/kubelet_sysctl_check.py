"""Build-time check of the guest rootfs: the kernel tunables systemd-sysctl applies at boot, after every sysctl.d file in
its own order (`systemd-sysctl --cat-config` on stdin), are the ones guest/90-kubelet.conf sets for the kubelet's
protectKernelDefaults. A later file setting one of them to something else would make the kubelet refuse to start."""
import sys

EXPECTED_KEYS = 6


def assignments(lines):
    """key -> value in order, the last assignment winning, as systemd-sysctl applies them."""
    values = {}
    for line in lines:
        text = line.strip()
        if not text or text.startswith(('#', ';')) or '=' not in text:
            continue
        key, _, value = text.partition('=')
        values[key.strip().lstrip('-').replace('/', '.')] = value.strip()
    return values


def problems(wanted, applied):
    if len(wanted) != EXPECTED_KEYS:
        return ['90-kubelet.conf sets %d tunables, not %d' % (len(wanted), EXPECTED_KEYS)]
    return ['%s is %s at boot, the kubelet needs %s' % (key, applied.get(key), value)
            for key, value in sorted(wanted.items()) if applied.get(key) != value]


def main(conf='/etc/sysctl.d/90-kubelet.conf'):
    with open(conf) as handle:
        wanted = assignments(handle)
    found = problems(wanted, assignments(sys.stdin))
    if found:
        sys.exit('kubelet kernel tunables: ' + '; '.join(found))


if __name__ == '__main__':
    main()
