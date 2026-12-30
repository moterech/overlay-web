# Changelog

## 0.1.0 — unreleased

First version: a browser port of the Tcl/Tk prototype `overlay-dsl`.

- Editing state, transactions, approval thresholds, linear undo/redo, and
  paged text with Japanese typesetting, ported from the prototype along with
  their tests.
- A Clojure DSL run by SCI in a sandboxed Web Worker, with recorded calls
  replayed by the host. Macros and GUI tools (windows, bound controls, buttons,
  events, timers), with versions and history.
- Video import, preview playback and an MP4 export with the overlays burnt in
  (mediabunny and WebCodecs), all through one canvas renderer.
- The Claude assistant: it edits through scripts, sees GUI activity and
  rendered previews, makes throttled suggestions, and leaves a tuning panel
  after each edit that isn't exact.
- A local server holding the API key, with a token and origin checks.
- Unit tests, an in-page selftest and an end-to-end run in headless Chrome.
