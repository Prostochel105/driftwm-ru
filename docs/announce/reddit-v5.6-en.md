# Reddit announcement — DriftWM RU V5.6.2

Suggested subreddits: r/androidapps, r/Android, r/fossdroid.
Suggested title: **I made a Russian fork of a launcher with an infinite canvas and cards instead of icons — it's smooth as butter now**

---

Hey r/androidapps!

I've been maintaining a Russian fork of **DriftWM for Android** — a launcher where
your home screen is an infinite canvas with app *cards* instead of a rigid icon
grid. I'm releasing **V5.6.2**, a reliability and smoothness update on top of V5.6.

**What it is**

- An endless canvas: pan and zoom freely, group cards together, resize them.
- A dock with 3–8 slots, with real folders you can drag icons around in.
- A settings screen with a live preview, six themes, background pictures
  (static or infinite tile), and an accent colour that recolours the whole UI.
- Full Russian UI that follows your system language (English falls back naturally).
- Rust core over JNI for the workspace model, gestures, snapping and persistence.

**New in V5.6.2**

- **No more grey-robot icons.** Icons are rendered from several package sources
  and the system's generic fallback is rejected, so a themed or stale
  `LauncherActivityInfo` can no longer overwrite a real icon. All icons load at
  once after launch instead of trickling in one per app switch.
- **No more frozen home screen.** A lost touch-up could leave a stale pointer in
  the Rust core, making every tap ignored until an app round-trip delivered
  `ACTION_CANCEL`. A fresh touch now resets that state immediately.
- **Built for 90/120 Hz.** The frame path no longer allocates temporary buffers
  per vsync, and the JNI hand-off copies the display list directly. Diagnostics
  now report display refresh rate and the measured frame interval in FPS.
- **Butter-smooth panning.** Per-card blur shadows and thousands of per-frame
  point draws were replaced with cheap primitives; touch redraws are synced to
  the display frame.
- **Satisfying drag animations.** A held card lifts and scales slightly, then
  glides into place when released. Inside folders, an accent divider shows the
  insertion slot and icons swap places *live* while you drag.
- All core toasts translated to Russian; clippy warning cleaned up.

**Download**

https://github.com/Prostochel105/driftwm-ru/releases/latest

Requirements: Android 11+ (API 30), arm64-v8a only. The APK is signed with a
committed debug key (same key for every build, so updates install over each other
without losing your layout). Because that key is public, **only install from the
repository's Releases page**. If you're coming from the original Drift, you'll
need to uninstall it first — it uses a different signature.

Licensed under GPL-3.0, same as upstream:
https://github.com/StepaandAlex69/DriftWM-for-Android

Happy to answer questions about the gestures or the Rust/JNI architecture!
