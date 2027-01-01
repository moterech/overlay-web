# PRD: Reframe the video (crop to remove unwanted areas)

**Status: under discussion.** Parked for now; Single-Frame Mode comes first.


**The idea.** Reframing removes **what shouldn't be in the picture**. It chooses one rectangle of the source to keep and scales it to fill the output. It works in **both modes**: on the moving clip in Video Mode, and on the held frame in Single-Frame Mode.

**Not a special effect.** Slow push-ins, "Ken Burns" moves and dramatic zooms are effects. Like the other effects in [Not planned](../../ROADMAP.md#not-planned), they are out of scope. A reframe is a framing decision: keep the subject, drop the rest.

## One fixed crop that covers the subject's range of motion

Most footage has a subject that moves within a wider shot than needed. In the example clip `V2_legibility_city.mp4` (a synthetic scene from NVIDIA's openly licensed PhysicalAI-WorldModel driving dataset, not included in this repo), a front-facing car camera turns through a junction while a small pedestrian crosses and walks ahead. Much of the picture is sky, building facades, empty road and the car's bonnet at the bottom.

The reframe is **one rectangle for the whole clip**. It covers everywhere the subject goes, plus a margin, and cuts everything outside. It doesn't follow the subject. This handles the large majority of cases, and it fits the time model as is: like every other property, it spans the whole clip, with nothing placed at timestamps and nothing to track or keyframe. Screen recordings are the same case, where the subject is a window or an area of the screen.

## Proposed behaviour

- **The assistant proposes it.** Ask "frame the pedestrian", "cut the bonnet and the sky" or "remove the desktop around the window". The assistant then:
  - finds the subject in a contact sheet of frames spread across the clip;
  - takes the area that covers all its positions, with a margin;
  - fits the output's aspect ratio;
  - avoids anything you marked as unwanted.

  It says what the crop gains. It also says when it can't gain much, for example "the pedestrian crosses almost the whole width, so this only removes the bonnet and some sky".
- **Several subjects** are covered the same way: the crop spans all of them.
- **The knob.** Following the tuning-panel rule, the assistant leaves the rectangle as on-canvas handles plus a panel with margin and position. Its aspect ratio is locked to the output, so the picture is never distorted. You can also draw it yourself without the assistant.
- **Quality.** Cropping enlarges the source's pixels. The panel shows the effective resolution and warns past a limit. It also suggests using a higher-resolution source when one exists; V2, for example, was scaled down from a 4K original.
- **Overlays.** Titles and captions stay where they are on screen. If you change the crop after placing annotations that point at things in the picture, the editor offers to move those annotations so they stay on their targets.
- **Project file and scripts.** A `:reframe` rectangle in source pixels, readable and writable through the DSL, with undo and approval like other properties.

## Open questions

- **When the range of motion is the whole frame,** a fixed crop can't help. Is saying so enough? Or should the assistant suggest splitting the clip?
- **Vertical and square outputs.** Is cropping a 9:16 or 1:1 frame from a 16:9 shot part of this feature, or a separate "export for social" feature?
- **Covering versus cropping.** Sometimes the unwanted thing sits in the middle of the picture, such as a licence plate or a face in the background, and cropping can't remove it. Boxes exist today. Is a blur or pixelate overlay in scope as a removal tool, not an effect?
