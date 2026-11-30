#!/usr/bin/env python3
"""Build a public catalog from explicitly published links; verify real HTTPS tunnels."""
from __future__ import annotations
import argparse, base64, concurrent.futures, datetime as dt, ipaddress, json, os, re, socket, subprocess, tempfile, time, threading, urllib.error, urllib.parse, urllib.request
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
SITE = ROOT / "website"
MAX_SOURCE_BYTES = 8 * 1024 * 1024
MAX_CANDIDATES = 1000
MAX_SCANNER_CANDIDATES = 1200
MAX_SCANNER_PER_SOURCE = 400
MAX_SCANNER_SUBSCRIPTION_LIMIT = 500
MAX_PUBLISHED = 1000
ALLOWED_SOURCE_HOSTS = {"raw.githubusercontent.com"}
SUPPORTED = {"vless", "vmess", "trojan", "ss", "socks", "socks5", "http", "https", "hysteria", "hysteria2", "hy2", "tuic", "anytls", "wireguard", "ssh"}
TEST_URL = "https://cp.cloudflare.com/generate_204"
SPEED_URL = "https://speed.cloudflare.com/__down?bytes=262144"
SERVICE_TESTS = {
    "YouTube": "https://www.youtube.com/generate_204",
    "Instagram": "https://www.instagram.com/robots.txt",
    "Telegram": "https://web.telegram.org/a/",
}
GEO_CACHE: dict[str, dict[str, str]] = {}
GEO_LOCK = threading.Lock()


def decode_feed(body: bytes) -> str:
    text = body.decode("utf-8-sig", errors="replace").strip()
    compact = re.sub(r"\s+", "", text)
    if len(compact) >= 24 and re.fullmatch(r"[A-Za-z0-9+/=_-]+", compact):
        try:
            decoded = base64.urlsafe_b64decode(compact + "=" * (-len(compact) % 4)).decode("utf-8")
            if any(x in decoded.lower() for x in tuple(scheme + "://" for scheme in SUPPORTED)):
                return decoded
        except (ValueError, UnicodeDecodeError):
            pass
    return text


def normalize_socks_uri(value: str) -> str:
    """Return a HAPP-compatible SOCKS URI with Base64(user:password) user-info."""
    parsed = urllib.parse.urlsplit(value)
    username = urllib.parse.unquote(parsed.username or "")
    password = urllib.parse.unquote(parsed.password or "")

    # Accept already-normalized HAPP links without double-encoding them.
    if username and not password:
        try:
            decoded_user_info = base64.b64decode(username, validate=True).decode("utf-8")
            if ":" in decoded_user_info:
                username, password = decoded_user_info.split(":", 1)
        except (ValueError, UnicodeError):
            pass

    credentials = base64.b64encode(
        (username + ":" + password).encode("utf-8")
    ).decode("ascii")
    endpoint = parsed.netloc.rsplit("@", 1)[-1]
    return urllib.parse.urlunsplit((
        "socks", credentials + "@" + endpoint, parsed.path, parsed.query, parsed.fragment
    ))


def _decode_b64(value: str) -> str | None:
    try:
        normalized = value.strip().replace("-", "+").replace("_", "/")
        return base64.b64decode(normalized + "=" * (-len(normalized) % 4), validate=True).decode("utf-8")
    except (ValueError, UnicodeError):
        return None


def _query(parsed: urllib.parse.SplitResult) -> dict[str, str]:
    return {key.lower(): values[-1] for key, values in urllib.parse.parse_qs(
        parsed.query, keep_blank_values=True
    ).items() if values}


def _parse_ss(value: str) -> tuple[urllib.parse.SplitResult, str, str] | None:
    body = value[len("ss://"):].split("#", 1)[0].split("?", 1)[0]
    candidate = value
    parsed = urllib.parse.urlsplit(candidate)
    if not parsed.hostname or not parsed.port:
        decoded = _decode_b64(body)
        if not decoded or "@" not in decoded:
            return None
        candidate = "ss://" + decoded
        parsed = urllib.parse.urlsplit(candidate)
    if not parsed.hostname or not parsed.port:
        return None
    userinfo = urllib.parse.unquote(parsed.username or "")
    password_part = urllib.parse.unquote(parsed.password or "")
    credentials = userinfo + ((":" + password_part) if password_part else "")
    if ":" not in credentials:
        credentials = _decode_b64(credentials) or ""
    if ":" not in credentials:
        return None
    method, password = credentials.split(":", 1)
    if not method or not password:
        return None
    return parsed, method, password


