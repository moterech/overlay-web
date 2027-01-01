# PRD: Effect presets

**Status: planned** (see "Next" in the [roadmap](../../ROADMAP.md)).

## The idea

Ready-made effects for annotations and titles, built on the existing animations, so nobody has to write keyframes for common motion.

**Presets work the same in every mode.** The same effect looks and behaves the same in Video Mode and in [Single-Frame Mode](single-frame-mode.md). There are no mode-dependent animations to learn.

**No preset is tied to a moment in the clip.** This fits the editor's time model: everything spans the whole clip.

## Kinds

- **Entrances** (appear, fade in, fly in, wipe) run **when playback begins**, like a slide's build: a short entrance at the start of the clip, after which the overlay stays.
  - The length is set in seconds, such as 0.5 s, and converted to progress for the clip's length.
- **Continuing effects** (blink, pulse, a gentle bob) run from the start **until the end of the clip**, with a period in seconds.
  - They need a new repeating animation with a period in seconds. Today's progress keyframes can't express that without one key for every blink.

## Decided

- Entrances run when playback begins, and continuing effects run until the end.
- There are no effects in the middle of the clip, and none triggered at a time.
- The presets are the same in every mode.
- The preview follows the position, not the Play button. When it is scrubbed or played from the middle, it shows overlays as they are at that point, already entered. Pressing Play doesn't replay the entrance, because the exported video always starts at the beginning.

## Open questions

- Should several entrances happen all at once, or one after another like a presentation build? If one after another, in layer order or in the order the overlays were added?
- What should the default lengths and periods be?
- Which presets go in the first set, and how they appear in the properties panel and the assistant's vocabulary.
