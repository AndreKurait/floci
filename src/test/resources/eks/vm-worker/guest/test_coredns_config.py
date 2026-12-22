"""Unit checks of the node-local cluster DNS configuration, without a guest.

    python3 -I -B -m unittest discover -s <this directory> -p 'test_coredns_config.py'
"""
import base64
import importlib.machinery
import importlib.util
import io
import json
import os
import subprocess
import tarfile
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
loader = importlib.machinery.SourceFileLoader('floci_coredns_config', os.path.join(HERE, 'floci-coredns-config'))
spec = importlib.util.spec_from_loader('floci_coredns_config', loader)
dns = importlib.util.module_from_spec(spec)
loader.exec_module(dns)

CA = base64.b64encode(b'-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n').decode()


def kubeconfig(**changes):
    config = {
        'apiVersion': 'v1', 'kind': 'Config', 'current-context': 'coredns',
        'clusters': [{'name': 'cluster', 'cluster': {'server': 'https://10.202.0.2:6443',
                                                      'certificate-authority-data': CA}}],
        'users': [{'name': 'coredns', 'user': {'token': 'eyJhbGciOiJSUzI1NiJ9.e30.c2ln'}}],
        'contexts': [{'name': 'coredns', 'context': {'cluster': 'cluster', 'user': 'coredns'}}],
    }
    config.update(changes)
    return json.dumps(config).encode()


def disk(members, pad=10240):
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode='w', format=tarfile.USTAR_FORMAT) as archive:
        for name, content, kind in members:
            info = tarfile.TarInfo(name)
            info.type = kind
            info.size = len(content) if kind == tarfile.REGTYPE else 0
            archive.addfile(info, io.BytesIO(content) if kind == tarfile.REGTYPE else None)
    data = buffer.getvalue()
    return data + bytes(max(0, pad - len(data)))


GOOD = [('cluster-dns', b'10.100.0.10\n', tarfile.REGTYPE), ('kubeconfig', kubeconfig(), tarfile.REGTYPE)]


class AddressTest(unittest.TestCase):

    def test_one_unicast_ipv4_address_is_accepted(self):
        self.assertEqual('10.100.0.10', dns.cluster_dns(b'10.100.0.10\n'))
        self.assertEqual('172.20.0.10', dns.cluster_dns(b'172.20.0.10'))

    def test_anything_else_is_refused(self):
        for text in (b'127.0.0.1', b'169.254.169.254', b'224.0.0.1', b'0.0.0.0', b'240.0.0.1', b'fd00::10',
                     b'10.100.0.10/32', b'010.100.0.10', b'10.100.0.10 10.100.0.11', b'', b'kube-dns'):
            with self.subTest(text=text):
                with self.assertRaises(ValueError):
                    dns.cluster_dns(text)


class KubeconfigTest(unittest.TestCase):

    def test_a_token_kubeconfig_for_one_https_cluster_is_accepted(self):
        accepted = json.loads(dns.kubeconfig(kubeconfig()))
        self.assertEqual('eyJhbGciOiJSUzI1NiJ9.e30.c2ln', accepted['users'][0]['user']['token'])

    def test_any_other_credential_or_shape_is_refused(self):
        base = json.loads(kubeconfig())

        def variant(change):
            config = json.loads(json.dumps(base))
            change(config)
            return json.dumps(config).encode()

        variants = {
            'exec plugin': lambda c: c['users'][0]['user'].update(exec={'command': 'aws'}),
            'client certificate': lambda c: c['users'][0]['user'].update({'client-certificate': '/etc/x'}),
            'token file': lambda c: c['users'][0].update(user={'tokenFile': '/var/run/token'}),
            'empty token': lambda c: c['users'][0].update(user={'token': ''}),
            'plain http': lambda c: c['clusters'][0]['cluster'].update(server='http://10.202.0.2:6443'),
            'insecure': lambda c: c['clusters'][0]['cluster'].update({'insecure-skip-tls-verify': True}),
            'CA file': lambda c: c['clusters'][0].update(cluster={'server': 'https://10.202.0.2:6443',
                                                                    'certificate-authority': '/etc/ca'}),
            'two users': lambda c: c['users'].append(c['users'][0]),
            'other context': lambda c: c.update({'current-context': 'admin'}),
            'context naming another user': lambda c: c['contexts'][0]['context'].update(user='admin'),
            'not a kubeconfig': lambda c: c.update(kind='Secret'),
            'cluster not an object': lambda c: c.update(clusters=['https://10.202.0.2:6443']),
            'user without fields': lambda c: c['users'][0].pop('user'),
        }
        for name, change in variants.items():
            with self.subTest(name):
                with self.assertRaises(ValueError):
                    dns.kubeconfig(variant(change))
        with self.assertRaises(ValueError):
            dns.kubeconfig(b'not json')


