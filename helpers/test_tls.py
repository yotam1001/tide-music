"""Offline proof that the shared TLS context verifies exactly like stock requests."""
import datetime
import importlib.util
import ipaddress
import os
import select
import socket
import ssl
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

import youtube_music

DAY = datetime.timedelta(days=1)


def make_certificate(name, issuer=None, address="127.0.0.1", start=-1, end=30):
    """A P-256 certificate: a CA without an issuer or address, otherwise a server leaf."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, name)])
    parent, signer = issuer or (None, key)
    authority = address is None
    now = datetime.datetime.now(datetime.timezone.utc)
    builder = (x509.CertificateBuilder().subject_name(subject)
               .issuer_name(parent.subject if parent else subject)
               .public_key(key.public_key()).serial_number(x509.random_serial_number())
               .not_valid_before(now + start * DAY).not_valid_after(now + end * DAY)
               .add_extension(x509.BasicConstraints(ca=authority, path_length=None), critical=True)
               .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
               .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(signer.public_key()), critical=False)
               .add_extension(x509.KeyUsage(
                   digital_signature=True, key_cert_sign=authority, crl_sign=authority,
                   content_commitment=False, key_encipherment=False, data_encipherment=False,
                   key_agreement=False, encipher_only=False, decipher_only=False), critical=True))
    if address:
        builder = builder.add_extension(
            x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address(address))]), critical=False)
    return builder.sign(signer, hashes.SHA256()), key


def pem(certificate):
    from cryptography.hazmat.primitives.serialization import Encoding
    return certificate.public_bytes(Encoding.PEM)


class Handler(BaseHTTPRequestHandler):
    """Answers GET, and tunnels CONNECT so the same server can act as a proxy."""

    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Length", "2")
        self.end_headers()
        self.wfile.write(b"ok")

    def do_CONNECT(self):
        self.server.tunnels += 1
        # An inspecting proxy answers as the target, with its own certificate.
        host, port = (self.server.impersonate or self.path).split(":")
        with socket.create_connection((host, int(port)), timeout=5) as upstream:
            self.send_response(200)
            self.end_headers()
            while True:
                pending = getattr(self.connection, "pending", int)()
                ready = [self.connection] if pending else select.select([self.connection, upstream], [], [], 5)[0]
                if not ready:
                    return
                for source in ready:
                    data = source.recv(65536)
                    if not data:
                        return
                    (upstream if source is self.connection else self.connection).sendall(data)

    def log_message(self, *args):
        pass


class Server(ThreadingHTTPServer):
    daemon_threads = True
    tunnels = 0
    impersonate = None
    request_queue_size = 128

    def handle_error(self, request, client_address):
        pass  # A client that rejects the certificate drops the connection.


@unittest.skipUnless(all(importlib.util.find_spec(name) for name in ("requests", "cryptography")),
                     "needs the packaged helper runtime and a certificate generator")
class SharedTlsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        folder = tempfile.TemporaryDirectory()
        cls.addClassCleanup(folder.cleanup)
        cls.folder = Path(folder.name)
        trusted, other = make_certificate("Trusted", address=None), make_certificate("Other", address=None)
        cls.bundle, cls.other_bundle = cls.folder / "trusted.pem", cls.folder / "other.pem"
        cls.bundle.write_bytes(pem(trusted[0]))
        cls.other_bundle.write_bytes(pem(other[0]))
        cls.good = cls.serve("good", make_certificate("good", trusted))
        cls.untrusted = cls.serve("untrusted", make_certificate("untrusted", other))
        cls.bad = {
            "self signed": cls.serve("self", make_certificate("self")),
            "expired": cls.serve("expired", make_certificate("expired", trusted, start=-30, end=-1)),
            "not yet valid": cls.serve("future", make_certificate("future", trusted, start=10)),
            "wrong host": cls.serve("wrong", make_certificate("127.0.0.1", trusted, address="127.0.0.2")),
            "untrusted root": cls.untrusted,
        }
        cls.plain = cls.serve("plain")
        cls.inspector = cls.serve("inspector")
        cls.inspector.impersonate = "127.0.0.1:%d" % cls.untrusted.server_port

    @classmethod
    def serve(cls, name, identity=None):
        server = Server(("127.0.0.1", 0), Handler)
        if identity:
            from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat
            path = cls.folder / (name + "-server.pem")
            path.write_bytes(pem(identity[0]) + identity[1].private_bytes(
                Encoding.PEM, PrivateFormat.PKCS8, NoEncryption()))
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(path)
            server.socket = context.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
        threading.Thread(target=server.serve_forever, args=(0.05,), daemon=True).start()
        cls.addClassCleanup(server.server_close)
        cls.addClassCleanup(server.shutdown)
        server.url = "%s://127.0.0.1:%d" % ("https" if identity else "http", server.server_port)
        return server

    def setUp(self):
        import requests
        import urllib3.connection
        self.requests = requests
        youtube_music.shared_tls_context.cache_clear()
        self.addCleanup(youtube_music.shared_tls_context.cache_clear)
        environment = {name: value for name, value in os.environ.items() if name.upper() not in
                       ("REQUESTS_CA_BUNDLE", "CURL_CA_BUNDLE", "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "SSLKEYLOGFILE")}
        self.enter(patch.dict(os.environ, {**environment, "NO_PROXY": "127.0.0.1"}, clear=True))
        self.enter(patch("requests.adapters.DEFAULT_CA_BUNDLE_PATH", str(self.bundle)))
        self.handshakes = []
        wrap = urllib3.connection.ssl_wrap_socket

        def record(*args, **kwargs):
            self.handshakes.append(kwargs)
            return wrap(*args, **kwargs)

        self.enter(patch("urllib3.connection.ssl_wrap_socket", record))

    def enter(self, manager):
        manager.__enter__()
        self.addCleanup(manager.__exit__, None, None, None)

    def session(self, stock=False):
        session = self.requests.Session() if stock else youtube_music.provider_session()
        self.addCleanup(session.close)
        return session

    def get(self, session, server, **options):
        return session.get(server.url, timeout=10, headers={"Connection": "close"}, **options).text

    def assert_shared(self, handshake, shared=True):
        context = youtube_music.shared_tls_context(str(self.bundle))
        self.assertEqual(handshake["ssl_context"] is context, shared)
        self.assertEqual(handshake["ca_certs"] is None, shared)

    def test_context_matches_the_one_requests_builds(self):
        import certifi
        for bundle in (str(self.bundle), certifi.where()):
            with self.subTest(bundle=Path(bundle).name), \
                    patch("requests.adapters.DEFAULT_CA_BUNDLE_PATH", bundle):
                self.handshakes.clear()
                for stock in (True, False):
                    try:
                        self.get(self.session(stock), self.good)
                    except self.requests.exceptions.SSLError:
                        self.assertNotEqual(bundle, str(self.bundle))
                old, new = [handshake["ssl_context"] for handshake in self.handshakes]
                self.assertIsNot(old, new)
                self.assertIs(new, youtube_music.shared_tls_context(bundle))
                for name in ("protocol", "options", "minimum_version", "maximum_version", "verify_mode",
                             "verify_flags", "check_hostname", "hostname_checks_common_name",
                             "post_handshake_auth", "security_level", "keylog_filename"):
                    self.assertEqual(getattr(old, name), getattr(new, name), name)
                self.assertEqual(old.get_ciphers(), new.get_ciphers())
                self.assertEqual(old.cert_store_stats(), new.cert_store_stats())
                self.assertEqual(sorted(old.get_ca_certs(True)), sorted(new.get_ca_certs(True)))
        self.assertEqual(new.verify_mode, ssl.CERT_REQUIRED)
        self.assertTrue(new.check_hostname)

    def test_bad_certificates_are_rejected_like_stock(self):
        reasons = {}
        for stock in (True, False):
            session = self.session(stock)
            for name, server in self.bad.items():
                with self.subTest(name, stock=stock):
                    # A good connection first, so nothing it leaves behind can help a bad one.
                    self.assertEqual(self.get(session, self.good), "ok")
                    with self.assertRaises(self.requests.exceptions.SSLError) as caught:
                        self.get(session, server)
                    error = caught.exception.args[0].reason.args[0]
                    self.assertIsInstance(error, ssl.SSLCertVerificationError)
                    self.assertEqual(reasons.setdefault(name, error.verify_code), error.verify_code)
        self.assertEqual(len(set(reasons.values())), len(reasons), reasons)

    def test_parallel_connections_and_sessions_load_the_roots_once(self):
        load, loads = ssl.SSLContext.load_verify_locations, []

        def count(context, *args, **kwargs):
            loads.append(context)
            return load(context, *args, **kwargs)

        with patch.object(ssl.SSLContext, "load_verify_locations", count):
            first, second = self.session(), self.session()
            servers = [self.good, self.untrusted, self.good, self.bad["wrong host"]] * 50

            def attempt(job):
                try:
                    return self.get(*job)
                except self.requests.exceptions.SSLError:
                    return "rejected"

            with ThreadPoolExecutor(32) as pool:
                results = list(pool.map(attempt, zip([first, first, second, second] * 50, servers)))
        self.assertEqual(results, ["ok", "rejected"] * 100)
        self.assertEqual(len(self.handshakes), 200)
        self.assertEqual(len(loads), 1)
        for handshake in self.handshakes:
            self.assert_shared(handshake)

    def test_custom_bundles_keep_the_stock_path(self):
        for name in ("REQUESTS_CA_BUNDLE", "CURL_CA_BUNDLE"):
            with self.subTest(name), patch.dict(os.environ, {name: str(self.other_bundle)}):
                self.handshakes.clear()
                session = self.session()
                self.assertEqual(self.get(session, self.untrusted), "ok")
                with self.assertRaises(self.requests.exceptions.SSLError):
                    self.get(session, self.good)
                for handshake in self.handshakes:
                    self.assert_shared(handshake, False)
                    self.assertEqual(handshake["ca_certs"], str(self.other_bundle))

    def test_inspecting_proxy_needs_its_authority_in_a_custom_bundle(self):
        proxies = {"https": self.inspector.url}
        session = self.session()
        with self.assertRaises(self.requests.exceptions.SSLError):
            self.get(session, self.good, proxies=proxies)
        self.assert_shared(self.handshakes[0])
        with patch.dict(os.environ, {"REQUESTS_CA_BUNDLE": str(self.other_bundle)}):
            self.assertEqual(self.get(session, self.good, proxies=proxies), "ok")
        # The custom authority must not leak into the shared context.
        with self.assertRaises(self.requests.exceptions.SSLError):
            self.get(session, self.good, proxies=proxies)
        self.assertEqual(self.inspector.tunnels, 3)

    def test_a_stalled_handshake_times_out_without_blocking_others(self):
        session = self.session()
        with socket.create_server(("127.0.0.1", 0)) as silent, ThreadPoolExecutor(1) as pool:
            url = "https://127.0.0.1:%d" % silent.getsockname()[1]
            stalled = pool.submit(session.get, url, timeout=2)
            for _ in range(5):
                self.assertEqual(self.get(session, self.good), "ok")
            self.assertFalse(stalled.done())
            with self.assertRaises(self.requests.exceptions.Timeout):
                stalled.result(10)
        self.assertEqual(self.get(session, self.good), "ok")

    def assert_stock_and_verifying(self, session):
        self.handshakes.clear()
        self.assertEqual(self.get(session, self.good), "ok")
        for server in self.bad.values():
            with self.assertRaises(self.requests.exceptions.SSLError):
                self.get(session, server)
        for handshake in self.handshakes:
            self.assertEqual(handshake["ca_certs"], str(self.bundle))

    def test_a_context_that_does_not_verify_is_never_used(self):
        from urllib3.util.ssl_ import create_urllib3_context as build

        def unverified(**options):
            return build(cert_reqs=ssl.CERT_NONE)

        def any_host(**options):
            context = build(**options)
            context.check_hostname = False
            return context

        for weak in (unverified, any_host):
            with self.subTest(weak.__name__):
                with patch("urllib3.util.ssl_.create_urllib3_context", weak):
                    session = self.session()
                self.assertIs(type(session.get_adapter(self.good.url)), self.requests.adapters.HTTPAdapter)
                self.assert_stock_and_verifying(session)
        # Weakened after setup: the next request leaves it.
        session = self.session()
        self.assertEqual(self.get(session, self.good), "ok")
        youtube_music.shared_tls_context(str(self.bundle)).check_hostname = False
        self.assert_stock_and_verifying(session)

    def test_unexpected_library_behaviour_uses_the_stock_adapter(self):
        from urllib3.connectionpool import HTTPSConnectionPool
        adapter, create = self.requests.adapters.HTTPAdapter, HTTPSConnectionPool._new_conn

        def ignores_context(self, request, verify, proxies=None, cert=None):
            return self.poolmanager.connection_from_url(request.url)

        def skips_hostname(pool):
            connection = create(pool)
            connection.assert_hostname = False
            return connection

        for owner, name, changed in ((adapter, "get_connection_with_tls_context", ignores_context),
                                     (HTTPSConnectionPool, "_new_conn", skips_hostname),
                                     (HTTPSConnectionPool, "_new_conn", None)):
            with self.subTest(getattr(changed, "__name__", "missing")):
                with patch.object(owner, name, changed):
                    session = self.session()
                self.assertIs(type(session.get_adapter(self.good.url)), adapter)
                self.assert_stock_and_verifying(session)

    def test_a_bundle_that_loads_fewer_roots_uses_the_stock_adapter(self):
        root = self.bundle.read_bytes()
        bundle = self.folder / "partial.pem"
        for name, content in (("repeated", root * 2), ("unread block", root + root.replace(b" CERTIFICATE", b" OTHER"))):
            with self.subTest(name), patch("requests.adapters.DEFAULT_CA_BUNDLE_PATH", str(bundle)):
                bundle.write_bytes(content)
                session = self.session()
                self.assertIs(type(session.get_adapter(self.good.url)), self.requests.adapters.HTTPAdapter)
                self.assertEqual(self.get(session, self.good), "ok")
                with self.assertRaises(self.requests.exceptions.SSLError):
                    self.get(session, self.untrusted)

    def test_an_unverified_request_cannot_weaken_the_shared_context(self):
        session = self.session()
        self.assertEqual(self.get(session, self.good), "ok")
        self.assertEqual(self.get(session, self.untrusted, verify=False), "ok")
        self.assertIsNot(self.handshakes[0]["ssl_context"], self.handshakes[1]["ssl_context"])
        for server in self.bad.values():
            with self.assertRaises(self.requests.exceptions.SSLError):
                self.get(session, server)
        self.assertEqual(self.get(session, self.good), "ok")

    def test_plain_proxy_tunnels_through_the_shared_context(self):
        session, before = self.session(), self.plain.tunnels
        proxies = {"https": self.plain.url}
        self.assertEqual(self.get(session, self.good, proxies=proxies), "ok")
        for server in self.bad.values():
            with self.assertRaises(self.requests.exceptions.SSLError):
                self.get(session, server, proxies=proxies)
        self.assertEqual(self.plain.tunnels - before, 1 + len(self.bad))
        for handshake in self.handshakes:
            self.assert_shared(handshake)

    def test_tls_proxy_is_verified_with_the_stock_bundle(self):
        session, before = self.session(), self.good.tunnels
        self.assertEqual(self.get(session, self.good), "ok")
        self.handshakes.clear()
        proxies = {"https": self.good.url}
        for _ in range(2):
            self.assertEqual(self.get(session, self.good, proxies=proxies), "ok")
        self.assertEqual(len(self.handshakes), 4)
        for handshake in self.handshakes:
            self.assert_shared(handshake, False)
            self.assertEqual(handshake["ca_certs"], str(self.bundle))
        with self.assertRaises(self.requests.exceptions.SSLError):
            self.get(session, self.untrusted, proxies=proxies)
        self.assertEqual(self.good.tunnels - before, 3)
        # The proxy's own certificate is checked before any tunnel opens.
        before = self.untrusted.tunnels
        with self.assertRaises((self.requests.exceptions.SSLError, self.requests.exceptions.ProxyError)):
            self.get(session, self.good, proxies={"https": self.untrusted.url})
        self.assertEqual(self.untrusted.tunnels, before)

    def test_an_unusable_bundle_falls_back_to_stock_and_still_verifies(self):
        broken = self.folder / "broken.pem"
        for name, content in (("missing", None), ("empty", b""), ("no certificate", b"fixture\n"),
                              ("truncated", self.bundle.read_bytes()[:-60]),
                              ("not text", b"\xff\xfe\x00")):
            with self.subTest(name), patch("requests.adapters.DEFAULT_CA_BUNDLE_PATH", str(broken)):
                broken.unlink(missing_ok=True)
                if content is not None:
                    broken.write_bytes(content)
                session = self.session()
                self.assertIs(type(session.get_adapter(self.good.url)), self.requests.adapters.HTTPAdapter)
                for server in (self.good, self.untrusted):
                    with self.assertRaises(OSError):
                        self.get(session, server)
                # The failure is not remembered: a repaired bundle works again.
                broken.write_bytes(self.bundle.read_bytes())
                self.assertEqual(self.get(self.session(), self.good), "ok")
                self.assertEqual(youtube_music.shared_tls_context.cache_info().currsize, 1)
            youtube_music.shared_tls_context.cache_clear()

    def test_bundle_path_may_contain_other_scripts(self):
        folder = self.folder / "מוזיקה 音楽"
        folder.mkdir()
        bundle = folder / "roots.pem"
        bundle.write_bytes(self.bundle.read_bytes())
        with patch("requests.adapters.DEFAULT_CA_BUNDLE_PATH", str(bundle)):
            session = self.session()
            self.assertEqual(self.get(session, self.good), "ok")
            self.assertIs(self.handshakes[0]["ssl_context"], youtube_music.shared_tls_context(str(bundle)))
            with self.assertRaises(self.requests.exceptions.SSLError):
                self.get(session, self.untrusted)

    @unittest.skipUnless(importlib.util.find_spec("ytmusicapi"), "needs the packaged helper runtime")
    def test_provider_clients_use_the_shared_context(self):
        client, session = youtube_music.create_client(
            {"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "0"})
        self.addCleanup(session.close)
        self.assertEqual(self.get(client._session, self.good), "ok")
        self.assert_shared(self.handshakes[0])


if __name__ == "__main__":
    unittest.main()
