# Overlay DSL for the web

This is a browser port of `overlay-dsl`, the Tcl/Tk prototype. You add overlays (text, images, rectangles, shapes, lines, groups) to a single-shot video in three ways: by hand, with GUI tools, or by asking Claude. It is written in ClojureScript with shadow-cljs, Reagent and SCI. Video decoding and encoding use mediabunny over WebCodecs.

![The editor with the demo composition, the Title Tool and the assistant pane](docs/screenshot.png)

The key concept is unchanged: **no frame-by-frame adjustment**. There is no timeline. Every overlay spans the whole video, every animation runs from its first frame to its last, and long text is typeset into pages timed over the whole video (D19–D21).

**Documentation:** [the DSL reference](docs/DSL.md) · [security model](SECURITY.md) · [contributing](CONTRIBUTING.md) · [changelog](CHANGELOG.md)

## Requirements

- Node.js 20 or later, and Java 17 or later (for shadow-cljs) to build.
- A Chromium-based browser (Chrome, Edge) for WebCodecs H.264 encoding and `requestVideoFrameCallback`. Only Chrome on macOS has been tested.
- For the end-to-end tests: ffmpeg, and Chrome or Chromium. Set `CHROME=/path/to/chrome` if it isn't in the usual macOS location.

## Run

```sh
npm install
npm run build                           # release build of the app and the server
ANTHROPIC_API_KEY=… npm start           # http://127.0.0.1:8787/
```

The assistant needs `ANTHROPIC_API_KEY` in the server's environment. You can create a key in the Claude Console. Without a key, everything else still works and the chat pane says the assistant is off. The key stays in the server and never reaches the browser.

**Development:** run `npx shadow-cljs watch app` together with `node out/server.js --dev`. The `--dev` flag relaxes the content security policy for watch builds, which use eval and live reload.

## Tests

```sh
npm test         # unit tests under Node: state, typesetting, the SCI engine, the assistant's pure parts
npm run e2e      # headless Chrome: server protections + the in-page selftest + playback rate
npm run screenshot  # regenerate docs/screenshot.png
```

The end-to-end run (`e2e/run.mjs`) does the following:
1. It generates a 640×360, 24 fps clip with ffmpeg.
2. It starts the server without a key and opens `/?selftest`.
3. It loads the clip and runs the in-page checks in `overlay.host.selftest`. The assistant talks to a fake Messages API there, so nothing leaves the machine.
4. It saves a screenshot to `e2e/out/app.png`.

The checks cover:
- macro runs, undo and redo;
- rollback with line numbers;
- bulk approval (reject and approve);
- GUI tools: loading, bound controls, button callbacks, read-only top-level code;
- the watchdog, and GUI-tool reload after a restart;
- the assistant's tool loop: commit and preview images, tuning panels (generic, exact, or the assistant's own), rejection, error feedback, the GUI activity digest, and the request shape;
- video probing, frame previews, and the MP4 export;
- a playback rate of at least 15 fps.

## How it is put together

| Piece | Namespace | Notes |
|---|---|---|
| Editing state | `overlay.state` | One world map in an atom: document, active script versions, selection, transaction, linear undo/redo (D17). Transactions count creations, deletions and writes for approval (AI-04, D14). Ported from `state.tcl`. |
| Typesetting | `overlay.typeset` | Kinsoku with push-back, yakumono compression, Latin words kept whole, phrase-boundary preference, page timing and warnings. Ported from `typeset.tcl` along with its tests. |
| Script API | `overlay.api` | The command table shared by worker and host, plus the API reference given to the assistant. |
| Script engine | `overlay.dsl` | SCI with only the DSL namespaces registered. |
| Sandbox | `overlay.worker` | A Web Worker that runs `overlay.dsl`. |
| Host | `overlay.host.engine` | Transactions, approval, script versions (SHA-256), history, the job queue, the worker watchdog (5 s without a pong), crash-loop protection, and change propagation. |
| Renderer | `overlay.host.render` | One canvas renderer for the preview, the assistant's images and the export. |
| Video | `overlay.host.video` | Probing, preview playback (`requestVideoFrameCallback`), exact-frame snapshots from a second video element, and export through a mediabunny `Conversion` that copies the audio. |
| Assistant | `overlay.host.chat` | Ported from `chat.tcl`, including the tuning-panel rule: an edit not marked `exact` ends with a GUI tool, and the host generates `tune_<macro>` if Claude installs none. |
| Server | `overlay.server` | Static files and the `/api/messages` proxy. |

### How scripts run

Scripts are Clojure and run in SCI inside the worker. The host keeps the only real state.
1. The worker runs a script against its own copy of the world and records every state-changing call, such as `[:overlay/create [:title {...}]]`.
2. The host replays the recorded calls through the same state functions, inside a real transaction. That transaction decides approval and undo.

A rejected bulk edit or a failing replay therefore changes nothing. The worker never holds authority over the state.

GUI tools work the same way. Their top-level code only builds windows, as data the host renders, and is read-only. Button commands, `(on :selection f)` handlers and `(after ms f)` timers run in the worker, and the host replays their calls as callback transactions. Bound controls (sliders, numbers, colours) are applied directly by the host, attributed to the tool. A slider drag coalesces into one undo step.

### Security model

Scripts run in SCI inside a Web Worker whose content security policy allows no network access and no `eval`. The host trusts no message from the worker and replays only validated DSL calls. The page has a strict CSP. The local server keeps the API key, listens on 127.0.0.1 only, and requires a per-launch token, a same-origin `Origin` and a local `Host` header. [SECURITY.md](SECURITY.md) gives the details and explains how to report a vulnerability.

### Differences from the Tcl version

- **Script syntax.** The DSL is Clojure: `(overlay/create :title {:type :text :position [960 420]})` instead of `overlay create title -type text -position {960 420}`.
  - Ids, types and enum values are keywords.
  - Keyframes are `[[progress value] ...]`.
  - Easings are `:ease-in`, `:ease-out` and `:ease-in-out`.
  - Property names are the same: `:position.x`, `:shadow.color`, and so on.
  - The example scripts are in `overlay.examples` (Scripts > Add example…).
- **Preview.** It draws the `<video>` element directly, so there is no frame cache on disk (the Tcl version extracted about 2.3 GB of PNGs). Preview, assistant images and export share one renderer, so Japanese text looks the same everywhere.
- **Projects.** They are saved as `.ovw` files (transit JSON) by download. Browsers cannot keep file paths, so after opening a project you open its video again; its name and metadata are kept in the project.
- **Watchdog.** The worker is killed if it doesn't answer a ping within 5 s, which is the execution time limit. There is no memory limit, because browsers don't expose a worker's memory use.

### Not ported yet

- The local model server (`server/local_api.py`) and its DSL checker. The checker would become a walk over the script's forms.
- The session logger, task markers, and the user-test reset and seed tools.
- Image crop handles on the preview. You can still crop with the `:crop.*` properties, in a tuning panel or a script.
- Settings dialogs. Approval thresholds can be set in `localStorage` as `overlay.thresholds`, capped by the host policy of 10, 0 and 100.


## License

Copyright (c) 2026 moterech.

Licensed under the [Eclipse Public License 2.0](LICENSE) (SPDX: `EPL-2.0`). No Secondary Licenses are designated. The release build bundles third-party software under its own licenses, including EPL-1.0, MIT, Apache-2.0 and MPL-2.0; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and [NOTICE.md](NOTICE.md).

"Claude" is a trademark of Anthropic. This project is not affiliated with or endorsed by Anthropic.
