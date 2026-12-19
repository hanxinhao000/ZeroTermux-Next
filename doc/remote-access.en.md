[中文](remote-access.md)

# Remote web access API

This document specifies the remote web access interface: a browser connects over HTTPS to ZeroTermux‑Next on the phone, pairs once, then uses environments and terminals within its permission. The implementation splits in two: the `remote/` package is the transport-independent core (pairing, certificates, request handler), while the HTTP/HTTPS server and WebSocket framing live in a separate server single; the web page is built against this document.

Remote access has a single entry point: HTTPS. A plain HTTP request to the same port gets a 308 redirect to the same host and path over `https://`, since an address typed without a scheme often opens as http; the listener peeks at the first byte (`MSG_PEEK`) to tell a TLS handshake from a plain request without consuming it, so TLS reads the stream from its start. Certificates are managed on the phone's settings page — generated on device (a self-signed certificate whose private key is sealed at rest) or uploaded (PEM chain plus private key, or PKCS#12). Environment and session operations no longer go through a dedicated REST API; they reuse the MCP tool catalog instead: the page calls `tools/list` and `tools/call` in the same JSON-RPC dialect an MCP service speaks, and what it can do is decided jointly by the remote access entry's permission and the catalog. The bundled page uses only a subset — high-risk operations like deleting environments or exporting backups never appear on it.

## Authentication

After pairing, the browser holds a random credential (256 bits, base64url); the server stores only its SHA-256 digest. The credential travels either way:

- Cookie `zt_remote`: `Path=/; HttpOnly; Secure; SameSite=Strict`, issued by the pairing endpoint, session-scoped.
- `Authorization: Bearer <credential>` header: for clients that do not keep cookies.

A missing or unknown credential gets `401` on every endpoint except the pairing page and pairing endpoint. Each authenticated request refreshes the browser's last-access time.

## Pairing

The phone starts pairing to get a six-digit code, valid for five minutes: a code pairs exactly one browser, regenerating retires the old code, and five wrong submissions retire the current one. The flow:

1. The browser opens `https://<phone address>:<port>/` and gets the pairing page (plain HTML+JS, no external resources). An already-paired browser sees "already paired" and a link to the environment list on this page.
2. The user opens the pairing dialog on the phone and enters the code the browser submitted.
3. The browser `POST`s the code to `/api/pairing` and receives the credential (once, in the response body and as `Set-Cookie`).

Pairing outcomes:

| Situation | HTTP | `error.kind` |
| --- | --- | --- |
| Wrong code (attempts remain) | 400 | `pairing.wrong_code`, with `attemptsLeft` |
| Code older than five minutes | 400 | `pairing.expired` |
| No usable code (never started, consumed, locked, cancelled) | 400 | `pairing.unavailable` |
| Browser already holds a valid credential | 409 | `pairing.already_paired` |

A successful pairing response:

```json
{"credential": "...", "browser": {"id": "...", "name": "Chrome on Android", "pairedAt": 1760000000000, "lastAccessAt": null}}
```

`browser.name` is derived from the User-Agent (browser family and OS, e.g. "Chrome on Android"); the raw UA is never echoed back.

## Permissions

Every remote-access endpoint is checked against the remote access entry's current permission (the same `access` model MCP services use: a level per functional zone plus object scopes, including "full access"). The permission template is resolved on each request, so template edits apply immediately; a deleted template reference denies everything. Unpaired requests can only reach the pairing page and pairing endpoint.

- `POST /api/tools/{list,call}`: the exact same check chain as an MCP service — `tools/list` returns only the tools the caller's permission allows, and `tools/call` checks each tool's declared zone, level and object scope; a failed check answers `isError` with `permission_denied`. Tools that need user confirmation raise a dialog on the phone under the "Remote access" identity.
- `GET /api/events`: requires only a paired credential, with no further permission — it pushes coarse invalidation hints, never data.
- `WS /api/terminal/{sessionId}`: Sessions zone at Operate level, with the session's environment inside the object scope; out-of-scope answers `403 permission.denied`, a missing session `404`.

## Endpoints

The pairing endpoint `POST /api/pairing` is described above. Every other endpoint requires a paired credential (the `zt_remote` cookie or `Authorization: Bearer`). Paths outside `/api/` are served as static assets; the old environment and session REST routes are deleted and answer `404`.

