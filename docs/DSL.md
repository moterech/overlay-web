# The overlay DSL

This is the reference for the small scripting language behind the assistant, the tool panels and the macros. You don't need it for everyday editing; the [user guide](GUIDE.md) covers that.

Scripts are Clojure, interpreted by [SCI](https://github.com/babashka/sci) in a sandboxed Web Worker. There are two kinds:

- **Macros** run once, as one undoable transaction. If a macro fails, everything it changed is rolled back.
- **GUI tools** stay loaded while they are active. Their top-level code builds windows and is **read-only**. Changes happen in callbacks: button commands, event handlers and timers. Each callback is one undo step.

You manage scripts in the **Scripts** window, or let the assistant write them. Every saved version is kept, with its origin (`human` or `ai`).

```clojure
;; kind: macro
(overlay/create :title {:type :text :text "Hello" :position [960 420] :anchor :center
                        :fontsize 96 :color "white" :shadow.color "#00000080"})
(animation/create :title :intro {:type :keyframe :property :opacity
                                 :keys [[0 0] [0.05 1] [1 1]] :easing :ease-out})
```

## Conventions

- **Ids:** overlay ids, animation names, editor and panel names are keywords that match `[A-Za-z_][A-Za-z0-9_-]*` (for example `:title` or `:lower-third`). Overlay ids are global.
- **Values:** types and enum values are keywords (`:text`, `:center`, `:ease-out`). Colours are strings: `"#rrggbb"`, `"#rrggbbaa"` or a CSS colour name. `""` means none.
- **Coordinates:** project pixels, with the origin at the top left and y pointing down.
- **Rotation:** degrees, clockwise, about the anchor point. A `:triangle` points up at 0.
- **No timeline.** Every overlay exists for the whole video. Every animation runs from the first frame to the last, so there is no `:start` or `:duration`. Timing within the video is shaped with keyframes at progress 0..1. This is deliberate: the tool is for single-shot videos. Split a video with cuts into separate projects.
- **No JS interop.** `js/…`, `.method` calls and reflection helpers are not available. Use the functions below and `clojure.core`.
- **Errors:** errors carry `ex-data` with a `:code` vector, such as `[:overlay :exists :title]`. The host reports the message and line.

## Properties

Every type has:

| Property | Kind | Default |
|---|---|---|
| `:position.x`, `:position.y` | number | 0 |
| `:size.w`, `:size.h` | number ≥ 0 | 200, 100 |
| `:anchor` | `:nw :n :ne :w :center :e :sw :s :se` | `:nw` |
| `:opacity` | 0..1 | 1 |
| `:visible` | boolean | true |
| `:rotation` | degrees | 0 |
| `:scale` | 0.01..100 | 1 |

Each type adds its own:

| Type | Properties |
|---|---|
| `:text` | `:text`, `:fontsize` (integer), `:font` (`"Helvetica" "Times" "Courier" "Menlo" "Avenir" "Georgia"`), `:color`, `:shadow.color`, `:shadow.offset.x/y`, `:paging`, `:maxlines`, `:kinsoku` (`:strong :weak :none`), `:mindur`, `:maxcps` |
| `:image` | `:resource` (an image resource id), `:crop.left/top/right/bottom` (0..0.99) |
| `:rect` | `:fill`, `:outline`, `:width` |
| `:shape` | `:kind` (`:ellipse :triangle`), `:fill`, `:outline`, `:width` |
| `:line` | `:color`, `:width` (drawn from the position to position + size) |
| `:group` | none: children (`:parent :group-id`) inherit position, scale, opacity and visibility |

Composite properties take vectors:
- `:position [x y]`
- `:size [w h]`
- `:shadow.offset [x y]`
- `:crop [left top right bottom]`

Japanese text is drawn with Hiragino (or Noto CJK) as a fallback for each font.

### Paged text

A text overlay with `:paging true` is typeset into pages that are shown in turn over the whole video:
- The line length is `size.w / fontsize` em; full-width characters count 1 and half-width 0.5.
- A page holds at most `:maxlines` lines.
- Japanese kinsoku rules apply.
- A newline breaks a line, and a blank line starts a new page.

Pages get time in proportion to their characters, with at least `:mindur` seconds each. `(overlay/pages :id)` lists the pages, with each page's progress range and reading speed. The host warns when a page exceeds `:maxcps` characters per second, or when the box is too short for `:maxlines` lines.

## Commands

### Overlays

| Call | Notes |
|---|---|
| `(overlay/create id {:type t ...})` | Initial values are part of the creation, not writes. `:parent` puts it in a group. |
| `(overlay/configure id {...})` | Validates everything before changing anything. `:type` can't change. |
| `(overlay/get id prop)` | Also `:type` and `:parent`; a composite gives a vector. |
| `(overlay/delete id ...)` | Deletes descendants too. Any deletion needs approval by default. |
| `(overlay/exists? id)`, `(overlay/list)`, `(overlay/list {:type :text :parent :g})`, `(overlay/children id)` | |
| `(overlay/select id ...)`, `(overlay/selection)` | Selection is not undoable. |
| `(overlay/show id)`, `(overlay/hide id)`, `(overlay/raise id)`, `(overlay/lower id)` | |
| `(overlay/pages id)` | `[{:index :start :end :lines :chars :seconds :cps :warnings} ...]` |
| `(property/get id prop)`, `(property/set id prop v)`, `(property/info id prop)`, `(property/list id)` | |

### Animations

At most one animation per property path per overlay. `:position` and `:position.x` overlap.

| `:type` | Meaning | Options |
|---|---|---|
| `:fade`, `:opacity` | multiplies opacity | `:from` `:to` (default 0 → 1 for fade) |
| `:move` | adds an offset to the position | `:from [dx dy]` `:to [dx dy]` |
| `:scale` | multiplies scale | `:from` `:to` |
| `:rotate` | adds degrees | `:from` `:to` |
| `:keyframe` | sets any numeric property | `:property`, `:keys [[progress value] ...]` from 0 to 1 |

All types take `:easing`: `:linear`, `:ease-in`, `:ease-out` or `:ease-in-out`.

`(animation/create id name opts)`, `(animation/configure id name opts)`, `(animation/delete id name)`, `(animation/list id)`, `(animation/info id name)`

### Layout

- `(layout/align id {:to :frame :anchor :s :margin [top right bottom left]})`: `:to` can also be another overlay's id.
- `(layout/move id dx dy)`
- `(layout/size id w h)`

### Preview and resources

- `(preview/info)` gives `{:width :height :fps :frames :playhead :seconds :video}`.
- `(preview/playhead)`, `(preview/seek frame)`, `(preview/play)`, `(preview/pause)`.
- `(preview/render)` exports an MP4. It always asks the user first.
- `(resource/list)`, `(resource/list {:type :image})`, `(resource/info id)`. Images you import become resources named `:img_<file name>`.

### Modes

A project is in **Video Mode** (the clip's moving picture) or **Single-Frame Mode** (one frame of the clip held as the picture for the whole clip). The clip's audio and length are the same in both modes, and overlays, animations and paged text behave identically.

- `(project/mode)` returns `:video` or `:frame`.
- `(project/held-frame)` returns the held frame, or `nil`. It is kept after switching back to Video Mode.
- `(project/hold-frame n)` switches to Single-Frame Mode holding frame `n`, or changes the held frame.
- `(project/video-mode)` switches back to Video Mode.

A transaction that switches modes, in either direction, **always asks the user's approval**, whatever the thresholds. Changing the held frame within Single-Frame Mode doesn't.

### Output

`println`, `print` and `prn` write to the app's log. A macro's return value is reported to the assistant.

## GUI tools

```clojure
;; kind: gui
(editor/create :tune {:title "Tune the title"})
(editor/panel :tune :p {:title "Title" :element :title})   ; :bind is relative to :title
(editor/control :tune :p :slider {:label "Opacity" :bind :opacity :min 0 :max 1})
(editor/control :tune :p :position {:label "Position"})
(editor/control :tune :p :button {:label "Bigger"
                                  :command (fn [] (overlay/configure :title {:fontsize 120}))})
(on :selection (fn [ids] (when (seq ids) (editor/rebind :tune :p (first ids)))))
(editor/show :tune)
```

| Function | Notes |
|---|---|
| `(editor/create name {:title t})` | One window. A script may create several. |
| `(editor/panel name panel {:title t :element id})` | With `:element`, `:bind` is a property keyword and follows `editor/rebind`. Without it, `:bind` is `[id prop]`. |
| `(editor/control name panel kind opts)` | `kind`: `:slider :number :text :check :combo :color :position :size :button :layerlist :label`. Options: `:label :bind :min :max :step :values :command`. |
| `(editor/properties name panel id)` | One control per property of `id`. |
| `(editor/rebind name panel id)`, `(editor/show name)`, `(editor/hide name)`, `(editor/destroy name)` | |
| `(on event f)` | Events: `:selection` (ids), `:playhead` (frame), `:framerate` (rate), `:preview-click` (id x y), `:preview-drag` (id dx dy phase), `:state` (changes), `:render` (status). |
| `(after ms f)` | A one-shot timer. |

**Bound controls** edit through the host directly. A slider drag coalesces into one undo step. A value the schema rejects is reported and the control reverts.

**Limits for each script:** 200 timers, 200 subscriptions, 50 editors in all, and scripts of at most 256 KB.

## Approval

The host counts each transaction's creations, deletions and property writes. A write to a group counts once for the group and once for each descendant. Above the thresholds, the change is held: the preview shows it, and nothing is committed until the user approves.

| | Default | Host cap |
|---|---|---|
| Creations | 3 | 10 |
| Deletions | 0 | 0 |
| Writes | 20 | 100 |

A script transaction that switches between Video Mode and Single-Frame Mode always needs approval, whatever the counters.

Edits made directly in the host UI never need approval.