def parse_link(line: str) -> dict[str, Any] | None:
    value = line.strip().strip("\ufeff")
    if not value or value.startswith(("#", "//")):
        return None
    match = re.search(
        r"(?:vless|vmess|trojan|ss|socks5?|http|https|hysteria2?|hy2|tuic|anytls|wireguard|ssh)://\S+",
        value, flags=re.I
    )
    if not match:
        return None
    value = match.group(0).rstrip(",')]}")
    try:
        scheme = value.split("://", 1)[0].lower()
        if scheme not in SUPPORTED:
            return None
        name = urllib.parse.unquote(value.rsplit("#", 1)[1])[:80] if "#" in value else ""
        if scheme == "vmess":
            encoded = value[len("vmess://"):].split("#", 1)[0].split("?", 1)[0]
            data_text = _decode_b64(encoded)
            if not data_text:
                return None
            data = json.loads(data_text)
            host, port = str(data.get("add") or "").strip(), int(data.get("port") or 0)
            uuid = str(data.get("id") or "").strip()
            if not host or not (1 <= port <= 65535) or not re.fullmatch(
                r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", uuid
            ):
                return None
            return {"uri": value, "protocol": "VMESS", "host": host, "port": port,
                    "name": name or str(data.get("ps") or host)[:80], "vmess": data, "query": {}}
        if scheme in {"ss", "shadowsocks"}:
            parsed_ss = _parse_ss(value if scheme == "ss" else "ss://" + value.split("://", 1)[1])
            if not parsed_ss:
                return None
            parsed, method, password = parsed_ss
            return {"uri": value, "protocol": "SHADOWSOCKS", "host": parsed.hostname,
                    "port": parsed.port, "name": name or parsed.hostname, "method": method,
                    "password": password, "query": _query(parsed)}
        parsed = urllib.parse.urlsplit(value)
        default_ports = {"trojan": 443, "hysteria": 443, "hysteria2": 443, "hy2": 443,
                         "tuic": 443, "anytls": 443, "https": 443, "http": 80, "ssh": 22}
        port = parsed.port or default_ports.get(scheme, 0)
        if not parsed.hostname or not (1 <= port <= 65535):
            return None
        query = _query(parsed)
        user = urllib.parse.unquote(parsed.username or "")
        password = urllib.parse.unquote(parsed.password or "")
        if scheme in {"socks", "socks5"} and user and not password:
            decoded_credentials = _decode_b64(user)
            if decoded_credentials and ":" in decoded_credentials:
                user, password = decoded_credentials.split(":", 1)
        if scheme == "vless":
            if not user:
                return None
            return {"uri": value, "protocol": "VLESS", "host": parsed.hostname, "port": port,
                    "name": name or parsed.hostname, "uuid": user, "query": query}
        if scheme in {"socks", "socks5"}:
            normalized_uri = normalize_socks_uri(value)
            return {"uri": normalized_uri, "protocol": "SOCKS5", "host": parsed.hostname,
                    "port": port, "name": name or parsed.hostname, "username": user,
                    "password": password, "query": query}
        if scheme in {"http", "https"}:
            return {"uri": value, "protocol": scheme.upper(), "host": parsed.hostname,
                    "port": port, "name": name or parsed.hostname, "username": user,
                    "password": password, "query": query}
        protocol = {
            "trojan": "TROJAN", "hysteria": "HYSTERIA", "hysteria2": "HYSTERIA2",
            "hy2": "HYSTERIA2", "tuic": "TUIC", "anytls": "ANYTLS",
            "wireguard": "WIREGUARD", "ssh": "SSH",
        }[scheme]
        return {"uri": value, "protocol": protocol, "host": parsed.hostname,
                "port": port, "name": name or parsed.hostname,
                "username": user, "password": password, "query": query}
    except (ValueError, UnicodeError, KeyError, TypeError, json.JSONDecodeError):
        return None
def is_public_host(host: str) -> bool:
    try:
        addresses = {x[4][0] for x in socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)}
    except (OSError, UnicodeError):
        return False
    if not addresses:
        return False
    for address in addresses:
        try:
            if not ipaddress.ip_address(address.split("%", 1)[0]).is_global:
                return False
        except ValueError:
            return False
    return True


def validate_source_url(url: str) -> bool:
    try:
        p = urllib.parse.urlsplit(url)
        return p.scheme == "https" and p.hostname in ALLOWED_SOURCE_HOSTS and not p.username and not p.password
    except ValueError:
        return False


def fetch_sources(config_path: Path) -> list[tuple[str, str]]:
    config = json.loads(config_path.read_text(encoding="utf-8"))
    collected = []
    for source in config.get("sources", []):
        name, url = str(source.get("name", "Public feed")), str(source.get("url", ""))
        protocol_hint = str(source.get("protocol") or "").strip().lower()
        if not validate_source_url(url):
            print("Skipping non-whitelisted source: " + name)
            continue
        request = urllib.request.Request(url, headers={"User-Agent": "ScanerProxyCatalog/1.0"})
        try:
            with urllib.request.urlopen(request, timeout=15) as response:
                body = response.read(MAX_SOURCE_BYTES + 1)
            if len(body) > MAX_SOURCE_BYTES:
                print("Source is larger than the configured limit: " + name)
                continue
            for raw_line in decode_feed(body).splitlines():
                line = raw_line.strip()
                if protocol_hint == "socks5" and re.fullmatch(r"(?:\d{1,3}\.){3}\d{1,3}:\d{1,5}", line):
                    line = "socks5://" + line
                if line:
                    collected.append((name, line))
        except (OSError, urllib.error.URLError, TimeoutError) as exc:
            print("Source unavailable: " + name + ": " + str(exc))
    return collected



