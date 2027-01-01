# Feature survey + roadmap

Written 2026-12-31 after the 2D-mode / shader / permission fixes. Two groups of work:
(1) split the app into a 2D photographic mode and a 3D stereoscopic mode, (2) turn the
dead UVC "camera adjustments" into a GPU color pipeline that actually does something.

> Why the UVC sliders were dead: this camera (Novatek "DEMO1") exposes no UVC processing
> unit (`mProcSupports = 0x0`) and no camera terminal (`mControlSupports = 0x0`), so every
> setter is a no-op and every getter returns 0. See README -> "Changes in this fork".
> All color work has to happen in the fragment shader, which has the happy side effect of
> baking into saved photos and video (both go through the same GL program).

## 1. Mode split: 2D vs 3D

| | 2D mode (default) | 3D mode |
|---|---|---|
| Top bar | timer, aspect, grid, exposure | same |
| 3D-only controls | hidden | SBS / Anaglyph, parallax H+V, L/R swap, 2D lens, vignette |
| Menus | no stereo entries, no parallax, no anaglyph matrix | everything |
| Camera menu | resolution, fps, photo/video format, powerline | same |
| Color | color panel, LUTs, looks | same (grade applies per eye before the anaglyph mix) |

Implementation: one `Mode` enum persisted in prefs, applied at `setupUI()` — show/hide the
3D-only views and filter the settings menu items. No separate activities; the GL renderer
already has `uMode` and handles 3D=0 as 2D.

2D mode is *user configurable*: which lens, aspect crop, look, LUT, timer, grid, etc.
The mode itself is the only thing that changes what's on screen.

## 2. GPU color pipeline (replaces "Camera Adjustments")

Fragment-shader stage after the sample, before the stereo mix (so SBS/anaglyph both get it):

- Exposure (EV, stops) — multiply, with soft shoulder instead of clipping
- Contrast (pivot 0.5), Saturation, Vibrance (protects skin tones)
- Temperature / Tint (white balance in linear-ish space)
- Gamma, Highlights, Shadows, Blacks
- Film grain (luma-weighted), optional vignette
- 3D LUT: `.cube` file, sampled as a 2D strip texture, with a strength slider
- Built-in looks (procedural, no external data): Neutral, Chrome/Bleach bypass, Teal-Orange,
  Noir, Sepia, Faded/Warm, Cold, UV-ish false color, Cyanotype
- Presets: named JSON in app files dir (`presets/*.json`), load/save/delete, apply on connect

LUT loading: pick a `.cube` via the system file picker, parse (LUT_3D_SIZE, DOMAIN_MIN/MAX,
lines), pack into a RGBA8888 strip texture. Persist a copy in app files dir and remember the
name. A "LUT shelf" — the last N used LUTs shown as tappable chips instead of a file dialog.

## 3. Expected camera-app features (the "everyone has this" list)

Borrowed patterns only; none of this needs third-party code.

- **Self timer** 3s / 5s / 10s, with countdown overlay + optional beep; also delay for video start
- **Aspect ratio as crop** (1:1, 4:3, 3:2, 16:9, 21:9) in the settings menu, not a HUD button.
  Current button stretches; keep a separate "Stretch" toggle for the old behaviour
- **Grid overlays** (thirds / golden / cross), **horizon/level** (accelerometer is already used by EIS)
- **Histogram** (from a small readback or GPU-side sampling), **zebra stripes**, **focus peaking** (edge detect in shader)
- **EV quick slider on screen** — the one control photographers touch constantly
- **Pinch-to-zoom + zoom slider** (renderer already has `setDigitalZoom`)
- **Tap to expose** — sample the pixel under the tap, set exposure offset (a camera-app classic, shader-only)
- **Burst / interval shooting** (N frames, interval 0.5-10s)
- **Timestamp + location watermark** (off by default)
- **Audio level meter + mute** (recorder already encodes AAC)
- **Last-photo thumbnail** in the corner, tap to open gallery
- **Photo booleans** as a HUD strip: flash-ish overlay, timer, grid, aspect, mode
- **White balance presets** (Daylight/Cloudy/Tungsten/Fluorescent) -> temperature+tint tuples
- **Focus** — depends on the camera; no autofocus on Tom's unit, keep on roadmap
- **Photo/video format + bitrate** (already present)
- **Anamorphic / letterbox bars** (2.35:1 look without cropping the file) — 2D only
- **IR-film emulation** ("Aerochrome" style: red foliage, blue-green sky) as a look preset, later

## 4. Third-party code / LUT rights

Checked 2026-12-31:

