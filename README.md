# Scaner Proxy X — online catalog

Static website hosted on GitHub Pages. The Android app can publish verified multi-protocol HAPP catalogs through GitHub App Device Flow without asking the user to create or paste a personal access token. The browser uploader below remains available as a separate legacy/manual workflow and still uses a fine-grained personal access token.

## Upload flow

1. Select the JSON exported by the Android app (or paste its complete contents).
2. Create a GitHub fine-grained personal access token for **only** `kinderDmitry/Scaner-proxy`.
3. Grant the token the repository permission **Contents: Read and write**. An expiration date is recommended.
4. Paste the token into the password field on the website and press **Проверить токен и отправить JSON**.
5. The browser encrypts the JSON with AES-256-GCM and wraps the AES key with the repository's RSA public key. Only the encrypted envelope is committed to `incoming/upload.json` on `main`.
6. GitHub Actions decrypts it using the private key stored in the repository's Actions secret, checks supported proxy protocols with sing-box, and publishes only verified entries.

The token is used only in page memory, is not written to localStorage/sessionStorage, URL, or the uploaded JSON, and is cleared from the field after a successful upload. The website does not receive or store the token on a server. Do not share the token or paste it into chat. If it is exposed, revoke it in GitHub settings.

## Android app: GitHub App Device Flow

1. Install the GitHub App on `kinderDmitry/Scaner-proxy` with **Contents: Read and write**.
2. In Scaner Proxy X, open **Публикация HAPP** and press **Подключить GitHub**.
3. Enter the one-time device code at the GitHub verification page. The app polls for approval and stores the expiring user token encrypted with Android Keystore; it requests `offline_access` and restricts the token to this repository ID.
4. Choose 1–500 proxy nodes. The app automatically publishes verified HAPP-compatible nodes in small incremental batches while scanning; there is no separate manual transfer step.
5. GitHub Actions decrypts the envelope with `UPLOAD_PRIVATE_KEY_PEM`, verifies every supported uploaded protocol with sing-box, and updates the existing HAPP subscription endpoint: `https://kinderdmitry.github.io/Scaner-proxy/sub/all.txt`.

The subscription URL does not change when the selected node count changes. The app never embeds a Client Secret or a personal access token. The encrypted upload still requires the repository Actions secret `UPLOAD_PRIVATE_KEY_PEM` configured for the existing catalog workflow.

## One-time repository setup

In **Settings → Developer settings → Personal access tokens → Fine-grained tokens**, create a token with repository access limited to `kinderDmitry/Scaner-proxy` and **Contents: Read and write**.

Separately, in **Settings → Secrets and variables → Actions**, create this repository secret:

- `UPLOAD_PRIVATE_KEY_PEM` — the RSA private key matching the public key embedded in `website/index.html`.

Never commit the private key to the repository or paste it into the website. Without this secret, the upload can be stored but the verification workflow cannot decrypt it.

## Two independent HAPP subscriptions

