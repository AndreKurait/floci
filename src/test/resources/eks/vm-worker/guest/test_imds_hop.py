"""Unit checks of the guest metadata hop relay, without a guest, a namespace or a metadata service.

    python3 -I -m unittest discover -s <this directory> -p 'test_imds_hop.py'
"""
import importlib.machinery
import importlib.util
import json
import os
import socket
import tempfile
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
loader = importlib.machinery.SourceFileLoader('floci_imds_hop', os.path.join(HERE, 'floci-imds-hop'))
spec = importlib.util.spec_from_loader('floci_imds_hop', loader)
hop = importlib.util.module_from_spec(spec)
loader.exec_module(hop)

TOKEN_RESPONSE = (b'HTTP/1.1 200 OK\r\nx-aws-ec2-metadata-token-ttl-seconds: 60\r\n'
                  b'x-floci-put-response-hop-limit: 2\r\ncontent-length: 4\r\nconnection: keep-alive\r\n\r\nTOKN')


class RequestTest(unittest.TestCase):

    def test_a_token_put_asks_for_the_hop_limit_and_a_client_cannot_supply_it(self):
        head = (b'PUT /latest/api/token HTTP/1.1\r\nHost: 169.254.169.254\r\n'
                b'X-aws-ec2-metadata-token-ttl-seconds: 60\r\nx-floci-put-response-hop-limit: 64\r\n'
                b'X-Floci-Put-Response-Hop-Limit-Request: 9\r\nConnection: keep-alive')
        start, headers = hop.parse_head(head)
        request = hop.upstream_request(start, headers, b'').decode()
        self.assertTrue(request.startswith('PUT /latest/api/token HTTP/1.1\r\n'))
        self.assertIn('X-aws-ec2-metadata-token-ttl-seconds: 60\r\n', request)
        self.assertEqual(1, request.lower().count('x-floci-put-response-hop-limit-request: 1'))
        self.assertNotIn('hop-limit: 64', request.lower())
        self.assertIn('Content-Length: 0\r\n', request)
        self.assertTrue(request.endswith('Connection: close\r\n\r\n'))

    def test_every_put_asks_for_the_hop_limit_whatever_path_or_form_it_names(self):
        for target in ('/latest/api/token', '/latest/api/token/', '/latest/./api/token', '/latest/api/%74oken',
                       '//latest/api/token', '/latest/api/token?x=1', 'http://169.254.169.254/latest/api/token',
                       '/latest/meta-data/instance-id'):
            for method in ('PUT', 'put'):
                with self.subTest(target=target, method=method):
                    start, headers = hop.parse_head(('%s %s HTTP/1.1\r\nHost: 169.254.169.254\r\n'
                                                     'X-aws-ec2-metadata-token-ttl-seconds: 60' % (method, target))
                                                    .encode())
                    request = hop.upstream_request(start, headers, b'').decode()
                    self.assertEqual(1, request.lower().count('x-floci-put-response-hop-limit-request: 1'))

    def test_a_get_goes_on_unchanged(self):
        start, headers = hop.parse_head(b'GET /latest/meta-data/instance-id HTTP/1.1\r\nHost: 169.254.169.254\r\n'
                                        b'X-aws-ec2-metadata-token: abc')
        request = hop.upstream_request(start, headers, b'').decode()
        self.assertNotIn('hop-limit', request.lower())
        self.assertIn('X-aws-ec2-metadata-token: abc\r\n', request)

    def test_a_malformed_request_is_refused(self):
        for head in (b'GET /x', b'GET /x HTTP/1.1\r\nbad header', b'GET /x HTTP/1.1\r\n :x'):
            with self.subTest(head=head):
                with self.assertRaises(hop.HttpError):
                    hop.parse_head(head)


