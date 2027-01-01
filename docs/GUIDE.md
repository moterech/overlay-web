# User guide

This guide is for people making videos. You don't need to know anything about programming. To install and start the editor, see the [Quick start](../README.md#quick-start) in the README. Then open <http://127.0.0.1:8787/> in Chrome.

## The idea in one paragraph

You start from **one video shot in one take** and put **overlays** on top of it: text, images, shapes and lines. Each overlay is visible for the whole video. Animations, such as a fade-in or a slide, also stretch over the whole video. Their shape decides when things happen: "fade in during the first 5 %" or "slide in, then stay". There is no timeline to manage. If your video has cuts, edit each take as its own project.

## The window

| Area | What it does |
|---|---|
| **Toolbar** (top) | New, Open/Save Project, Open Video, Import Image, Undo/Redo, Scripts, the frame rate, Switch to Single-Frame Mode / Video Mode, Export MP4. |
| **Preview** (centre) | The current frame with all overlays. Click to select, drag to move. |
| **Transport** (below the preview) | Play/pause, the frame slider, the position as frame and percent, and **Capture…**. |
| **Layers** (left) | Every overlay, topmost first. Click to select. **Delete** removes the selection. |
| **Assistant** (right) | Chat with Claude, who edits for you. |
| **Tool panels** (floating) | Small windows with sliders and buttons, left by the assistant or by scripts. |
| **Log** (bottom bar) | Click it to see what happened, including errors. |

## 1. Open a video

Click **Open Video…** and choose a file. MP4 with H.264 is the safest choice; anything your browser can play usually works. The project takes on the video's size and frame rate, and the log shows what was detected.

