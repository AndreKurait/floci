"""Unit checks of the guest VM launcher and guest-agent client, without QEMU, passt or Docker.

    python3 -I -m unittest discover -s <this directory> -p 'test_vm_worker.py'
"""
import base64
import hashlib
import importlib.machinery
import importlib.util
import io
import json
import os
import re
import socket
import tarfile
import tempfile
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def load(name, filename):
    loader = importlib.machinery.SourceFileLoader(name, os.path.join(HERE, filename))
    spec = importlib.util.spec_from_loader(name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


launcher = load('floci_vm_launcher', 'launcher.py')
guest_exec = load('floci_guest_exec', 'floci-guest-exec')
vm_control = load('floci_vm_control', 'floci-vm-control')
package = load('floci_package_rootfs', 'package-rootfs.py')
sysctl_check = load('floci_kubelet_sysctl_check', 'kubelet_sysctl_check.py')
trust_anchor = load('floci_eic_trust_anchor', 'guest/floci-eic-trust-anchor')
coredns_config = load('floci_coredns_config', 'guest/floci-coredns-config')

def anchor_pem():
    der = bytes([0x30, 0x82, 0x01, 0x0a]) + bytes(range(256))
    encoded = base64.b64encode(der).decode()
    return ('-----BEGIN CERTIFICATE-----\n' + '\n'.join(encoded[i:i + 64] for i in range(0, len(encoded), 64))
            + '\n-----END CERTIFICATE-----\n').encode()


ENV = {
    'FLOCI_EC2_GUEST_VCPUS': '2',
    'FLOCI_EC2_GUEST_MEMORY_MIB': '4096',
    'FLOCI_EC2_GUEST_IPV4': '10.201.1.17',
    'FLOCI_EC2_GUEST_MAC': '02:6E:4A:00:00:11',
    'FLOCI_EC2_GUEST_SYSTEM_UUID': 'ec2a1b2c-3d4e-5f60-7182-93a4b5c6d7e8',
    'AWS_EC2_INSTANCE_ID': 'i-0123456789abcdef0',
}


class GuestConfigTest(unittest.TestCase):

    def test_reads_the_size_and_identity_floci_hands_the_container(self):
        config = launcher.guest_config(ENV)
        self.assertEqual((2, 4096, '10.201.1.17', '02:6e:4a:00:00:11'),
                         (config.vcpus, config.memory_mib, config.ipv4, config.mac))

    def test_refuses_a_missing_or_invalid_value(self):
        for name, value in [('FLOCI_EC2_GUEST_VCPUS', ''), ('FLOCI_EC2_GUEST_VCPUS', '0'),
                            ('FLOCI_EC2_GUEST_MEMORY_MIB', '64'), ('FLOCI_EC2_GUEST_IPV4', '169.254.169.254'),
                            ('FLOCI_EC2_GUEST_IPV4', '127.0.0.1'), ('FLOCI_EC2_GUEST_MAC', '03:00:00:00:00:01'),
                            ('FLOCI_EC2_GUEST_SYSTEM_UUID', '12345678-3d4e-5f60-7182-93a4b5c6d7e8'),
                            ('AWS_EC2_INSTANCE_ID', 'not-an-instance')]:
            with self.subTest(name=name, value=value):
                with self.assertRaises(ValueError):
                    launcher.guest_config(dict(ENV, **{name: value}))

    def test_a_guest_without_an_interface_mac_keeps_qemus(self):
        config = launcher.guest_config({k: v for k, v in ENV.items() if k != 'FLOCI_EC2_GUEST_MAC'})
        self.assertIsNone(config.mac)
        self.assertIn('virtio-net-pci,netdev=net0', launcher.qemu_command(config, 'tcg'))


class CommandTest(unittest.TestCase):

    def test_the_interface_is_the_one_holding_the_instance_address(self):
        addresses = json.dumps([
            {'ifname': 'lo', 'addr_info': [{'local': '127.0.0.1'}]},
            {'ifname': 'eth0', 'addr_info': [{'local': '172.18.0.12'}]},
            {'ifname': 'eth1', 'addr_info': [{'local': '10.201.1.17', 'prefixlen': 24}]}])
        self.assertEqual('eth1', launcher.interface_for('10.201.1.17', addresses))
        with self.assertRaises(ValueError):
            launcher.interface_for('10.9.9.9', addresses)
        # The guest's netmask is the subnet's, not the classful /8 passt would give a 10.x address (Q5-04).
        self.assertEqual(24, launcher.prefix_for('10.201.1.17', addresses))
        for missing in ('10.9.9.9', '172.18.0.12'):
            with self.assertRaises(ValueError):
                launcher.prefix_for(missing, addresses)

    def test_passt_gives_the_guest_the_instance_address_and_publishes_nothing_on_the_host(self):
        command = launcher.passt_command(launcher.guest_config(ENV), 'eth1', 24)
        self.assertEqual('24', command[command.index('--netmask') + 1])
        self.assertEqual('eth1', command[command.index('--interface') + 1])
        self.assertEqual('10.201.1.17', command[command.index('--address') + 1])
        self.assertEqual('10.201.1.17', command[command.index('--outbound') + 1])
        self.assertEqual('22,10250', command[command.index('--tcp-ports') + 1])
        self.assertEqual('none', command[command.index('--udp-ports') + 1])
        self.assertIn('--no-map-gw', command)

    def test_the_lease_is_the_subnets_with_the_vpc_router_as_gateway(self):
        # The helper's interface is on the VPC's Docker network (10.201.0.0/16, gateway 10.201.0.1); EC2 leases the
        # subnet's prefix with the router at its base + 1 (q5-kvm-06: /16 where the subnet is a /24).
        config = launcher.guest_config(dict(ENV, FLOCI_EC2_GUEST_SUBNET_CIDR='10.201.1.0/24'))
        command = launcher.passt_command(config, 'eth1', 16)
        self.assertEqual('24', command[command.index('--netmask') + 1])
        self.assertEqual('10.201.1.1', command[command.index('--gateway') + 1])
        self.assertEqual(1, command.count('--netmask'))
        without = launcher.passt_command(launcher.guest_config(ENV), 'eth1', 16)
        self.assertEqual('16', without[without.index('--netmask') + 1])
        self.assertNotIn('--gateway', without)

    def test_a_subnet_that_cannot_hold_the_instance_is_refused(self):
        for cidr in ['10.201.2.0/24', '10.201.1.0/29x', '10.201.1.5/24', '10.201.0.0/15', '10.201.1.16/29',
                     '10.201.1.0/30', '10.201.1.16/28', '10.201.0.0/16x']:
            with self.subTest(cidr=cidr):
                with self.assertRaises(ValueError):
                    launcher.guest_config(dict(ENV, FLOCI_EC2_GUEST_SUBNET_CIDR=cidr))
        for address, cidr in [('10.201.1.0', '10.201.1.0/24'), ('10.201.1.1', '10.201.1.0/24'),
                              ('10.201.1.255', '10.201.1.0/24')]:
            with self.subTest(address=address):
                with self.assertRaises(ValueError):
                    launcher.guest_config(dict(ENV, FLOCI_EC2_GUEST_IPV4=address, FLOCI_EC2_GUEST_SUBNET_CIDR=cidr))
        self.assertEqual('10.201.0.0/16', str(launcher.guest_config(
            dict(ENV, FLOCI_EC2_GUEST_SUBNET_CIDR='10.201.0.0/16')).subnet))

    def test_qemu_boots_the_instance_types_size_under_tcg_with_its_identity(self):
        command = launcher.qemu_command(launcher.guest_config(ENV), 'tcg')
        self.assertEqual('2', command[command.index('-smp') + 1])
        self.assertEqual('4096M', command[command.index('-m') + 1])
        self.assertEqual('tcg,thread=multi', command[command.index('-accel') + 1])
        self.assertIn('virtio-net-pci,netdev=net0,mac=02:6e:4a:00:00:11', command)
        self.assertIn('type=1,manufacturer=Amazon EC2,product=Floci EC2 guest,'
                      'uuid=ec2a1b2c-3d4e-5f60-7182-93a4b5c6d7e8,serial=ec2a1b2c-3d4e-5f60-7182-93a4b5c6d7e8', command)
        self.assertIn('type=2,manufacturer=Amazon EC2,asset=i-0123456789abcdef0', command)
        self.assertNotIn('-no-reboot', command)
        self.assertFalse(any('kvm' in part for part in command))

    def test_kvm_runs_the_guest_on_the_host_cpu_model(self):
        command = launcher.qemu_command(launcher.guest_config(ENV), 'kvm')
        self.assertEqual('kvm', command[command.index('-accel') + 1])
        self.assertEqual('host', command[command.index('-cpu') + 1])
        self.assertEqual('2', command[command.index('-smp') + 1])
        with self.assertRaises(ValueError):
            launcher.qemu_command(launcher.guest_config(ENV), 'auto')


class TrustAnchorTest(unittest.TestCase):

    def write(self, path, content):
        with open(path, 'wb') as handle:
            handle.write(content)

    def test_the_trust_anchor_floci_gave_reaches_the_guest_on_a_read_only_disk_after_its_root(self):
        with tempfile.TemporaryDirectory() as directory:
            pem = os.path.join(directory, 'eic-trust-anchor.pem')
            name = os.path.join(directory, 'eic-trust-anchor.name')
            disk = os.path.join(directory, 'floci-config.tar')
            self.write(pem, anchor_pem())
            self.write(name, b'Floci_Local_CA')

            self.assertTrue(launcher.build_config_disk(pem, name, disk))
            self.assertEqual(0, os.path.getsize(disk) % 512)
            options = launcher.config_disk_options(disk)
            self.assertEqual(['-drive', 'file=%s,if=none,id=flocicfg,format=raw,readonly=on' % disk,
                              '-device', 'virtio-blk-pci,drive=flocicfg,serial=floci-config'], options)
            command = launcher.qemu_command(launcher.guest_config(ENV), 'tcg', options)
            self.assertEqual(options, command[-4:])
            self.assertLess(command.index('file=' + launcher.ROOT_DISK + ',if=none,id=root,format=qcow2,discard=unmap'),
                            command.index(options[1]), 'the root disk keeps the first virtio-blk slot: /dev/vda')
            # What the guest's own reader makes of it, from the disk's raw bytes.
            with open(disk, 'rb') as handle:
                self.assertEqual((anchor_pem().decode(), 'Floci_Local_CA'), trust_anchor.read_config(handle.read()))

    def test_no_anchor_means_no_disk_and_an_old_disk_is_never_reused(self):
        with tempfile.TemporaryDirectory() as directory:
            pem = os.path.join(directory, 'eic-trust-anchor.pem')
            name = os.path.join(directory, 'eic-trust-anchor.name')
            disk = os.path.join(directory, 'floci-config.tar')
            self.write(disk, b'left by an earlier boot')
            self.assertFalse(launcher.build_config_disk(pem, name, disk))
            self.assertFalse(os.path.lexists(disk))
            self.write(pem, b'x' * (launcher.CONFIG_PEM_MAX_BYTES + 1))
            self.write(name, b'Floci_Local_CA')
            self.assertFalse(launcher.build_config_disk(pem, name, disk))
            self.assertFalse(os.path.lexists(disk))


class ClusterDnsDiskTest(unittest.TestCase):

    KUBECONFIG = json.dumps({
        'apiVersion': 'v1', 'kind': 'Config', 'current-context': 'coredns',
        'clusters': [{'name': 'cluster', 'cluster': {
            'server': 'https://10.202.0.2:6443',
            'certificate-authority-data': base64.b64encode(anchor_pem()).decode()}}],
        'users': [{'name': 'coredns', 'user': {'token': 'token'}}],
        'contexts': [{'name': 'coredns', 'context': {'cluster': 'cluster', 'user': 'coredns'}}]}).encode()

    def write(self, path, content):
        with open(path, 'wb') as handle:
            handle.write(content)

    def test_the_cluster_dns_configuration_reaches_the_guest_on_a_read_only_disk_of_its_own(self):
        with tempfile.TemporaryDirectory() as directory:
            address = os.path.join(directory, 'coredns-cluster-dns')
            config = os.path.join(directory, 'coredns-kubeconfig')
            disk = os.path.join(directory, 'floci-dns.tar')
            self.write(address, b'10.100.0.10')
            self.write(config, self.KUBECONFIG)

            self.assertTrue(launcher.build_dns_disk(address, config, disk))
            self.assertEqual(0, os.path.getsize(disk) % 512)
            options = launcher.dns_disk_options(disk)
            self.assertEqual(['-drive', 'file=%s,if=none,id=flocidns,format=raw,readonly=on' % disk,
                              '-device', 'virtio-blk-pci,drive=flocidns,serial=floci-dns'], options)
            command = launcher.qemu_command(launcher.guest_config(ENV), 'tcg', launcher.config_disk_options() + options)
            self.assertLess(command.index('file=' + launcher.ROOT_DISK + ',if=none,id=root,format=qcow2,discard=unmap'),
                            command.index(options[1]), 'the root disk keeps the first virtio-blk slot: /dev/vda')
            with open(disk, 'rb') as handle:
                found, text = coredns_config.read_config(handle.read())
            self.assertEqual('10.100.0.10', found)
            self.assertEqual(json.loads(self.KUBECONFIG), json.loads(text))

    def test_no_configuration_means_no_disk_and_an_old_disk_is_never_reused(self):
        with tempfile.TemporaryDirectory() as directory:
            address = os.path.join(directory, 'coredns-cluster-dns')
            config = os.path.join(directory, 'coredns-kubeconfig')
            disk = os.path.join(directory, 'floci-dns.tar')
            self.write(disk, b'left by an earlier boot')
            self.write(address, b'10.100.0.10')
            self.assertFalse(launcher.build_dns_disk(address, config, disk))
            self.assertFalse(os.path.lexists(disk))
            self.write(config, b'x' * (launcher.DNS_KUBECONFIG_MAX_BYTES + 1))
            self.assertFalse(launcher.build_dns_disk(address, config, disk))
            self.assertFalse(os.path.lexists(disk))


class PackageRootfsTest(unittest.TestCase):

    def test_the_disk_is_checked_for_exactly_the_files_the_image_recipe_adds(self):
        with open(os.path.join(HERE, 'rootfs.Dockerfile')) as handle:
            recipe = handle.read().replace('\\\n', ' ')
        copied = {}
        for line in recipe.splitlines():
            words = line.split()
            if words[:1] == ['COPY'] and words[1].startswith('--chmod='):
                *sources, target = words[2:]
                for source in sources:
                    copied[source] = target + os.path.basename(source) if target.endswith('/') else target
        self.assertEqual({source: target for source, target, _ in package.GUEST_FILES}, copied)
        guest = {'guest/' + name for name in os.listdir(os.path.join(HERE, 'guest')) if not name.startswith('test_')}
        self.assertEqual(guest, {source for source, _, _ in package.GUEST_FILES if source.startswith('guest/')})
        enabled = re.search(r'systemctl enable ([^&]+)&&', recipe).group(1).split()
        self.assertEqual([unit + '.service' for unit in enabled], package.ENABLED_UNITS)

    def test_the_recipe_finds_the_kubernetes_plugin_in_either_coredns_plugin_listing(self):
        # CoreDNS before its caddy fork of 2025 lists plugins under headers, indented, as dns.<name>; CoreDNS 1.14.7
        # (caddy 15135a999495) prints one bare name per line (q3h-g4a-image-03). The recipe accepts both, and only the
        # kubernetes plugin.
        with open(os.path.join(HERE, 'rootfs.Dockerfile')) as handle:
            recipe = handle.read()
        pattern = re.search(r"coredns -plugins \| grep -Eqx '([^']+)'", recipe).group(1)

        def found(listing):
            return any(re.fullmatch(pattern, line) for line in listing.splitlines())

        self.assertTrue(found('Server types:\n  dns\n\nOther plugins:\n  dns.cache\n  dns.kubernetes\n'))
        self.assertTrue(found('cache\nforward\nkubernetes\nloop\n'))
        self.assertFalse(found('cache\nforward\nk8s_external\nloop\n'))
        self.assertFalse(found('kubernetes-extra\n'))

    def test_the_guest_has_the_aws_cli_nodeadms_kubeconfig_runs(self):
        # nodeadm writes the kubelet's kubeconfig with `aws eks get-token` as its exec credential plugin, as on the EKS
        # optimized AMI; a guest without it fails every API call (q5-kvm-07: exec: executable aws not found).
        with open(os.path.join(HERE, 'rootfs.Dockerfile')) as handle:
            recipe = handle.read().replace('\\\n', ' ')
        self.assertIn('! rpm -q awscli-2', recipe)
        self.assertRegex(recipe, r'command -v [^&]*\baws\b')
        self.assertIn('rpm -q awscli-2 && aws --version', recipe)
        self.assertIn('usr/bin/aws', package.REQUIRED_FILES)

    def test_the_guest_sets_the_kernel_tunables_the_kubelet_protects(self):
        # The EKS kubelet config sets protectKernelDefaults: the kubelet refuses to start unless each tunable its
        # setupKernelTunables checks has the value it expects (q5-kvm-09: vm/overcommit_memory 0, kernel/panic 0).
        with open(os.path.join(HERE, 'guest', '90-kubelet.conf')) as handle:
            wanted = sysctl_check.assignments(handle)
        self.assertEqual({'vm.overcommit_memory': '1', 'vm.panic_on_oom': '0', 'kernel.panic': '10',
                          'kernel.panic_on_oops': '1', 'kernel.keys.root_maxkeys': '1000000',
                          'kernel.keys.root_maxbytes': '25000000'}, wanted)
        self.assertIn(('guest/90-kubelet.conf', '/etc/sysctl.d/90-kubelet.conf', 0o644), package.GUEST_FILES)
        with open(os.path.join(HERE, 'rootfs.Dockerfile')) as handle:
            recipe = handle.read()
        self.assertIn('systemd-sysctl --cat-config | /usr/bin/python3 -I /tmp/kubelet_sysctl_check.py', recipe)
        self.assertIn('rm /tmp/kubelet_sysctl_check.py', recipe)

    def test_a_later_sysctl_file_overriding_the_kubelets_tunables_fails_the_build(self):
        with open(os.path.join(HERE, 'guest', '90-kubelet.conf')) as handle:
            wanted = sysctl_check.assignments(handle)
        boot = ['# /usr/lib/sysctl.d/50-default.conf', 'kernel.panic = 0', '-vm.overcommit_memory=0',
                '# /etc/sysctl.d/90-kubelet.conf'] + ['%s = %s' % item for item in wanted.items()]
        self.assertEqual([], sysctl_check.problems(wanted, sysctl_check.assignments(boot)))
        later = boot + ['# /etc/sysctl.d/99-other.conf', '; a comment', 'kernel/panic = 0']
        self.assertEqual(['kernel.panic is 0 at boot, the kubelet needs 10'],
                         sysctl_check.problems(wanted, sysctl_check.assignments(later)))
        partial = dict(wanted)
        partial.pop('vm.panic_on_oom')
        self.assertEqual(1, len(sysctl_check.problems(partial, sysctl_check.assignments(boot))))

    def test_an_export_with_other_devices_or_an_escaping_path_is_refused_before_anything_is_extracted(self):
        for name, kind in (('dev/sda', tarfile.CHRTYPE), ('../escape', tarfile.REGTYPE)):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                tar = os.path.join(directory, 'rootfs.tar')
                with tarfile.open(tar, 'w') as archive:
                    for device in sorted(package.DEVICES):
                        member = tarfile.TarInfo(device)
                        member.type = tarfile.CHRTYPE
                        archive.addfile(member)
                    member = tarfile.TarInfo(name)
                    member.type = kind
                    archive.addfile(member, io.BytesIO(b''))
                root = os.path.join(directory, 'root')
                os.mkdir(root)
                with self.assertRaises(SystemExit):
                    package.extract(tar, package.Path(root))
                self.assertEqual([], os.listdir(root))

    def test_the_root_is_generalized_and_never_carries_host_keys(self):
        with tempfile.TemporaryDirectory() as directory:
            root = package.Path(directory)
            (root / 'etc/ssh').mkdir(parents=True)
            (root / 'etc/resolv.conf').write_text('nameserver 10.0.0.2\n')
            (root / 'etc/machine-id').write_text('0123456789abcdef0123456789abcdef\n')
            (root / '.dockerenv').write_text('')
            # Docker's empty placeholder in the export, and the image's own file the recipe kept.
            (root / 'etc/hosts').write_text('')
            (root / package.KEPT_HOSTS).parent.mkdir(parents=True)
            (root / package.KEPT_HOSTS).write_text(AL2023_HOSTS)
            package.generalize(root, (os.getuid(), os.getgid()))
            self.assertFalse((root / '.dockerenv').exists())
            self.assertEqual(AL2023_HOSTS, (root / 'etc/hosts').read_text())
            self.assertEqual(0o644, os.stat(root / 'etc/hosts').st_mode & 0o777)
            self.assertEqual('/run/systemd/resolve/resolv.conf', os.readlink(root / 'etc/resolv.conf'))
            self.assertEqual('', (root / 'etc/machine-id').read_text())
            (root / 'etc/ssh/ssh_host_ed25519_key').write_text('key')
            with self.assertRaises(SystemExit):
                package.generalize(root, (os.getuid(), os.getgid()))

    def test_a_root_without_its_own_hosts_file_naming_localhost_on_loopback_is_refused(self):
        for kept in (None, '', '127.0.0.1 localhost\n', '::1 localhost\n', '# 127.0.0.1 localhost\n::1 localhost\n'):
            with self.subTest(kept=kept), tempfile.TemporaryDirectory() as directory:
                root = package.Path(directory)
                (root / 'etc/ssh').mkdir(parents=True)
                (root / 'etc/hosts').write_text('')
                if kept is not None:
                    (root / package.KEPT_HOSTS).parent.mkdir(parents=True)
                    (root / package.KEPT_HOSTS).write_text(kept)
                with self.assertRaises(SystemExit):
                    package.generalize(root, (os.getuid(), os.getgid()))
                self.assertEqual('', (root / 'etc/hosts').read_text(), 'nothing is changed')

    def test_localhost_must_name_both_loopback_addresses(self):
        self.assertTrue(package.maps_localhost_to_loopback(AL2023_HOSTS))
        self.assertTrue(package.maps_localhost_to_loopback('127.0.0.1\tlocalhost\n::1 localhost\n'))
        self.assertFalse(package.maps_localhost_to_loopback('127.0.0.1 localhost.localdomain\n::1 localhost\n'))
        self.assertFalse(package.maps_localhost_to_loopback('10.0.0.1 localhost\n::1 localhost\n'))

    def test_the_recipe_ships_al2023s_stock_hosts_file_proven_by_the_setup_packages_digest(self):
        with open(os.path.join(HERE, 'rootfs.Dockerfile')) as handle:
            recipe = handle.read().replace('\\\n', ' ')
        # The GUEST-47 stage form: the CoreDNS stage and the root image, no base stage (q3h-g4a-image-06).
        self.assertEqual(['FROM ${COREDNS_IMAGE} AS coredns', 'FROM ${ROOTFS_IMAGE}'],
                         [line for line in recipe.splitlines() if line.startswith('FROM ')])
        self.assertNotIn('--from=base', recipe)
        self.assertIn('COPY --chmod=0644 guest/etc-hosts /' + package.KEPT_HOSTS, recipe)
        self.assertIn("rpm -q --qf '%{FILEDIGESTALGO}' setup", recipe)
        self.assertIn('test "$algorithm" = 8', recipe)
        self.assertIn("rpm -q --qf '[%{FILEDIGESTS} %{FILENAMES}\\n]' setup", recipe)
        self.assertIn('test "$actual" = "$expected"', recipe)
        self.assertIn('/etc/nsswitch.conf', recipe)
        # Each check names itself when it fails, and nothing reads BuildKit's own /etc/hosts as if it were the guest's.
        self.assertGreaterEqual(recipe.count('|| fail "'), 6)
        self.assertNotIn('getent -s', recipe)

    def test_the_recipes_stock_hosts_file_is_the_al2023_setup_packages(self):
        # setup-2.13.7-3.amzn2023.0.2 records sha256 498f4942... (158 bytes, file digest algorithm 8) for /etc/hosts,
        # measured on AL2023 and in the pinned base image; the build checks the base's installed package again.
        with open(os.path.join(HERE, 'guest', 'etc-hosts'), 'rb') as handle:
            stock = handle.read()
        self.assertEqual('498f494232085ec83303a2bc6f04bea840c2b210fbbeda31a46a6e5674d4fc0e',
                         hashlib.sha256(stock).hexdigest())
        self.assertEqual(158, len(stock))
        self.assertTrue(package.maps_localhost_to_loopback(stock.decode()))
        self.assertIn(('guest/etc-hosts', '/' + package.KEPT_HOSTS, 0o644), package.GUEST_FILES)


# /etc/hosts laid out as AL2023's setup package has it; the recipe proves the real file by that package's RPM digest.
AL2023_HOSTS = ('127.0.0.1   localhost localhost.localdomain localhost4 localhost4.localdomain4\n'
                '::1         localhost localhost.localdomain localhost6 localhost6.localdomain6\n')


class AcceleratorTest(unittest.TestCase):

    def test_the_requested_accelerator_comes_from_floci_and_defaults_to_tcg(self):
        self.assertEqual('tcg', launcher.guest_config(ENV).accelerator)
        self.assertEqual('kvm', launcher.guest_config(dict(ENV, FLOCI_EC2_GUEST_ACCELERATOR='KVM')).accelerator)
        with self.assertRaises(ValueError):
            launcher.guest_config(dict(ENV, FLOCI_EC2_GUEST_ACCELERATOR='hvf'))

    def test_kvm_is_used_only_when_its_device_is_usable_and_never_silently_replaced(self):
        with tempfile.TemporaryDirectory() as directory:
            device = os.path.join(directory, 'kvm')
            self.assertEqual('tcg', launcher.select_accelerator('auto', device))
            self.assertEqual('tcg', launcher.select_accelerator('tcg', device))
            with self.assertRaises(RuntimeError):
                launcher.select_accelerator('kvm', device)
            with open(device, 'w'):
                pass
            self.assertEqual('kvm', launcher.select_accelerator('auto', device))
            self.assertEqual('kvm', launcher.select_accelerator('kvm', device))
            self.assertEqual('tcg', launcher.select_accelerator('tcg', device))


class FakeAgent(threading.Thread):
    """A guest agent on a unix socket: answers sync, guest-exec and guest-exec-status like qemu-ga."""

    def __init__(self, path, status, stale=b'', fsfreeze=None):
        super().__init__(daemon=True)
        self.fsfreeze = fsfreeze or {}
        self.server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.server.bind(path)
        self.server.listen(1)
        self.status = status
        self.stale = stale
        self.requests = []

    def run(self):
        conn, _ = self.server.accept()
        reader = conn.makefile('rb')
        conn.sendall(self.stale)
        polls = 0
        for raw in reader:
            request = json.loads(raw.lstrip(b'\xff'))
            self.requests.append(request)
            name = request['execute']
            if name == 'guest-sync-delimited':
                conn.sendall(b'\xff' + json.dumps({'return': request['arguments']['id']}).encode() + b'\n')
            elif name == 'guest-exec':
                conn.sendall(json.dumps({'return': {'pid': 4242}}).encode() + b'\n')
            elif name.startswith('guest-fsfreeze-'):
                conn.sendall(json.dumps(self.fsfreeze[name]).encode() + b'\n')
            elif name == 'guest-exec-status':
                polls += 1
                answer = {'exited': False} if polls == 1 else self.status
                conn.sendall(json.dumps({'return': answer}).encode() + b'\n')
        reader.close()
        conn.close()
        self.server.close()


class GuestExecTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.socket = os.path.join(self.directory.name, 'qga.sock')
        self.lock = os.path.join(self.directory.name, 'qga.lock')

    def tearDown(self):
        self.directory.cleanup()

    def exec_with(self, status, stale=b''):
        agent = FakeAgent(self.socket, status, stale)
        agent.start()
        out, err = io.BytesIO(), io.BytesIO()
        code = guest_exec.run(5, 'ctr', ['--namespace', 'k8s.io', 'tasks', 'list'], out, err,
                              socket_path=self.socket, lock_path=self.lock)
        agent.join(5)
        return agent, code, out.getvalue(), err.getvalue()

    def test_answers_with_the_guest_processs_output_and_exit_code(self):
        agent, code, out, err = self.exec_with({
            'exited': True, 'exitcode': 3,
            'out-data': base64.b64encode(b'TASK PID STATUS\n').decode(),
            'err-data': base64.b64encode(b'warning\n').decode()},
            stale=json.dumps({'return': {}}).encode() + b'\n')
        self.assertEqual(3, code)
        self.assertEqual(b'TASK PID STATUS\n', out)
        self.assertEqual(b'warning\n', err)
        executed = [r for r in agent.requests if r['execute'] == 'guest-exec'][0]['arguments']
        self.assertEqual({'path': 'ctr', 'arg': ['--namespace', 'k8s.io', 'tasks', 'list'],
                          'capture-output': True}, executed)

    def test_a_signal_ends_with_128_plus_the_signal(self):
        _, code, _, _ = self.exec_with({'exited': True, 'signal': 9})
        self.assertEqual(137, code)

    def test_an_unreachable_agent_is_never_answered_for(self):
        out, err = io.BytesIO(), io.BytesIO()
        code = guest_exec.run(1, 'true', [], out, err, socket_path=self.socket, lock_path=self.lock)
        self.assertEqual(guest_exec.UNREACHABLE, code)
        self.assertEqual(b'', out.getvalue())

    def freeze_with(self, action, answers):
        if os.path.exists(self.socket):
            os.unlink(self.socket)
        agent = FakeAgent(self.socket, None, fsfreeze=answers)
        agent.start()
        out, err = io.BytesIO(), io.BytesIO()
        code = guest_exec.fsfreeze(5, action, out, err, socket_path=self.socket, lock_path=self.lock)
        agent.join(5)
        return agent, code, out.getvalue(), err.getvalue()

    def test_the_guests_file_systems_are_frozen_and_thawed_by_its_agent(self):
        agent, code, out, _ = self.freeze_with('freeze', {'guest-fsfreeze-freeze': {'return': 2}})
        self.assertEqual((0, b'2\n'), (code, out))
        self.assertEqual(['guest-sync-delimited', 'guest-fsfreeze-freeze'], [r['execute'] for r in agent.requests])
        _, code, out, _ = self.freeze_with('thaw', {'guest-fsfreeze-thaw': {'return': 2}})
        self.assertEqual((0, b'2\n'), (code, out))
        _, code, out, _ = self.freeze_with('status', {'guest-fsfreeze-status': {'return': 'thawed'}})
        self.assertEqual((0, b'thawed\n'), (code, out))

    def test_a_freeze_the_agent_refuses_or_cannot_be_asked_for_is_never_reported_done(self):
        _, code, out, err = self.freeze_with('freeze', {'guest-fsfreeze-freeze': {
            'error': {'class': 'GenericError', 'desc': 'failed to freeze /: Device or resource busy'}}})
        self.assertEqual((guest_exec.REFUSED, b''), (code, out))
        self.assertIn(b'Device or resource busy', err)
        os.unlink(self.socket)
        out, err = io.BytesIO(), io.BytesIO()
        code = guest_exec.fsfreeze(1, 'freeze', out, err, socket_path=self.socket, lock_path=self.lock)
        self.assertEqual((guest_exec.UNREACHABLE, b''), (code, out.getvalue()))

    def test_fsfreeze_arguments(self):
        self.assertEqual((25, 'freeze'), guest_exec.parse_fsfreeze(['--fsfreeze', 'freeze']))
        self.assertEqual((40, 'thaw'), guest_exec.parse_fsfreeze(['--timeout', '40', '--fsfreeze', 'thaw']))
        self.assertIsNone(guest_exec.parse_fsfreeze(['--', 'true']))
        for bad in [['--fsfreeze'], ['--fsfreeze', 'pause'], ['--fsfreeze', 'freeze', 'extra'],
                    ['--timeout', '0', '--fsfreeze', 'freeze']]:
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    guest_exec.parse_fsfreeze(bad)

    def test_arguments(self):
        self.assertEqual((25, 'ctr', ['version']), guest_exec.parse(['--', 'ctr', 'version']))
        self.assertEqual((7, 'sh', ['-ec', 'true']), guest_exec.parse(['--timeout', '7', '--', 'sh', '-ec', 'true']))
        for bad in [[], ['ctr'], ['--'], ['--timeout', '0', '--', 'true'], ['--timeout']]:
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    guest_exec.parse(bad)


class FakeQmp(threading.Thread):
    """An emulator monitor on a unix socket: the QMP greeting and the commands floci-vm-control sends, over a model of
    plugged devices and block nodes. device_del is answered at once and DEVICE_DELETED follows unless eject is False."""

    def __init__(self, path, devices=None, nodes=None, eject=True, refuse=()):
        super().__init__(daemon=True)
        self.server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.server.bind(path)
        self.server.listen(1)
        self.devices = dict(devices or {})
        self.nodes = set(nodes or ())
        self.eject = eject
        self.refuse = set(refuse)
        self.requests = []

    def run(self):
        conn, _ = self.server.accept()
        reader = conn.makefile('rb')

        def send(message):
            conn.sendall(json.dumps(message).encode() + b'\n')

        send({'QMP': {'version': {}, 'capabilities': []}})
        for raw in reader:
            request = json.loads(raw)
            self.requests.append(request)
            name, args = request['execute'], request.get('arguments', {})
            if name in self.refuse:
                send({'error': {'class': 'GenericError', 'desc': name + ' refused'}})
            elif name == 'qom-list':
                send({'return': [{'name': 'type', 'type': 'string'}]
                      + [{'name': d, 'type': 'child<virtio-blk-pci>'} for d in self.devices]})
            elif name == 'qom-get':
                send({'return': self.devices[args['path'].rsplit('/', 1)[1]]})
            elif name == 'query-named-block-nodes':
                send({'return': [{'node-name': n} for n in sorted(self.nodes)]})
            elif name == 'blockdev-add':
                self.nodes.add(args['node-name'])
                send({'return': {}})
            elif name == 'device_add':
                self.devices[args['id']] = args['serial']
                send({'return': {}})
            elif name == 'device_del':
                send({'return': {}})
                if self.eject:
                    del self.devices[args['id']]
                    send({'event': 'DEVICE_DELETED', 'data': {'device': args['id'], 'path': '/x'}})
            elif name == 'blockdev-del':
                self.nodes.discard(args['node-name'])
                send({'return': {}})
            else:
                send({'return': {}})
        reader.close()
        conn.close()
        self.server.close()


class VmControlTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.socket = os.path.join(self.directory.name, 'qmp.sock')
        self.lock = os.path.join(self.directory.name, 'qmp.lock')

    def tearDown(self):
        self.directory.cleanup()

    def control(self, argv, **qmp):
        monitor = FakeQmp(self.socket, **qmp)
        monitor.start()
        err = io.StringIO()
        timeout, action, options = vm_control.parse(argv)
        code = vm_control.run(timeout, action, options, err, socket_path=self.socket, lock_path=self.lock)
        monitor.join(5)
        return monitor, code, err.getvalue()

    def commands(self, monitor):
        return [r['execute'] for r in monitor.requests if r['execute'] not in ('qmp_capabilities',)]

    ATTACH = ['attach', '--slot', '2', '--port', '10812', '--export', 'vol-0123456789abcdef0',
              '--serial', 'vol0123456789abcdef0']

    def test_a_volume_is_plugged_from_its_nbd_export_into_its_root_port(self):
        monitor, code, err = self.control(self.ATTACH)
        self.assertEqual(0, code, err)
        self.assertEqual(['qom-list', 'query-named-block-nodes', 'blockdev-add', 'device_add'], self.commands(monitor))
        added = {r['execute']: r['arguments'] for r in monitor.requests if 'arguments' in r}
        self.assertEqual({'driver': 'raw', 'node-name': 'floci-vol-2', 'file': {
            'driver': 'nbd', 'server': {'type': 'inet', 'host': '127.0.0.1', 'port': '10812'},
            'export': 'vol-0123456789abcdef0'}}, added['blockdev-add'])
        self.assertEqual({'driver': 'virtio-blk-pci', 'id': 'floci-vol-2', 'drive': 'floci-vol-2',
                          'serial': 'vol0123456789abcdef0', 'bus': 'floci-port-2'}, added['device_add'])

    def test_attaching_again_leaves_the_plugged_disk_and_another_disk_in_the_slot_is_refused(self):
        monitor, code, _ = self.control(self.ATTACH, devices={'floci-vol-2': 'vol0123456789abcdef0'},
                                        nodes={'floci-vol-2'})
        self.assertEqual(0, code)
        self.assertEqual(['qom-list', 'qom-get'], self.commands(monitor))
        os.unlink(self.socket)
        monitor, code, err = self.control(self.ATTACH, devices={'floci-vol-2': 'volother'})
        self.assertEqual(vm_control.REFUSED, code)
        self.assertIn('another disk', err)

    def test_a_disk_the_emulator_refuses_leaves_no_block_node_behind(self):
        monitor, code, _ = self.control(self.ATTACH, refuse={'device_add'})
        self.assertEqual(vm_control.REFUSED, code)
        self.assertEqual(['qom-list', 'query-named-block-nodes', 'blockdev-add', 'device_add', 'blockdev-del'],
                         self.commands(monitor))
        self.assertEqual(set(), monitor.nodes)

    def test_a_volume_is_unplugged_once_the_guest_released_it_then_its_node_removed(self):
        monitor, code, err = self.control(['detach', '--slot', '2'], devices={'floci-vol-2': 'vol0123456789abcdef0'},
                                          nodes={'floci-vol-2'})
        self.assertEqual(0, code, err)
        self.assertEqual(['qom-list', 'device_del', 'query-named-block-nodes', 'blockdev-del'], self.commands(monitor))
        self.assertEqual(({}, set()), (monitor.devices, monitor.nodes))

    def test_a_guest_that_never_releases_the_disk_keeps_it_and_its_node(self):
        monitor, code, err = self.control(['--timeout', '1', 'detach', '--slot', '2'],
                                          devices={'floci-vol-2': 'vol0123456789abcdef0'}, nodes={'floci-vol-2'},
                                          eject=False)
        self.assertEqual(vm_control.TIMED_OUT, code, err)
        self.assertNotIn('blockdev-del', self.commands(monitor))
        self.assertEqual({'floci-vol-2'}, monitor.nodes)

    def test_detaching_what_is_gone_already_is_done(self):
        monitor, code, _ = self.control(['detach', '--slot', '5'])
        self.assertEqual(0, code)
        self.assertEqual(['qom-list', 'query-named-block-nodes'], self.commands(monitor))

    def test_an_absent_monitor_is_never_answered_for(self):
        err = io.StringIO()
        code = vm_control.run(1, 'detach', {'slot': 0}, err, socket_path=self.socket, lock_path=self.lock)
        self.assertEqual(vm_control.UNREACHABLE, code)

    def test_arguments(self):
        self.assertEqual((30, 'detach', {'slot': 7}), vm_control.parse(['detach', '--slot', '7']))
        self.assertEqual((5, 'attach', {'slot': 0, 'port': 10810, 'export': 'vol-0abc1234',
                                        'serial': 'vol0abc1234'}),
                         vm_control.parse(['--timeout', '5', 'attach', '--slot', '0', '--port', '10810',
                                           '--export', 'vol-0abc1234', '--serial', 'vol0abc1234']))
        for bad in [[], ['detach'], ['detach', '--slot', '8'], ['detach', '--slot', '-1'], ['eject', '--slot', '0'],
                    ['attach', '--slot', '0', '--port', '10810', '--export', '../x', '--serial', 'vol1'],
                    ['attach', '--slot', '0', '--port', '10810', '--export', 'vol-0abc1234', '--serial', 'a,b'],
                    ['attach', '--slot', '0', '--port', '0', '--export', 'vol-0abc1234', '--serial', 'vol1'],
                    ['detach', '--port', '1', '--slot', '0']]:
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    vm_control.parse(bad)

    def test_the_launcher_offers_a_root_port_per_slot_after_the_root_disk(self):
        command = launcher.qemu_command(launcher.guest_config(ENV), 'tcg')
        ports = [command[i + 1] for i, part in enumerate(command) if part == '-device'
                 and command[i + 1].startswith('pcie-root-port')]
        self.assertEqual(['pcie-root-port,id=floci-port-%d,chassis=%d' % (n, n + 1) for n in range(8)], ports)
        self.assertEqual(vm_control.ROOT_PORTS, launcher.ROOT_PORTS)
        self.assertLess(command.index('virtio-blk-pci,drive=root'), command.index(ports[0]))


if __name__ == '__main__':
    unittest.main()
