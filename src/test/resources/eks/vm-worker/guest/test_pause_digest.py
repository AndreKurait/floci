"""Unit checks of the guest's sandbox-image digest record, without a guest.

    python3 -I -B -m unittest discover -s <this directory> -p 'test_pause_digest.py'
"""
import importlib.machinery
import importlib.util
import os
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
loader = importlib.machinery.SourceFileLoader('floci_pause_digest', os.path.join(HERE, 'floci-pause-digest'))
spec = importlib.util.spec_from_loader('floci_pause_digest', loader)
pause = importlib.util.module_from_spec(spec)
loader.exec_module(pause)

DIGEST = 'sha256:bb7ba1817d29246c4cc311985d1f030cfe628c157b9de5f4e033ed3b3a5cf112'
OTHER = 'sha256:' + 'e' * 64
HEADER = 'REF' + ' ' * 70 + 'TYPE' + ' ' * 39 + 'DIGEST' + ' ' * 66 + 'SIZE      PLATFORMS   LABELS'
MANIFEST = 'application/vnd.oci.image.manifest.v1+json'


def row(ref, digest=DIGEST, labels='io.cri-containerd.image=managed'):
    return '%-72s %-43s %s 721.8 KiB linux/amd64 %s' % (ref, MANIFEST, digest, labels)


# A guest's image listing: the cached sandbox image under its tag and its source name, and no digest record.
CACHED_LISTING = '\n'.join([HEADER, row('docker.io/example/eks-pause:20261211-01'),
                       row('localhost/kubernetes/pause:latest', labels='io.cri-containerd.image=managed,'
                           'io.cri-containerd.pinned=pinned'),
                       row('sha256:df9fb0cb6b6dec22b92950fd71a502846268be09043e81c78f27a943c668ddb6')]) + '\n'


class PlanTest(unittest.TestCase):

    def test_the_digest_record_of_the_cached_image_is_added_as_a_pull_by_digest_leaves_it(self):
        self.assertEqual(['images', 'tag', '--force', 'localhost/kubernetes/pause:latest',
                          'localhost/kubernetes/pause@' + DIGEST], pause.plan(CACHED_LISTING))

    def test_nothing_is_done_when_the_record_names_the_cached_manifest(self):
        listing = CACHED_LISTING + row('localhost/kubernetes/pause@' + DIGEST) + '\n'
        self.assertIsNone(pause.plan(listing))

    def test_a_stale_digest_record_is_replaced_by_the_cached_manifests(self):
        listing = CACHED_LISTING + row('localhost/kubernetes/pause@' + OTHER, digest=OTHER) + '\n'
        self.assertEqual('localhost/kubernetes/pause@' + DIGEST, pause.plan(listing)[-1])

    def test_the_digest_is_the_cached_images_own_and_never_a_pinned_one(self):
        listing = CACHED_LISTING.replace(DIGEST, OTHER)
        self.assertEqual('localhost/kubernetes/pause@' + OTHER, pause.plan(listing)[-1])

    def test_a_missing_cached_image_or_an_unexpected_listing_fails_closed(self):
        with self.assertRaises(SystemExit):
            pause.plan('\n'.join([HEADER, row('docker.io/example/eks-pause:20261211-01')]))
        with self.assertRaises(ValueError):
            pause.plan('NAME DIGEST\n')
        with self.assertRaises(ValueError):
            pause.plan('')

    def test_names(self):
        self.assertEqual('localhost:5000/x/pause@' + DIGEST, pause.digest_name('localhost:5000/x/pause:3.10', DIGEST))
        self.assertEqual('localhost/kubernetes/pause@' + DIGEST, pause.digest_name('localhost/kubernetes/pause', DIGEST))


class DropInTest(unittest.TestCase):

    def test_kubelet_runs_it_before_it_starts(self):
        with open(os.path.join(HERE, 'kubelet-floci-pause-digest.conf')) as handle:
            text = handle.read()
        self.assertIn('[Service]\nExecStartPre=/usr/local/libexec/floci-pause-digest\n', text)
        self.assertNotIn('ExecStartPre=-', text, 'a failure must keep kubelet from starting')


if __name__ == '__main__':
    unittest.main()
