# Architecture

This page explains how overlay-web is built, for contributors. If you only want to use the editor, see the [user guide](GUIDE.md).

## Principles

1. **No timeline, by design.** Every overlay spans the whole video, and every animation runs from the first frame to the last. Long text is typeset into pages timed over the whole video. This is what makes editing by conversation practical: nothing needs frame-accurate placement. Features that need cuts or time ranges are out of scope (see [CONTRIBUTING.md](../CONTRIBUTING.md)).
2. **One source of truth.** The host owns the only real editing state. Scripts, the assistant and tool panels all go through the same transactional state functions, so every change can be undone and checked for approval.
3. **Scripts are untrusted.** A script may come from a person, the assistant or a shared file. Scripts run in a sandbox, and the host accepts only validated DSL calls back from them.
4. **Always leave a knob.** When the assistant can't be sure an edit is exactly right, it finishes by leaving a tuning panel for the values it chose. The user shouldn't have to ask for it.
5. **What you see is what you export.** The preview, the images shown to the assistant and the MP4 export use one canvas renderer.
6. **Local first.** Video decoding, preview and export happen in the browser. Only assistant requests leave the machine.

## Pieces

| Piece | Namespace | Notes |
|---|---|---|
| Editing state | `overlay.state` | One world map in an atom: document, active script versions, selection, transaction, linear undo/redo (500 steps). Transactions count creations, deletions and writes for the approval thresholds. |
| Typesetting | `overlay.typeset` | Line breaking and paging for long text: kinsoku with push-back, yakumono compression, Latin words kept whole, phrase-boundary preference, page timing and reading-speed warnings. Deterministic and independent of installed fonts. |
| Script API | `overlay.api` | The command table shared by worker and host (op → function, mode, usage), plus the API reference given to the assistant. |
| Script engine | `overlay.dsl` | SCI, with only the DSL namespaces and `clojure.core` registered. |
| Sandbox | `overlay.worker` | A Web Worker that runs `overlay.dsl`. |
| Host | `overlay.host.engine` | Transactions and approval, script versions (SHA-256), history, the job queue, the worker watchdog and crash-loop protection, change propagation. |
| Renderer | `overlay.host.render` | One canvas renderer for the preview, the assistant's images and the export. |
| Video | `overlay.host.video` | Probing, preview playback (`requestVideoFrameCallback`), exact-frame snapshots from a second video element, and export through a mediabunny `Conversion` that copies the audio. |
| Preview | `overlay.host.preview` | Pointer editing on the canvas, captures, and the preview images sent to the assistant. |
| Projects | `overlay.host.project` | Saving and opening projects: document, undo/redo, script versions, history, imported images, video metadata. |
| Project file format | `overlay.project-file` | Plain EDN, written and checked here (see Design notes). Pure, so it is unit-tested under Node. |
| Assistant | `overlay.host.chat` | The Claude tool loop, the editor-activity digest, throttled suggestions, and the tuning-panel rule. |
| UI | `overlay.host.ui`, `overlay.host.app` | Reagent components, keyboard shortcuts, dialogs. |
| Server | `overlay.server` | Static files with strict CSPs, and the `/api/messages` relay that holds the API key. |

All of it is in `src/overlay/`. Tests live in `test/overlay/` (unit tests under Node), in `overlay.host.selftest` (in-page checks) and in `e2e/` (headless Chrome).

## How scripts run

Scripts are Clojure interpreted by SCI inside the worker. The host keeps the only real state.
1. The worker runs a script against its own copy of the world. It records every state-changing call, such as `[:overlay/create [:title {...}]]`.
2. The host replays the recorded calls through the same state functions, inside a real transaction. That transaction decides approval and undo.

A rejected bulk edit or a failing replay therefore changes nothing. The worker never holds authority over the state.

Each op in `overlay.api` has a mode:
- `:read` answers from the worker's copy;
- `:mut` is recorded and replayed;
- `:select` changes the selection;
- `:effect` asks the host for something, such as a render, which needs approval;
- `:host` is host-only.

GUI tools work the same way.
- **Top-level code** only builds windows, as data the host renders, and is read-only.
- **Callbacks** — button commands, `(on :selection f)` handlers and `(after ms f)` timers — run in the worker. The host replays their calls as callback transactions.
- **Bound controls** (sliders, numbers, colours) are applied by the host directly and attributed to the tool. A slider drag becomes one undo step.

**Watchdog.** The host pings the worker every second. If it gets no answer within 5 s, it terminates the worker and starts a new one; committed state is never lost. More than 3 crashes in 60 s counts as a crash loop: the worker is restarted without loading GUI tools. Browsers don't expose a worker's memory use, so there is no memory limit.

