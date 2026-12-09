# AGENTS.md

Notes for coding agents (and people) changing this app. Read this before touching camera,
streaming, motion, recording or screen code. Most regressions in this repo came from a new feature
quietly breaking one of the rules below.

## What the app is

An Android app that turns a phone into an IP camera. A foreground service owns the camera and
serves everything from it:

- a web UI, MJPEG and snapshots over HTTP(S) (`helpers/StreamingServerHelper.kt`, web UI in
  `app/src/main/assets/index.html`)
- RTSP main and sub streams, H.264 video with AAC or Opus audio (`helpers/RtspServer.kt`)
- ONVIF with WS-Discovery, snapshots and motion events for NVRs like Home Assistant
  (`helpers/OnvifServer.kt`)
- motion detection, motion events and recordings on the phone (`helpers/MotionMonitor.kt`,
  `helpers/LocalRecorder.kt`)
- an optional relay for remote access (`helpers/Relay*.kt`)

`StreamingService.kt` runs the camera lifecycle (`startCamera`, `stopCamera`,
`runningConfigServesDemand`), viewers, recording and motion. `activities/MainActivity.kt` is the
on-phone screen: the live preview, black-screen mode and wake on motion (peephole).

## The hard rule: one camera stream, never restart it

The camera runs one session, and everything taps and splits that one stream: RTSP/ONVIF, the
browser, MJPEG, recordings, motion detection, snapshots and the phone's own screen.

**Only an explicit camera, lens or resolution change may restart the camera.** Nothing else may
call `startCamera`/`debouncedStartCamera`/`stopCamera` or change the bound use cases. That
includes:

- the screen turning on or off, the app coming to the front or going to the background
- wake on motion
- a viewer joining or leaving (web, MJPEG, RTSP main or sub, ONVIF)
- a motion event starting or ending
- a snapshot, a recording starting or stopping, loading the web UI (`/info.json`)

Why it matters: a restart drops the H.264 encoder and freezes every viewer for 2 to 3 seconds, resets
the motion detector (it ignores the first 6 seconds after each start) and cuts recordings.
Home Assistant records motion over RTSP, so a restart at motion start ruins exactly the clip
that matters.

This rule has been broken and fixed more than once (21437a7 and 7799876 fixed it, 04a93b4 and
e5712ed broke it again on the Samsung A50). If a feature seems to need a restart, find a way to
tap the running stream instead, or ask first.

## How the one stream works

- **CameraX backend** (`helpers/CameraXCapture.kt`, the default). The session binds the H.264
  encoder surface, an ImageAnalysis stream (YUV frames for MJPEG, motion detection and
  snapshots) and ImageCapture (stills). That is already 3 streams, the limit for most HALs.
- **The GL pipe** (`helpers/CameraGlPipe.kt`) takes the camera output that goes to the encoder
  surface and draws it both into the encoder and onto the phone screen (`setScreenOutput`).
  So the screen never needs its own camera output, and showing or hiding it changes nothing in
  the camera session.
- **Keep the stream off the main thread.** Nothing that moves frames may depend on the main
  looper. Waking the screen (wake on motion) keeps the main thread busy for 100 to 250 ms while
  MainActivity resumes, and anything waiting on it freezes every viewer and the motion clip for
  that long. A SurfaceTexture or other callback created on a thread without a Looper is
  delivered on the main thread unless you pass a Handler; the GL pipe's frame-available callback
  did exactly that, so the stream stalled at every wake on the A50.
- **Camera1 backend** (`helpers/Camera1Capture.kt`), used when Camera2 is known broken for a lens
  or chosen in settings, always runs the pipe.
- Demand-driven restarts (screen or viewer changes) go through `debouncedStartCamera(ifNeeded =
  true)` or `startCameraIfNeeded()`, which check `runningConfigServesDemand` again once they hold
  the camera lock. `captureRunning` only turns true after the first frame, so a plain
  `debouncedStartCamera()` queued during a start restarts the camera that just came up (seen at
  app launch with Home Assistant reconnecting). Plain restarts are for setting changes only.
- An H.264 encoder nobody watches is simply not fed (`encoderFeedWanted`). Viewers joining or
  leaving reuse the running session (`runningConfigServesDemand`, logs "Viewer joined the
  running stream (no camera restart)").
- **Lenses without the pipe**: front lenses, LEGACY lenses, and a lens/size whose session could
  not bind the encoder surface (`encoderSurfaceFailedKey`). H.264 is then fed from analysis
  frames, and the screen needs CameraX's own Preview, which is a separate camera output. The
  screen only gets it while nothing else uses the camera; otherwise it shows a "preview paused"
  message (`screenPreviewPaused`). Don't "fix" that message by restarting the camera.

## Device quirks

- **Hardware levels.** The Galaxy A50's lenses are all LIMITED. Anything gated on FULL or LEVEL_3
  silently takes the fallback path there. `supportsSurfaceEncoder()` accepts LIMITED, FULL and
  LEVEL_3; a lens that still can't bind falls back through `encoderSurfaceFailedKey`.
- **Background camera access.** Android refuses the camera to a service started from the
  background (boot, locked phone, Do Not Disturb). CameraX binds but never delivers a frame. That
  is handled as `accessBlocked` with a 30 s retry; don't mark the lens Camera2-broken for it
  (35aff0b).
- **Camera2-broken lenses.** `camera2_unusable_<id>` marks a lens whose CameraX session never
  delivers frames. Frame-needing starts of that lens go to Camera1.
- **Probing cameras.** Never probe or open a camera while the session is running. `/info.json`
  used to probe with Camera1 and knocked the running camera offline on the A50 (fee246c).
- **Warm-up.** A freshly opened camera spends a few seconds settling exposure and focus; the
  motion detector ignores the first 6 seconds after each start (43be1a4).
- **Saved controls.** Zoom, pan, exposure and focus are handed to the backend before it binds so
  the first frame is already right (c4bcfa0). New camera controls should follow that.
- **Recording owns the session.** Stopping or restarting the camera while `LocalRecorder` is
  recording finalizes the file. Check `localRecorder?.isRecording` before any stop or restart.
- **Torch.** The torch needs an open camera; `cameraHeldForTorch` keeps it open with no viewers.
- **Motion through a restart.** A motion event survives a camera restart (04f3bd2). That is a
  safety net, not permission to restart.

## Before you finish a camera change

1. Walk every trigger in the hard-rule list and show it doesn't reach `startCamera`.
2. Check both paths: with the pipe (CameraX rear lenses, Camera1) and without it (front lens,
   LEGACY, failed encoder key).
3. On a device, watch logcat while you turn the screen on and off, connect and disconnect viewers
   and trigger motion:

   ```
   adb logcat | grep -E 'startCamera\(\) called|Motion (started|ended)|Viewer (joined|left)'
   ```

   None of those events may be followed by `startCamera() called`.
4. If the phone is in real use as a camera, back up its settings before testing anything that
   changes them, and restore them afterwards.

## Build and test

```
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

Unit tests live in `app/src/test/kotlin/com/github/digitallyrefined/androidipcamera/helpers/`.
Camera session behavior can't be unit tested; verify it on a device as above.

## Conventions

- Commit messages: short imperative subject, then a plain-prose body that explains the user-visible
  problem and why the change fixes it.
- No em-dashes in new code, comments, UI text, docs or commit messages.
- When you add a quirk or a rule like the ones above, add it to this file too. Rules that live only
  in commit messages and code comments get broken.
