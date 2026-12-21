"""PID 1 of a Floci guest VM container: boots the worker VM under QEMU TCG with passt networking.

Floci starts this container in the instance's network helper namespace and tells it, through the environment, the
instance type's size and the instance's network identity. The guest is the instance: its own kernel, systemd,
cloud-init (EC2 datasource against Floci's IMDS), nodeadm, containerd and kubelet. This process only supplies the
virtual hardware, and it never answers for the guest.

Python 3.9 standard library only: it runs from the verified emulator image.
"""
import io
import ipaddress
import json
import os
import re
import signal
import socket
import subprocess
import sys
import tarfile
import time

KERNEL_VERSION = '6.12.113-138.209.amzn2023.x86_64'
KERNEL = '/usr/lib/modules/' + KERNEL_VERSION + '/vmlinuz'
INITRD = '/opt/floci-vm/initrd.img'
BASE_DISK = '/opt/floci-vm/rootfs.qcow2'
STATE_DIR = '/var/lib/floci-vm'
ROOT_DISK = STATE_DIR + '/root.qcow2'
RUN_DIR = '/tmp/floci-vm'
PASST_SOCKET = RUN_DIR + '/passt.sock'
QGA_SOCKET = RUN_DIR + '/qga.sock'
QMP_SOCKET = RUN_DIR + '/qmp.sock'
LAUNCH_RECORD = STATE_DIR + '/launch.json'
# Floci's EC2 Instance Connect trust anchor, which Floci copies into the created container before it starts.
TRUST_ANCHOR_PEM = STATE_DIR + '/eic-trust-anchor.pem'
TRUST_ANCHOR_NAME = STATE_DIR + '/eic-trust-anchor.name'
# The read-only disk that hands the guest what Floci gave it for the guest itself: a raw tar of CONFIG_MEMBERS, found in
# the guest by its virtio serial. The pinned guest kernel has no fw_cfg sysfs (CONFIG_FW_CFG_SYSFS is not set).
CONFIG_DISK = RUN_DIR + '/floci-config.tar'
CONFIG_SERIAL = 'floci-config'
CONFIG_PEM_MEMBER = 'eic-anchor.pem'
CONFIG_NAME_MEMBER = 'eic-anchor-name'
CONFIG_PEM_MAX_BYTES = 64 * 1024
CONFIG_NAME_MAX_BYTES = 256
# What Floci gives a worker of an EKS Auto Mode cluster for the node's own cluster DNS (floci-coredns-config in the
# guest): the cluster DNS address and CoreDNS's read-only kubeconfig, copied into the created container like the trust
# anchor and handed over on a second read-only disk of their own.
CLUSTER_DNS = STATE_DIR + '/coredns-cluster-dns'
CLUSTER_DNS_KUBECONFIG = STATE_DIR + '/coredns-kubeconfig'
DNS_DISK = RUN_DIR + '/floci-dns.tar'
DNS_SERIAL = 'floci-dns'
DNS_ADDRESS_MEMBER = 'cluster-dns'
DNS_KUBECONFIG_MEMBER = 'kubeconfig'
DNS_ADDRESS_MAX_BYTES = 64
DNS_KUBECONFIG_MAX_BYTES = 64 * 1024
KVM_DEVICE = '/dev/kvm'
ACCELERATORS = ('kvm', 'tcg', 'auto')
INBOUND_TCP_PORTS = '22,10250'
SHUTDOWN_SECONDS = 90
UUID_PATTERN = re.compile(r'ec2[0-9a-f]{5}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}')
MAC_PATTERN = re.compile(r'(?:[0-9a-f]{2}:){5}[0-9a-f]{2}')


class GuestConfig:
    """The guest's size and identity, as Floci hands them to the container."""

    def __init__(self, vcpus, memory_mib, ipv4, mac, system_uuid, instance_id, accelerator='tcg', subnet=None):
        self.vcpus = vcpus
        self.memory_mib = memory_mib
        self.ipv4 = ipv4
        self.mac = mac
        self.system_uuid = system_uuid
        self.instance_id = instance_id
        self.accelerator = accelerator
        self.subnet = subnet  # ipaddress.IPv4Network of the instance's subnet, or None from an older Floci


