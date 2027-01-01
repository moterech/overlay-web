# Changelog

All notable changes are listed here. Versions follow [Semantic Versioning](https://semver.org/); before 1.0, minor versions may include breaking changes, such as to the project file format or the scripting API.

## Unreleased

- Fixed: images rendered for the assistant (previews, close-ups, captures)
  could show the wrong frame when two were requested at once, because they
  share one hidden video element. Access to it is now queued, and each
  caller draws while the element shows its frame.
- **Breaking:** projects are saved as plain EDN (`.edn`, format
  `overlay-web-project/2`) instead of transit JSON (`.ovw`). Old `.ovw` files
  can no longer be opened.
- Documentation for a standalone project: a user guide, an architecture
  overview and a roadmap toward a hosted version. The README is rewritten
  for people making videos.
- Removed references to the original specification's requirement IDs from
  code comments, test names, and messages shown to users and the assistant.

## 0.1.0 — not tagged yet

First version, published on GitHub on 2026-12-31.

- Editing state with transactions, approval thresholds and linear undo/redo.
  Paged text with Japanese typesetting.
- A Clojure DSL run by SCI in a sandboxed Web Worker. The host replays the
  calls each script records. Macros and GUI tools (windows, bound controls,
  buttons, events, timers), with versions and history.
- Video import, preview playback and an MP4 export with the overlays burnt in
  (mediabunny and WebCodecs), all through one canvas renderer.
- The Claude assistant:
  - it edits through scripts;
  - it sees GUI activity and rendered previews;
  - it makes throttled suggestions;
  - it leaves a tuning panel after each edit that isn't exact.
- A local server holding the API key, with a token and origin checks.
- Unit tests, an in-page selftest and an end-to-end run in headless Chrome.
