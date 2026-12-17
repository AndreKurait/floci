"""Turns the export of the rootfs.Dockerfile image into the guest VM's root disk, without mounting anything.

Runs offline in an owned container of the verified rootfs image e15123d9... (it carries mke2fs, debugfs and qemu-img)
with --network none, NET_ADMIN and NET_RAW dropped and no new privileges, exactly as the proven worker-vm-disk01
packaging did: extracting with the export's owners and capability xattrs needs Docker's default CHOWN, FOWNER and
SETFCAP inside the container, nothing more. Inputs are copied into /work beforehand, outputs copied out:

    /work/rootfs.tar            `docker export` of a never-started container of the built rootfs image
    /work/rootfs.tar.sha256     its sha256, recorded when it was exported
    /work/recipe/<source>       each GUEST_FILES source, from this recipe directory

The export is extracted and checked entry by entry, the Docker runtime markers are removed, resolv.conf and machine-id
are generalized, and mke2fs -d writes the ext4 image. Device nodes are written only into the disk's inode table by
debugfs. Every guest file of GUEST_FILES and every enable link is read back from the disk. Output:
/work/guest-rootfs.qcow2 and /work/guest-rootfs-proof.json.
"""
import hashlib
import json
import os
import stat
import subprocess
import sys
import tarfile
from pathlib import Path, PurePosixPath

DISK_BYTES = 20 * 1024 ** 3
DEVICES = {'dev/null', 'dev/random', 'dev/urandom', 'dev/zero'}
# (source in /work/recipe, path in the guest, mode)
GUEST_FILES = [
    ('10-floci-guest-bridge.conflist', '/etc/cni/net.d/10-floci-guest-bridge.conflist', 0o644),
    ('guest/floci-imds-hop', '/usr/local/libexec/floci-imds-hop', 0o755),
    ('guest/floci-eic-trust-anchor', '/usr/local/libexec/floci-eic-trust-anchor', 0o755),
    ('guest/floci-pause-digest', '/usr/local/libexec/floci-pause-digest', 0o755),
    ('guest/floci-coredns-config', '/usr/local/libexec/floci-coredns-config', 0o755),
    ('guest/floci-imds-hop.service', '/etc/systemd/system/floci-imds-hop.service', 0o644),
    ('guest/floci-imds-policy.service', '/etc/systemd/system/floci-imds-policy.service', 0o644),
    ('guest/floci-eic-trust-anchor.service', '/etc/systemd/system/floci-eic-trust-anchor.service', 0o644),
    ('guest/floci-coredns-config.service', '/etc/systemd/system/floci-coredns-config.service', 0o644),
    ('guest/coredns.service', '/etc/systemd/system/coredns.service', 0o644),
    ('guest/kubelet-floci-imds-policy.conf', '/etc/systemd/system/kubelet.service.d/50-floci-imds-policy.conf', 0o644),
    ('guest/kubelet-floci-pause-digest.conf', '/etc/systemd/system/kubelet.service.d/60-floci-pause-digest.conf', 0o644),
    ('guest/networkd-floci-imds.conf', '/etc/systemd/networkd.conf.d/50-floci-imds.conf', 0o644),
    ('guest/90-kubelet.conf', '/etc/sysctl.d/90-kubelet.conf', 0o644),
    ('guest/etc-hosts', '/usr/share/floci-guest/etc-hosts', 0o644),
]
# Units rootfs.Dockerfile enables: each needs its multi-user.target.wants link.
ENABLED_UNITS = ['sshd.service', 'floci-imds-policy.service', 'floci-imds-hop.service',
                 'floci-eic-trust-anchor.service', 'floci-coredns-config.service', 'coredns.service']
# AL2023's stock /etc/hosts, which rootfs.Dockerfile puts here proven by the setup package's digest: a container's
# export carries Docker's empty placeholder in its place (q5-kvm-18: no localhost in the guest).
KEPT_HOSTS = 'usr/share/floci-guest/etc-hosts'
REQUIRED_FILES = ['usr/sbin/sshd', 'usr/bin/ssh', 'opt/aws/bin/eic_run_authorized_keys',
                  'opt/aws/bin/eic_curl_authorized_keys', 'usr/bin/update-ca-trust', 'usr/bin/kubelet',
                  # nodeadm's kubeconfig authenticates the kubelet with `aws eks get-token` (q5-kvm-07).
                  'usr/bin/aws',
                  # The node's own cluster DNS, from the pinned CoreDNS release image (coredns.service).
                  'usr/local/bin/coredns']


