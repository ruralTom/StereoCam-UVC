# StereoCam UVC (Stereoscopic Camera App)

> English translation of [`@niclouapps`](https://github.com/NicLouApps)'s StereoCam UVC.
> Original project: https://github.com/NicLouApps/StereoCam-UVC — all credit for the
> app belongs to the original author. This fork only translates the Portuguese text
> (README, UI strings, layout labels, code comments) into English.

An open-source Android app built to manage and view UVC cameras in regular and
stereo mode (3D Side-by-Side and Anaglyph), letting you create and save 3D photos
and videos natively from external cameras over USB OTG.

## Features
- **USB OTG compatibility:** read images from external UVC USB cameras natively.
- **SBS (Side-by-Side) view:** supports cross-eyed or parallel stereoscopic rendering on screen.
- **Anaglyph view (Red/Cyan):** classic anaglyph rendering, configurable for use with 3D glasses.
- **L/R Swap:** lets you correct the left/right camera sides for glasses and displays.
- **Electronic Image Stabilization (EIS):** removes shake using gyroscope sensors.
- **Independent recording:** capture photos and record video in the supported formats.
- **Extended controls:** manage Auto Exposure, White Balance, Contrast, Saturation and
  Parallax between the two optical paths.

## Contributing
Feel free to fork this project, edit it however you like, submit pull requests with
performance improvements, and suggest new features!

**Important Credit Notice:** When publishing or distributing modified versions of this
app (whether by adding features or editing the code), **you must mention and give proper
credit to the original author `@niclouapps`** alongside your own name or team.

### App-side color grade (the UVC adjustment sliders were dead)

This camera (Novatek "DEMO1") exposes **no UVC processing unit and no camera terminal**
(`mProcSupports = 0x0`, `mControlSupports = 0x0`), so every `setBrightness/Contrast/...`
call is a silent no-op and every getter returns `min = max = def = 0`. That is why the old
"Camera Adjustments" sliders appeared to snap back to 0 after hitting OK.

Those entries are gone. In their place: **Camera Controls -> Color**, a panel that drives a
fragment-shader grade:

- Exposure (EV), contrast, saturation, vibrance, temperature, tint, gamma, highlights,
  shadows, film grain
- Eight procedural looks: Neutral, Bleach Bypass, Teal & Orange, Noir, Sepia, Faded, Cold,
  Cyanotype
- Presets saved as JSON in `SharedPreferences` (`ColorPrefs`), auto-applied on start and on
  camera connect; RESET ALL clears the grade too

The grade runs at the end of the fragment shader, so it is baked into the preview, photo
captures (`glReadPixels`) and video (same GL program) without any extra copy step.

## Changes in this fork (beyond the English translation)

### Aspect ratio as a real crop
Aspect ratio moved out of the HUD into Advanced Settings -> Aspect Ratio (AUTO, 1:1, 4:3,
3:2, 16:9, 21:9, 32:9), with the choice persisted in `MeuApp3D_Prefs` and restored across
restarts and mode switches. The shader applies the ratio as a per-eye crop window
(`uCropOffset` / `uCropScale`), so a 1:1 preview keeps geometry instead of squashing the
frame; SBS applies the crop inside each eye using eye-local X coordinates. The old stretch
behaviour is still available as Advanced Settings -> Aspect Stretch.

### 2D single-lens mode
The original 2D mode was a raw pass-through of the whole frame, which shows a squeezed
stereo pair on a 32:9 camera. With 3D off, the preview now crops to one eye (left by
default, switchable under Advanced Settings -> 2D Lens) and scales it back to normal
aspect. A camera that already delivers 16:9 is passed through untouched. Photos and video
in 2D mode save a normal single frame instead of a side-by-side double image.

### Phone camera as a capture source
The phone's own cameras are a second source, so the app is usable (and its crop, grade,
grid and aspect math testable) without the USB box attached. Advanced Settings -> Camera
source lists the USB stereo camera plus one entry per phone lens: the rear wide, the rear
ultra-wide and the telephoto are separate entries, each labelled by its 35 mm-equivalent
focal length ("Rear wide · 24 mm"), and the front camera last. On devices that expose a
logical camera with physical sub-cameras the lenses are enumerated through
`physicalCameraIds`; duplicate-focal "virtual crop" entries are dropped.

The choice persists (`camera_source`, default `usb`). While a phone camera is live the
UVC-only rows (Resolution, Frame rate, Stream format) are hidden, and the 3D modes stay
USB-only: the Mode row is dimmed out with "Needs the USB stereo camera", and the last 3D
option used (side-by-side or anaglyph, side-by-side if never chosen) comes back on its own
when a stereo camera is connected again. A phone stream is fed into
the same Surface the UVC camera uses, so the GL pipeline is unchanged; the renderer only
gained an input rotation (`uInputRotation`, quarter-turns clocked the way
`SENSOR_ORIENTATION` is defined) plus a mirror flag for the front camera's selfie preview.
Orientation is recomputed when the display rotates (the activity handles rotation itself,
so the app also listens for display changes).