def fetch_uploaded(config_path: Path = ROOT / "incoming" / "upload.json") -> list[tuple[str, str, dict[str, str]]]:
    """Read explicitly uploaded JSON; decrypt the browser's hybrid RSA/AES envelope."""
    if not config_path.exists():
        return []
    payload = json.loads(config_path.read_text(encoding="utf-8"))
    if isinstance(payload, dict) and payload.get("encrypted") is True:
        pem = os.environ.get("UPLOAD_PRIVATE_KEY_PEM", "")
        if "BEGIN PRIVATE KEY" not in pem and "BEGIN RSA PRIVATE KEY" not in pem:
            raise RuntimeError("UPLOAD_PRIVATE_KEY_PEM GitHub Actions secret is required")
        try:
            from cryptography.hazmat.primitives import hashes, serialization
            from cryptography.hazmat.primitives.asymmetric import padding
            from cryptography.hazmat.primitives.ciphers.aead import AESGCM
            private_key = serialization.load_pem_private_key(pem.encode("utf-8"), password=None)
            if payload.get("algorithm") != "AES-256-GCM+RSA-OAEP-256":
                raise ValueError("Unsupported upload encryption algorithm")
            iv = base64.b64decode(payload["iv"], validate=True)
            ciphertext = base64.b64decode(payload["ciphertext"], validate=True)
            wrapped_key = base64.b64decode(payload["wrappedKey"], validate=True)
            if len(iv) != 12 or len(wrapped_key) < 256:
                raise ValueError("Invalid encrypted envelope")
            aes_key = private_key.decrypt(
                wrapped_key,
                padding.OAEP(mgf=padding.MGF1(algorithm=hashes.SHA256()),
                             algorithm=hashes.SHA256(), label=None))
            if len(aes_key) != 32:
                raise ValueError("Invalid AES key length")
            decrypted = AESGCM(aes_key).decrypt(iv, ciphertext, None)
            payload = json.loads(decrypted.decode("utf-8"))
        except Exception as exc:
            raise ValueError("Uploaded JSON could not be decrypted or validated") from exc
    source_name = (
        str(payload.get("source") or "App upload").strip()[:80]
        if isinstance(payload, dict) else "App upload"
    ) or "App upload"
    values = payload.get("configs", []) if isinstance(payload, dict) else payload
    if not isinstance(values, list):
        raise ValueError("Uploaded JSON must contain a configs array")
    if len(values) > MAX_CANDIDATES:
        raise ValueError("Uploaded JSON contains more than 1000 configurations")
    collected: list[tuple[str, str, dict[str, str]]] = []
    for value in values:
        if isinstance(value, str):
            line, metadata = value, {}
        elif isinstance(value, dict):
            line = str(value.get("uri") or value.get("rawConfig") or value.get("config") or "")
            metadata = {
                key: str(value.get(key) or "").strip()
                for key in ("country", "countryCode", "city")
            }
        else:
            continue
        # Scaner Proxy X exports objects with uri + optional geo fields.
        # Empty geo fields are valid: the verifier can resolve them later.
        if line.strip() and parse_link(line.strip()):
            collected.append((source_name, line.strip(), metadata))
    return collected



def country_flag(code: str) -> str:
    normalized = code.upper()
    if not re.fullmatch(r"[A-Z]{2}", normalized):
        return "❗"
    return "".join(chr(0x1F1E6 + ord(char) - ord("A")) for char in normalized)


def lookup_geo(host: str) -> dict[str, str]:
    try:
        addresses = sorted({entry[4][0] for entry in socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)})
        address = next((value for value in addresses if ipaddress.ip_address(value.split("%", 1)[0]).is_global), "")
        if not address:
            return {"country": "", "countryCode": "", "city": "", "name": "❗"}
        with GEO_LOCK:
            cached = GEO_CACHE.get(address)
        if cached:
            return cached
        # Use independent geolocation providers. A single provider outage or rate
        # limit must not silently erase country metadata for every verified node.
        geo_data: dict[str, Any] = {}
        providers = (
            ("https://ipwho.is/" + urllib.parse.quote(address) + "?fields=success,country,country_code,city",
             "country", "country_code", "success"),
            ("https://ipapi.co/" + urllib.parse.quote(address) + "/json/",
             "country_name", "country", None),
        )
        for url, country_key, code_key, success_key in providers:
            try:
                request = urllib.request.Request(url, headers={"User-Agent": "ScanerProxyCatalog/1.0"})
                with urllib.request.urlopen(request, timeout=4) as response:
                    candidate = json.loads(response.read(32768).decode("utf-8"))
                if success_key is not None and candidate.get(success_key) is not True:
                    continue
                country_value = str(candidate.get(country_key) or "").strip()
                code_value = str(candidate.get(code_key) or "").strip().upper()
                if country_value and re.fullmatch(r"[A-Z]{2}", code_value):
                    geo_data = candidate
                    break
            except (OSError, ValueError, KeyError, json.JSONDecodeError):
                continue
        country = str(geo_data.get("country_name") or geo_data.get("country") or "").strip()
        code = str(geo_data.get("country") if geo_data.get("country_name") else geo_data.get("country_code") or "").strip().upper()
        city = str(geo_data.get("city") or "").strip() if country else ""
        name = country_flag(code) + (" " + country if country else "")
        if city:
            name += " · " + city
        result = {"country": country, "countryCode": code, "city": city, "name": name or "❗"}
        with GEO_LOCK:
            GEO_CACHE[address] = result
        return result
    except (OSError, ValueError, KeyError, json.JSONDecodeError):
        return {"country": "", "countryCode": "", "city": "", "name": "❗"}


def _tls_options(query: dict[str, str], default_server_name: str) -> dict[str, Any]:
    tls: dict[str, Any] = {"enabled": True}
    server_name = query.get("sni") or query.get("servername") or default_server_name
    if server_name:
        tls["server_name"] = server_name
    alpn = query.get("alpn", "")
    if alpn:
        tls["alpn"] = [part.strip() for part in alpn.split(",") if part.strip()]
    fingerprint = query.get("fp") or query.get("client-fingerprint")
    if fingerprint and fingerprint != "none":
        tls["utls"] = {"enabled": True, "fingerprint": fingerprint}
    if query.get("allowinsecure") == "1" or query.get("insecure") == "1":
        tls["insecure"] = True
    if query.get("security", "").lower() == "reality" or query.get("pbk"):
        public_key = query.get("pbk") or query.get("public_key")
        if not public_key:
            raise ValueError("Reality profile is missing its public key")
        reality: dict[str, Any] = {"enabled": True, "public_key": public_key}
        if query.get("sid"):
            reality["short_id"] = query["sid"]
        tls["reality"] = reality
    return tls


def _transport_options(network: str, query: dict[str, str]) -> dict[str, Any] | None:
    network = (network or "tcp").lower()
    if network in {"", "tcp", "raw"}:
        return None
    if network in {"ws", "websocket"}:
        transport: dict[str, Any] = {"type": "ws", "path": query.get("path") or "/"}
        host = query.get("host")
        if host:
            transport["headers"] = {"Host": host}
        return transport
    if network == "grpc":
        return {"type": "grpc", "service_name": query.get("servicename") or query.get("service_name") or query.get("path", "").lstrip("/")}
    if network in {"httpupgrade", "http-upgrade"}:
        transport = {"type": "httpupgrade", "path": query.get("path") or "/"}
        if query.get("host"):
            transport["host"] = query["host"]
        return transport
    if network in {"http", "h2"}:
        return {"type": "http", "path": query.get("path") or "/",
                "host": [query.get("host") or query.get("sni") or "localhost"]}
    raise ValueError("Unsupported sing-box transport: " + network)


