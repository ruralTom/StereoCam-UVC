# StereoCam UVC — look and interaction guide

Written 2026-12-31 while rebuilding the Advanced Settings dialog. This is the reference
for UI work on the fork: what the app looks like, which controls it uses, and the rules
that keep new screens consistent with the ones already there.

Guidance taken from `@skydashnet/material-design-3-ui-skill` (M3 semantics, component
choice, anti-patterns) and `@compoodment/design-clean-ui` (task-first layout, plain
labels, progressive disclosure), adapted to the app's own dark, monochrome style.

## 1. Design intent

This is a camera viewfinder, not a dashboard. The live preview owns the screen; every
other surface is an overlay that has to get out of the way. A control earns its place
only if it changes what the camera does, and rare controls live behind the settings
button rather than on the HUD.

Three rules that follow from that:

- **Preview first.** No permanent panels over the image. Dialogs dim and close; they do
  not permanently reorganise the viewfinder.
- **One place per decision.** Camera source/format lives in Advanced Settings. Stereo
  parallax lives on the 3D controls. Colour lives in the colour panel. If an option
  shows up twice, one of the copies is a bug.
- **Plain labels.** "Composition grid", not "Grid (thirds/golden)". The current value is
  shown as a summary line, never folded into the title.

## 2. Theme roles

The app is deliberately monochrome dark so the preview's colour is the only colour on
screen. These are the roles used by the Advanced Settings dialog and anything else in
`MonochromaticDialogTheme`:

| Role | Value | Used for |
|---|---|---|
| Surface | `#121212` | dialog background |
| On surface | `#FFFFFF` | row titles, dialog title, button text |
| On surface variant | `#B3FFFFFF` | value summaries, section headers |
| Outline / chevron | `#99FFFFFF` | trailing `›` affordance |
| Dim | `0.8` | background dim behind dialogs |
| Switch track (off) | `#4F4F4F` | toggle track, unchecked |
| Switch track (on) | `#8C8C8C` | toggle track, checked |
| Switch thumb (off) | `#B3B3B3` | toggle thumb, unchecked |
| Switch thumb (on) | `#FFFFFF` | toggle thumb, checked |

Type scale in the dialog: title 16sp (viewfinder overlay titles ~18sp), row title 16sp,
row summary 13sp, section header 12sp uppercase with 0.06 letter spacing, chevron 22sp.

Spacing: rows are at least 56dp tall, 24dp start / 20dp end padding, 8dp vertical
padding; the summary sits 2dp under its title.

## 3. Component map

### Advanced Settings list

A plain `ListView` adapter (`SettingsListAdapter`) inside an `AlertDialog`, not a
`PreferenceFragment` — the dialog plumbing already lives in `MainActivity` and the
screen does not need its own navigation destination.

Every row declares its behaviour, and the control follows from it:

| Row kind | Control | Meaning |
|---|---|---|
| `KIND_DIALOG` | trailing `›` | opens another dialog; current value on the summary line |
| `KIND_SWITCH` | `SwitchCompat` | changes the setting immediately and stays open |
| `KIND_ACTION` | none | runs once (e.g. Reset camera memory) |
| `KIND_HEADER` | none, not selectable | section label: CAPTURE, VIEW, STABILIZATION, TOOLS |

Rules:

- A row that opens another surface always carries `›`. A `›` with no surface behind it,
  or a surface with no `›`, is a bug.
- A switch applies immediately. No Save button, no confirm dialog for a reversible
  setting.
- Picking a value in a sub-dialog refreshes the summary in the parent list through
  `refreshSettingsRows()`, so the parent never shows a stale value.
- Tapping anywhere on a switch row toggles it (the row is the hit target, the switch is
  the state indicator).
- Sub-dialogs stay `AlertDialog`s with `MonochromaticDialogTheme`; pickers use
  `setSingleChoiceItems` so the current selection is marked with a radio dot.

### Dialogs

- Modal is justified: they block on a decision or a focused edit. No dialog for a
  passing message — use the toast (`showCustomToast`).
- Destructive/reset actions state what they reset ("Forget this camera's saved
  settings").
- Dialogs close on Cancel/Close and on back.

### HUD

- Icon buttons only for the three or four things used while framing a shot (shutter,
  record, gallery, settings).
- No toggle that changes a persistent mode from the HUD when the same mode is in
  Advanced Settings (the 2D/3D button was removed for this reason).
- Grid is drawn in a `View` above the preview, never in the GL surface, so it cannot
  land in a photo or video.

## 4. States

- Switch and picker values are read from the same fields the renderer uses, so the
  summary always matches what the camera is doing.
- Settings that depend on a connected camera (resolution, frame rate, stream format)
  keep their last known value; opening them without a camera shows the camera's error
  toast (`No resolution available`) rather than an empty dialog.
- 3D-only rows (3D photo format, 3D video format) are absent in 2D mode instead of
  greyed out, so the list matches the active mode.

## 5. Accessibility

- Touch targets: rows are 56dp minimum; the `CLOSE` button is the platform dialog
  button (48dp+).
- Contrast: body text `#FFFFFF` on `#121212` (~17:1); summaries `#B3FFFFFF` (~11:1);
  chevrons and headers `#99FFFFFF` (~6:1). Switch track/thumb were lifted from the
  default dark-on-dark styling after a screenshotted review showed the off track at
  roughly 1.5:1 against the surface.
- State is never colour-only: switches move their thumb and keep their checked state;
  selection uses a radio dot; the chevron says "opens something" in shape, not colour.
- Every icon-only button keeps a `contentDescription` (e.g. `Advanced Settings`).

## 6. Motion

Dialogs use the platform fade/scale. No custom animation: the viewfinder is already
moving. The one deliberate exception is the parallax panel slide, which exists to show
where the panel came from.

## 7. Self-audit (2026-12-31, settings dialog)

| Category | Score | Note |
|---|---|---|
| Task clarity | 2 | rows say what they do; summaries give the value without opening |
| Information hierarchy | 2 | four sections, capture first |
| Component semantics | 2 | chevron = opens, switch = toggles, plain = runs once |
| Token discipline | 1 | colours are literals in the layout/theme; a real token file is future work |
| Adaptive behavior | 1 | landscape-only phone layout; dialog scrolls, no tablet tuning |
| States & feedback | 2 | toggles apply live; parent summaries refresh after sub-dialogs |
| Accessibility | 1 | contrast and targets checked; no formal TalkBack pass yet |
| Expressive restraint | 2 | monochrome, no decoration |

No `0` in component semantics, states, or accessibility, so the screen is releasable.
Known follow-up: move the repeated `#FFFFFF`/`#B3FFFFFF`/`#99FFFFFF` literals into
`colors.xml` / theme attributes the next time the dialog theme is touched.
