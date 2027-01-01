# Roadmap

overlay-web aims to be a **free, casual video editor that runs online**. You open a page, drop in a one-take video, say what you want, nudge a few sliders and download the result. This page is the current plan, not a promise. Larger features have their own product requirements documents in [docs/prd](docs/prd/). Priorities can change, and [issues](https://github.com/moterech/overlay-web/issues) and discussion are welcome.

## Where it is now (0.1)

- The full editing loop works in Chrome on macOS: open, edit by hand / with panels / with the assistant, export MP4.
- You run it yourself (`npm start`), and the assistant uses your own Anthropic API key.
- Some overlays can only be created through the assistant or a script; there's no "Add text" button yet.

## Next: everyday editing without scripts

These make the editor usable by anyone, with or without the assistant.

- [ ] **Add buttons** for text, image, shape and line, with sensible defaults, placed in the centre of the frame.
- [ ] **A properties panel** for the selection: text, font, colours, size, opacity and animation presets. No script needed.
- [ ] **On-canvas handles** to resize, rotate and crop, plus snapping to edges, centres and safe areas.
- [ ] **Presets:** lower-third, title card, watermark/logo corner, caption bar, paged narration.
- [ ] **Effect presets:** entrances when playback begins, and continuing effects such as a blink until the end of the clip. They work the same in every mode. [PRD](docs/prd/effect-presets.md)
- [ ] **More text styling:** outline and a background box. **Arrowheads** on lines.
- [ ] **Drag and drop** a video or image onto the window. Paste or drop your own reference images into the chat.
- [ ] **Bring back a closed tool panel** from a menu, instead of deactivating and reactivating it.
- [ ] **A settings dialog** for approval thresholds and assistant options (model effort, suggestions).
- [ ] **Export options:** resolution, quality, and a WebM fallback where H.264 encoding isn't available.

## Toward a hosted version

The app is already almost entirely client-side: video decoding, preview, rendering and export all run in the browser. The open questions are about the assistant and the server.

- [ ] **Static hosting of the editor**, with the same strict content security policies. Without the assistant, it needs no backend at all.
- [ ] **How the assistant is paid for and reached.** This decision is still open. Options:
  - bring your own API key, with clear handling so it never leaves the user's control;
  - a hosted relay with accounts, quotas and abuse protection;
  - both, with the editor usable without either.
- [ ] **Replace the localhost protections.** Today the server relies on a per-launch token, `Origin` and `Host` checks, and binding to 127.0.0.1. A hosted relay needs real sessions, rate limits, request-size and cost limits, and logging that doesn't keep user content.
- [ ] **Projects in the browser:** save to browser storage or to a file the user picks (File System Access API where available), alongside `.edn` downloads. Keep projects portable.
- [ ] **Browser coverage:** test and fill gaps in Edge, Firefox and Safari (WebCodecs encoding, `requestVideoFrameCallback`), Windows and Linux. Say clearly what each browser can do.
- [ ] **Performance on ordinary laptops:** long and 4K videos, export speed, memory use.
- [ ] **Privacy policy and terms** for the hosted site. They must explain what is sent to Anthropic when the assistant is used (messages, a project description, recent editor actions, preview frames) and state that nothing else leaves the browser.
- [ ] **Installable app (PWA)** that works offline, apart from the assistant.

## Under discussion

- **Single-Frame Mode:** hold one frame of the clip as the picture for the whole clip, while the audio and length stay unchanged.
  - A prototype exists for trying it out.
  - Open points include whether a panel is the best way to change the candidate frame.
  - [PRD](docs/prd/single-frame-mode.md) · [user guide](docs/GUIDE.md#7-single-frame-mode-hold-one-frame-keep-the-sound)
- **Reframe the video:** one fixed crop that covers the subject's range of motion, to remove unwanted areas. Zoom and pan are for removing, not an effect. Parked until Single-Frame Mode is settled. [PRD](docs/prd/reframe.md)

## Later

- [ ] **Projects from a still image** instead of a video: a screenshot, a slide or a photo as the base picture. Open questions:
  - What is the output: an image, or a video? A video needs a length and a sound source, such as a narration recording or silence.
  - How does it relate to Single-Frame Mode, which always takes its frame and its sound from a clip?

- [ ] **Find frames by the recording's own speech** (for Single-Frame Mode). Transcribe the clip's audio so the assistant can find "where I say 'now click Save'" the way it uses narration pages. This is left out of Single-Frame Mode's initial scope. There are two options:
  - in the browser: private, but slower;
  - through an API: faster, but the audio leaves your machine, and the privacy notes must say so.
- [ ] Localised UI, Japanese first (the typesetting already handles Japanese text).
- [ ] Accessibility: keyboard-only editing, screen-reader labels, and a high-contrast theme.
- [ ] A local or alternative model for the assistant. The assistant would also get a static check of scripts before they run.
- [ ] Sharing presets and tool panels as small files.

## Not planned

These go against the idea of the tool. Use a full video editor for them.

- A timeline, cuts, trimming, or joining several clips.
- Making overlays appear or disappear at specific times, or frame-by-frame keyframing.
- "Pause / freeze frame for n seconds": held frames inserted into a clip, which makes the output discontinuous. [Single-Frame Mode](docs/prd/single-frame-mode.md) is a different thing: the clip keeps its length and its audio, and only its picture is held.
- Colour grading, filters, transitions between clips, and audio editing.
- Zoom and pan as effects (push-ins, "Ken Burns" moves). [Reframing](docs/prd/reframe.md) to remove unwanted areas is a different thing.
- Tracking a moving subject with a moving crop. A fixed crop that covers the subject's range of motion handles nearly every case with no tracking at all.

If your video has several takes, split it into single-take clips and make one project per clip.