def to_singbox_outbound(item: dict[str, Any]) -> dict[str, Any]:
    protocol = item["protocol"]
    query = item.get("query") or {}
    out: dict[str, Any] = {
        "tag": "proxy", "server": item["host"], "server_port": item["port"]
    }
    if protocol == "VLESS":
        out.update({"type": "vless", "uuid": item["uuid"]})
        if query.get("flow"):
            out["flow"] = query["flow"]
        security = query.get("security", "none").lower()
        if security in {"tls", "reality"}:
            out["tls"] = _tls_options(query, item["host"])
        transport = _transport_options(query.get("type", "tcp"), query)
        if transport:
            out["transport"] = transport
        return out
    if protocol == "VMESS":
        data = item["vmess"]
        out.update({"type": "vmess", "uuid": str(data["id"]),
                    "security": str(data.get("scy") or "auto"),
                    "alter_id": int(data.get("aid") or 0)})
        network = str(data.get("net") or "tcp").lower()
        if network in {"ws", "websocket"}:
            transport: dict[str, Any] = {"type": "ws", "path": data.get("path") or "/"}
            if data.get("host"):
                transport["headers"] = {"Host": data["host"]}
            out["transport"] = transport
        elif network == "grpc":
            out["transport"] = {"type": "grpc", "service_name": data.get("path") or ""}
        elif network in {"http", "h2"}:
            out["transport"] = {"type": "http", "path": data.get("path") or "/",
                                "host": [data.get("host") or item["host"]]}
        elif network not in {"", "tcp", "raw"}:
            raise ValueError("Unsupported VMess transport: " + network)
        if str(data.get("tls") or "").lower() in {"tls", "true", "reality"}:
            out["tls"] = {"enabled": True, "server_name": data.get("sni") or data.get("host") or item["host"]}
        return out
    if protocol == "TROJAN":
        out.update({"type": "trojan", "password": item.get("username") or item.get("password") or "",
                    "tls": _tls_options(query, item["host"])})
        transport = _transport_options(query.get("type", "tcp"), query)
        if transport:
            out["transport"] = transport
        if not out["password"]:
            raise ValueError("Trojan password is missing")
        return out
    if protocol == "SHADOWSOCKS":
        out.update({"type": "shadowsocks", "method": item["method"], "password": item["password"]})
        plugin = query.get("plugin", "")
        if plugin:
            parts = plugin.split(";")
            if parts[0] not in {"obfs-local", "v2ray-plugin"}:
                raise ValueError("Unsupported Shadowsocks plugin: " + parts[0])
            out["plugin"] = parts[0]
            out["plugin_opts"] = ";".join(parts[1:])
        return out
    if protocol == "SOCKS5":
        out.update({"type": "socks", "version": "5"})
        if item.get("username"):
            out["username"] = item["username"]
            out["password"] = item.get("password", "")
        return out
    if protocol in {"HTTP", "HTTPS"}:
        out["type"] = "http"
        if item.get("username"):
            out["username"] = item["username"]
            out["password"] = item.get("password", "")
        if protocol == "HTTPS":
            out["tls"] = _tls_options(query, item["host"])
        return out
    if protocol == "HYSTERIA2":
        password = item.get("username") or item.get("password") or ""
        if not password:
            raise ValueError("Hysteria2 password is missing")
        out.update({"type": "hysteria2", "password": password, "tls": _tls_options(query, item["host"])})
        obfs = query.get("obfs")
        if obfs:
            if obfs != "salamander":
                raise ValueError("Unsupported Hysteria2 obfuscation")
            out["obfs"] = {"type": obfs, "password": query.get("obfs-password", "")}
        for source, target in (("upmbps", "up_mbps"), ("downmbps", "down_mbps")):
            if query.get(source):
                out[target] = int(query[source])
        return out
    if protocol == "HYSTERIA":
        out.update({"type": "hysteria", "tls": _tls_options(query, item["host"])})
        auth = item.get("username") or item.get("password")
        if auth:
            out["auth_str"] = auth
        if query.get("obfs"):
            out["obfs"] = query["obfs"]
        for source, target in (("upmbps", "up_mbps"), ("downmbps", "down_mbps")):
            if query.get(source):
                out[target] = int(query[source])
        return out
    if protocol == "TUIC":
        uuid = item.get("username", "")
        password = item.get("password", "")
        if not uuid or not password:
            raise ValueError("TUIC UUID/password are missing")
        out.update({"type": "tuic", "uuid": uuid, "password": password,
                    "tls": _tls_options(query, item["host"])})
        for key in ("congestion_control", "udp_relay_mode", "heartbeat"):
            if query.get(key):
                out[key] = query[key]
        return out
    if protocol == "ANYTLS":
        password = item.get("username") or item.get("password") or ""
        if not password:
            raise ValueError("AnyTLS password is missing")
        out.update({"type": "anytls", "password": password, "tls": _tls_options(query, item["host"])})
        return out
    if protocol == "WIREGUARD":
        private_key = item.get("username") or ""
        public_key = query.get("public_key") or query.get("publickey")
        addresses = query.get("address") or query.get("local_address")
        if not private_key or not public_key or not addresses:
            raise ValueError("WireGuard private/public key and local address are required")
        out.update({"type": "wireguard", "private_key": private_key,
                    "peer_public_key": public_key,
                    "local_address": [part.strip() for part in addresses.split(",") if part.strip()]})
        if query.get("pre_shared_key"):
            out["pre_shared_key"] = query["pre_shared_key"]
        if query.get("mtu"):
            out["mtu"] = int(query["mtu"])
        if query.get("reserved"):
            out["reserved"] = [int(part.strip()) for part in query["reserved"].split(",")]
        return out
    if protocol == "SSH":
        user = item.get("username") or "root"
        out.update({"type": "ssh", "user": user})
        if item.get("password"):
            out["password"] = item["password"]
        if query.get("private_key"):
            out["private_key"] = query["private_key"]
        return out
    raise ValueError("Unsupported protocol: " + protocol)