| Source | License | Ship it? |
|---|---|---|
| `abpy/FujifilmCameraProfiles` (dng/dcp + .cube) | **no LICENSE file** | No. No license = all rights reserved. Fine to look at, not to redistribute. |
| `YahiaAngelo/Film-Luts` (G'MIC film LUTs) | MIT | Yes, with the MIT notice + credit. |
| `niclouapps/StereoCam-UVC` (this app) | MIT + attribution clause | Must credit `@niclouapps` in any distributed modified build. |
| `serenegiant/AndroidUSBCamera` (uvccamera) | Apache-2.0 | Already a dependency; NOTICE required. |

Decision: built-in looks are computed in the shader (no data to license), user LUTs are
imported by the user from wherever they got them, and we never bundle the Fujifilm DCPs.
If we later bundle a small LUT pack, take it from the MIT collection and add its notice to
`docs/THIRD_PARTY.md`.

## 5. Build order

1. Color pipeline + panel (exposure, contrast, saturation, temp, tint, gamma, highlights,
   shadows) + presets -> replaces the dead UVC panel. Works in 2D and 3D.
2. Mode split (2D/3D UI gating).
3. Aspect-ratio crop + grid + self timer + EV slider on the HUD.
4. LUT import + shelf + built-in looks.
5. Later: histogram, zebra, peaking, burst, watermark, IR-film look.

## 6. Hardware-dependent checks (need the UVC device attached)

Nothing here can be validated with the phone alone; the phone runs the app, the shaders
compile, and the UI state persists, but there is no frame being drawn.

> Updated 2026-12-31: the phone camera is now a capture source (Advanced Settings -> Camera
> source), so a live frame no longer requires the UVC device. Crop geometry, aspect stretch,
> the grid rect, the 2D single-lens crop and the grade can all be checked on the phone's own
> lenses. Still UVC-only below: real stream formats (MJPEG vs YUV), the DEMO1's dead
> processing unit, and the 32:9 / dual-stream capture math.

- **Aspect crop geometry** — 1:1 / 4:3 / 3:2 / 16:9 / 21:9 / 32:9 must crop for real (no
  squash) in 2D, SBS and Anaglyph; `uCropOffset`/`uCropScale` must stay per-eye in SBS.
- **Aspect Stretch toggle** — flipping it must visibly letterbox/crop vs stretch on a live
  frame, and the choice must survive a mode switch.
- **Mode split rendering** — 2D single-lens crop (left/right eye), SBS layout, Anaglyph
  red/cyan composite, parallax and swap L/R behaviour.
- **Capture math per mode** — photo + video in 2D single-lens, SBS (`SAVE_FORMAT_DUAL`
  doubling the ratio so each eye keeps the requested aspect), Anaglyph, and 2D with the
  crop active; check pixel dimensions of the saved files in `/sdcard/DCIM/StereoCam UVC/`.
- **Color grade after the crop change** — preview, `glReadPixels` photo and video must all
  still carry the grade with crop uniforms live (Cyanotype is a good check).
- **Grid overlay** — alignment must match the cropped/letterboxed preview, not the raw one.
  The rect the overlay draws in is published by the renderer and was verified headless
  against 1:1, 4:3, AUTO and SBS (two per-eye grids); still confirm on a live frame that
  the picture itself lands inside that same rect for every stream format.
- **Self timer / EV slider** — shutter timing and exposure steps against a real frame.
- **EIS + rotated-camera interplay** — 180° rotate, EIS offsets and parallax fine slider
  all compound in `drawFrame`; verify none of them fight the crop window.

## 5. Idea parking lot

- **Fake 3D from one lens** (Tom, 2027-01-01): synthesise a stereo pair from a single
  camera frame entirely in-app — depth from a monocular cue (focus/defocus gradient,
  horizon line, or a cheap depth-net if a model is ever bundled) plus a horizontal
  warp: left eye = image shifted one way, right eye = shifted the other, disoccluded
  edges filled by a second sample along the warp. Needs: a depth estimate stage before
  the stereo mix, an "Synthetic 3D" entry in the Mode dialog that is available for
  single-lens sources (phone lens and mono USB camera), and a depth strength slider
  reusing the parallax panel. Preview-cost friendly version: warp only, no depth net —
  a fixed "pop-out" ramp (near at the bottom, far at the top) already looks like the
  old 2D-to-3D TV conversions.

## 6. Tom's list, 2027-01-01 (phone call / next session)

Recorded verbatim-ish at 02:49 from Tom after a session with the phone camera build
(`e74b458`). None of it started yet.

1. **Gallery button disappears going through the colour tones.** Walking the look/filter
   picker (Advanced Settings -> colour/looks) hides the gallery button at the bottom, and it
   doesn't come back until the menu is left some other way. Something in the look-panel show
   path is toggling views it shouldn't (the gallery button `btnOpenGallery` is probably
   being hidden by the same code that hides the 3D-only controls, or by a panel that sets
   HUD visibility).

   Found it while writing this down: `showCameraSettingsPanel()` hides
   `btnOpenGallery` before the settings menu opens, and it is only put back inside
   `btnCameraControls`'s "close the panel" branch. Going from the settings menu into
   `panel_menu_color` -> `showColorPanel()` (or `showCameraAdjustmentPanel`) skips that
   branch, so the gallery button stays GONE until you leave through the camera-controls
   button. Fix: restore the HUD from `dismissColorPanel()` / the adjustment panel's close,
   or better, one `syncHudVisibility()` helper both panels and the menu call.
2. **Filter / image adjustment panel covers the whole screen.** You can't see what the look
   does while you're picking it. Wants it as a side sheet or bottom strip so the preview
   stays visible behind/above it while adjusting. (Design: preview pinned to one side, panel
   the other, or a translucent overlay with the preview clipped above it.)
3. **White balance quick button, top-left** on the camera screen: Auto (if the source
   supports it), Tungsten, Daylight, Fluorescent/CFL, Cloudy, Shade. Same family as the
   looks presets but as a one-tap HUD control next to the source picker.
4. **Custom white balance by colour temperature** - a Kelvin slider (e.g. 2000-10000 K)
   with a tint nudge, likely living in the same popup as the presets.

Note for whoever picks this up: the colour work is all shader-side (`ColorGrade.kt` +
`uTemp`/`uTint` uniforms in `CameraRenderer.kt`), so both (3) and (4) are pre-set tuples of
the temperature/tint pair that already exists - the preset table is the whole feature, plus
a HUD button and a slider for the custom case. Auto white balance is a no-op on the UVC
unit (no camera terminal, see the top of this file) and on phone lenses the Camera2 pipeline
does its own AWB, so "Auto" for us means temp=0/tint=0.