## The assistant

`overlay.host.chat` runs a manual tool loop against the Messages API, at most 6 rounds per user turn. The host stays in the loop for every tool call, so approval still applies.

| Tool | What the host does |
|---|---|
| `run_macro {name, code, label, exact}` | Stores a new script version (origin `ai`) and runs it. It returns the outcome: committed counters, a rejection or the error with its line, plus rendered preview images when something visible changed. |
| `install_gui_tool {name, code}` | Stores and activates a GUI tool. |
| `view_preview {frame, focus}` | Renders another frame, and a close-up of the listed overlays. |
| `view_frames {from, to, count}` | A contact sheet: one image of up to 24 numbered thumbnails of the video's own frames, used to find frames by content. |
| `propose_frames {candidates}` | Single-Frame Mode when the frame was found by content: holds the best candidate (the mode switch goes through approval) and installs the generated `pick_frame` picker. |
| `get_state {ids}` | Full property maps. |

- **Context.** Each user turn starts with an `[Editor context]` block: project facts, the selection, the overlays, and a digest of GUI activity since the last turn (drags, tool-panel edits, undo/redo, approvals, script errors).
- **Suggestions.** They are throttled, sent as `[GUI events]` turns, and can't call tools.
- **Tuning rule.** An edit not marked `exact` should end with a GUI tool. If Claude installs none, the host generates a generic `tune_<macro>` panel for up to 6 overlays. When the inexact edit changed the held frame, it generates the `pick_frame` frame picker instead.
- **Choosing the held frame.** A frame the user pointed at (seconds, a frame number, the playhead, an attached capture, an earlier choice) is certain: Claude holds it with `run_macro` and `exact`. Anything found by content goes through `propose_frames` and the picker.

The request uses `claude-opus-5-5` with `output_config.effort` `medium`, a cached system prompt, and server-side refusal fallbacks (`fallbacks: "default"`).

## The server

`overlay.server` is a small Node HTTP server (`out/server.js`). It does two things:
- It serves `public/` with strict content security policies.
- It relays `POST /api/messages` to the Claude API, adding the key from `ANTHROPIC_API_KEY`.

It binds to 127.0.0.1 and checks a per-launch token, the `Origin` and the `Host` header. [SECURITY.md](../SECURITY.md) has the details. Moving to a hosted service changes this layer most; see the [roadmap](../ROADMAP.md#toward-a-hosted-version).

## Builds

`shadow-cljs.edn` defines three builds:
- `:app` — browser modules `shared` (state, wire), `main` and `worker`, written to `public/js`;
- `:server` — `out/server.js`;
- `:test` — `out/test.js`.

Release builds must finish with no warnings.

## Design notes

- **Preview.** It draws the `<video>` element directly onto the canvas; exact frames for export and assistant images come from a second, seeked video element. There is no frame cache on disk.
- **Single-Frame Mode.** The document has `:mode` (`:video` or `:frame`) and `:held-frame`.
  - The held frame is captured once from the snapshot video element as an `ImageBitmap` and cached. `video/background` gives the preview either that bitmap or the playing video.
  - `with-background` does the same for the assistant's images, and the export's per-frame callback draws the bitmap in place of the decoded frame while the audio is copied as usual. The main video element keeps playing in the preview, so the audio stays in sync.
  - Every use of the snapshot element (held-frame capture, assistant images, contact sheets) goes through `video/with-frame`, which serialises seeks and lets the caller draw while the element still shows the requested frame.
  - `engine/commit-or-approve!` treats a change of `:mode` by a script or the assistant as needing approval regardless of the counters. Frame-rate changes rescale `:held-frame`.
- **Fonts.** The renderer uses a fixed font list with CJK fallbacks, so Japanese text looks the same in the preview, the assistant's images and the export.
- **Project files** are plain EDN: one map with `:format "overlay-web-project/2"`, `:state` and `:project`.
  - They are written with one top-level key per line.
  - They are read with the strict EDN reader (`cljs.tools.reader.edn`), so nothing is evaluated and only `#inst` and `#uuid` tags are accepted.
  - Saving reads the text back and refuses to write a file that wouldn't reopen as the same value.
  - Worker messages still use transit, which is faster for the many small messages.
- **Projects and files.** Browsers can't keep file paths, so a project stores the video's name and metadata, and the user opens the video again after opening a project. Imported images are embedded as data URLs.
- **Approval thresholds.** The defaults are more than 3 creations, any deletion, or more than 20 writes. They can be overridden in `localStorage` as `overlay.thresholds`, capped by the host policy (10, 0, 100). There is no settings dialog yet.