class CorefileTest(unittest.TestCase):

    def test_it_is_awss_default_corefile_for_the_cluster_dns_address(self):
        text = dns.corefile('10.100.0.10')
        self.assertTrue(text.startswith('.:53 {\n    bind 10.100.0.10\n'))
        for line in ('10.100.0.10 kube-dns.kube-system.svc.cluster.local', 'fallthrough', 'health localhost:8080',
                     'ready localhost:8181', 'kubernetes cluster.local in-addr.arpa ip6.arpa {',
                     'kubeconfig /etc/kubernetes/coredns/kubeconfig', 'pods insecure',
                     'fallthrough in-addr.arpa ip6.arpa', 'prometheus localhost:9153', 'forward . /etc/resolv.conf',
                     'cache 30', 'loop', 'reload 5s 2s', 'loadbalance'):
            self.assertIn(line, text)
        self.assertNotIn('10.100.0.10:', text)
        self.assertEqual(text.count('{'), text.count('}'))


class DiskTest(unittest.TestCase):

    def test_the_configuration_is_read_from_the_disks_raw_bytes(self):
        address, text = dns.read_config(disk(GOOD))
        self.assertEqual('10.100.0.10', address)
        self.assertEqual(json.loads(kubeconfig()), json.loads(text))

    def test_a_disk_holding_anything_else_is_refused(self):
        for members in (GOOD[:1], GOOD + [('extra', b'x', tarfile.REGTYPE)], GOOD + [GOOD[0]],
                        [GOOD[0], ('kubeconfig', b'', tarfile.SYMTYPE)],
                        [GOOD[0], ('kubeconfig', b'x' * (64 * 1024 + 1), tarfile.REGTYPE)],
                        [('../cluster-dns', b'10.100.0.10', tarfile.REGTYPE), GOOD[1]],
                        [('cluster-dns', b'127.0.0.1', tarfile.REGTYPE), GOOD[1]]):
            with self.subTest(members=[m[0] for m in members]):
                with self.assertRaises(ValueError):
                    dns.read_config(disk(members))

    def test_the_disk_is_found_by_its_serial_and_must_be_read_only(self):
        with tempfile.TemporaryDirectory() as directory:
            sys_block = os.path.join(directory, 'block')
            for name, serial, ro in (('vda', '', '0'), ('vdb', 'floci-config', '1'), ('vdc', 'floci-dns', '1')):
                os.makedirs(os.path.join(sys_block, name))
                for attribute, value in (('serial', serial + '\n'), ('ro', ro + '\n')):
                    with open(os.path.join(sys_block, name, attribute), 'w') as handle:
                        handle.write(value)
            self.assertEqual('/dev/vdc', dns.find_device(sys_block))
            with open(os.path.join(sys_block, 'vdc', 'ro'), 'w') as handle:
                handle.write('0\n')
            with self.assertRaises(ValueError):
                dns.find_device(sys_block)
            self.assertIsNone(dns.find_device(os.path.join(directory, 'none')))


