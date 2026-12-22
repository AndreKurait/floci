"""Unit checks of the guest trust-anchor installer, without a guest.

    python3 -I -B -m unittest discover -s <this directory> -p 'test_eic_trust_anchor.py'
"""
import base64
import importlib.machinery
import importlib.util
import io
import os
import subprocess
import tarfile
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
loader = importlib.machinery.SourceFileLoader('floci_eic_trust_anchor', os.path.join(HERE, 'floci-eic-trust-anchor'))
spec = importlib.util.spec_from_loader('floci_eic_trust_anchor', loader)
anchor = importlib.util.module_from_spec(spec)
loader.exec_module(anchor)

DER = bytes([0x30, 0x82, 0x01, 0x0a]) + bytes(range(256))
B64 = base64.b64encode(DER).decode()
PEM = '-----BEGIN CERTIFICATE-----\n' + '\n'.join(B64[i:i + 64] for i in range(0, len(B64), 64)) \
      + '\n-----END CERTIFICATE-----\n'


class ValidateTest(unittest.TestCase):

    def test_one_certificate_under_a_plain_name_is_accepted(self):
        pem, name = anchor.validate(PEM.encode(), b'Floci_Local_CA\n')
        self.assertEqual(PEM, pem)
        self.assertEqual('Floci_Local_CA', name)

    def test_anything_else_is_refused(self):
        for pem, name in ((PEM + PEM, 'Floci'), ('not a pem', 'Floci'), (PEM, '../etc/passwd'), (PEM, 'a/b'),
                          (PEM, ''), (PEM.replace('MII', '!!!'), 'Floci'), ('junk\n' + PEM, 'Floci'),
                          ('-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n', 'Floci')):
            with self.subTest(pem=pem[:20], name=name):
                with self.assertRaises(ValueError):
                    anchor.validate(pem.encode(), name.encode())


def config_disk(members, pad=10240):
    """A config disk's bytes: a ustar archive of (name, content, type) padded with zeros, as a block device reads."""
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode='w', format=tarfile.USTAR_FORMAT) as archive:
        for name, content, kind in members:
            info = tarfile.TarInfo(name)
            info.type = kind
            info.size = len(content) if kind == tarfile.REGTYPE else 0
            archive.addfile(info, io.BytesIO(content) if kind == tarfile.REGTYPE else None)
    data = buffer.getvalue()
    return data + bytes(max(0, pad - len(data)))


GOOD = [('eic-anchor.pem', PEM.encode(), tarfile.REGTYPE), ('eic-anchor-name', b'Floci_Local_CA', tarfile.REGTYPE)]


class ConfigDiskTest(unittest.TestCase):

    def test_the_anchor_is_read_from_the_disks_raw_bytes(self):
        self.assertEqual((PEM, 'Floci_Local_CA'), anchor.read_config(config_disk(GOOD)))

    def test_a_disk_holding_anything_else_is_refused(self):
        for members in (GOOD[:1], GOOD + [('extra', b'x', tarfile.REGTYPE)], GOOD + [GOOD[0]],
                        [GOOD[0], ('eic-anchor-name', b'', tarfile.SYMTYPE)],
                        [('eic-anchor.pem', b'x' * (64 * 1024 + 1), tarfile.REGTYPE), GOOD[1]],
                        [('../eic-anchor.pem', PEM.encode(), tarfile.REGTYPE), GOOD[1]],
                        [GOOD[0], ('eic-anchor-name', b'../etc/passwd', tarfile.REGTYPE)]):
            with self.subTest(members=[m[0] for m in members]):
                with self.assertRaises(ValueError):
                    anchor.read_config(config_disk(members))
        with self.assertRaises(tarfile.TarError):
            anchor.read_config(b'not a tar archive at all' * 40)

    def test_the_disk_is_found_by_its_serial_and_must_be_read_only(self):
        with tempfile.TemporaryDirectory() as directory:
            sys_block = os.path.join(directory, 'block')
            for name, serial, ro in (('vda', '', '0'), ('vdb', 'floci-config', '1'), ('sda', 'floci-config', '1')):
                os.makedirs(os.path.join(sys_block, name))
                for attribute, value in (('serial', serial + '\n'), ('ro', ro + '\n')):
                    with open(os.path.join(sys_block, name, attribute), 'w') as handle:
                        handle.write(value)
            self.assertEqual('/dev/vdb', anchor.find_config_device(sys_block))
            with open(os.path.join(sys_block, 'vdb', 'ro'), 'w') as handle:
                handle.write('0\n')
            with self.assertRaises(ValueError):
                anchor.find_config_device(sys_block)
            os.rename(os.path.join(sys_block, 'vdb'), os.path.join(sys_block, 'xvdb'))
            self.assertIsNone(anchor.find_config_device(sys_block))
            self.assertIsNone(anchor.find_config_device(os.path.join(directory, 'none')))


class InstallTest(unittest.TestCase):

    def test_the_anchor_goes_to_the_trust_store_and_under_its_common_name(self):
        with tempfile.TemporaryDirectory() as directory:
            anchors = os.path.join(directory, 'anchors')
            by_name = os.path.join(directory, 'certs')
            calls = []

            def run(args, check):
                calls.append(args)
                return subprocess.CompletedProcess(args, 0)

            anchor.install(PEM, 'Floci_Local_CA', anchors, by_name, run)
            for path in (os.path.join(anchors, 'Floci_Local_CA.pem'), os.path.join(by_name, 'Floci_Local_CA.pem')):
                with open(path) as handle:
                    self.assertEqual(PEM, handle.read())
                self.assertEqual(0o644, os.stat(path).st_mode & 0o777)
            self.assertEqual([['update-ca-trust', 'extract'], ['openssl', 'rehash', by_name]], calls)


if __name__ == '__main__':
    unittest.main()