Error responses share one envelope, `application/json; charset=utf-8`:

```json
{"error": {"kind": "<kind>", ...}}
```

`error.kind` values: `auth.required` (401), `permission.denied` (403), `not_found` (404), `method.not_allowed` (405), `request.malformed` (400, body is not the JSON shape the endpoint takes), `pairing.*` (see the table above), `session.unavailable` (503, the session or its environment vanished before attach), `internal_error` (500, unexpected server or static asset read failure).

### `POST /api/tools/list`, `POST /api/tools/call`

Environment and session operations go through the MCP tool catalog; requests and responses are the MCP JSON-RPC 2.0 / Streamable HTTP dialect, the same implementation `/mcp/{segment}` uses:

- Request headers: `MCP-Protocol-Version: 2026-07-28`; `Mcp-Method` is `tools/list` or `tools/call`; `tools/call` additionally carries `Mcp-Name` with the tool name.
- Request body: `{"jsonrpc":"2.0","id":<n>,"method":"tools/<endpoint>","params":{...}}`; `tools/list` takes no params, `tools/call` params are `{"name":"<tool>","arguments":{...}}`.
- `tools/list` answers the tool list the caller's permission allows; `tools/call` answers `result.content` (text parts) and `result.structuredContent` (the structured result). A tool-level failure is not a JSON-RPC error but `result.isError: true` plus `structuredContent.error` (`kind` such as `permission_denied`, `not_found`, `user_denied`, `failed.<reason>`); JSON-RPC `error` is reserved for malformed requests.
- The catalog and parameter schemas are defined on the MCP side; this endpoint adds no fields of its own.

### `GET /api/events`

Server-pushed invalidation notices over Server-Sent Events: `Content-Type: text/event-stream`, each message `event: message` with `data: {"type":"invalidate","domains":[...]}`. `domains` names the areas that changed (`environments`, `sessions`, `plugins`, `settings`, `sync`, `profiles`, `ssh`, `ai`, `access`, `all`); the page refetches the matching data instead of polling. Disconnecting cancels the upstream subscription; EventSource reconnects on its own.

### `WS /api/terminal/{sessionId}`

WebSocket upgrade that attaches a terminal. The handshake requires `Origin` to equal `https://{Host}` — the page's own origin, port included — and answers `403` otherwise; authentication and permission then run before the handshake: `401` unauthenticated, `403` no permission, `404` session missing, `503 session.unavailable` when the backend cannot attach. After a successful upgrade the message protocol below applies.

## WebSocket terminal protocol

Once `/api/terminal/{sessionId}` upgrades to WebSocket:

- **Server → client, binary frames**: raw terminal output bytes. Right after connect the server sends the snapshot — the byte sequence that lets a fresh xterm-compatible terminal restore the current screen (cursor, colors, modes and scrollback) — then live output seamlessly; nothing repeats or is lost between snapshot and live output. Binary frames may be split arbitrarily; receivers concatenate in arrival order.
- **Server → client, text frames (JSON)**:
  - `{"type":"attached","sessionId":<id>,"snapshotComplete":<bool>}`: sent once after the snapshot binary frames and before live output. `snapshotComplete` false means the snapshot starts mid-retained-buffer and earlier state may be missing.
  - `{"type":"exit","status":<code>}`: the program exited, with its exit code.
  - `{"type":"end","reason":"session_ended"|"overflowed"}`: the output stream ended. `overflowed` means this client consumed too slowly and was dropped from the buffer; other clients are unaffected.
- **Client → server, text frames (JSON)**:
  - `{"type":"input","data":"<base64>"}`: bytes written to the program.
  - `{"type":"resize","columns":<n>,"rows":<n>}`: terminal size in character cells (pixel sizes do not apply on the web). Currently recorded only; the size-negotiation policy is decided separately.
- **Client → server, close frame**: detaches the observer; the server emits its end semantics once buffered output drains.

All writes go through the session's single ordered write path, interleaving safely with input from the app UI and AI.

## Transport limits

The MCP and remote-access listeners share the same HTTP implementation and limits:

- Authentication completes from the request headers before the body is read; an unauthenticated request body is capped at 64 KiB (pairing fits), an authenticated one at 8 MiB, and `413` past either.
- The request head and body share a 30-second deadline: stalling or trickling bytes gets the connection closed when the budget runs out.
- At most 8 concurrent connections per source address, 64 in total; excess connections are closed on accept.

The MCP endpoint speaks plaintext HTTP: anyone who can sniff packets on the same Wi-Fi can read the access token, and the token is the service's whole permission. Remote access only speaks HTTPS and is not affected by this.

## Certificates and trust

A self-signed certificate triggers a browser warning; the pairing flow asks the user to compare the SHA-256 fingerprint shown on the phone (`CertificateMetadata.fingerprint`, colon-separated uppercase hex) before continuing. Regenerating the certificate replaces only the certificate, not pairing — paired browsers must re-trust the new fingerprint. Uploaded certificates import as PEM (certificate chain, leaf first, plus a PKCS#8/PKCS#1/SEC1 private key) or PKCS#12 (with password); import validates key-to-certificate match and the validity window, and the private key is sealed — never stored in plaintext.

## Web pages

The web UI source lives in `tools/remote-web/`, and its pre-built static bundle ships in `app/src/main/assets/remote/`. `remote/data/RemoteAssets.kt` serves these files with strict path normalization inside `assets/remote/` (`/` maps to `index.html`; `/api/` paths are excluded).

- **Layout**: three width ranges. From 1180 px a sidebar on the left holds Environments, Sessions and Plugins, with Settings and Appearance at the bottom; from 720 to 1179 px the sidebar shows icons only; at phone widths a floating dock takes its place and Settings and Appearance move to the top bar. From 900 px the environments page shows the list and the detail side by side: the selection highlight glides between rows, and the address follows the selection so it can be shared; narrower, the detail is a page of its own.
- **Pages**:
  - **Pairing**: shown when unpaired; submits the six-digit code shown on the phone and polls pairing status so a paired browser enters the environment list automatically.
  - **Environments**: name, distribution, runtime, status, storage, install phase and failure reason; Start, Stop and the other actions appear as permissions allow. SSH hosts are listed on the same page.
  - **Sessions**: grouped by environment with working directory, last command, running program and activity time, plus New session and Open terminal.
  - **Web terminal**: built on xterm.js 5.5 and `@xterm/addon-fit`, speaking the WebSocket terminal protocol above with automatic resize frames, exit/end notices, and reconnect support. Touch devices get the extra key row; a desktop keyboard does not. Terminal layouts and rewrites that plugins provide through schema 3 apply only to the terminal in the app; the web page always uses the default layout and shows the real output, and schema 2 extra keys still appear as before.
  - **Plugins and Settings**: the same operations as on the phone; entries absent from the tool catalog do not appear.
- **Data channels**: all page data comes from the tool catalog via `POST /api/tools/{list,call}`, and the SSE invalidation notices on `GET /api/events` refresh the current page in place, keeping its scroll position — no polling; operations absent from `tools/list` are hidden outright rather than shown disabled.
- **Language and appearance**: the interface follows the browser language; appearance follows the system by default, and the Appearance menu in the sidebar or top bar picks light, dark or system for this browser only. Errors map from `error.kind` or the tool reply's `structuredContent.error.kind` to localized copy without exposing error codes.
- **Motion**: page changes run as view transitions: sibling pages fade in, going deeper and coming back move on one horizontal axis (the old page leaves before the new one arrives, so the two never overlap), the terminal grows out of the session or button that opened it and shrinks back into it, and when a list is filtered the rows that go fade first before the rest close the gap. Durations match the phone (150, 300, 450 ms). With "reduce motion" on, none of it plays; a browser without view transitions simply switches.
- **Styles**: a single stylesheet, `tools/remote-web/styles/app.css`, colored from the app's three accents (misty blue, pine green, terracotta); distribution logos and the app icon come from the same drawables as the phone. The terminal uses xterm.js (MIT).
- **Regenerating assets**: run `npm install && npm run build` inside `tools/remote-web/` (bundled with esbuild) to regenerate `app/src/main/assets/remote/`. Gradle does not invoke Node during Android builds. `npm run dev` builds a preview with the in-page mock backend into `tools/remote-web/preview/` (not committed) and serves it on local port 8765, with `?mock=<scenario>` choosing the data; the bundle the app ships has no mock backend.