def check_services(local_port: int) -> dict[str, dict[str, Any]]:
    results: dict[str, dict[str, Any]] = {}
    proxy = "socks5h://127.0.0.1:" + str(local_port)
    for name, url in SERVICE_TESTS.items():
        try:
            result = subprocess.run(["curl", "--silent", "--show-error", "--location", "--output", "/dev/null",
                "--write-out", "%{http_code}", "--max-time", "5", "--connect-timeout", "2",
                "--proxy", proxy, url], capture_output=True, text=True, timeout=6)
            status = int(result.stdout.strip()) if result.returncode == 0 and result.stdout.strip().isdigit() else None
            reachable = status is not None and (200 <= status < 400)
            results[name] = {"ok": reachable, "status": status}
        except (OSError, ValueError, subprocess.SubprocessError):
            results[name] = {"ok": False, "status": None}
    return results



def happ_tcp_ping(host: str, port: int, timeout: float = 5.0) -> int | None:
    """Measure the same direct TCP connect latency used by HAPP's TCP ping."""
    started = time.perf_counter()
    try:
        with socket.create_connection((host, port), timeout=timeout):
            pass
        return max(1, round((time.perf_counter() - started) * 1000))
    except (OSError, ValueError):
        return None


def happ_via_proxy_get_ping(local_port: int) -> int | None:
    """Verify that HTTPS GET through the candidate tunnel returns HTTP 204."""
    proxy = "socks5h://127.0.0.1:" + str(local_port)
    try:
        result = subprocess.run(
            ["curl", "--silent", "--show-error", "--output", "/dev/null",
             "--write-out", "%{http_code} %{time_total}", "--request", "GET",
             "--max-time", "10", "--connect-timeout", "10",
             "--proxy", proxy, TEST_URL],
            capture_output=True, text=True, timeout=12)
        parts = result.stdout.strip().split()
        if result.returncode != 0 or len(parts) != 2 or parts[0] != "204":
            return None
        return max(1, round(float(parts[1]) * 1000))
    except (OSError, ValueError, subprocess.SubprocessError):
        return None

def with_location_label(uri: str, label: str) -> str:
    parts = urllib.parse.urlsplit(uri)
    return urllib.parse.urlunsplit((parts.scheme, parts.netloc, parts.path, parts.query, urllib.parse.quote(label, safe="")))


def lookup_geo_via_proxy(local_port: int) -> dict[str, str]:
    """Resolve the actual egress IP location through the candidate's local sing-box proxy."""
    providers = (
        ("ipwho.is", "https://ipwho.is/?fields=success,country,country_code,city"),
        ("ipapi.co", "https://ipapi.co/json/"),
    )
    for provider, address in providers:
        try:
            response = subprocess.run(
                ["curl", "--silent", "--show-error", "--fail", "--max-time", "7",
                 "--connect-timeout", "3", "--proxy", f"socks5h://127.0.0.1:{local_port}", address],
                capture_output=True, text=True, timeout=9
            )
            if response.returncode != 0:
                continue
            data = json.loads(response.stdout)
            if provider == "ipwho.is":
                if not data.get("success"):
                    continue
                country = str(data.get("country") or "").strip()
                code = str(data.get("country_code") or "").strip().upper()
                city = str(data.get("city") or "").strip()
            else:
                if data.get("error"):
                    continue
                country = str(data.get("country_name") or "").strip()
                code = str(data.get("country_code") or "").strip().upper()
                city = str(data.get("city") or "").strip()
            if country and re.fullmatch(r"[A-Z]{2}", code):
                return {"country": country, "countryCode": code, "city": city}
        except (OSError, ValueError, TypeError, subprocess.TimeoutExpired):
            continue
    return {"country": "", "countryCode": "", "city": ""}