The rotation model is the Camera2 one, plus a fixed quarter turn for the SurfaceTexture
transform the shader does not otherwise compensate: rear lenses use `sensor - display`,
the mirrored front lens uses `sensor + display` (mirroring reverses the apparent direction
of rotation) with its own offset. Measured on the Pixel 7 Pro: rear 90/display 90 -> 90,
rear/display 0 -> 180, front/display 90 -> 270, front/display 0 -> 180.

**Selfie mirror, on screen:** while the front lens is live a mirror button sits in the top
right corner. Tapping it flips the preview left/right (and the saved photo/video with it),
persists as `selfie_mirror` (default on), and dims when mirroring is off. The rear lenses
never mirror.

**Background and foreground:** the phone stream is closed in `onStop` and reopened on the
way back in. Android revokes camera access from backgrounded apps and reports it as
`ERROR_CAMERA_DISABLED` (code 3), which used to land as a "disabled by the device policy"
dialog on return; that error is now only logged while the activity is in the background,
and the lens that was live is handed back in `onResume`.

**The + button:** the top-left source picker lists what can feed the preview - any
plugged-in USB camera first (the live one is ticked), then the phone's lenses. It no
longer stops at "No USB device found" when the USB box is unplugged.

**Fallback to the phone:** Advanced Settings -> Phone fallback (default on) uses the main
rear camera whenever the USB source is selected and nothing is attached - at launch, when
the UVC device detaches, or when the toggle is switched on. A toast names the camera it
fell back to ("No USB camera — using Rear wide · 24 mm"), the Camera source row shows
"(fallback)" next to the label, and switching the toggle off drops the phone stream and
waits for the USB device again.

### Where the fixes landed (2027-01-01)

- Phone camera: rotation formula split by facing, aspect reported in display axes.
- Self mirror button, phone lenses in the + picker, phone lens allowed to take photos and
  record video without the "Connect a camera first" toast.
- Mode row dimmed when the source cannot do 3D (no camera, phone lens, mono USB camera).
- Background/foreground lifecycle for the phone camera.

### Composition grid follows the picture
The grid overlay used to be laid out against the whole view, so with any aspect other than
AUTO the guide lines ran out into the black bars instead of sitting on the image.
`CameraRenderer` now publishes the rendered frame rect (the fit-centre scale after aspect
crop and digital zoom) as view-normalized coordinates whenever it draws to the display -
never from the off-screen photo or recording draws - and `GridOverlayView` draws inside it.
In SBS the rect holds two eyes side by side, so each eye gets its own grid.

Two related geometry fixes came with it:
- SBS with a manual aspect now doubles the displayed ratio, because the quad on screen
  holds two eyes; previously a 1:1 eye was shown as a 1:1 double-frame, squashing both.
- Renderer setters now notify the render thread's wait, so a settings change repaints
  (and republishes the rect) even when no camera frames are arriving.

### Preview was black: GLSL float suffixes
The fragment shader used Java-style float literals (`1.0f`, `2.0f`, `0.01f`) inside the
auto-crop block. GLSL ES rejects those, so the shader failed to compile with
`Undeclared variable 'f'` and nothing was drawn. Fixed to plain GLSL floats. This affected
the original app as well.

### Preview was black: Android camera sensor-privacy toggle
On Android 13+ `UsbUserPermissionManager.hasPermission()` refuses access to any UVC device
that reports video capture while the system CAMERA sensor-privacy toggle is on - even
after the user accepts the USB permission dialog. `UsbManager.hasPermission()` stays
false and `USBMonitor.openDevice()` throws
`SecurityException: User has not given <uid>/<package> permission to access device ...` on
`UsbDevice.getSerialNumber()`.
Turn the camera (and microphone, for devices with audio capture) privacy toggle OFF and the
same action works. The app now says this in its error dialog.

### Diagnostics and error reporting
- `Diag.kt` writes a log to the app's private `files/diag.txt`
  (`adb shell run-as com.example.meuapp3d cat files/diag.txt`), because app log lines were
  not appearing in logcat at all.
- The empty `catch (Exception) { }` in `UsbCameraManager.openCamera()` is gone; every
  failure path now reports what happened.
- `connectToDevice()` polls `hasPermission()` for a moment before giving up and retries
  `openDevice()` once, since the broadcast can arrive before the permission is readable.

## License
Distributed under the MIT License with an Attribution Clause. See `LICENSE` for details.
