## [1.11.6] - 2026-11-29

### Changed
- Restricted the public Global Scanner to VLESS configurations only.
- SOCKS5 links and address-only SOCKS feeds are no longer collected or verified by the public scanner.
- Removed known SOCKS5-only feeds from the source list; mixed feeds are filtered to VLESS before verification.
- Updated the scanner page to show VLESS-only counts and remove the protocol selector.
- Left the separate uploaded-JSON catalog compatibility behavior unchanged.

### Tests
- Added regression coverage proving mixed feeds only submit VLESS nodes to the verification stage.

## [1.11.5] - 2026-11-29

### Fixed
- Unified the scanner's server-side probe and HAPP subscription ping URL: Cloudflare generate_204.
- Changed the scanner to one fresh Via Proxy GET, matching HAPP's default ping mode rather than taking the best of two independent requests.
- Require an exact HTTP 204 response within 10 seconds; redirects, other statuses, timeouts, and connection errors are rejected.
- Added a final publication gate: only nodes with `verified=true` and a positive measured latency up to 10 seconds can appear in JSON catalogs or HAPP subscriptions.
- Updated scanner UI to explain the screening method and distinguish server-side latency from the user's device ping.

### Tests
- Added regression coverage for single-request HAPP default-mode behavior and for excluding nodes without a valid measured ping.

[object Object]