The video stays on your computer. Nothing is uploaded, except for the preview images sent to the assistant when you use it (see [Privacy](#privacy)).

## 2. Add overlays

### By asking the assistant

Type into the Assistant pane and press Enter. For example:
- "Add a title 'Spring Workshop' at the top, white with a soft shadow, fading in at the start."
- "Put a lower-third with my name, Sam Lee, in the bottom left, sliding in from the left."
- "Add this narration as paged subtitles at the bottom: …"
- "Make the logo smaller and move it to the top-right corner."

The assistant makes the change, then looks at the result to check it. It tells you what it did. It usually also leaves a **tuning panel** (next section).

It also sees what you do in the editor, so you can say "this one", "the one I just moved" or "do the same for the others".

- **Stop** cancels a request that is taking too long.
- **Clear** starts a fresh conversation.

### By hand, with the example scripts

Without the assistant, open **Scripts**, choose an example from **Add example…** and press **Run**:
- `setup_demo` is a title, a lower-third and a logo;
- `captions` adds a few captions;
- `narration` is a paged text.

Then change the values in a tool panel or in the script.

A plain "Add text / Add shape" button is not there yet; it's on the [roadmap](../ROADMAP.md).

### Images

**Import Image…** adds a picture, such as a logo, to the project. Then ask the assistant to place it, for example "put the logo in the top-right corner at 50 % opacity". You can also use it from a script. Imported images are saved inside the project file.

## 3. Fine-tune with tool panels

After an edit, the assistant normally leaves a panel named like `tune_lower_third`. It has sliders and fields for the values it had to guess: position, size, font size, colours, opacity. It may also have buttons for alternatives it considered.

- Drag a slider and watch the preview. One drag is one undo step.
- **▾** collapses a panel. **×** hides the window, but the tool stays active. To bring it back, open **Scripts**, select the tool, click **Deactivate** and then **Activate**.
- Ask for a new panel any time: "give me sliders for the title's size and colour".
- Skip the panel by being exact ("at x 120, y 900, size 48"). You can also untick **Tuning panels** in the Assistant pane.

## 4. Move, select, delete, undo

- **Click** an overlay in the preview or in Layers to select it. **Drag** it in the preview to move it.
- **Delete** or **Backspace** removes the selection.
- **⌘Z / Ctrl+Z** undoes, and **⇧⌘Z / Ctrl+Shift+Z** redoes. Every change can be undone, including the assistant's edits and panel changes.

## 5. Approvals

Changes made by the assistant or by scripts ask for your OK when they're big:
- more than 3 new overlays;
- any deletion;
- more than 20 property changes at once;
- switching between Video Mode and Single-Frame Mode, in either direction (see below).

A dialog explains what would change; **Approve** or **Reject** it. A rejected change leaves nothing behind. Your own edits in the editor never ask.

## 6. Long text (paged text)

For a narration or explanation, ask for **paged text** or turn on `paging` for a text overlay. The editor then does the rest:
- it breaks the text into lines that fit the box, following Japanese rules too;
- it groups the lines into pages (2 lines per page by default);
- it shows the pages one after another over the whole video, each for a time proportional to its length.

A blank line in the text forces a new page. If a page would go by faster than people can read, the assistant sees a warning. It then adjusts the box, the font size or the text.

## 7. Single-Frame Mode: hold one frame, keep the sound

> **Experimental.** Single-Frame Mode is still under discussion, and how it works may change. See its [design document](prd/single-frame-mode.md).

Sometimes the moving picture gets in the way. In a narrated screen recording, a talk or a demo, the voice is doing the explaining, and one clean, annotated frame says it better than a jittery, scrolling picture. **Single-Frame Mode** holds one frame of your clip as the picture for the whole video:
- The clip's **audio plays unchanged**, and the video keeps its length.
- Your overlays, animations and paged text work exactly as before.
- **Export MP4** writes the held frame with the overlays and the original sound.

This is not a "pause" or "freeze for n seconds": nothing is inserted into the clip and nothing is cut. Only the picture under the overlays changes.

**By hand.** Move the playhead to the frame you want and click **Switch to Single-Frame Mode**. The transport shows "holding frame N". **Switch to Video Mode** brings the moving picture back; the held frame is remembered, and both switches can be undone.

**With the assistant.** Say which frame you want, in your own words:
- **"Hold at 12 s"**, **"frame 300"**, **"hold this frame"** (the playhead), a capture you attached, or a frame you chose earlier: you pointed at it yourself, so the assistant uses exactly that frame.
- **"Hold on the settings dialog"**, **"the moment the chart appears"**: the assistant finds candidates by looking through the video. It also uses the timing of your paged narration and the wording of captions. Because it might misjudge what it sees, it switches to its best candidate and opens a **Pick the held frame** panel: a button for every candidate with a short reason, nudges of ±1 and ±10 frames, and a way back to Video Mode.

When the assistant or a script switches modes, in either direction, you always get an approval dialog first. Changing the held frame within Single-Frame Mode, for example in the picker, doesn't ask.

Animations work exactly as in Video Mode. Annotations are usually static (arrows, boxes, circles, labels). If one should move, ask for a short entrance at the start, such as a fade or a short slide in, or an effect that continues to the end, such as a blink.

## 8. Show the assistant what you mean

- **Capture…** lets you drag a region of the preview, or click for the whole frame. You can send it with a question ("why is this text cut off?") or attach it to your next message.
- **Attach Preview** attaches the current frame.
- **Suggestions**, when ticked, lets the assistant offer a short tip after something notable happens, such as a script error or the same edit repeated. It stays quiet otherwise.

## 9. Play and check

- **Space** or **▶** plays and pauses.
- The slider moves through the video frame by frame.
- The frame-rate button in the toolbar changes the project's frame rate. This is rarely needed; you can undo it.

## 10. Export

Click **Export MP4**. The editor renders every frame with the overlays and keeps the original audio. It then downloads the file. **Cancel** stops the export. Exporting needs a Chromium-based browser (Chrome, Edge) and takes roughly as long as the video, or longer for high resolutions.

## 11. Save and reopen

- **Save Project** downloads a `.edn` file (plain text in the [EDN](https://github.com/edn-format/edn) data format). It contains every overlay, animation, script, undo history and imported image.
- **Open Project…** loads one back. Browsers can't remember where your video file was, so **open the video again** afterwards. The project remembers its name.
- **New** starts over. It asks first if there are unsaved changes.

## Keyboard shortcuts

| Key | Action |
|---|---|
| Space | Play / pause |
| ⌘Z / Ctrl+Z | Undo |
| ⇧⌘Z / Ctrl+Shift+Z | Redo |
| Delete, Backspace | Delete the selection |
| Esc | Cancel a capture |
| Enter / Shift+Enter (in chat) | Send / new line |

## Privacy

- **Stays on your machine:** your video, the rendering and the export. The editor has no analytics or tracking.
- **Sent to Anthropic, when you use the assistant:** your message, a description of the project, a short log of your recent actions in the editor, and preview images (frames of your video with the overlays). When it looks for a frame for Single-Frame Mode, it also sends contact sheets: single images of small thumbnails from your video. Nothing is sent without an API key. With **Suggestions** on, a short automatic request is sent after notable events.
- **Storage:** chat history is kept only in the open tab and isn't saved in the project.

## Troubleshooting

| Problem | Try |
|---|---|
| "The server has no ANTHROPIC_API_KEY" | Stop the server, start it again with `ANTHROPIC_API_KEY=… npm start`, and reload the page. |
| The video doesn't open | Convert it to MP4 (H.264 + AAC), for example with HandBrake or `ffmpeg -i in.mov -c:v libx264 -c:a aac out.mp4`. |
| Export fails or is missing | Use Chrome or Edge; Safari and Firefox lack parts of WebCodecs that the export needs. |
| Playback stutters | Very large videos (4K, high frame rates) may preview slowly. The export isn't affected. |
| A panel disappeared | It is hidden but still active. In **Scripts**, select it and click **Deactivate**, then **Activate**. Or ask the assistant for the panel again. |
| Something went wrong | Open the log bar at the bottom. Undo usually gets you back. |

## Going further

Everything the assistant does is a short script you can read, change and rerun in **Scripts**. Every version is kept. The [scripting reference](DSL.md) documents the language and every property.
