# overlay-web

**A free, casual video editor for dressing up one-take videos.** Put titles, captions, logos, shapes and long paged text on top of a video and export an MP4. You can drag things yourself, use small tool panels, or ask the built-in assistant (Claude): "add a lower-third with my name that fades in".

It runs in your web browser. Your video is decoded, previewed and exported on your own computer; it is never uploaded. Today you start it locally with one command. A hosted version that needs no install is the goal (see the [roadmap](ROADMAP.md)).

![The editor with a demo composition, a tool panel and the assistant](docs/screenshot.png)

**Docs:** [user guide](docs/GUIDE.md) · [scripting reference](docs/DSL.md) · [architecture](docs/ARCHITECTURE.md) · [roadmap](ROADMAP.md) · [security](SECURITY.md) · [contributing](CONTRIBUTING.md) · [changelog](CHANGELOG.md)

> **Status: early (0.1).** It works end to end in Chrome on macOS: open, edit, assist, export. Expect rough edges. Other browsers and platforms are untested. Some everyday controls, such as an "Add text" button, are still missing; the [roadmap](ROADMAP.md) lists them.

## What it's for

Videos shot in **one continuous take**, where the overlays stay on for the whole clip:
- a talk or a walkthrough with a name title and a logo;
- a product demo with labels and highlight boxes;
- a tutorial with a narration text that pages along as the video plays;
- a short social clip with a caption and a watermark.

### What it deliberately doesn't do

There is **no timeline**. You can't cut, trim, join clips, or make something appear at 0:12 and vanish at 0:15.
- Every overlay is on screen for the whole video.
- Every animation runs from the first frame to the last. You shape its timing with keyframes, such as "fully visible by 5 %".
- Long text is split into pages automatically and timed over the whole video.

This keeps editing simple enough to do by conversation, with nothing to line up frame by frame. If your video has cuts, split it into single-take clips with any basic trimmer and make one project per clip.

## Features

- **Direct editing.** Drag overlays on the preview, pick them in the layers list, delete, undo and redo.
- **Overlay types:**
  - text, with font, size, colour and drop shadow;
  - images, such as a logo, with cropping;
  - rectangles, ellipses, triangles and lines;
  - groups.
- **Animations.** Fade, move, scale, rotate, and keyframes with easing on any property.
- **Paged text.** A long text is typeset into pages that fit a box, and each page is shown for a time that depends on its length. Japanese line-breaking rules (kinsoku) are built in.
- **The assistant.** Describe an edit and it writes a small script that makes it.
  - It checks the rendered result and fixes mismatches.
  - When it had to guess values, it leaves a **tuning panel** with sliders for them.
  - It notices what you do in the editor, so "do the same for the others" works.
- **Tool panels and scripts.** Reusable panels (sliders, buttons, colour pickers) and one-shot macros, written in a small Clojure-based scripting language.
  - They run in a sandbox.
  - Big changes, such as many new overlays or any deletion, ask for your approval first.
- **Single-Frame Mode** (experimental, still under discussion). Hold one frame of the clip as the picture for the whole video while the original audio plays, for example to annotate one clean frame of a narrated recording. The assistant can find the frame from your description and lets you pick among candidates.
- **Export.** MP4 (H.264) with the overlays burnt in and the original audio kept. The export is exactly what the preview shows.
- **Projects.** Saved as one plain-text `.edn` file that you can open again later, or read and diff.

## Quick start

You need [Node.js](https://nodejs.org/) 20+, Java 17+ (for the ClojureScript build) and Google Chrome or another Chromium-based browser.

```sh
git clone https://github.com/moterech/overlay-web.git
cd overlay-web
npm install
npm run build
ANTHROPIC_API_KEY=sk-ant-… npm start     # then open http://127.0.0.1:8787/
```

To make your first video:
1. Click **Open Video…**.
2. Type what you want into the **Assistant** pane.
3. Adjust the result in the panel that appears.
4. Click **Export MP4**.

The [user guide](docs/GUIDE.md) covers the rest.

**About the API key.** The assistant uses the Claude API, so it needs an Anthropic API key from the [Claude Console](https://console.anthropic.com/). Anthropic bills the API usage to your account; the editor itself is free. The key stays in the local server process and is never sent to the browser.

Without a key, everything except the assistant still works. You then add overlays with the example scripts (**Scripts → Add example…**) or your own.

## Development

```sh
npx shadow-cljs watch app           # live builds into public/js
node out/server.js --dev            # after one `npm run build`; --dev relaxes the CSP for live reload
npm test                            # unit tests under Node
npm run e2e                         # headless Chrome: server checks, in-page selftest, playback, export
npm run screenshot                  # regenerate docs/screenshot.png
```

The end-to-end tests also need ffmpeg. If Chrome isn't in the usual macOS location, set `CHROME=/path/to/chrome`. [CONTRIBUTING.md](CONTRIBUTING.md) has the ground rules, and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) explains how the pieces fit.

Built with:
- ClojureScript (shadow-cljs) and Reagent;
- [SCI](https://github.com/babashka/sci), which runs scripts in a Web Worker;
- [mediabunny](https://mediabunny.dev/) over WebCodecs for video;
- a small Node server that serves the app and relays assistant requests.

## License

Copyright (c) 2026 moterech.

Free and open source under the [Eclipse Public License 2.0](LICENSE) (SPDX: `EPL-2.0`). No Secondary Licenses are designated. The release build bundles third-party software under its own licenses (EPL-1.0, MIT, Apache-2.0, MPL-2.0); see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and [NOTICE.md](NOTICE.md).

"Claude" is a trademark of Anthropic. This project is not affiliated with or endorsed by Anthropic.
