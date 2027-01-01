# Security

overlay-web runs scripts written by people and by an AI model. These
protections are part of the design.

## Model

- **The scripts' sandbox.** Scripts run in SCI inside a dedicated Web Worker.
  - They reach only the DSL functions and `clojure.core`.
  - JS interop (`js/…`, `.method`) and reflection helpers (`aget`, `type`,
    `clj->js`, …) are denied.
  - The worker removes `fetch`, `XMLHttpRequest`, `WebSocket` and similar
    globals at startup.
- **The worker's content security policy:** `default-src 'none'; script-src 'self'`.
  The worker has no network access and no `eval` or `Function`, even if a
  script escaped SCI. This is the real boundary. SCI is there for
  predictability.
- **The host keeps the only real state.** The worker's messages are untrusted.
  The host accepts only recorded DSL calls, and replays them through its own
  validating state functions inside a transaction. Bulk changes need the
  user's approval (see `docs/DSL.md`). A hung or crashed worker is terminated
  after 5 s without a ping reply and restarted. No committed state is lost.
- **The page:** `script-src 'self'` (no `unsafe-eval`), `connect-src 'self'`,
  `frame-ancestors 'none'`, `object-src 'none'`.
- **The local server**
  - It listens on 127.0.0.1 only.
  - The API key stays in the server's environment and is never sent to the
    browser.
  - `/api/messages` requires a token generated at each launch and embedded in
    the page, which other sites cannot read.
  - It also requires a same-origin `Origin` and a local `Host` header, against
    CSRF and DNS rebinding.
  - Request bodies are limited to 32 MB.
  - `npm run e2e` checks each of these protections.
- **Data sent to Anthropic.** When the user sends a chat message (or a
  suggestion fires), the project state, a digest of recent GUI activity and
  any attached images go to the Claude API. The chat pane says so. Nothing is
  sent without an API key.

`--dev` relaxes the page and worker policies for shadow-cljs watch builds.
Don't use it for anything but development.

## Known limits

- Today the editor is meant to run on your own machine: the server is for
  one user and must not be exposed on a network. A hosted version will need
  a different server design; see the [roadmap](ROADMAP.md#toward-a-hosted-version).
- Browsers don't expose a worker's memory use, so a script can use a lot of
  memory until the tab or the watchdog stops it.

## Reporting a vulnerability

Supported versions: the latest commit on `main`. There are no maintained
release branches yet.

Please report security problems privately, using the repository's private
vulnerability reporting ("Report a vulnerability" under the Security tab),
rather than in a public issue. Include steps to reproduce. You can expect an
acknowledgement within a week.