- **Uploaded JSON HAPP subscription:** `https://kinderdmitry.github.io/Scaner-proxy/sub/all.txt` — plain UTF-8 text with HAPP metadata followed by one supported proxy URI per line. `sub/all.raw.txt` is an identical inspection copy.
- **Global public scanner HAPP subscription:** `https://kinderdmitry.github.io/Scaner-proxy/sub/scanner.txt` — separate plain UTF-8 text subscription with the same HAPP metadata and URI-per-line format. `sub/scanner.raw.txt` is an identical inspection copy. The searchable dashboard is `https://kinderdmitry.github.io/Scaner-proxy/scanner.html`.
- Each catalog has its own `data.json` (`data.json` and `data-scanner.json`), its own HAPP subscription, and its own Auto Pick. The fastest verified node is first and labeled **⚡ Автоподбор**; subsequent nodes carry the flag, country, and city.
- HAPP receives a plain-text subscription body with `#profile-title`, `#profile-update-interval: 1`, `#ping-result: time`, and `#subscription-ping-onopen-enabled: 1`, followed by one supported proxy URI per line. The Ping method (Via Proxy GET/HEAD, TCP or ICMP) is selected in HAPP's app settings and is not forced by subscription metadata. The scanner independently verifies each VLESS candidate with a real tunnel and the configured Via Proxy GET target before publication. Explicit `.base64` files remain available only as encoded diagnostic/export variants.
- GitHub Actions refreshes both catalogs on a 15-minute schedule to leave time for the expanded live VLESS checks. GitHub may delay scheduled starts; it is not an exact 15-minute SLA.
- HAPP SOCKS5 subscription entries use Base64-encoded `username:password` before `@`. Unauthenticated proxies use `socks://Og==@host:port` (`Og==` is Base64 for the empty `:` credential pair). Authenticated proxies encode the literal `username:password` pair once. Plain `IP:PORT` rows from a declared SOCKS5 feed are normalized to the unauthenticated HAPP form. Public discovery reads published configuration feeds only. It does not sweep arbitrary third-party IP ranges or scan networks without authorization.
- The public scanner accepts VLESS only (including supported Reality/TLS, TCP, WS, gRPC and HTTPUpgrade transports). SOCKS5, VMess, and unsupported transports such as XHTTP are filtered before consuming the scan quota because the pinned upstream sing-box runner cannot verify them. The scanner currently considers up to 1,200 unique candidates, with up to 400 per source, across the configured public feeds. The user-uploaded JSON catalog uses a multi-protocol parser and independent tunnel verification. Hosts resolving to private, loopback, link-local, multicast, or otherwise non-global addresses are rejected.
- Every published candidate must pass the HAPP-style Via Proxy GET check against `https://cp.cloudflare.com/generate_204` through a local sing-box inbound and the candidate proxy outbound. One fresh GET request must return exactly HTTP 204 within 10 seconds; its full elapsed time is stored as `latencyMs`. Candidates without a positive measured latency and a successful verification flag are excluded from every generated catalog and subscription. This server-side latency is a screening signal; HAPP independently measures latency from the user's device, so the exact number can differ by network and route. Speed is measured separately through the same tunnel.
- The global scanner subscription URL is always `https://kinderdmitry.github.io/Scaner-proxy/sub/scanner.txt`. The scanner dashboard slider prepares a global node-count setting without asking for a token. Press **Скопировать настройку JSON**, open the repository's `scanner-settings.json` editor, replace the file contents with the copied JSON, and commit directly to `main`. A push-triggered GitHub Actions run rebuilds the same `scanner.txt` endpoint with the selected number of nodes. The URL in HAPP never changes. The default is 50 nodes.

## Local tests

    python -m unittest discover -s tests -v
    python scripts/build_catalog.py --sing-box /path/to/sing-box

Public nodes are operated by third parties. A successful tunnel test is a point-in-time reachability check, not a guarantee of privacy, trustworthiness, speed, or future availability.

## Android on-device verification engine

The Android scanner embeds sing-box/libbox 1.14.6 and tests each supported candidate through a real local mixed-proxy inbound and the candidate's sing-box outbound. Android CI builds libbox from the official `SagerNet/sing-box` v1.14.6 source with Go 1.26.11, gomobile v0.1.13 and Android NDK r28; it does not use the JitPack artifact because that artifact was found to contain the older Go 1.26.8 binary. CI inspects the final APK's `libbox.so` and rejects that old runtime. To build the AAR locally on Linux, install Go 1.26.11, OpenJDK 17, Android SDK and NDK r28, then run `LIBBOX_VERSION=v1.14.6 bash scripts/build-libbox.sh`. The generated `app/libs/libbox.aar` is intentionally ignored by Git. The scanner does not treat an open TCP port as a working proxy and does not request Android VPN permission. Probe sockets are bound to an available physical Android network so an already-active HAPP VPN cannot accidentally validate a candidate through the existing tunnel.

For each successfully established tunnel the app:
- requires a real HTTPS HTTP 204 round-trip through the candidate;
- separately checks YouTube (`youtube.com/generate_204`), Instagram (`instagram.com/robots.txt`) and Telegram API (`api.telegram.org/getMe`; HTTP 401 is treated as reachable because the endpoint requires authentication);
- measures download throughput using a 1 MB Cloudflare download and stores the measured Mbps value;
- stores per-service outcomes, latency and speed in the local SQLite catalog.

The HAPP subscription is deliberately restricted to the six protocols documented by HAPP: VLESS, VMess, Trojan, Shadowsocks, SOCKS5 and Hysteria2. The embedded sing-box engine can parse additional outbound families, but TUIC, AnyTLS, WireGuard, Hysteria v1, HTTP(S) and SSH are excluded from HAPP discovery and publication because HAPP does not list them as supported import protocols. Some transports that HAPP/Xray may accept, including XHTTP and mKCP, are not supported by this pinned libbox build and are rejected rather than falsely marked as tested. Unsupported or incomplete profiles are rejected instead of being silently downgraded. A service marked reachable means its test endpoint answered through the proxy; it does not guarantee account login or every feature inside the official app.

The native engine is licensed under GPL-3.0. See [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The license text is bundled in the Android app assets.