def guest_config(environ):
    """Reads and checks the guest's configuration; refuses to boot a guest with a missing or invalid value."""
    def required(name):
        value = environ.get(name, '').strip()
        if not value:
            raise ValueError('Floci did not provide ' + name)
        return value

    vcpus = int(required('FLOCI_EC2_GUEST_VCPUS'))
    memory_mib = int(required('FLOCI_EC2_GUEST_MEMORY_MIB'))
    if vcpus < 1 or vcpus > 256 or memory_mib < 128:
        raise ValueError('Guest size out of range: %d vCPUs, %d MiB' % (vcpus, memory_mib))
    address = ipaddress.IPv4Address(required('FLOCI_EC2_GUEST_IPV4'))
    if address.is_loopback or address.is_link_local or address.is_multicast or address.is_unspecified:
        raise ValueError('Guest address is not a unicast interface address: %s' % address)
    mac = environ.get('FLOCI_EC2_GUEST_MAC', '').strip().lower() or None
    if mac is not None and (not MAC_PATTERN.fullmatch(mac) or int(mac[:2], 16) & 1):
        raise ValueError('Guest MAC is not a unicast address: %s' % mac)
    system_uuid = required('FLOCI_EC2_GUEST_SYSTEM_UUID').lower()
    if not UUID_PATTERN.fullmatch(system_uuid):
        raise ValueError('Guest system UUID is not EC2-shaped: %s' % system_uuid)
    instance_id = required('AWS_EC2_INSTANCE_ID')
    if not re.fullmatch(r'i-[0-9a-f]{8,32}', instance_id):
        raise ValueError('Not an EC2 instance id: %s' % instance_id)
    requested = environ.get('FLOCI_EC2_GUEST_ACCELERATOR', 'tcg').strip().lower() or 'tcg'
    if requested not in ACCELERATORS:
        raise ValueError('Unknown guest accelerator: %s' % requested)
    subnet = subnet_for(address, environ.get('FLOCI_EC2_GUEST_SUBNET_CIDR', '').strip())
    return GuestConfig(vcpus, memory_mib, str(address), mac, system_uuid, instance_id, requested, subnet)


def subnet_for(address, cidr):
    """The instance's subnet as Floci gives it (FLOCI_EC2_GUEST_SUBNET_CIDR), or None when it gives none. A subnet is
    /16 to /28, as EC2 allows, and holds the address; neither its network address nor the VPC router (its base + 1)
    nor its broadcast address is an instance's."""
    if not cidr:
        return None
    subnet = ipaddress.IPv4Network(cidr, strict=True)
    if not 16 <= subnet.prefixlen <= 28:
        raise ValueError('Guest subnet is not /16 to /28: %s' % cidr)
    if address not in subnet or address in (subnet.network_address, subnet.network_address + 1,
                                            subnet.broadcast_address):
        raise ValueError('Guest address %s is not an instance address of subnet %s' % (address, cidr))
    return subnet


def select_accelerator(requested, device=KVM_DEVICE):
    """kvm when asked for and usable, else a refusal: a guest asked to run on KVM never silently falls back to TCG.
    auto takes kvm when the device is usable and tcg otherwise; tcg is always tcg."""
    usable = os.path.exists(device) and os.access(device, os.R_OK | os.W_OK)
    if requested == 'kvm':
        if not usable:
            raise RuntimeError('KVM was requested but %s is not usable in this container' % device)
        return 'kvm'
    if requested == 'auto':
        return 'kvm' if usable else 'tcg'
    return 'tcg'


def interface_for(address, addresses_json):
    """The interface of the helper's namespace holding the instance's address, from `ip -j -4 address show`."""
    matches = [entry['ifname'] for entry in json.loads(addresses_json)
               for info in entry.get('addr_info', []) if info.get('local') == address]
    if len(matches) != 1:
        raise ValueError('Expected exactly one interface with %s, found %s' % (address, matches))
    return matches[0]


