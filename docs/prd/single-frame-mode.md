# PRD: Single-Frame Mode

**Status: under discussion.**

A prototype of this design exists so it can be tried ([user guide](../GUIDE.md#7-single-frame-mode-hold-one-frame-keep-the-sound)). It does not settle anything: it follows this document and changes with it.
- The prototype covers:
  - the mode switch, by hand and by the assistant, with approval in either direction;
  - the held frame in the preview, the assistant's images and the export, with the clip's audio kept;
  - the DSL ops;
  - the `view_frames` contact sheet;
  - `propose_frames` and the generated frame picker;
  - the certainty rule.
- The prototype doesn't cover:
  - thumbnails in the frame picker (it lists frames, times and reasons);
  - effect presets (a separate, mode-independent feature: [Effect presets](effect-presets.md));
  - a read op for paged-text timing in frames (the assistant converts page progress itself).

The design below is the reference.

## The idea

A project can switch its picture to **one frame of its own video, held still**. Everything else stays a video:
- the clip's **audio track plays unchanged**, from the first frame to the last;
- overlays and paged text run as usual;
- the export is still an MP4 of the same length.

Only the moving picture is replaced by the held frame.

**The typical use.** A narrated recording, such as a screen walkthrough, a talk or a demo, where the spoken explanation matters more than the moving picture:
1. Pick the one frame that best shows what the narration is about.
2. Switch to Single-Frame Mode.
3. Add annotations on it: arrows, circles, highlight boxes, labels.
4. Optionally add the paged narration text as captions.

The narration plays over a clean, annotated still. There is no cursor jitter, scrolling or half-open dialog distracting from it.

## Not "Pause for n seconds"

Classic editors have a "pause" or "freeze frame for n seconds" command. It inserts held frames into a clip: the picture stops for a while, then resumes, and the sound has to be cut or stretched around the gap. The output contains a discontinuous sequence (moving, frozen, moving again). That is timeline editing, and it stays out of scope (see [Not planned](../../ROADMAP.md#not-planned)).

Single-Frame Mode is a different concept:
- **Nothing is inserted.** The clip keeps its length and its audio. Only its picture comes from one frame for the whole duration. Neither the picture nor the sound has a discontinuity.
- **The time model is unchanged.**
  - Every overlay spans the whole output.
  - Every animation runs from the first frame to the last.
  - Paged text is timed over the whole clip, so it stays in step with the narration it transcribes.
- **It is a mode of the same project.** Switching back to Video Mode restores the moving picture. The overlays, scripts and history are shared.

## Proposed behaviour

- **Switching.**
  - Usually the assistant picks the frame from your request or the existing narration; see [Choosing the frame](#choosing-the-frame-the-assistants-job).
  - By hand, **Switch to Single-Frame Mode** holds the frame under the playhead. **Switch to Video Mode** returns to the moving clip.
  - Switching changes the current project; it doesn't create a new one. It is undoable like any other edit.
  - The project keeps the held frame number, so switching back and forth doesn't lose the choice.
- **Approval.** A switch started by the assistant or a script asks for your approval, in either direction. It uses the same dialog as a bulk edit. A switch you make yourself with the toolbar never asks, like your other editor actions.
- **Duration and audio.** Both are the clip's own, with nothing to set. Recording, importing or generating a separate voice-over is not part of this feature.
- **Preview.** Play, the frame slider and the clip's audio work as in Video Mode, but the picture underneath the overlays is the held frame.
- **Export.** It stays **Export MP4**. The current export already renders every output frame through the canvas and copies the audio. In this mode it draws the held frame where it would draw the current video frame.
- **Annotations.** Most annotations are **static**. When they are animated, they use the same **effect presets** as Video Mode ([Effect presets](effect-presets.md)): entrances when playback begins, or continuing effects such as a blink until the end of the clip. Animations never depend on the mode.
  - Arrowheads, on-canvas handles and annotation presets (see "Next" in the [roadmap](../../ROADMAP.md)) become more important in this mode.
- **Scripts and the assistant.**
  - A read op returns the mode and the held frame. For example, `(project/mode)` returns `:video` or `:frame`.
  - The assistant's context says which mode is on, so it knows what the picture is. Animations and effects are the same in both modes.
  - `view_preview` renders the held frame with the overlays at any position in the clip.
- **Project file.** New keys for the mode and the held frame.

## Choosing the frame: the assistant's job

Finding the right frame by scrubbing is exactly the kind of fiddly work this editor avoids. The assistant should interpret what you asked for and select the frame, or propose candidates, itself.

**What it reads:**
- **Your instruction,** such as "hold on the settings dialog" or "use the frame where the error message is shown".
- **Existing captions and narration in the project.**
  - Paged narration already has timing: each page is shown over a known part of the video. "The part about the Export button" therefore narrows the search to a frame range.
  - Plain captions give no timing, but their wording tells it what to look for on screen.
- **Not in the initial scope: the clip's own speech.** A transcript of the recording's audio would work like the narration does. It is listed under [Later](../../ROADMAP.md#later).

**How it finds the frame:**
1. **Narrow the search.** It uses the text first, such as a narration page's frame range, or the part of the video the instruction points to.
2. **Look.** It scans the range with a **contact sheet**: one image of small, numbered thumbnails, which costs far less than one image per frame. Then it checks the best few frames at full size with `view_preview`.
3. **Prefer frames that hold up as a still.** That means:
   - the thing to explain is fully visible;
   - the frame isn't mid-transition, mid-scroll or blurred by motion;
   - the cursor or a pop-up isn't covering it.

**What it leaves you.** This follows the same rule as every other edit: always leave a knob.
- **When it is certain,** it asks to switch and names the frame, with no picker. The approval dialog still applies; being certain only skips the picker. Certain means **you pointed at the frame yourself**:
  - seconds, such as "hold at 12 s" or "at 1:23". These are converted to the nearest frame at the project frame rate;
  - a frame number, such as "frame 2010";
  - "this frame" or "here", meaning the current playhead;
  - a preview capture attached to the message, which carries its frame number;
  - a frame chosen earlier in the conversation and referred to again ("go back to the one before").
- **Never certain: anything found by content.** "When the dialog opens" gets a picker, even when only one frame seems to match. The assistant selects its best candidate, but you may prefer another, so you always get a way to change it.
- **In that case,** it asks to switch to its best candidate. Once you approve, it leaves a **frame picker** panel. Changing the held frame in the picker is not a mode switch, so it doesn't ask again. The panel has:
  - a thumbnail for each candidate, with a one-line reason ("dialog fully open, cursor away");
  - a button to use each one;
  - ±1 and ±10 frame nudges.

**What this needs:**
- page timing in frames, from `(overlay/pages :id)` or a new read op;
- an assistant tool that returns a contact sheet for a frame range, such as `view_frames {from, to, count}`;
- a DSL call that holds a frame, such as `(project/hold-frame n)`, replayed and undoable like any other call;
- a new approval trigger: a transaction that changes the mode, in either direction, always asks, whatever the thresholds are;
- the frame-picker panel, as a generic GUI tool the host can generate. This is the same approach as today's tuning panels.

**Privacy.** Scanning sends more frames of your video to Anthropic than a normal edit does. Contact sheets keep that small. The chat pane should say when the assistant is scanning.

## Open questions

- **Is a GUI panel the best way to change the candidate?** A frame found by content is never certain (decided), so you always need a way to change it. The prototype uses a picker panel. Alternatives to compare:
  - **in the chat:** thumbnails of the candidates in the assistant's reply, and answers like "the second one" or "a bit later";
  - **on the transport:** candidate markers on the frame slider; clicking one holds it;
  - **in the preview:** arrow keys cycle through the candidates while the preview shows each one.

  The picker could also stay as the fallback.
- **Effects (decided):** entrances run when playback begins, and continuing effects such as a blink run until the end. They are the same in every mode. The remaining details are in [Effect presets](effect-presets.md).

**Decided against:** an imported picture as the held frame. The held frame always comes from the clip. An imported picture belongs on top of the clip as an image overlay. A project built on a still image, rather than a video, is a separate idea; see [Later](../../ROADMAP.md#later).