class InstallTest(unittest.TestCase):

    def test_the_kubeconfig_then_the_address_then_the_corefile_are_installed(self):
        with tempfile.TemporaryDirectory() as directory:
            corefile = os.path.join(directory, 'coredns', 'Corefile')
            config = os.path.join(directory, 'kubernetes', 'coredns', 'kubeconfig')
            calls = []

            def run(args, check, **kwargs):
                self.assertFalse(os.path.exists(corefile), 'the Corefile comes last')
                calls.append(args)
                return subprocess.CompletedProcess(args, 0)

            text = dns.kubeconfig(kubeconfig())
            dns.install('10.100.0.10', text, corefile, config, (os.getuid(), os.getgid()), run)

            with open(config) as handle:
                self.assertEqual(text, handle.read())
            self.assertEqual(0o640, os.stat(config).st_mode & 0o777)
            with open(corefile) as handle:
                self.assertEqual(dns.corefile('10.100.0.10', config), handle.read())
            self.assertEqual(0o644, os.stat(corefile).st_mode & 0o777)
            self.assertEqual([['/usr/sbin/ip', 'link', 'add', 'floci-dns0', 'type', 'dummy'],
                              ['/usr/sbin/ip', 'address', 'flush', 'dev', 'floci-dns0'],
                              ['/usr/sbin/ip', 'address', 'replace', '10.100.0.10/32', 'dev', 'floci-dns0'],
                              ['/usr/sbin/ip', 'link', 'set', 'floci-dns0', 'up']], calls)

    def test_a_failed_address_step_leaves_neither_the_kubeconfig_nor_the_corefile(self):
        with tempfile.TemporaryDirectory() as directory:
            corefile = os.path.join(directory, 'coredns', 'Corefile')
            config = os.path.join(directory, 'kubernetes', 'coredns', 'kubeconfig')

            def run(args, check, **kwargs):
                if args[1:3] == ['address', 'replace']:
                    raise subprocess.CalledProcessError(2, args)
                return subprocess.CompletedProcess(args, 0)

            with self.assertRaises(subprocess.CalledProcessError):
                dns.install('10.100.0.10', dns.kubeconfig(kubeconfig()), corefile, config,
                            (os.getuid(), os.getgid()), run)
            self.assertFalse(os.path.lexists(config), 'the token file is removed')
            self.assertFalse(os.path.lexists(corefile))

    def test_main_exits_non_zero_when_the_configuration_cannot_be_installed(self):
        installed = dns.install
        found = dns.find_device
        data = disk(GOOD)
        with tempfile.TemporaryDirectory() as directory:
            device = os.path.join(directory, 'vdc')
            with open(device, 'wb') as handle:
                handle.write(data)

            def failing(*args, **kwargs):
                raise subprocess.CalledProcessError(2, ['ip'])

            forgotten = []
            dns.install, dns.find_device = failing, lambda: device
            original_forget = dns.forget
            dns.forget = lambda paths=(): forgotten.append(paths)
            try:
                self.assertEqual(1, dns.main())
            finally:
                dns.install, dns.find_device, dns.forget = installed, found, original_forget
            self.assertEqual(1, len(forgotten), 'what an earlier boot left was removed first')

    def test_a_write_that_fails_partway_leaves_no_temporary_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'kubernetes', 'coredns', 'kubeconfig')
            chown = os.chown

            def failing_chown(*args):
                raise PermissionError('chown refused')

            dns.os.chown = failing_chown
            try:
                with self.assertRaises(PermissionError):
                    dns.write(path, 'token-bearing content', 0o640, (0, 0))
            finally:
                dns.os.chown = chown
            self.assertEqual([], os.listdir(os.path.dirname(path)), 'neither the file nor its temporary is left')

    def test_a_temporary_file_a_cut_short_write_left_is_forgotten(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'kubeconfig')
            with open(path + dns.TEMPORARY_SUFFIX, 'w') as handle:
                handle.write('from a write a power loss cut short')
            dns.forget((path,))
            self.assertEqual([], os.listdir(directory))

    def test_an_earlier_boots_configuration_is_forgotten_first(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = [os.path.join(directory, name) for name in ('Corefile', 'kubeconfig')]
            for path in paths:
                with open(path, 'w') as handle:
                    handle.write('from an earlier boot')
            dns.forget(paths)
            self.assertFalse(any(os.path.lexists(path) for path in paths))
            dns.forget(paths)


class UnitTest(unittest.TestCase):

    def read(self, name):
        with open(os.path.join(HERE, name)) as handle:
            return handle.read()

    def test_coredns_runs_unprivileged_after_its_configuration_and_only_with_one(self):
        unit = self.read('coredns.service')
        for line in ('Requires=floci-coredns-config.service', 'After=floci-coredns-config.service network.target',
                     'Before=kubelet.service', 'ConditionPathExists=/etc/coredns/Corefile', 'User=coredns',
                     'ExecStart=/usr/local/bin/coredns -conf /etc/coredns/Corefile',
                     'AmbientCapabilities=CAP_NET_BIND_SERVICE', 'CapabilityBoundingSet=CAP_NET_BIND_SERVICE',
                     'NoNewPrivileges=yes', 'ProtectSystem=strict'):
            self.assertIn(line + '\n', unit)
        config = self.read('floci-coredns-config.service')
        self.assertIn('Before=coredns.service kubelet.service\n', config)
        self.assertIn('ExecStart=/usr/bin/python3 -I /usr/local/libexec/floci-coredns-config\n', config)


if __name__ == '__main__':
    unittest.main()