def prefix_for(address, addresses_json):
    """The prefix length the helper's namespace gives the instance's address: its subnet's, as EC2's DHCP gives."""
    for entry in json.loads(addresses_json):
        for info in entry.get('addr_info', []):
            if info.get('local') == address and isinstance(info.get('prefixlen'), int) and 0 < info['prefixlen'] <= 32:
                return info['prefixlen']
    raise ValueError('No prefix length for %s' % address)


def passt_command(config, interface, prefix=None):
    """passt in the helper's namespace: the guest takes the instance's address and its subnet's netmask (passt would
    otherwise give a classful one, /8 for a 10.x address); only SSH and kubelet come in.

    With the subnet Floci gives, the lease is EC2's: the subnet's prefix and the VPC router, its base + 1, as the
    gateway. The helper's own interface is on the VPC's Docker network (the VPC's CIDR, Docker's gateway), so it is
    only the fallback for an older Floci. passt answers ARP for every address but the guest's and carries all traffic
    over the helper's sockets, so the router address needs no host of its own."""
    if config.subnet is not None:
        netmask = ['--netmask', str(config.subnet.prefixlen), '--gateway', str(config.subnet.network_address + 1)]
    else:
        netmask = ['--netmask', str(prefix)] if prefix is not None else []
    return ['/usr/bin/passt', '--foreground', '--one-off', '--chroot-fallback',
            '--socket', PASST_SOCKET,
            '--ipv4-only',
            '--interface', interface,
            '--address', config.ipv4] + netmask + [
            '--outbound', config.ipv4,
            '--no-map-gw',
            '--tcp-ports', INBOUND_TCP_PORTS,
            '--udp-ports', 'none']


def accelerator_options(accelerator):
    """KVM runs the guest on the host CPU's model, as an EC2 instance sees its host's; TCG emulates the widest model."""
    if accelerator == 'kvm':
        return ['-accel', 'kvm', '-cpu', 'host']
    if accelerator == 'tcg':
        return ['-accel', 'tcg,thread=multi', '-cpu', 'max']
    raise ValueError('Unresolved guest accelerator: %s' % accelerator)


def build_config_disk(pem=TRUST_ANCHOR_PEM, name=TRUST_ANCHOR_NAME, disk=CONFIG_DISK):
    """Writes the guest's config disk from the trust anchor Floci staged, and says whether there is one: none when
    Floci gave no anchor, or one too large to be one. A disk left by an earlier boot is never reused."""
    return build_disk(((CONFIG_PEM_MEMBER, pem, CONFIG_PEM_MAX_BYTES),
                       (CONFIG_NAME_MEMBER, name, CONFIG_NAME_MAX_BYTES)), disk, 'trust anchor')


def build_dns_disk(address=CLUSTER_DNS, kubeconfig=CLUSTER_DNS_KUBECONFIG, disk=DNS_DISK):
    """Writes the guest's cluster DNS disk from what Floci staged, and says whether there is one: none when Floci
    gave no cluster DNS configuration (any cluster but an EKS Auto Mode one whose nodes serve it), or a file too large.
    The guest checks the contents; this only carries them. A disk left by an earlier boot is never reused."""
    return build_disk(((DNS_ADDRESS_MEMBER, address, DNS_ADDRESS_MAX_BYTES),
                       (DNS_KUBECONFIG_MEMBER, kubeconfig, DNS_KUBECONFIG_MAX_BYTES)), disk, 'cluster DNS configuration')


def build_disk(sources, disk, what):
    """A raw tar of (member, path, limit) sources at disk, read-only members; False, and no disk, unless every source
    is a regular file within its limit."""
    if os.path.lexists(disk):
        os.unlink(disk)
    if not all(os.path.isfile(path) for _, path, _ in sources):
        return False
    members = []
    for member, path, limit in sources:
        with open(path, 'rb') as handle:
            content = handle.read(limit + 1)
        if len(content) > limit:
            log('%s is larger than %d bytes: the guest gets no %s' % (path, limit, what))
            return False
        members.append((member, content))
    with open(disk, 'xb') as handle:
        # A plain ustar archive, padded to tar's 10 KiB records: a whole number of 512-byte sectors.
        with tarfile.open(fileobj=handle, mode='w', format=tarfile.USTAR_FORMAT) as archive:
            for member, content in members:
                info = tarfile.TarInfo(member)
                info.size = len(content)
                info.mode = 0o444
                archive.addfile(info, io.BytesIO(content))
    return True


