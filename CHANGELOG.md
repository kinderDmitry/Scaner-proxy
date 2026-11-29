## [1.11.4] - 2026-11-29

### Fixed
- Changed HAPP's on-device proxy ping URL to Cloudflare's documented generate_204 endpoint.
- Explicitly set HAPP proxy ping mode to `default` (Via Proxy GET).
- Removed forced ping sorting from subscription metadata. HAPP 4.9.0 release notes identify a ping-trigger regression when sorting is set to ping; scanner output is already ordered by measured latency.
- Kept on-device HAPP ping independent from the server-side sing-box verification latency.

### Verified
- Updated regression assertions for both main and fixed-size subscription URLs.
- Preserved auto-ping-on-open and the valid `#ping-type: proxy` directive.

## [1.11.3] - 2026-11-29

### Fixed
- Corrected the HAPP ping directive to the required `#ping-type: proxy` syntax in every generated subscription, including fixed-size variants.
- Enabled HAPP ping checks when a subscription is opened and sorting by measured ping.
- Kept server-side verification real: two HTTPS GET requests through the sing-box tunnel must return HTTP 204; the best successful latency is stored for the website catalog.

### Verified
- Preserved public VLESS discovery alongside SOCKS5; added a regression test proving VLESS-only scanner catalogs are published and counted correctly.
- Added regression coverage for HAPP ping metadata and automatic ping-on-open behavior.

## [1.11.2] - 2026-11-14

### Fixed
- Normalize every SOCKS5 link for HAPP: authenticated links use `socks://username:password@host:port`, and unauthenticated links use `socks://@host:port`.
- Apply the same canonical format to uploaded JSON, public scanner feeds, displayed/copyable node URIs, and every generated subscription variant.
- Document both accepted SOCKS5 formats directly beside the website upload control and add regression tests.

## [1.11.1] - 2026-11-14

### Fixed
- Corrected all HAPP-facing `.txt` subscriptions to return plain UTF-8 text instead of Base64-encoding the entire subscription body.
- Applied the same format to uploaded JSON, public scanner, HAPP aliases, and every fixed-size limit variant.
- Retained Base64 output only under the explicit `.base64` extension.

## [1.11.0] - 2026-11-14

### Added
- Separate HAPP subscription for uploaded JSON and public-feed scanner results.
- Global scanner page with search by country, city, endpoint, protocol and source.
- Public SOCKS5 feed sources from ProxyScrape and Thordata, alongside the existing VLESS feeds; address-only SOCKS5 rows are normalized using the source protocol declaration.
- Independent fastest-node Auto Pick and fixed-size subscription variants for both catalogs.
- Plain UTF-8 `.txt` subscription endpoints for HAPP, with short profile titles, official refresh interval metadata, and one supported URI per line.
- Kept explicit `.base64` files for diagnostic/export use; `.raw.txt` files mirror the plain-text subscription body.

### Changed
- Catalog builder now fetches and verifies public feeds as a separate source family; uploaded JSON is no longer mixed into scanner results.
- Both catalogs retain their last successful publication if a source returns no candidates or no candidate passes verification.
- Every subscription entry displays the measured fastest node first, then geo-labelled nodes.

### Safety
- Public discovery consumes published feed URLs only; it does not sweep arbitrary third-party address ranges.
- Private, loopback, link-local, multicast and non-global endpoints remain excluded.

## [1.10.0] - 2026-11-13

### Added
- Filter-aware result pipeline: protocol, country, availability and favorites filters are applied before every bulk copy/share/JSON export.
- Direct result-count selector: 25, 50, 100, 200, 500, 1,000 or all stored results (up to 5,000 loaded).
- Persistent WorkManager fallback for background monitoring every 15 minutes when Android permits network work.
- Hourly refresh of published public VLESS/SOCKS5 feeds during background monitoring.
- Parallel GeoIP lookup through ipwho.is, ipapi.co and ipinfo.io.

### Changed
- Result filtering and sorting run on Dispatchers.Default with a short input debounce.
- GeoIP enrichment is moved off the critical tunnel-check worker queue and processed separately in batches.
- Best verified and lowest-latency candidates remain prioritized for repeated checks.

### Notes
- Android controls exact background execution timing; WorkManager is not a real-time guarantee.
- Active IP/port checks remain limited to authorized ranges; public discovery uses published configuration feeds only.
- HAPP/Hiddify exports include only verified, supported configurations matching the active result filters.

## 1.9.3
- Сканирование нескольких IPv4/CIDR диапазонов за один запуск.
- До 4 диапазонов, максимум /24 на диапазон и 1024 уникальных адреса суммарно.
- Пересекающиеся диапазоны объединяются без повторных проверок.
- Обновлены подсказки и поле ввода диапазонов; ограничения и предупреждение об авторизованном сканировании видны в интерфейсе.

## 1.9.2
- Обновлена адаптивная иконка приложения: щит, глобус и сетевой радар.
- Обновлены фирменные цвета, статусные акценты и брендинг Scaner Proxy X.
- Сохранены applicationId, SQLite и SharedPreferences для установки поверх предыдущей версии при совпадении подписи.

# Changelog

## 1.9.1 (versionCode 12)

- First versioned update after 1.9.0.
- Android package identity remains `com.happ.proxyfinder` so this build can update an existing installation.
- The CI debug signing key remains stable between builds to preserve update compatibility.
- Existing SQLite and SharedPreferences data are retained; no storage migration is introduced in this release.

## 1.9.0 (versionCode 11)

- Previous baseline release.