class ResponseTest(unittest.TestCase):

    def test_a_token_is_sent_with_the_hop_limit_floci_names_and_without_its_header(self):
        response, ttl, status = hop.client_response(TOKEN_RESPONSE, True)
        self.assertEqual(2, ttl)
        self.assertEqual('200', status)
        text = response.decode()
        self.assertNotIn('x-floci', text.lower())
        self.assertIn('x-aws-ec2-metadata-token-ttl-seconds: 60\r\n', text)
        self.assertTrue(text.endswith('Content-Length: 4\r\nConnection: close\r\n\r\nTOKN'))

    def test_an_unknown_hop_limit_fails_closed_and_is_clamped(self):
        for raw, expected in ((b'HTTP/1.1 200 OK\r\n\r\nT', 1),
                              (b'HTTP/1.1 200 OK\r\nx-floci-put-response-hop-limit: x\r\n\r\nT', 1),
                              (b'HTTP/1.1 200 OK\r\nx-floci-put-response-hop-limit: 0\r\n\r\nT', 1),
                              (b'HTTP/1.1 200 OK\r\nx-floci-put-response-hop-limit: 99\r\n\r\nT', 64)):
            with self.subTest(raw=raw):
                self.assertEqual(expected, hop.client_response(raw, True)[1])

    def test_every_put_response_is_limited_whatever_its_status(self):
        for raw in (b'HTTP/1.1 200 OK\r\nx-floci-put-response-hop-limit: 1\r\n\r\nT',
                    b'HTTP/1.1 404 Not Found\r\n\r\n', b'HTTP/1.1 400 Bad Request\r\n\r\nbad ttl'):
            with self.subTest(raw=raw):
                self.assertEqual(1, hop.client_response(raw, True)[1])

    def test_a_token_carried_by_any_other_method_is_limited_too(self):
        raw = b'HTTP/1.1 200 OK\r\nX-aws-ec2-metadata-token-ttl-seconds: 60\r\n\r\nTOKN'
        self.assertEqual(1, hop.client_response(raw, False)[1])

    def test_every_other_response_keeps_the_default_ttl(self):
        self.assertIsNone(hop.client_response(b'HTTP/1.1 401 Unauthorized\r\n\r\n', False)[1])
        self.assertIsNone(hop.client_response(b'HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok', False)[1])


class NetworkTest(unittest.TestCase):

    def test_the_container_subnets_come_from_the_guests_cni_configuration(self):
        with tempfile.NamedTemporaryFile('w', suffix='.conflist', delete=False) as handle:
            json.dump({'plugins': [{'type': 'bridge', 'ipam': {'ranges': [[{'subnet': '10.88.0.0/16'}]]}},
                                   {'type': 'portmap'}]}, handle)
        try:
            self.assertEqual(['10.88.0.0/16'], hop.pod_subnets(handle.name))
        finally:
            os.unlink(handle.name)

    def test_loose_reverse_path_filtering_is_set_on_the_hops_interface_only(self):
        self.assertEqual([('fimds0', '2')], hop.rp_filter_settings())

    def test_the_relay_is_run_to_configure_or_to_serve_and_nothing_else(self):
        for argv in ([], ['--serve', '--configure'], ['serve'], ['--help']):
            with self.subTest(argv=argv):
                with self.assertRaises(SystemExit):
                    hop.main(argv)

    def test_only_container_traffic_takes_the_hop(self):
        commands = [' '.join(c) for c in hop.network_commands(['10.88.0.0/16'])]
        self.assertIn('ip rule add from 10.88.0.0/16 to 169.254.169.254/32 lookup 170 priority 1000', commands)
        self.assertIn('ip route replace 169.254.169.254/32 via 169.254.0.2 dev fimds0 table 170', commands)
        self.assertIn('ip -n floci-imds address replace 169.254.169.254/32 dev fimds1', commands)
        self.assertIn('ip -n floci-imds route replace 10.88.0.0/16 via 169.254.0.1 dev fimds1', commands)
        self.assertFalse(any('route' in c and 'table' not in c and '-n' not in c and '169.254.169.254' in c
                             for c in commands))


class FailClosedTest(unittest.TestCase):

    def test_container_metadata_traffic_leaving_any_other_way_than_the_hop_is_dropped(self):
        ruleset = hop.firewall_ruleset(['10.88.0.0/16', '10.89.0.0/16'])
        lines = [line.strip() for line in ruleset.splitlines()]
        # Replaced whole and atomically, so a reapply never leaves a gap or a duplicate.
        self.assertEqual(['add table inet floci_imds_hop', 'delete table inet floci_imds_hop',
                          'table inet floci_imds_hop {'], lines[:3])
        self.assertIn('type filter hook forward priority -10; policy accept;', lines)
        self.assertIn('ip saddr { 10.88.0.0/16, 10.89.0.0/16 } ip daddr 169.254.169.254 oifname != "fimds0" '
                      'counter drop', lines)
        # Only forwarded traffic: the guest's own processes, host-network containers included, are never touched.
        self.assertFalse(any('hook output' in line or 'hook input' in line for line in lines))

    def test_systemd_networkd_leaves_the_hops_rule_and_route_alone(self):
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'networkd-floci-imds.conf')) as handle:
            lines = [line.strip() for line in handle if line.strip() and not line.startswith('#')]
        self.assertEqual(['[Network]', 'ManageForeignRoutingPolicyRules=no', 'ManageForeignRoutes=no'], lines)


class Recording:
    """A real socket whose IP TTL changes are recorded before they are applied."""

    def __init__(self, sock):
        self.sock = sock
        self.ttls = []

    def setsockopt(self, level, option, value):
        if (level, option) == (socket.IPPROTO_IP, socket.IP_TTL):
            self.ttls.append(value)
            self.applied = None
            self.sock.setsockopt(level, option, value)
            self.applied = self.sock.getsockopt(level, option)
            return None
        return self.sock.setsockopt(level, option, value)

    def __getattr__(self, name):
        return getattr(self.sock, name)