def sha256(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as handle:
        for block in iter(lambda: handle.read(1 << 20), b''):
            digest.update(block)
    return digest.hexdigest()


def run(args, **kwargs):
    print(json.dumps(args), flush=True)
    return subprocess.run(args, check=True, **kwargs)


def debugfs(image, request):
    return run(['debugfs', '-R', request, str(image)], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
               text=True).stdout


def extract(tar, root):
    """Extracts the export, devices excepted, and checks every entry's owner, mode, bytes, link and xattrs."""
    with tarfile.open(tar, 'r:') as archive:
        members = archive.getmembers()
    devices = []
    for member in members:
        path = PurePosixPath(member.name.removeprefix('./'))
        if path.is_absolute() or '..' in path.parts:
            raise SystemExit('unsafe path in the export: ' + member.name)
        if member.isdev():
            devices.append(dict(path=str(path), major=member.devmajor, minor=member.devminor, mode=member.mode,
                                uid=member.uid, gid=member.gid))
    if {d['path'] for d in devices} != DEVICES:
        raise SystemExit('unexpected device nodes in the export: %s' % sorted(d['path'] for d in devices))
    run(['tar', '--extract', '--file', str(tar), '--directory', str(root), '--numeric-owner', '--same-owner',
         '--same-permissions', '--xattrs', '--xattrs-include=*'] + ['--exclude=' + d['path'] for d in devices])
    verified = 0
    with tarfile.open(tar, 'r:') as archive:
        for member in archive:
            if member.isdev():
                continue
            local = root / member.name
            status = local.lstat()
            if (status.st_uid, status.st_gid, stat.S_IMODE(status.st_mode)) != (member.uid, member.gid, member.mode):
                raise SystemExit('%s extracted with the wrong owner or mode' % member.name)
            if member.isfile() and sha256(local) != hashlib.sha256(archive.extractfile(member).read()).hexdigest():
                raise SystemExit('%s extracted with the wrong bytes' % member.name)
            if member.issym() and os.readlink(local) != member.linkname:
                raise SystemExit('%s extracted with the wrong link' % member.name)
            for key, value in member.pax_headers.items():
                if not key.startswith('SCHILY.xattr.') or os.getxattr(local, key[len('SCHILY.xattr.'):],
                        follow_symlinks=False) != value.encode('utf8', 'surrogateescape'):
                    raise SystemExit('%s extracted with the wrong extended attribute %s' % (member.name, key))
            verified += 1
    return devices, verified


def maps_localhost_to_loopback(text):
    """Whether a hosts file names localhost on 127.0.0.1 and on ::1, as AL2023's does."""
    found = set()
    for line in text.splitlines():
        fields = line.split('#', 1)[0].split()
        if len(fields) > 1 and 'localhost' in fields[1:] and fields[0] in ('127.0.0.1', '::1'):
            found.add(fields[0])
    return found == {'127.0.0.1', '::1'}


def generalize(root, owner=(0, 0)):
    transforms = []
    kept = root / KEPT_HOSTS
    if not kept.is_file() or kept.is_symlink() or not maps_localhost_to_loopback(kept.read_text()):
        raise SystemExit('the image kept no hosts file of its own that names localhost on loopback: ' + KEPT_HOSTS)
    hosts = root / 'etc/hosts'
    if hosts.exists() or hosts.is_symlink():
        hosts.unlink()
    hosts.write_bytes(kept.read_bytes())
    os.chown(hosts, *owner)
    os.chmod(hosts, 0o644)
    transforms.append(dict(path='etc/hosts', change="put back the image's own hosts file (localhost) over Docker's "
                                                    'empty export placeholder'))
    for marker in ('.dockerenv', 'run/.containerenv'):
        if (root / marker).exists():
            (root / marker).unlink()
            transforms.append(dict(path=marker, change='remove inherited Docker runtime marker'))
    resolv = root / 'etc/resolv.conf'
    if resolv.exists() or resolv.is_symlink():
        resolv.unlink()
    resolv.symlink_to('/run/systemd/resolve/resolv.conf')
    transforms.append(dict(path='etc/resolv.conf', change='use the enabled systemd-resolved guest resolver'))
    (root / 'etc/machine-id').write_text('')
    transforms.append(dict(path='etc/machine-id', change='generalize; systemd generates a unique identity at boot'))
    keys = sorted(str(p.relative_to(root)) for p in (root / 'etc/ssh').glob('ssh_host_*'))
    if keys:
        raise SystemExit('the image carries SSH host keys: %s' % keys)
    return transforms


def check_disk(raw, recipe):
    files = []
    for source, target, mode in GUEST_FILES:
        readback = raw.parent / 'readback'
        debugfs(raw, 'dump %s %s' % (target, readback))
        if not readback.exists() or sha256(readback) != sha256(recipe / source):
            raise SystemExit(target + ' is not on the disk as in the recipe')
        readback.unlink()
        status = debugfs(raw, 'stat ' + target)
        if 'User:     0' not in status or 'Group:     0' not in status or ('Mode:  %04o' % mode) not in status:
            raise SystemExit(target + ' has the wrong owner or mode on the disk:\n' + status)
        files.append(dict(path=target, sha256=sha256(recipe / source), mode='%04o' % mode))
    links = []
    for unit in ENABLED_UNITS:
        link = '/etc/systemd/system/multi-user.target.wants/' + unit
        status = debugfs(raw, 'stat ' + link)
        if 'Type: symlink' not in status:
            raise SystemExit(unit + ' is not enabled on the disk')
        links.append(link)
    for path in REQUIRED_FILES:
        if 'Inode:' not in debugfs(raw, 'stat /' + path):
            raise SystemExit('/' + path + ' is missing from the disk')
    readback = raw.parent / 'readback'
    hosts = []
    for path in ('/etc/hosts', '/' + KEPT_HOSTS):
        debugfs(raw, 'dump %s %s' % (path, readback))
        if not readback.exists():
            raise SystemExit(path + ' is missing from the disk')
        hosts.append(readback.read_bytes())
        readback.unlink()
    if hosts[0] != hosts[1] or not maps_localhost_to_loopback(hosts[0].decode('utf8', 'replace')):
        raise SystemExit("/etc/hosts on the disk is not the image's own, naming localhost on loopback")
    status = debugfs(raw, 'stat /etc/hosts')
    if 'User:     0' not in status or 'Group:     0' not in status or 'Mode:  0644' not in status:
        raise SystemExit('/etc/hosts has the wrong owner or mode on the disk:\n' + status)
    for device in DEVICES:
        if 'Type: character special' not in debugfs(raw, 'stat /' + device):
            raise SystemExit('/' + device + ' is not a character device on the disk')
    return files, links


def main(work):
    tar = work / 'rootfs.tar'
    tar_sha256 = (work / 'rootfs.tar.sha256').read_text().split()[0]
    if sha256(tar) != tar_sha256:
        raise SystemExit('the export is not the recorded one')
    root = work / 'rootfs'
    root.mkdir()
    devices, verified = extract(tar, root)
    transforms = generalize(root)
    raw = work / 'guest-rootfs.raw'
    with raw.open('xb') as handle:
        handle.truncate(DISK_BYTES)
    run(['mke2fs', '-q', '-t', 'ext4', '-F', '-L', '/', '-d', str(root), str(raw)])
    commands = ['cd /dev']
    for d in devices:
        name = PurePosixPath(d['path']).name
        commands += ['mknod %s c %d %d' % (name, d['major'], d['minor']),
                     'set_inode_field /%s mode %07o' % (d['path'], stat.S_IFCHR | d['mode']),
                     'set_inode_field /%s uid %d' % (d['path'], d['uid']),
                     'set_inode_field /%s gid %d' % (d['path'], d['gid'])]
    (work / 'debugfs-devices.commands').write_text('\n'.join(commands) + '\n')
    run(['debugfs', '-w', '-f', str(work / 'debugfs-devices.commands'), str(raw)])
    files, links = check_disk(raw, work / 'recipe')
    run(['e2fsck', '-f', '-n', str(raw)])
    output = work / 'guest-rootfs.qcow2'
    run(['qemu-img', 'convert', '-f', 'raw', '-O', 'qcow2', '-c', str(raw), str(output)])
    run(['qemu-img', 'check', str(output)])
    raw.unlink()
    info = json.loads(run(['qemu-img', 'info', '--output=json', str(output)], stdout=subprocess.PIPE,
                          text=True).stdout)
    if info['virtual-size'] != DISK_BYTES:
        raise SystemExit('the disk has the wrong size')
    proof = dict(exportTarSha256=tar_sha256, verifiedExtractedEntries=verified, transforms=transforms,
                 devicesCreatedOnlyInDiskInodes=devices, guestFiles=files, enabledUnitLinks=links,
                 outputSha256=sha256(output), outputBytes=output.stat().st_size, hostDeviceCreated=False,
                 hostMountsUsed=False, fullWorkerRuntimeQualified=False)
    (work / 'guest-rootfs-proof.json').write_text(json.dumps(proof, indent=2) + '\n')
    print(json.dumps(proof), flush=True)


if __name__ == '__main__':
    main(Path(sys.argv[1] if len(sys.argv) > 1 else '/work'))