def config_disk_options(disk=CONFIG_DISK):
    """The config disk, read-only, after the root disk so the root stays /dev/vda; the guest finds it by its serial."""
    return ['-drive', 'file=%s,if=none,id=flocicfg,format=raw,readonly=on' % disk,
            '-device', 'virtio-blk-pci,drive=flocicfg,serial=' + CONFIG_SERIAL]


def dns_disk_options(disk=DNS_DISK):
    """The cluster DNS disk, read-only, after the root disk; the guest finds it by its serial."""
    return ['-drive', 'file=%s,if=none,id=flocidns,format=raw,readonly=on' % disk,
            '-device', 'virtio-blk-pci,drive=flocidns,serial=' + DNS_SERIAL]


def qemu_command(config, accelerator, extra=()):
    """The guest: its accelerator, the instance type's vCPUs and memory, its MAC, an EC2-shaped SMBIOS identity."""
    nic = 'virtio-net-pci,netdev=net0' + (',mac=' + config.mac if config.mac else '')
    return ['/usr/bin/qemu-system-x86_64',
            '-machine', 'q35', *accelerator_options(accelerator),
            '-smp', str(config.vcpus), '-m', '%dM' % config.memory_mib,
            # As on Nitro, the system serial is the system UUID: cloud-init identifies AWS by the two matching.
            '-smbios', 'type=1,manufacturer=Amazon EC2,product=Floci EC2 guest,uuid=' + config.system_uuid
            + ',serial=' + config.system_uuid,
            # As on Nitro, the board's asset tag is the instance ID: the EC2 Instance Connect agent checks it.
            '-smbios', 'type=2,manufacturer=Amazon EC2,asset=' + config.instance_id,
            '-rtc', 'base=utc,clock=host',
            '-nodefaults', '-display', 'none', '-monitor', 'none',
            # The serial console goes to the container's own output, which Floci reads as the instance's console.
            '-chardev', 'file,id=console,path=/dev/stdout', '-serial', 'chardev:console',
            '-kernel', KERNEL, '-initrd', INITRD,
            '-append', 'root=/dev/vda rootfstype=ext4 rw console=ttyS0 loglevel=5 panic=0',
            '-drive', 'file=' + ROOT_DISK + ',if=none,id=root,format=qcow2,discard=unmap',
            '-device', 'virtio-blk-pci,drive=root',
            '-device', 'virtio-serial-pci',
            '-chardev', 'socket,path=' + QGA_SOCKET + ',server=on,wait=off,id=qga0',
            '-device', 'virtserialport,chardev=qga0,name=org.qemu.guest_agent.0',
            '-qmp', 'unix:' + QMP_SOCKET + ',server=on,wait=off',
            '-netdev', 'stream,id=net0,server=off,addr.type=unix,addr.path=' + PASST_SOCKET,
            '-device', nic] + root_port_options() + list(extra)


ROOT_PORTS = 8


def root_port_options():
    """PCIe root ports a data volume is hot-plugged into, one each (q35 plugs nothing into its root complex itself);
    after the root disk, which stays the first virtio disk, /dev/vda."""
    options = []
    for slot in range(ROOT_PORTS):
        options += ['-device', 'pcie-root-port,id=floci-port-%d,chassis=%d' % (slot, slot + 1)]
    return options


def ensure_root_disk():
    """The guest's root disk: kept in the container's own layer, so it survives stop/start and is captured by a
    commit; created over the read-only base disk on the first boot only."""
    if os.path.exists(ROOT_DISK):
        return False
    subprocess.run(['/usr/bin/qemu-img', 'create', '-f', 'qcow2', '-F', 'qcow2', '-b', BASE_DISK, ROOT_DISK],
                   check=True, stdout=sys.stderr)
    return True