class RelayTest(unittest.TestCase):

    def relay(self, request, upstream_response):
        upstream = socket.socket()
        upstream.bind(('127.0.0.1', 0))
        upstream.listen(1)
        received = {}

        def answer():
            conn, _ = upstream.accept()
            data = b''
            while b'\r\n\r\n' not in data:
                data += conn.recv(4096)
            received['request'] = data
            conn.sendall(upstream_response)
            conn.close()

        thread = threading.Thread(target=answer)
        thread.start()
        listener = socket.socket()
        listener.bind(('127.0.0.1', 0))
        listener.listen(1)
        client = socket.create_connection(listener.getsockname())
        server_side, _ = listener.accept()
        recording = Recording(server_side)
        client.sendall(request)
        ttl = hop.relay_one(recording, connect=lambda: socket.create_connection(upstream.getsockname()))
        reply = b''
        while True:
            chunk = client.recv(65536)
            if not chunk:
                break
            reply += chunk
        thread.join(5)
        for s in (client, listener, upstream):
            s.close()
        return ttl, recording, reply, received['request']

    def test_a_token_put_is_relayed_and_written_with_the_hop_limit_as_its_ttl(self):
        ttl, recording, reply, upstream = self.relay(
            b'PUT /latest/api/token HTTP/1.1\r\nHost: 169.254.169.254\r\n'
            b'X-aws-ec2-metadata-token-ttl-seconds: 60\r\n\r\n', TOKEN_RESPONSE)
        self.assertEqual(2, ttl)
        self.assertEqual([2], recording.ttls)
        self.assertEqual(2, recording.applied)
        self.assertIn(b'x-floci-put-response-hop-limit-request: 1', upstream)
        self.assertTrue(reply.endswith(b'\r\n\r\nTOKN'))
        self.assertNotIn(b'x-floci', reply.lower())

    def test_a_variant_path_put_is_still_written_with_the_hop_limit(self):
        ttl, recording, reply, upstream = self.relay(
            b'PUT /latest/./api/%74oken/ HTTP/1.1\r\nHost: 169.254.169.254\r\n'
            b'X-aws-ec2-metadata-token-ttl-seconds: 60\r\n\r\n',
            TOKEN_RESPONSE.replace(b'hop-limit: 2', b'hop-limit: 1'))
        self.assertEqual(1, ttl)
        self.assertEqual([1], recording.ttls)
        self.assertIn(b'x-floci-put-response-hop-limit-request: 1', upstream)

    def test_a_put_floci_names_no_hop_limit_for_is_written_with_ttl_one(self):
        ttl, recording, _, _ = self.relay(
            b'PUT /latest/api/token HTTP/1.1\r\nHost: 169.254.169.254\r\n'
            b'X-aws-ec2-metadata-token-ttl-seconds: 60\r\n\r\n',
            b'HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nTOKN')
        self.assertEqual(1, ttl)
        self.assertEqual([1], recording.ttls)

    def test_a_chunked_request_is_closed_unanswered_and_never_relayed(self):
        listener = socket.socket()
        listener.bind(('127.0.0.1', 0))
        listener.listen(1)
        client = socket.create_connection(listener.getsockname())
        server_side, _ = listener.accept()
        client.sendall(b'PUT /latest/api/token HTTP/1.1\r\nHost: 169.254.169.254\r\n'
                       b'Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n')
        connected = []
        self.assertIsNone(hop.relay_one(server_side, connect=lambda: connected.append(1)))
        self.assertEqual(b'', client.recv(65536))
        self.assertEqual([], connected)
        client.close()
        listener.close()

    def test_an_unreachable_metadata_service_gets_no_made_up_answer(self):
        listener = socket.socket()
        listener.bind(('127.0.0.1', 0))
        listener.listen(1)
        client = socket.create_connection(listener.getsockname())
        server_side, _ = listener.accept()
        client.sendall(b'GET /latest/meta-data/ HTTP/1.1\r\nHost: 169.254.169.254\r\n\r\n')

        def refuse():
            raise ConnectionRefusedError('no metadata service')

        self.assertIsNone(hop.relay_one(server_side, connect=refuse))
        self.assertEqual(b'', client.recv(65536))
        client.close()
        listener.close()

    def test_a_get_is_relayed_with_the_default_ttl(self):
        ttl, recording, reply, upstream = self.relay(
            b'GET /latest/meta-data/instance-id HTTP/1.1\r\nHost: 169.254.169.254\r\n\r\n',
            b'HTTP/1.1 200 OK\r\nContent-Length: 19\r\n\r\ni-0123456789abcdef0')
        self.assertIsNone(ttl)
        self.assertEqual([], recording.ttls)
        self.assertTrue(reply.endswith(b'i-0123456789abcdef0'))


if __name__ == '__main__':
    unittest.main()