def test_candidate(item: dict[str, Any], sing_box: str, measure_details: bool = True) -> dict[str, Any] | None:
    if not is_public_host(item["host"]):
        return None
    try:
        outbound = to_singbox_outbound(item)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            local_port = sock.getsockname()[1]
        config = {"log": {"level": "error"},
                  "inbounds": [{"type": "mixed", "tag": "in", "listen": "127.0.0.1", "listen_port": local_port}],
                  "outbounds": [outbound, {"type": "direct", "tag": "direct"}], "route": {"final": "proxy"}}
        with tempfile.TemporaryDirectory(prefix="proxy-check-") as temp:
            path = Path(temp) / "config.json"
            path.write_text(json.dumps(config), encoding="utf-8")
            process = subprocess.Popen([sing_box, "run", "-c", str(path)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                ready = False
                for _ in range(15):
                    if process.poll() is not None:
                        return None
                    try:
                        with socket.create_connection(("127.0.0.1", local_port), timeout=0.15):
                            ready = True
                            break
                    except OSError:
                        time.sleep(0.08)
                if not ready:
                    return None
                # Match HAPP's selected mode: via Proxy GET to Google's 204 URL.
                # This is the latency HAPP displays in the selected mode.
                tunnel_latency_ms = happ_via_proxy_get_ping(local_port)
                if tunnel_latency_ms is None:
                    return None
                speed_mbps = 0.0
                services: dict[str, dict[str, Any]] = {}
                # Public scanner mode mirrors HAPP's actual Ping test: one GET through
                # the VLESS tunnel. Expensive speed/service probes remain for JSON uploads.
                if measure_details:
                    speed = subprocess.run(["curl", "--silent", "--show-error", "--output", "/dev/null",
                        "--write-out", "%{http_code} %{speed_download}", "--max-time", "10", "--connect-timeout", "3",
                        "--proxy", "socks5h://127.0.0.1:" + str(local_port), SPEED_URL],
                        capture_output=True, text=True, timeout=12)
                    speed_parts = speed.stdout.strip().split()
                    if speed.returncode == 0 and len(speed_parts) == 2 and speed_parts[0] == "200":
                        speed_mbps = round(float(speed_parts[1]) * 8 / 1_000_000, 2)
                    services = check_services(local_port)
                # Uploaded app profiles are independently geolocated through the proxy
                # egress. Never substitute the proxy server's endpoint location.
                resolved_geo = lookup_geo_via_proxy(local_port) if measure_details else lookup_geo(item["host"])
                for field in ("country", "countryCode", "city"):
                    if resolved_geo.get(field):
                        item[field] = resolved_geo[field]
                    elif measure_details and item.get(field):
                        item[field] = item[field]
                item["name"] = location_label(item)
                item["uri"] = with_location_label(item["uri"], item["name"])
                # Publish the exact same via-Proxy GET check that HAPP will run.
                item["latencyMs"] = tunnel_latency_ms
                item["tunnelLatencyMs"] = tunnel_latency_ms
                item["speedMbps"] = speed_mbps
                item["services"] = services
                item["verified"] = True
                item["checkedAt"] = dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds")
                item["test"] = "HAPP via Proxy GET: Google generate_204 HTTP 204"
                return item
            finally:
                process.terminate()
                try: process.wait(timeout=1)
                except subprocess.TimeoutExpired: process.kill()
    except (OSError, ValueError, subprocess.SubprocessError, KeyError):
        return None


def subscription_uri(uri: str, label: str) -> str:
    parts = urllib.parse.urlsplit(uri)
    if parts.scheme.lower() in {"socks", "socks5"}:
        uri = normalize_socks_uri(uri)
        parts = urllib.parse.urlsplit(uri)
    return urllib.parse.urlunsplit((parts.scheme, parts.netloc, parts.path, parts.query, urllib.parse.quote(label, safe="")))


def location_label(node: dict[str, Any]) -> str:
    country = str(node.get("country") or "").strip()
    country_code = str(node.get("countryCode") or "").strip()
    city = str(node.get("city") or "").strip()
    if not country:
        return "❗ Неизвестная геолокация"
    flag = country_flag(country_code)
    return flag + " " + country + ((" — " + city) if city else "")


def subscription_lines(nodes: list[dict[str, Any]]) -> list[str]:
    if not nodes:
        return []
    labels = [location_label(node) for node in nodes[1:]]
    totals: dict[str, int] = {}
    for label in labels:
        totals[label] = totals.get(label, 0) + 1
    seen: dict[str, int] = {}
    lines = [subscription_uri(nodes[0]["uri"], "⚡ Автоподбор")]
    for node, label in zip(nodes[1:], labels):
        if totals[label] > 1:
            seen[label] = seen.get(label, 0) + 1
            label += " · " + str(seen[label])
        lines.append(subscription_uri(node["uri"], label))
    return lines


def write_outputs(verified: list[dict[str, Any]], site_dir: Path = SITE, prefix: str = "") -> None:
    """Write one isolated catalog and its HAPP-compatible text subscriptions."""
    sub = site_dir / "sub"
    sub.mkdir(parents=True, exist_ok=True)
    nl = chr(10)
    prefix = re.sub(r"[^a-z0-9-]", "", prefix.lower()).strip("-")
    # Publish only nodes with a successful, measured HAPP-style ping.
    verified = [
        node for node in verified
        if node.get("verified") is True
        and isinstance(node.get("latencyMs"), (int, float))
        and not isinstance(node.get("latencyMs"), bool)
        and 0 < node["latencyMs"] <= 10000
    ]
    verified = sorted(
        verified,
        key=lambda x: (int(x.get("latencyMs") or 2147483647),
                       -float(x.get("speedMbps") or 0), x["host"])
    )
    groups = {
        "all": verified,
        "vless": [x for x in verified if x["protocol"] == "VLESS"],
        "socks5": [x for x in verified if x["protocol"] == "SOCKS5"],
    }
    all_name = prefix or "all"
    scanner_limit = 50
    if prefix == "scanner":
        settings_file = site_dir.parent / "scanner-settings.json"
        if settings_file.exists():
            try:
                configured = json.loads(settings_file.read_text(encoding="utf-8")).get("limit", 50)
                scanner_limit = max(1, min(MAX_SCANNER_SUBSCRIPTION_LIMIT, int(configured)))
            except (OSError, ValueError, TypeError, json.JSONDecodeError):
                scanner_limit = 50
    for key, nodes in groups.items():
        filename = all_name if key == "all" else (f"{prefix}-{key}" if prefix else key)
        lines = subscription_lines(nodes) if key == "all" else [x["uri"] for x in nodes]
        if prefix == "scanner" and key == "all":
            lines = lines[:scanner_limit]
        title = "Global Scanner" if prefix else "JSON Upload"
        profile_metadata = [
            f"#profile-title: {title}",
            "#profile-update-interval: 1",
        ]
        if prefix == "scanner":
            profile_metadata.append(
                "#profile-web-page-url: https://kinderdmitry.github.io/Scaner-proxy/scanner.html"
            )
        body = nl.join(profile_metadata + [
            "#ping-type proxy",
            "#check-url-via-proxy: https://cp.cloudflare.com/generate_204",
            "#ping-result: time",
            "#subscription-ping-onopen-enabled: 1",
        ] + lines)
        if lines:
            body += nl
        encoded_body = base64.b64encode(body.encode("utf-8")).decode("ascii") + nl
        # HAPP standard subscriptions are plain UTF-8 text: metadata followed by one URI per line.
        # Keep the legacy Base64 representation only under the explicit .base64 extension.
        (sub / (filename + ".raw.txt")).write_text(body, encoding="utf-8")
        (sub / (filename + ".txt")).write_text(body, encoding="utf-8")
        (sub / (filename + ".base64")).write_text(encoded_body, encoding="ascii")
        (sub / (filename + "-happ.txt")).write_text(body, encoding="utf-8")

    # GitHub Pages is static: publish fixed-size variants with auto-pick always first.
    all_lines = subscription_lines(verified)
    for limit in (0, 10, 25, 50, 100, 200, 500):
        selected = all_lines[:1 + limit] if all_lines else []
        title = "Global Scanner" if prefix else "JSON Upload"
        profile_metadata = [
            f"#profile-title: {title}",
            "#profile-update-interval: 1",
        ]
        if prefix == "scanner":
            profile_metadata.append(
                "#profile-web-page-url: https://kinderdmitry.github.io/Scaner-proxy/scanner.html"
            )
        body = nl.join(profile_metadata + [
            "#ping-type proxy",
            "#check-url-via-proxy: https://cp.cloudflare.com/generate_204",
            "#ping-result: time",
            "#subscription-ping-onopen-enabled: 1",
        ] + selected)
        if selected:
            body += nl
        filename = f"{all_name}-{limit}"
        encoded_body = base64.b64encode(body.encode("utf-8")).decode("ascii") + nl
        # All public .txt endpoints, including fixed-size variants, use the same plain-text format.
        (sub / (filename + ".raw.txt")).write_text(body, encoding="utf-8")
        (sub / (filename + ".txt")).write_text(body, encoding="utf-8")
        (sub / (filename + ".base64")).write_text(encoded_body, encoding="ascii")
        (sub / (all_name + "-happ-" + str(limit) + ".txt")).write_text(body, encoding="utf-8")

    # The public scanner page offers every integer from 1 to 500. GitHub Pages is
    # static, so publish one immutable plain-text endpoint per selected count.
    # The auto-pick server is included in the chosen total, not added on top.
    if prefix == "scanner":
        for limit in range(1, MAX_SCANNER_SUBSCRIPTION_LIMIT + 1):
            selected = all_lines[:limit]
            profile_metadata = [
                "#profile-title: Global Scanner",
                "#profile-update-interval: 1",
                "#profile-web-page-url: https://kinderdmitry.github.io/Scaner-proxy/scanner.html",
            ]
            body = nl.join(profile_metadata + [
                "#ping-type proxy",
                "#check-url-via-proxy: https://cp.cloudflare.com/generate_204",
                "#ping-result: time",
                "#subscription-ping-onopen-enabled: 1",
            ] + selected)
            if selected:
                body += nl
            filename = f"{all_name}-{limit}"
            encoded_body = base64.b64encode(body.encode("utf-8")).decode("ascii") + nl
            (sub / (filename + ".raw.txt")).write_text(body, encoding="utf-8")
            (sub / (filename + ".txt")).write_text(body, encoding="utf-8")
            (sub / (filename + ".base64")).write_text(encoded_body, encoding="ascii")
            (sub / (all_name + "-happ-" + str(limit) + ".txt")).write_text(body, encoding="utf-8")

    protocol_names = sorted({str(node.get("protocol") or "UNKNOWN") for node in verified} | {"VLESS", "SOCKS5"})
    protocol_counts = {name: sum(1 for node in verified if node.get("protocol") == name) for name in protocol_names}
    payload = {
        "updatedAt": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
        "total": len(verified),
        "protocols": protocol_counts,
        "verification": "Каждая запись прошла HTTPS-запрос через sing-box; не прошедшие проверку исключены.",
        "nodes": [{
            k: x.get(k) for k in (
                "protocol", "host", "port", "name", "uri", "checkedAt", "test", "verified",
                "country", "countryCode", "city", "latencyMs", "speedMbps", "services", "source"
            )
        } for x in verified],
    }
    data_name = "data" + (("-" + prefix) if prefix else "") + ".json"
    (site_dir / data_name).write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + nl, encoding="utf-8"
    )


def is_testable_vless(item: dict[str, Any]) -> bool:
    """Reject transports the pinned upstream sing-box runner cannot verify."""
    if item.get("protocol") != "VLESS":
        return True
    transport = str(item.get("query", {}).get("type", "tcp")).lower()
    return transport in {"", "tcp", "raw", "ws", "grpc", "httpupgrade", "http-upgrade"}


def canonical_cache_key(uri: str) -> str:
    parts = urllib.parse.urlsplit(uri)
    normalized = normalize_socks_uri(uri) if parts.scheme.lower() in {"socks", "socks5"} else uri
    parts = urllib.parse.urlsplit(normalized)
    return urllib.parse.urlunsplit((parts.scheme.lower(), parts.netloc, parts.path, parts.query, ""))


def load_verified_cache(path: Path, ttl_seconds: int = 600) -> dict[str, dict[str, Any]]:
    try:
        payload = json.loads(path.read_text(encoding="utf-8"))
        nodes = payload.get("nodes", []) if isinstance(payload, dict) else []
    except (OSError, ValueError, TypeError):
        return {}
    now = dt.datetime.now(dt.timezone.utc)
    cache: dict[str, dict[str, Any]] = {}
    for node in nodes:
        if not isinstance(node, dict) or node.get("verified") is not True:
            continue
        if not isinstance(node.get("latencyMs"), (int, float)) or not node.get("uri"):
            continue
        try:
            checked = dt.datetime.fromisoformat(str(node.get("checkedAt", "")).replace("Z", "+00:00"))
            if checked.tzinfo is None:
                checked = checked.replace(tzinfo=dt.timezone.utc)
            age = (now - checked.astimezone(dt.timezone.utc)).total_seconds()
            if 0 <= age <= ttl_seconds:
                cache[canonical_cache_key(str(node["uri"]))] = dict(node)
        except (ValueError, TypeError):
            continue
    return cache


def verify_records(raw: list[tuple[str, str, dict[str, str]]], sing_box: str,
                   workers: int = 8, max_candidates: int = MAX_CANDIDATES,
                   per_source_limit: int = 200,
                   allowed_protocols: set[str] | None = None,
                   measure_details: bool = True,
                   verified_cache: dict[str, dict[str, Any]] | None = None) -> tuple[int, list[dict[str, Any]]]:
    """Parse and verify one source family without mixing it with another."""
    candidates: dict[str, dict[str, Any]] = {}
    per_source: dict[str, int] = {}
    grouped: dict[str, list[tuple[str, str, dict[str, str]]]] = {}
    for record in raw:
        grouped.setdefault(record[0], []).append(record)

    # Round-robin source intake prevents the first large feed from filling the
    # global cap before later sources are even considered.
    positions = {name: 0 for name in grouped}
    while len(candidates) < max_candidates:
        made_progress = False
        for source_name, records in grouped.items():
            if per_source.get(source_name, 0) >= per_source_limit:
                continue
            while positions[source_name] < len(records):
                _, line, geo_metadata = records[positions[source_name]]
                positions[source_name] += 1
                item = parse_link(line)
                if not item or (allowed_protocols is not None and item["protocol"] not in allowed_protocols):
                    continue
                if not is_testable_vless(item) or item["uri"] in candidates:
                    continue
                item["source"] = source_name
                for field in ("country", "countryCode", "city"):
                    if geo_metadata.get(field):
                        item[field] = geo_metadata[field]
                candidates[item["uri"]] = item
                per_source[source_name] = per_source.get(source_name, 0) + 1
                made_progress = True
                break
            if len(candidates) >= max_candidates:
                break
        if not made_progress or len(candidates) >= max_candidates:
            break

    items = list(candidates.values())
    if not items:
        return 0, []

    verified: list[dict[str, Any]] = []
    uncached: list[dict[str, Any]] = []
    cache = verified_cache or {}
    for item in items:
        cached = cache.get(canonical_cache_key(item["uri"]))
        if cached is None or not is_public_host(item["host"]):
            uncached.append(item)
            continue
        reused = dict(cached)
        reused["source"] = item.get("source", reused.get("source", ""))
        for field in ("country", "countryCode", "city"):
            if item.get(field):
                reused[field] = item[field]
        verified.append(reused)
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        futures = [pool.submit(test_candidate, item, sing_box, measure_details) for item in uncached]
        for future in concurrent.futures.as_completed(futures):
            result = future.result()
            if result:
                verified.append(result)
                if len(verified) >= MAX_PUBLISHED:
                    for pending in futures:
                        pending.cancel()
                    break
    return len(items), verified


def build(config_path: Path, sing_box: str, site_dir: Path = SITE, workers: int = 8,
          uploaded_only: bool = False) -> dict[str, int]:
    """Build the uploaded catalog independently; optionally refresh the public scanner too."""
    uploaded_raw = fetch_uploaded()
    public_raw = [] if uploaded_only else [(name, line, {}) for name, line in fetch_sources(config_path)]
    uploaded_cache = load_verified_cache(site_dir / "data.json")
    totals = {"candidates": 0, "verified": 0}
    catalogs = [("", uploaded_raw, site_dir / "data.json", "uploaded JSON", uploaded_cache)]
    if not uploaded_only:
        catalogs.append(("scanner", public_raw, site_dir / "data-scanner.json", "public scanner", None))

    for prefix, raw, existing_catalog, label, cache in catalogs:
        candidate_count, verified = verify_records(
            raw, sing_box, workers,
            max_candidates=MAX_SCANNER_CANDIDATES if prefix else MAX_CANDIDATES,
            per_source_limit=MAX_SCANNER_PER_SOURCE if prefix else 200,
            allowed_protocols={"VLESS"} if prefix == "scanner" else None,
            measure_details=not bool(prefix),
            verified_cache=cache,
        )
        totals["candidates"] += candidate_count
        totals["verified"] += len(verified)
        if not candidate_count:
            if prefix == "scanner" or not existing_catalog.exists():
                write_outputs([], site_dir, prefix=prefix)
            print(f"No candidates from {label}; " +
                  ("public scanner catalog cleared to avoid stale nodes" if prefix == "scanner" else "previous catalog preserved"))
            continue
        if not verified:
            if prefix == "scanner":
                write_outputs([], site_dir, prefix=prefix)
                print(f"No {label} candidate passed the HTTPS tunnel check; stale public nodes removed")
            else:
                print(f"No {label} candidate passed the HTTPS tunnel check; previous catalog preserved")
                if not existing_catalog.exists():
                    write_outputs([], site_dir, prefix=prefix)
            continue
        write_outputs(verified, site_dir, prefix=prefix)
        print(f"{label}: candidates {candidate_count}; verified {len(verified)}")

    print("Total candidates: " + str(totals["candidates"]) +
          "; total verified: " + str(totals["verified"]))
    return totals


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--sources", type=Path, default=ROOT / "sources.json")
    parser.add_argument("--sing-box", default=os.environ.get("SING_BOX_BIN", "sing-box"))
    parser.add_argument("--site", type=Path, default=SITE)
    parser.add_argument("--workers", type=int, default=16)
    parser.add_argument("--uploaded-only", action="store_true",
                        help="Verify and publish only the uploaded HAPP catalog; preserve the global scanner files.")
    args = parser.parse_args()
    build(args.sources, args.sing_box, args.site, max(1, min(args.workers, 12)),
          uploaded_only=args.uploaded_only)


if __name__ == "__main__":
    main()