def qmp(command, timeout=5):
    """One QMP command on the emulator's own monitor socket."""
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
        conn.settimeout(timeout)
        conn.connect(QMP_SOCKET)
        reader = conn.makefile('rb')
        json.loads(reader.readline())
        for request in ({'execute': 'qmp_capabilities'}, {'execute': command}):
            conn.sendall(json.dumps(request).encode() + b'\n')
            while True:
                reply = json.loads(reader.readline())
                if 'return' in reply or 'error' in reply:
                    break
            if 'error' in reply:
                raise RuntimeError(reply['error'])


def log(message):
    sys.stderr.write('floci-vm: ' + message + '\n')
    sys.stderr.flush()


def main():
    config = guest_config(os.environ)
    os.makedirs(RUN_DIR, mode=0o700, exist_ok=True)
    for stale in (PASST_SOCKET, QGA_SOCKET, QMP_SOCKET):
        if os.path.exists(stale):
            os.unlink(stale)
    addresses = subprocess.run(['/usr/sbin/ip', '-j', '-4', 'address', 'show'], check=True,
                               stdout=subprocess.PIPE).stdout
    interface = interface_for(config.ipv4, addresses)
    prefix = prefix_for(config.ipv4, addresses)
    created = ensure_root_disk()
    accelerator = select_accelerator(config.accelerator)
    config_disk, dns_disk = build_config_disk(), build_dns_disk()
    disks = (config_disk_options() if config_disk else []) + (dns_disk_options() if dns_disk else [])
    command = qemu_command(config, accelerator, disks)
    record = {'instanceId': config.instance_id, 'requestedAccelerator': config.accelerator,
              'configDisk': config_disk, 'clusterDnsDisk': dns_disk,
              'accelerator': accelerator, 'cpu': accelerator_options(accelerator)[3],
              'vcpus': config.vcpus, 'memoryMib': config.memory_mib, 'ipv4': config.ipv4, 'interface': interface,
              'newRootDisk': created, 'startedAtUnix': time.time(), 'qemu': command,
              'passt': passt_command(config, interface, prefix)}
    with open(LAUNCH_RECORD, 'w') as handle:
        json.dump(record, handle, indent=2)
    log('launch ' + json.dumps({k: record[k] for k in ('instanceId', 'accelerator', 'cpu', 'vcpus', 'memoryMib',
                                                       'ipv4', 'interface', 'newRootDisk', 'clusterDnsDisk')}))
    net = subprocess.Popen(passt_command(config, interface, prefix), stdout=sys.stderr, stderr=sys.stderr)
    deadline = time.monotonic() + 10
    while not os.path.exists(PASST_SOCKET):
        if net.poll() is not None or time.monotonic() > deadline:
            raise RuntimeError('passt did not start (exit %s)' % net.poll())
        time.sleep(0.05)
    vm = subprocess.Popen(command)
    stopping = {'requested': None}

    def stop(signum, frame):
        if stopping['requested'] is None:
            stopping['requested'] = time.monotonic()
            log('signal %d: asking the guest to power down' % signum)
            try:
                qmp('system_powerdown')
            except (OSError, ValueError, RuntimeError) as error:
                log('ACPI power-down request failed: %s' % error)

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    while vm.poll() is None:
        if stopping['requested'] is not None and time.monotonic() - stopping['requested'] > SHUTDOWN_SECONDS:
            log('guest did not power down within %d s; stopping the emulator' % SHUTDOWN_SECONDS)
            vm.terminate()
            try:
                vm.wait(timeout=10)
            except subprocess.TimeoutExpired:
                vm.kill()
            break
        time.sleep(0.2)
    code = vm.wait()
    if net.poll() is None:
        net.terminate()
        try:
            net.wait(timeout=10)
        except subprocess.TimeoutExpired:
            net.kill()
    log('emulator exited %d' % code)
    return code


if __name__ == '__main__':
    sys.exit(main())
