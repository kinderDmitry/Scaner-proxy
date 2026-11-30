import base64
from datetime import datetime, timedelta, timezone
import importlib.util
import io
import json
import os
import tempfile
import unittest
from types import SimpleNamespace
import urllib.parse
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

MODULE = Path(__file__).parents[1] / "scripts" / "build_catalog.py"
spec = importlib.util.spec_from_file_location("build_catalog", MODULE)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)


class FeedParsingTests(unittest.TestCase):
    def test_parses_vless_reality_websocket(self):
        link = "vless://11111111-1111-4111-8111-111111111111@example.com:443?security=reality&sni=cdn.example.com&pbk=public&sid=abcd&type=ws&path=%2Fedge#DE-node"
        item = mod.parse_link(link)
        self.assertEqual(item["protocol"], "VLESS")
        self.assertEqual(item["query"]["path"], "/edge")
        self.assertEqual(item["query"]["security"], "reality")

    def test_parses_and_normalizes_socks5(self):
        item = mod.parse_link("socks5://user:p%40ss@example.com:1080#Frankfurt")
        self.assertEqual(item["protocol"], "SOCKS5")
        self.assertTrue(item["uri"].startswith("socks://"))
        self.assertEqual(item["password"], "p@ss")
        self.assertEqual(item["uri"], "socks://dXNlcjpwQHNz@example.com:1080#Frankfurt")

    def test_normalizes_socks_without_auth_to_explicit_empty_userinfo(self):
        item = mod.parse_link("socks5://192.0.2.10:1080#NoAuth")
        self.assertEqual(item["uri"], "socks://Og==@192.0.2.10:1080#NoAuth")
        self.assertEqual(item["username"], "")
        self.assertEqual(item["password"], "")

    def test_normalizes_socks_with_auth_to_username_password_at_host(self):
        item = mod.parse_link("socks://alice:p%40ss@192.0.2.10:1080")
        self.assertEqual(item["uri"], "socks://YWxpY2U6cEBzcw==@192.0.2.10:1080")
        self.assertEqual(item["username"], "alice")
        self.assertEqual(item["password"], "p@ss")

    def test_decodes_already_normalized_happ_socks_credentials_for_sing_box(self):
        item = mod.parse_link("socks://YWxpY2U6cEBzcw==@proxy.example:1080")
        self.assertEqual(item["username"], "alice")
        self.assertEqual(item["password"], "p@ss")
        outbound = mod.to_singbox_outbound(item)
        self.assertEqual(outbound["username"], "alice")
        self.assertEqual(outbound["password"], "p@ss")

    def test_rejects_unsupported_or_malformed_links(self):
        self.assertIsNone(mod.parse_link("vmess://abc"))
        self.assertIsNone(mod.parse_link("vless://uuid@example.com"))
        self.assertIsNone(mod.parse_link("ssr://opaque"))
        self.assertIsNone(mod.parse_link("not a proxy"))

    def test_parses_only_happ_supported_vmess_trojan_shadowsocks_and_hysteria2(self):
        vmess = {"add": "vmess.example", "port": "443",
                 "id": "11111111-1111-4111-8111-111111111111",
                 "aid": "0", "scy": "auto", "net": "ws", "tls": "tls",
                 "sni": "cdn.example", "path": "/ws", "host": "cdn.example"}
        encoded = base64.urlsafe_b64encode(json.dumps(vmess).encode()).decode().rstrip("=")
        self.assertEqual(mod.parse_link("vmess://" + encoded)["protocol"], "VMESS")
        self.assertEqual(mod.parse_link("trojan://secret@node.example:443?sni=cdn.example")["protocol"], "TROJAN")
        credentials = base64.urlsafe_b64encode(b"aes-128-gcm:secret").decode().rstrip("=")
        self.assertEqual(mod.parse_link("ss://" + credentials + "@node.example:8388")["protocol"], "SHADOWSOCKS")
        self.assertEqual(mod.parse_link("hysteria2://secret@node.example:443?sni=cdn.example")["protocol"], "HYSTERIA2")
        self.assertIsNone(mod.parse_link("hysteria://secret@node.example:443"))
        self.assertIsNone(mod.parse_link("tuic://11111111-1111-4111-8111-111111111111:secret@node.example:443"))
        self.assertIsNone(mod.parse_link("anytls://secret@node.example:443"))
        self.assertIsNone(mod.parse_link("wireguard://private-key@node.example:443"))
        self.assertIsNone(mod.parse_link("http://node.example:8080"))
        self.assertIsNone(mod.parse_link("ssh://user:pass@node.example:22"))

    def test_decodes_base64_subscription(self):
        body = "vless://11111111-1111-4111-8111-111111111111@example.com:443#node\n"
        self.assertIn("vless://", mod.decode_feed(base64.b64encode(body.encode())))


    def test_reads_uploaded_json_config_strings_and_objects(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "upload.json"
            path.write_text(json.dumps({"configs": [
                "vless://11111111-1111-4111-8111-111111111111@example.com:443#node",
                {"uri": "socks5://proxy.example:1080", "country": "Германия", "countryCode": "DE", "city": "Франкфурт"}
            ]}), encoding="utf-8")
            result = mod.fetch_uploaded(path)
            self.assertEqual(len(result), 2)
            self.assertEqual(result[0][0], "App upload")
            self.assertTrue(result[1][1].startswith("socks5://"))
            self.assertEqual(result[1][2], {"country": "Германия", "countryCode": "DE", "city": "Франкфурт"})


    def test_decrypts_hybrid_rsa_aes_uploaded_json(self):
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import padding, rsa
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        private_pem = private_key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption()).decode()
        public_key = private_key.public_key()
        key = bytes(range(32))
        iv = bytes(range(12))
        clear = json.dumps({"configs": ["socks5://proxy.example:1080"]}).encode()
        encrypted = AESGCM(key).encrypt(iv, clear, None)
        wrapped = public_key.encrypt(key, padding.OAEP(
            mgf=padding.MGF1(algorithm=hashes.SHA256()),
            algorithm=hashes.SHA256(), label=None))
        wrapper = {
            "encrypted": True,
            "algorithm": "AES-256-GCM+RSA-OAEP-256",
            "iv": base64.b64encode(iv).decode(),
            "ciphertext": base64.b64encode(encrypted).decode(),
            "wrappedKey": base64.b64encode(wrapped).decode()
        }
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "upload.json"
            path.write_text(json.dumps(wrapper), encoding="utf-8")
            with patch.dict(os.environ, {"UPLOAD_PRIVATE_KEY_PEM": private_pem}):
                result = mod.fetch_uploaded(path)
        self.assertEqual(result[0][1], "socks5://proxy.example:1080")


    def test_rejects_invalid_uploaded_json_shape(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "upload.json"
            path.write_text('{"configs":"not-an-array"}', encoding="utf-8")
            with self.assertRaises(ValueError):
                mod.fetch_uploaded(path)

    def test_rejects_untrusted_feed_hosts(self):
        self.assertTrue(mod.validate_source_url("https://raw.githubusercontent.com/u/r/main/list.txt"))
        self.assertFalse(mod.validate_source_url("https://example.com/list.txt"))
        self.assertFalse(mod.validate_source_url("http://raw.githubusercontent.com/u/r/main/list.txt"))

    def test_socks5_feed_protocol_hint_normalizes_address_only_rows(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "sources.json"
            path.write_text(json.dumps({"sources": [{
                "name": "SOCKS5 public list",
                "url": "https://raw.githubusercontent.com/example/list/main/socks5.txt",
                "protocol": "socks5"
            }]}), encoding="utf-8")
            with patch.object(mod.urllib.request, "urlopen", return_value=io.BytesIO(b"8.8.8.8:1080\n")):
                records = mod.fetch_sources(path)
        self.assertEqual(records, [("SOCKS5 public list", "socks5://8.8.8.8:1080")])


    def test_lookup_geo_via_proxy_uses_candidate_tunnel(self):
        response = SimpleNamespace(
            returncode=0,
            stdout=json.dumps({"success": True, "country": "Germany", "country_code": "DE", "city": "Nuremberg"})
        )
        with patch.object(mod.subprocess, "run", return_value=response) as run:
            geo = mod.lookup_geo_via_proxy(12345)
        self.assertEqual(geo, {"country": "Germany", "countryCode": "DE", "city": "Nuremberg"})
        command = run.call_args.args[0]
        self.assertIn("--proxy", command)
        self.assertIn("socks5h://127.0.0.1:12345", command)

    def test_lookup_geo_via_proxy_falls_back_to_second_provider(self):
        failed = SimpleNamespace(returncode=1, stdout="")
        fallback = SimpleNamespace(
            returncode=0,
            stdout=json.dumps({"country_name": "Germany", "country_code": "DE", "city": "Nuremberg"})
        )
        with patch.object(mod.subprocess, "run", side_effect=[failed, fallback]) as run:
            geo = mod.lookup_geo_via_proxy(12345)
        self.assertEqual(geo["countryCode"], "DE")
        self.assertEqual(geo["city"], "Nuremberg")
        self.assertEqual(run.call_count, 2)

class GeoTests(unittest.TestCase):
    def test_subscription_name_replaces_feed_label_with_location_only(self):
        uri = "vless://uuid@example.com:443?security=tls#old-feed-name"
        renamed = mod.with_location_label(uri, "🇩🇪 Германия · Франкфурт")
        self.assertEqual(urllib.parse.unquote(renamed.rsplit("#", 1)[1]), "🇩🇪 Германия · Франкфурт")

    def test_country_flag(self):
        self.assertEqual(mod.country_flag("DE"), "🇩🇪")
        self.assertEqual(mod.country_flag(""), "❗")


    def test_lookup_geo_falls_back_when_primary_provider_fails(self):
        from urllib.error import URLError
        address = "8.8.4.4"
        mod.GEO_CACHE.pop(address, None)
        response = io.BytesIO(json.dumps({
            "country_name": "Germany", "country": "DE", "city": "Frankfurt"
        }).encode("utf-8"))
        with (
            patch.object(mod.socket, "getaddrinfo", return_value=[(2, 1, 6, "", (address, 0))]),
            patch.object(mod.urllib.request, "urlopen", side_effect=[URLError("provider unavailable"), response]),
        ):
            result = mod.lookup_geo("fallback-geo-test.example")
        self.assertEqual(result["country"], "Germany")
        self.assertEqual(result["countryCode"], "DE")
        self.assertEqual(result["city"], "Frankfurt")

    def test_load_verified_cache_ignores_stale_and_unverified_nodes(self):
        now = datetime.now(timezone.utc)
        fresh = {
            "uri": "vless://11111111-1111-4111-8111-111111111111@proxy.example:443#fresh",
            "verified": True, "latencyMs": 42,
            "checkedAt": now.isoformat()
        }
        stale = dict(fresh, uri="trojan://secret@old.example:443#old",
                     checkedAt=(now - timedelta(minutes=20)).isoformat())
        invalid = dict(fresh, uri="socks5://bad.example:1080", verified=False)
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "data.json"
            path.write_text(json.dumps({"nodes": [fresh, stale, invalid]}), encoding="utf-8")
            cache = mod.load_verified_cache(path, ttl_seconds=600)
        self.assertEqual(len(cache), 1)
        self.assertIn("proxy.example", next(iter(cache.values()))["uri"])

    def test_verify_records_reuses_fresh_cached_result_but_rechecks_public_host(self):
        raw_uri = "vless://11111111-1111-4111-8111-111111111111@proxy.example:443"
        item = mod.parse_link(raw_uri)
        cached = {
            "uri": raw_uri + "#🇩🇪 Germany", "protocol": "VLESS",
            "host": "proxy.example", "port": 443, "verified": True,
            "latencyMs": 42, "checkedAt": datetime.now(timezone.utc).isoformat(),
            "services": {"YouTube": {"ok": True, "status": 204}}
        }
        key = mod.canonical_cache_key(raw_uri)
        with patch.object(mod, "is_public_host", return_value=True), \
             patch.object(mod, "test_candidate") as probe:
            count, verified = mod.verify_records(
                [("upload", raw_uri, {})], "sing-box", verified_cache={key: cached}
            )
        self.assertEqual(count, 1)
        self.assertEqual(len(verified), 1)
        self.assertEqual(verified[0]["latencyMs"], 42)
        probe.assert_not_called()

    def test_verify_records_does_not_reuse_cache_for_private_host(self):
        raw_uri = "vless://11111111-1111-4111-8111-111111111111@private.example:443"
        cached = {
            "uri": raw_uri, "protocol": "VLESS", "host": "private.example",
            "port": 443, "verified": True, "latencyMs": 42,
            "checkedAt": datetime.now(timezone.utc).isoformat()
        }
        key = mod.canonical_cache_key(raw_uri)
        with patch.object(mod, "is_public_host", return_value=False), \
             patch.object(mod, "test_candidate", return_value=None) as probe:
            count, verified = mod.verify_records(
                [("upload", raw_uri, {})], "sing-box", verified_cache={key: cached}
            )
        self.assertEqual(count, 1)
        self.assertEqual(verified, [])
        probe.assert_called_once()

class VerificationTests(unittest.TestCase):
    def test_public_scanner_verification_ignores_socks_and_keeps_only_vless(self):
        raw = [
            ("mixed-feed", "socks5://user:pass@proxy.example:1080", {}),
            ("mixed-feed", "vless://11111111-1111-4111-8111-111111111111@node.example:443?security=tls", {}),
        ]
        accepted = mod.parse_link(raw[1][1])
        with patch.object(mod, "test_candidate", return_value=accepted) as verify:
            count, nodes = mod.verify_records(raw, "sing-box", allowed_protocols={"VLESS"}, measure_details=False)
        self.assertEqual(count, 1)
        self.assertEqual([node["protocol"] for node in nodes], ["VLESS"])
        verify.assert_called_once()
        self.assertEqual(verify.call_args.args[2], False)
    def test_scanner_skips_xhttp_before_it_consumes_source_quota(self):
        raw = [
            ("large-feed", "vless://11111111-1111-4111-8111-111111111111@xhttp.example:443?security=tls&type=xhttp", {}),
            ("large-feed", "vless://22222222-2222-4222-8222-222222222222@first.example:443?security=tls&type=tcp", {}),
            ("large-feed", "vless://33333333-3333-4333-8333-333333333333@second.example:443?security=tls&type=tcp", {}),
        ]
        accepted = mod.parse_link(raw[1][1])
        with patch.object(mod, "test_candidate", return_value=accepted) as verify:
            count, nodes = mod.verify_records(
                raw, "sing-box", per_source_limit=1,
                allowed_protocols={"VLESS"}, measure_details=False
            )
        self.assertEqual(count, 1)
        self.assertEqual([node["host"] for node in nodes], ["first.example"])
        verify.assert_called_once()

    def test_scanner_never_exceeds_global_candidate_limit(self):
        raw = [
            (f"feed-{i}", f"socks5://node{i}.example:1080", {}) for i in range(10)
        ]
        with patch.object(mod, "test_candidate", side_effect=lambda item, _binary, _details=True: item):
            count, verified = mod.verify_records(
                raw, "unused-sing-box", max_candidates=1, per_source_limit=10
            )
        self.assertEqual(count, 1)
        self.assertEqual(len(verified), 1)

    def test_scanner_candidate_limits_are_expanded(self):
        self.assertEqual(mod.MAX_SCANNER_CANDIDATES, 1200)
        self.assertEqual(mod.MAX_SCANNER_PER_SOURCE, 400)

    def test_happ_tcp_ping_measures_direct_tcp_connect_latency(self):
        from unittest.mock import MagicMock
        clock = iter((10.0, 10.084))
        with patch.object(mod.time, "perf_counter", side_effect=lambda: next(clock)), \
             patch.object(mod.socket, "create_connection", return_value=MagicMock()) as connect:
            latency = mod.happ_tcp_ping("node.example", 443)
        self.assertEqual(latency, 84)
        connect.assert_called_once_with(("node.example", 443), timeout=5.0)

    def test_happ_tcp_ping_rejects_unreachable_nodes(self):
        with patch.object(mod.socket, "create_connection", side_effect=OSError("refused")):
            self.assertIsNone(mod.happ_tcp_ping("node.example", 443))

    def test_happ_via_proxy_get_ping_matches_default_get_mode(self):
        from types import SimpleNamespace
        response = SimpleNamespace(returncode=0, stdout="204 0.110000")
        with patch.object(mod.subprocess, "run", return_value=response) as run:
            latency = mod.happ_via_proxy_get_ping(10808)
        self.assertEqual(latency, 110)
        run.assert_called_once()
        command = run.call_args.args[0]
        self.assertIn("--request", command)
        self.assertEqual(command[command.index("--request") + 1], "GET")
        self.assertEqual(command[-1], "https://cp.cloudflare.com/generate_204")
        self.assertIn("socks5h://127.0.0.1:10808", command)
        self.assertIn("--max-time", command)
        self.assertEqual(command[command.index("--max-time") + 1], "10")
    def test_happ_via_proxy_get_ping_rejects_non_204_response(self):
        from types import SimpleNamespace
        for response in (
            SimpleNamespace(returncode=0, stdout="200 0.050000"),
            SimpleNamespace(returncode=28, stdout=""),
        ):
            with patch.object(mod.subprocess, "run", return_value=response):
                self.assertIsNone(mod.happ_via_proxy_get_ping(10808))
    def test_builds_vless_reality_outbound(self):
        item = mod.parse_link("vless://11111111-1111-4111-8111-111111111111@example.com:443?security=reality&sni=cdn.example.com&pbk=pub&sid=short&type=ws&path=%2Fws")
        outbound = mod.to_singbox_outbound(item)
        self.assertEqual(outbound["type"], "vless")
        self.assertTrue(outbound["tls"]["reality"]["enabled"])
        self.assertEqual(outbound["transport"]["path"], "/ws")

    def test_builds_authenticated_socks_outbound(self):
        item = mod.parse_link("socks5://user:pass@example.com:1080")
        outbound = mod.to_singbox_outbound(item)
        self.assertEqual(outbound["type"], "socks")
        self.assertEqual(outbound["username"], "user")

    def test_builds_happ_supported_vmess_trojan_shadowsocks_and_hysteria2_outbounds(self):
        vmess = {"add": "vmess.example", "port": "443",
                 "id": "11111111-1111-4111-8111-111111111111",
                 "aid": "0", "scy": "auto", "net": "ws", "tls": "tls",
                 "sni": "cdn.example", "path": "/ws", "host": "cdn.example"}
        encoded = base64.urlsafe_b64encode(json.dumps(vmess).encode()).decode().rstrip("=")
        vmess_out = mod.to_singbox_outbound(mod.parse_link("vmess://" + encoded))
        self.assertEqual(vmess_out["type"], "vmess")
        self.assertEqual(vmess_out["transport"]["type"], "ws")
        trojan = mod.to_singbox_outbound(mod.parse_link("trojan://secret@node.example:443?sni=cdn.example"))
        self.assertEqual(trojan["password"], "secret")
        ss_user = base64.urlsafe_b64encode(b"aes-128-gcm:secret").decode().rstrip("=")
        ss = mod.to_singbox_outbound(mod.parse_link("ss://" + ss_user + "@node.example:8388"))
        self.assertEqual(ss["method"], "aes-128-gcm")
        hy2 = mod.to_singbox_outbound(mod.parse_link("hysteria2://secret@node.example:443?obfs=salamander&obfs-password=pass"))
        self.assertEqual(hy2["obfs"]["password"], "pass")


    def test_service_checks_report_http_status_and_timeouts(self):
        from types import SimpleNamespace
        responses = [
            SimpleNamespace(returncode=0, stdout="204"),
            SimpleNamespace(returncode=0, stdout="403"),
            SimpleNamespace(returncode=0, stdout="401")
        ]
        with patch.object(mod.subprocess, "run", side_effect=responses) as run:
            results = mod.check_services(10808)
        self.assertTrue(results["YouTube"]["ok"])
        self.assertFalse(results["Instagram"]["ok"])
        self.assertEqual(results["Instagram"]["status"], 403)
        self.assertFalse(results["Telegram Web"]["ok"])
        self.assertEqual(results["Telegram Web"]["status"], 401)
        self.assertIn("https://web.telegram.org/a/", run.call_args_list[2].args[0])

    def test_rejects_private_and_unresolvable_hosts(self):
        with patch.object(mod.socket, "getaddrinfo", return_value=[(2, 1, 6, "", ("127.0.0.1", 0))]):
            self.assertFalse(mod.is_public_host("localhost"))
        with patch.object(mod.socket, "getaddrinfo", side_effect=OSError("DNS failure")):
            self.assertFalse(mod.is_public_host("bad.invalid"))


    def test_uploaded_only_build_skips_public_sources_and_preserves_scanner_catalog(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            (site / "sub").mkdir()
            (site / "sub" / "scanner.txt").write_text("existing scanner subscription", encoding="utf-8")
            (site / "data-scanner.json").write_text('{"total":7}', encoding="utf-8")
            with patch.object(mod, "fetch_uploaded", return_value=[]), \
                 patch.object(mod, "fetch_sources", side_effect=AssertionError("public feeds must not be fetched")):
                mod.build(Path(temp) / "sources.json", "sing-box", site, uploaded_only=True)
            self.assertEqual((site / "sub" / "scanner.txt").read_text(encoding="utf-8"),
                             "existing scanner subscription")
            self.assertEqual(json.loads((site / "data-scanner.json").read_text(encoding="utf-8"))["total"], 7)

class OutputTests(unittest.TestCase):
    def test_only_verified_nodes_are_written(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            good = {"uri": "socks://proxy.example:1080", "protocol": "SOCKS5", "host": "proxy.example",
                    "port": 1080, "name": "good", "checkedAt": "2026-01-01T00:00:00+00:00",
                    "test": "HAPP Via Proxy GET HTTP 204", "verified": True, "latencyMs": 42,
                    "services": {"YouTube": {"ok": True, "status": 204}, "Instagram": {"ok": False, "status": 403}}}
            mod.write_outputs([good], site)
            text = (site / "sub" / "all.raw.txt").read_text()
            expected_uri = mod.subscription_uri(good["uri"], "⚡ Автоподбор")
            self.assertIn(expected_uri, text)
            self.assertIn("#profile-update-interval: 1", text)
            data = json.loads((site / "data.json").read_text())
            self.assertEqual(data["total"], 1)
            self.assertEqual(data["protocols"]["SOCKS5"], 1)
            self.assertEqual(data["nodes"][0]["services"]["YouTube"]["ok"], True)
            self.assertIs(data["nodes"][0]["verified"], True)
            self.assertIn("Instagram", data["nodes"][0]["services"])

    def test_write_outputs_excludes_nodes_without_a_real_positive_ping(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            nodes = [
                {"uri": "socks://Og==@good.example:1080", "protocol": "SOCKS5",
                 "host": "good.example", "port": 1080, "verified": True, "latencyMs": 84},
                {"uri": "socks://Og==@missing.example:1080", "protocol": "SOCKS5",
                 "host": "missing.example", "port": 1080, "verified": True},
                {"uri": "socks://Og==@failed.example:1080", "protocol": "SOCKS5",
                 "host": "failed.example", "port": 1080, "verified": False, "latencyMs": 25},
                {"uri": "socks://Og==@zero.example:1080", "protocol": "SOCKS5",
                 "host": "zero.example", "port": 1080, "verified": True, "latencyMs": 0},
            ]
            mod.write_outputs(nodes, site, prefix="scanner")
            data = json.loads((site / "data-scanner.json").read_text(encoding="utf-8"))
            subscription = (site / "sub" / "scanner.txt").read_text(encoding="utf-8")
            self.assertEqual(data["total"], 1)
            self.assertEqual([node["host"] for node in data["nodes"]], ["good.example"])
            self.assertIn("good.example", subscription)
            self.assertNotIn("missing.example", subscription)
            self.assertNotIn("failed.example", subscription)
            self.assertNotIn("zero.example", subscription)
    def test_happ_subscription_urls_serve_plain_utf8_text_with_supported_uri_lines(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            node = {"uri": "socks://Og==@proxy.example:1080#Auto", "protocol": "SOCKS5",
                    "host": "proxy.example", "port": 1080, "speedMbps": 10.0, "latencyMs": 45, "verified": True}
            mod.write_outputs([node], site)
            mod.write_outputs([node], site, prefix="scanner")
            for name, title in (("all.txt", "JSON Upload"),
                                ("scanner.txt", "Global Scanner")):
                published = (site / "sub" / name).read_text(encoding="utf-8")
                raw_alias = (site / "sub" / name.replace(".txt", ".raw.txt")).read_text(encoding="utf-8")
                self.assertEqual(published, raw_alias)
                self.assertTrue(published.startswith("#profile-title: " + title + "\n"))
                self.assertIn("#profile-update-interval: 1\n", published)
                self.assertIn("#ping-type proxy\n", published)
                self.assertIn("#check-url-via-proxy: https://cp.cloudflare.com/generate_204\n", published)
                self.assertIn("#ping-result: time\n", published)
                self.assertIn("#subscription-ping-onopen-enabled: 1\n", published)
                self.assertIn("#ping-type proxy\n", published)
                self.assertNotIn("#proxy-ping-mode: default\n", published)
                self.assertNotIn("#subscriptions-sort-type: ping\n", published)
                self.assertIn("\nsocks://Og==@proxy.example:1080", published)
                self.assertNotIn("#subscription-auto-update-enable", published)
                self.assertFalse(published.startswith("I3Byb2ZpbGUt"))
                encoded = (site / "sub" / name.replace(".txt", ".base64")).read_text(encoding="ascii").strip()
                self.assertEqual(base64.b64decode(encoded, validate=True).decode("utf-8"), published)
            self.assertEqual((site / "sub" / "all-happ.txt").read_text(encoding="utf-8"),
                             (site / "sub" / "all.txt").read_text(encoding="utf-8"))
            self.assertEqual((site / "sub" / "scanner-happ.txt").read_text(encoding="utf-8"),
                             (site / "sub" / "scanner.txt").read_text(encoding="utf-8"))


    def test_vless_is_published_in_global_scanner_subscription_and_counted(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            node = {
                "uri": "vless://11111111-1111-4111-8111-111111111111@vless.example:443?security=tls#DE",
                "protocol": "VLESS", "host": "vless.example", "port": 443,
                "latencyMs": 145, "speedMbps": 12.5, "verified": True
            }
            mod.write_outputs([node], site, prefix="scanner")
            published = (site / "sub" / "scanner.txt").read_text(encoding="utf-8")
            data = json.loads((site / "data-scanner.json").read_text(encoding="utf-8"))
            self.assertIn("vless://", published)
            self.assertEqual(data["protocols"]["VLESS"], 1)
            self.assertEqual(data["protocols"]["SOCKS5"], 0)
            self.assertEqual(data["nodes"][0]["latencyMs"], 145)

    def test_scanner_txt_uses_one_global_configured_limit(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            site = root / "website"
            site.mkdir()
            (root / "scanner-settings.json").write_text('{"limit": 2}', encoding="utf-8")
            nodes = [
                {"uri": f"vless://11111111-1111-4111-8111-111111111111@node{i}.example:443?security=tls",
                 "protocol": "VLESS", "host": f"node{i}.example", "port": 443,
                 "latencyMs": 10+i, "verified": True}
                for i in range(5)
            ]
            mod.write_outputs(nodes, site, prefix="scanner")
            stable = (site / "sub" / "scanner.txt").read_text(encoding="utf-8")
            self.assertEqual(sum(line.startswith("vless://") for line in stable.splitlines()), 2)
            self.assertIn("Автоподбор", urllib.parse.unquote(stable))
            (root / "scanner-settings.json").write_text('{"limit": 4}', encoding="utf-8")
            mod.write_outputs(nodes, site, prefix="scanner")
            changed = (site / "sub" / "scanner.txt").read_text(encoding="utf-8")
            self.assertEqual(sum(line.startswith("vless://") for line in changed.splitlines()), 4)
            self.assertNotEqual(stable, changed)

    def test_happ_subscription_variants_preserve_limit_and_are_plain_text(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            nodes = [
                {"uri": f"socks://Og==@node{i}.example:1080#node{i}", "protocol": "SOCKS5",
                 "host": f"node{i}.example", "port": 1080, "speedMbps": 20-i, "latencyMs": 20+i, "verified": True}
                for i in range(3)
            ]
            mod.write_outputs(nodes, site, prefix="scanner")
            for limit in (1, 2, 3, 10, 25, 50, 100, 200, 500):
                for name in (f"scanner-{limit}.txt", f"scanner-happ-{limit}.txt"):
                    published = (site / "sub" / name).read_text(encoding="utf-8")
                    self.assertTrue(published.startswith("#profile-title: Global Scanner\n"))
                    self.assertIn("#ping-type proxy\n", published)
                    self.assertIn("#check-url-via-proxy: https://cp.cloudflare.com/generate_204\n", published)
                    self.assertIn("#ping-result: time\n", published)
                    self.assertIn("#subscription-ping-onopen-enabled: 1\n", published)
                    self.assertNotIn("#proxy-ping-mode: default\n", published)
                    self.assertNotIn("#subscriptions-sort-type: ping\n", published)
                    self.assertEqual(sum(line.startswith("socks://") for line in published.splitlines()), min(3, limit))
                    self.assertIn("Автоподбор", urllib.parse.unquote(published))
                    self.assertFalse(published.startswith("I3Byb2ZpbGUt"))
                encoded = (site / "sub" / f"scanner-{limit}.base64").read_text(encoding="ascii").strip()
                self.assertEqual(base64.b64decode(encoded, validate=True).decode("utf-8"),
                                 (site / "sub" / f"scanner-{limit}.txt").read_text(encoding="utf-8"))

    def test_no_uploaded_json_keeps_previous_catalog_without_failing(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sources = root / "sources.json"
            sources.write_text('{"sources":[]}', encoding="utf-8")
            site = root / "site"
            site.mkdir()
            current = site / "data.json"
            current.write_text("previous-catalog", encoding="utf-8")
            with patch.object(mod, "fetch_uploaded", return_value=[]):
                result = mod.build(sources, "missing-sing-box", site)
            self.assertEqual(result, {"candidates": 0, "verified": 0})
            self.assertEqual(current.read_text(encoding="utf-8"), "previous-catalog")

    def test_public_scanner_clears_stale_nodes_when_no_fresh_candidates_exist(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sources = root / "sources.json"
            sources.write_text('{"sources":[]}', encoding="utf-8")
            site = root / "site"
            site.mkdir()
            (site / "data-scanner.json").write_text(
                json.dumps({"total": 1, "nodes": [{"host": "stale.example"}]}), encoding="utf-8"
            )
            with patch.object(mod, "fetch_uploaded", return_value=[]):
                result = mod.build(sources, "missing-sing-box", site)
            self.assertEqual(result, {"candidates": 0, "verified": 0})
            current = json.loads((site / "data-scanner.json").read_text(encoding="utf-8"))
            self.assertEqual(current["total"], 0)
            self.assertEqual(current["nodes"], [])

    def test_public_scanner_clears_old_nodes_when_all_fresh_candidates_fail(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sources = root / "sources.json"
            sources.write_text('{"sources":[]}', encoding="utf-8")
            site = root / "site"
            site.mkdir()
            (site / "data-scanner.json").write_text(
                json.dumps({"total": 1, "nodes": [{"host": "stale.example"}]}), encoding="utf-8"
            )
            with patch.object(mod, "fetch_uploaded", return_value=[]):
                with patch.object(mod, "verify_records", side_effect=[(0, []), (1, [])]):
                    result = mod.build(sources, "missing-sing-box", site)
            self.assertEqual(result, {"candidates": 1, "verified": 0})
            current = json.loads((site / "data-scanner.json").read_text(encoding="utf-8"))
            self.assertEqual(current["total"], 0)
            self.assertEqual(current["nodes"], [])

    def test_subscription_starts_with_fastest_auto_pick_then_geo_named_configs(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            nodes = [
                {"uri": "socks://Og==@slow.example:1080", "protocol": "SOCKS5", "host": "slow.example", "port": 1080,
                 "speedMbps": 3.0, "latencyMs": 30, "verified": True, "country": "Germany", "countryCode": "DE", "city": "Berlin"},
                {"uri": "socks://Og==@fast.example:1080", "protocol": "SOCKS5", "host": "fast.example", "port": 1080,
                 "speedMbps": 30.0, "latencyMs": 80, "verified": True, "country": "France", "countryCode": "FR", "city": "Paris"},
                {"uri": "socks://Og==@mid.example:1080", "protocol": "SOCKS5", "host": "mid.example", "port": 1080,
                 "speedMbps": 12.0, "latencyMs": 50, "verified": True, "country": "Netherlands", "countryCode": "NL", "city": "Amsterdam"},
            ]
            mod.write_outputs(nodes, site)
            lines = [line for line in (site / "sub" / "all.raw.txt").read_text().splitlines() if line.startswith("socks://")]
            self.assertTrue(lines[0].startswith("socks://Og==@slow.example:1080"))
            self.assertIn("Автоподбор", urllib.parse.unquote(lines[0]))
            self.assertTrue(lines[1].startswith("socks://Og==@mid.example:1080"))
            self.assertIn("🇳🇱 Netherlands — Amsterdam", urllib.parse.unquote(lines[1]))
            self.assertTrue(lines[2].startswith("socks://Og==@fast.example:1080"))
            self.assertIn("🇫🇷 France — Paris", urllib.parse.unquote(lines[2]))

    def test_static_subscription_limits_always_keep_auto_pick_first(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            nodes = [
                {"uri": f"socks://node{i}.example:1080", "protocol": "SOCKS5", "host": f"node{i}.example",
                 "port": 1080, "speedMbps": float(100-i), "latencyMs": 20+i, "verified": True,
                 "country": "Germany", "countryCode": "DE", "city": f"City{i}"}
                for i in range(30)
            ]
            mod.write_outputs(nodes, site)
            for limit in (0, 10, 25, 50, 100, 200, 500):
                lines = [line for line in (site / "sub" / f"all-{limit}.raw.txt").read_text().splitlines()
                         if line.startswith("socks://")]
                self.assertEqual(len(lines), min(30, limit + 1))
                self.assertIn("Автоподбор", urllib.parse.unquote(lines[0]))
                self.assertTrue(lines[0].startswith("socks://Og==@node0.example:1080"))

    def test_duplicate_geo_labels_receive_unique_suffixes(self):
        nodes = [
            {"uri": "socks://Og==@first.example:1080", "country": "Germany", "countryCode": "DE", "city": "Berlin"},
            {"uri": "socks://Og==@second.example:1080", "country": "Germany", "countryCode": "DE", "city": "Berlin"},
            {"uri": "socks://Og==@third.example:1080", "country": "Germany", "countryCode": "DE", "city": "Berlin"},
        ]
        labels = [urllib.parse.unquote(line.rsplit("#", 1)[1]) for line in mod.subscription_lines(nodes)]
        self.assertEqual(labels[1:], ["🇩🇪 Germany — Berlin · 1", "🇩🇪 Germany — Berlin · 2"])

    def test_unknown_geo_is_explicit(self):
        node = {"uri": "socks://Og==@unknown.example:1080", "country": "", "countryCode": "", "city": ""}
        label = urllib.parse.unquote(mod.subscription_lines([{"uri": "socks://Og==@auto.example:1080"}, node])[1].rsplit("#", 1)[1])
        self.assertEqual(label, "❗ Неизвестная геолокация")

    def test_outputs_are_sorted_by_happ_get_latency(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            slower = {"uri": "socks://Og==@slow.example:1080", "protocol": "SOCKS5", "host": "slow.example",
                      "port": 1080, "name": "slow", "checkedAt": "2026-01-01", "test": "HTTPS",
                      "speedMbps": 4.0, "latencyMs": 90, "verified": True}
            faster = {"uri": "socks://Og==@fast.example:1080", "protocol": "SOCKS5", "host": "fast.example",
                      "port": 1080, "name": "fast", "checkedAt": "2026-01-01", "test": "HTTPS",
                      "speedMbps": 40.0, "latencyMs": 120, "verified": True}
            mod.write_outputs([slower, faster], site)
            lines = [line for line in (site / "sub" / "all.raw.txt").read_text().splitlines() if line.startswith("socks://")]
            self.assertTrue(lines[0].startswith(slower["uri"] + "#"))
            self.assertTrue(lines[1].startswith(faster["uri"] + "#"))
            self.assertIn("Автоподбор", urllib.parse.unquote(lines[0]))

    def test_first_empty_run_creates_valid_subscription_files(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sources = root / "sources.json"
            sources.write_text('{"sources":[]}', encoding="utf-8")
            site = root / "site"
            with patch.object(mod, "fetch_uploaded", return_value=[]):
                result = mod.build(sources, "missing-sing-box", site)
            self.assertEqual(result, {"candidates": 0, "verified": 0})
            self.assertEqual(json.loads((site / "data.json").read_text())["total"], 0)
            self.assertTrue((site / "sub" / "all.txt").exists())

    def test_uploaded_catalog_clears_stale_nodes_when_all_candidates_fail(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            (site / "sub").mkdir()
            (site / "data.json").write_text(
                json.dumps({"total": 1, "nodes": [{"host": "stale.example"}]}), encoding="utf-8"
            )
            (site / "sub" / "all.txt").write_text("socks://stale.example:1080", encoding="utf-8")
            raw = [("upload", "socks://new.example:1080", {})]
            with patch.object(mod, "fetch_uploaded", return_value=raw), \
                 patch.object(mod, "fetch_sources", side_effect=AssertionError("upload-only build must not fetch public feeds")), \
                 patch.object(mod, "verify_records", return_value=(1, [])):
                result = mod.build(Path(temp) / "sources.json", "sing-box", site, uploaded_only=True)
            self.assertEqual(result, {"candidates": 1, "verified": 0})
            self.assertEqual(json.loads((site / "data.json").read_text(encoding="utf-8"))["total"], 0)
            subscription = (site / "sub" / "all.txt").read_text(encoding="utf-8")
            self.assertIn("#profile-title: JSON Upload", subscription)
            self.assertFalse(any(
                line.startswith(("vless://", "vmess://", "trojan://", "ss://", "socks://", "socks5://", "hysteria2://", "hy2://"))
                for line in subscription.splitlines()
            ))

    def test_empty_run_preserves_existing_catalog(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sources = root / "sources.json"
            sources.write_text('{"sources":[]}')
            site = root / "site"
            site.mkdir()
            current = site / "data.json"
            current.write_text("previous-good-catalog")
            with patch.object(mod, "fetch_uploaded", return_value=[]):
                result = mod.build(sources, "missing-sing-box", site)
            self.assertEqual(result, {"candidates": 0, "verified": 0})
            self.assertEqual(current.read_text(), "previous-good-catalog")


    def test_scanner_catalog_uses_independent_subscription_and_data_files(self):
        with tempfile.TemporaryDirectory() as temp:
            site = Path(temp)
            nodes = [
                {"uri": "vless://11111111-1111-4111-8111-111111111111@fast.example:443?security=tls", "protocol": "VLESS", "host": "fast.example",
                 "port": 443, "speedMbps": 25.0, "latencyMs": 40, "verified": True,
                 "country": "Germany", "countryCode": "DE", "city": "Frankfurt am Main"},
                {"uri": "vless://11111111-1111-4111-8111-111111111111@slow.example:443?security=tls", "protocol": "VLESS", "host": "slow.example",
                 "port": 443, "speedMbps": 4.0, "latencyMs": 120, "verified": True,
                 "country": "Japan", "countryCode": "JP", "city": "Tokyo"},
            ]
            mod.write_outputs(nodes, site, prefix="scanner")
            scanner_subscription = (site / "sub" / "scanner.raw.txt").read_text(encoding="utf-8")
            self.assertIn("#profile-web-page-url: https://kinderdmitry.github.io/Scaner-proxy/scanner.html\n", scanner_subscription)
            for limit in (0, 10, 25, 50, 100, 200, 500):
                limited = (site / "sub" / f"scanner-{limit}.txt").read_text(encoding="utf-8")
                self.assertIn("#profile-web-page-url: https://kinderdmitry.github.io/Scaner-proxy/scanner.html\n", limited)
            lines = [line for line in scanner_subscription.splitlines()
                     if line.startswith("vless://")]
            self.assertEqual(len(lines), 2)
            self.assertIn("Автоподбор", urllib.parse.unquote(lines[0]))
            self.assertIn("🇯🇵 Japan — Tokyo", urllib.parse.unquote(lines[1]))
            self.assertEqual(json.loads((site / "data-scanner.json").read_text())["total"], 2)
            self.assertTrue((site / "sub" / "scanner-10.txt").exists())

    def test_build_collects_public_feeds_into_separate_scanner_subscription(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sources = root / "sources.json"
            sources.write_text('{"sources":[]}', encoding="utf-8")
            site = root / "site"
            def verify(item, _sing_box, _measure_details=True):
                item.update({"country": "Germany", "countryCode": "DE", "city": "Berlin",
                             "latencyMs": 35, "speedMbps": 12.5, "checkedAt": "2026-11-14T00:00:00+00:00",
                             "services": {}, "verified": True})
                return item
            with (
                patch.object(mod, "fetch_uploaded", return_value=[]),
                patch.object(mod, "fetch_sources", return_value=[("Public feed", "vless://11111111-1111-4111-8111-111111111111@scanner.example:443?security=tls")]),
                patch.object(mod, "test_candidate", side_effect=verify),
            ):
                result = mod.build(sources, "unused-sing-box", site)
            self.assertEqual(result, {"candidates": 1, "verified": 1})
            self.assertEqual(json.loads((site / "data.json").read_text())["total"], 0)
            self.assertEqual(json.loads((site / "data-scanner.json").read_text())["total"], 1)
            scanner_lines = [line for line in (site / "sub" / "scanner.raw.txt").read_text().splitlines()
                             if line.startswith("vless://")]
            self.assertEqual(len(scanner_lines), 1)
            self.assertIn("Автоподбор", urllib.parse.unquote(scanner_lines[0]))
            self.assertTrue((site / "sub" / "all.txt").exists())


    def test_scanner_candidate_limits_are_balanced_across_public_sources(self):
        raw = [
            ("feed-a", f"socks5://a{i}.example:1080", {}) for i in range(5)
        ] + [
            ("feed-b", f"socks5://b{i}.example:1080", {}) for i in range(5)
        ] + [
            ("feed-c", f"socks5://c{i}.example:1080", {}) for i in range(5)
        ]
        with patch.object(mod, "test_candidate", side_effect=lambda item, _binary, _measure_details=True: item):
            count, verified = mod.verify_records(
                raw, "unused-sing-box", workers=2, max_candidates=6, per_source_limit=2
            )
        self.assertEqual(count, 6)
        self.assertEqual(len(verified), 6)
        self.assertEqual({item["source"] for item in verified}, {"feed-a", "feed-b", "feed-c"})


    def test_first_scanner_run_publishes_valid_empty_files_when_no_proxy_passes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            sources = root / "sources.json"
            sources.write_text('{"sources":[]}', encoding="utf-8")
            site = root / "site"
            with (
                patch.object(mod, "fetch_uploaded", return_value=[]),
                patch.object(mod, "fetch_sources", return_value=[("Public feed", "vless://11111111-1111-4111-8111-111111111111@dead.example:443?security=tls")]),
                patch.object(mod, "test_candidate", return_value=None),
            ):
                result = mod.build(sources, "unused-sing-box", site)
            self.assertEqual(result, {"candidates": 1, "verified": 0})
            self.assertEqual(json.loads((site / "data-scanner.json").read_text())["total"], 0)
            self.assertTrue((site / "sub" / "scanner.txt").exists())


if __name__ == "__main__":
    unittest.main()
