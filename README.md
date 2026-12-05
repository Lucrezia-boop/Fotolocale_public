# Fotolocale

A fully offline, local photos and videos app for Android. A Google Photos
replacement that is physically incapable of touching the network.

## The offline guarantee

Open `app/src/main/AndroidManifest.xml`: there is **no
`android.permission.INTERNET`** declared. Android enforces permissions at the
OS level, so an app without that permission cannot open any network
connection, ever. This is verifiable by you (read the manifest in this repo,
or run `aapt dump permissions` on the APK) and is not a matter of trusting a
privacy policy. All libraries used (Coil for thumbnails, AndroidX Palette for
color extraction, AndroidX Biometric for locks) run entirely on-device.

## Features

- **Auto-updating albums.** Every folder that contains images or videos
  (Camera, Download, Screenshots, WhatsApp, etc.) becomes an album, plus "All
  media" and "Videos". A content observer watches the device media index, so
  new photos and downloads appear automatically within a second.
- **Editing** for images: brightness, contrast, saturation, color filters
  (Mono, Sepia, Vivid, Warm, Cool, Fade), crop with a draggable frame,
  90-degree rotation. Save as a copy (into `Pictures/Fotolocale`, which shows
  up as its own album) **or overwrite the original**. Overwriting a file the
  app doesn't own always shows one system confirmation dialog; that dialog is
  imposed by Android and cannot be skipped by any app.
- **Scroll position kept**: opening a photo or album and coming back returns
  to the same place in the grid instead of jumping to the top. Paging through
  photos in the viewer and pressing back lands on the one left on, not the one
  first opened. Both the home screen and each album remember their own place.
- **Video resume**: reopening a video continues from where it was left off,
  the way VLC does, instead of restarting at zero. The position is remembered
  per file (keyed by size, duration and name, so it survives a library rescan
  or an overwrite), saved every few seconds and again on exit, and cleared
  once the video is watched to the end. A video barely started, under five
  seconds in, still opens from the beginning.
- **Markup** on photos: draw freehand with a finger, adjustable thickness,
  eight preset colors plus a hue/saturation wheel with a lightness slider for
  any color at all. Undo removes the last stroke, Clear removes them all.
  Strokes are stored in normalized coordinates, so what is drawn on the
  downscaled preview lands in exactly the same place at full resolution, and
  they survive later rotations and crops pinned to the part of the picture
  they were drawn on. Ink sits above the color adjustments, so changing the
  sliders or filters afterwards never repaints the pen.
- **Files opened from other apps** ("Open with" from a file manager or a
  share sheet) get the full viewer: info, edit and delete, for photos, GIFs
  and video alike, whether or not media permission was ever granted. Editing
  an incoming file works through the sender's uri grant. That grant is
  usually read-only, so if overwriting the original is refused the edit is
  saved into `Pictures/Fotolocale` instead rather than lost. Deleting one is
  confirmed in-app, because a file from a foreign provider gets no system
  confirmation dialog and no trash.
- **Per-album controls**: hide the cover thumbnail (a neutral icon is shown
  instead), and lock the album behind fingerprint or the device PIN/pattern.
  Both settable independently for every album, auto or user-created.
- **Locked albums are hidden from every other app.** Locking moves the
  album's files into the app's private vault (one shared vault, contents
  segregated per album), removing them from the system media index, exactly
  like Google Photos' Locked Folder. Gallery apps, file managers and cloud
  backups cannot see them. New files that later land in a locked folder are
  swept into the vault automatically (Android requires one system
  confirmation for the sweep; a banner in the album lets you retry if you
  dismiss it). Opening a locked album after fingerprint/PIN shows only that
  album's vault content. Unlocking restores the files to their original
  folders. Locked album covers always show a neutral icon.
- **Album management**: create empty albums from the home page (+ button),
  rename any album, delete albums (virtual albums are removed without
  touching files; folder or locked albums delete their contents, with clear
  confirmation of what happens).
- **Concurrent multi-key sorting**: date added, file size, duration, and
  resolution in pixels, each ascending or descending, used alone or stacked
  (e.g. date descending, then size ascending). The grid is grouped into
  sections by the primary key. The same sort control also sits on the home
  page and acts globally: albums follow the global rules unless they set
  their own (the in-album sheet has a "Follow global sorting" reset).
- **Type filter (funnel icon)**: photos / GIFs / videos, multi-selectable,
  on the home page (global, hides non-matching content everywhere) and
  inside every album (per-album override, with "Follow global filter"
  reset).
- **Selection**: long-press to start, tap to extend, per-section select-all
  checkboxes (per date, per size bucket, ...), and a global select-all that
  cuts across all sections. Selections can be deleted or gathered into
  custom albums.
- **Rubik** font throughout (variable font, bundled; OFL license in
  `RUBIK_LICENSE_OFL.txt`).
- **Color palettes**: build a custom one from 4 colors, or pick any image and
  get 3 palette options extracted from it on-device.

## New in v1.3

- **Home page sections.** The album grid is split into two collapsible groups:
  **nowrite** first (albums Android forbids moving content into: system trees
  like WhatsApp, Download, plus All media / Videos), then **personal** (your
  writable Pictures/DCIM albums). Tap a banner to collapse or expand; the
  state survives app restarts. Whatever sits under nowrite will never appear
  in a Move-to-album destination list.
- **Destination list fixes.** The list is built from the unfiltered album set,
  so a global photo/GIF/video filter can no longer hide a valid destination
  that merely looks empty under the filter. The list is also scrollable, and
  eligibility follows the explicit writability rule above.

## New in v1.2

- **Vault page** (shield icon on the home page, also reachable from the
  long-press menu on the app icon). Shows vault stats, opens the full vault
  contents behind fingerprint/PIN, and carries the red **Unlock all folders
  (x/y locked)** button that restores everything to the phone gallery.
- **Safe uninstall flow.** Android does not allow an app to intercept its own
  uninstall, so the protection works the other way around: a "Safe uninstall"
  shortcut sits in the app icon's long-press menu, and the flow inside the
  vault page checks the locked-folder count, requires typing the total folder
  count in letters (e.g. 19 -> nineteen), asks for biometrics, and only then
  opens the system uninstall dialog. Always uninstall from there.
- **Physical albums.** "Add to album" became **Move to album**: items
  physically change folder (MediaStore relative path), so nothing appears in
  two albums at once. New albums are folder-backed; the folder materializes
  when the first items move in. Old virtual albums from v1.1 are migrated
  automatically, including their locked vault content.
- **Honest lock wording.** Before any lock or auto-sweep, the app explains
  that the upcoming system prompt says "delete" only because Android words it
  that way; the operation is the second half of a move into the vault.
- **Transfer progress.** Every vault operation (lock, unlock, unlock-all,
  sweep, moves) shows one moving bar with MB done / MB total, percentage, and
  files done / files total.
- **libVLC player.** Video playback now uses VLC's engine: broad codec
  support (fixes black-screen videos), volume gain to 200%, double-tap either
  side of the screen to skip (5/10/30 s, cyclable), playback speed 0.5x-2x,
  and a proper seek bar. The APK grows by roughly 40-60 MB because the codecs
  ship inside it; the build targets arm64 phones (all modern devices).

## Building the APK (no tools needed, browser only)

1. Create a new **private** repository on GitHub.
2. On the empty repo page click **"uploading an existing file"** and drag in
   the **contents** of this folder (not the folder itself), so `gradlew` and
   `settings.gradle.kts` sit at the repo root. Make sure the `.github` folder
   comes along.
3. Commit. The **Actions** tab will run "Build APK" automatically
   (3–6 minutes).
4. Download the `fotolocale-apk` artifact from the finished run; inside the
   zip is `app-debug.apk`.
5. Move it to the phone, tap it, allow installs from that source.

If the Actions tab is empty, `.github/workflows/build-apk.yml` didn't make it
into the upload; recreate it with **Add file → Create new file**.

Alternatively, open the folder in Android Studio and run it directly.

## Notes and limits

- Requires Android 11 or newer (the overwrite/delete confirmations use
  `MediaStore.createWriteRequest`, API 30+).
- On first launch, grant access to photos and videos.
- Album locks use the phone's own biometrics/PIN. If no screen lock is set up
  on the phone, locks are inactive (there is nothing to authenticate with).
- Hidden (vault) items live inside the app's private storage: deleting them
  skips the system trash and is permanent (the app warns first), and
  **uninstalling the app deletes the vault**. Unlock albums before
  uninstalling if you want to keep their content.
- Moving files in or out of the vault shows a progress bar; deleting the
  originals during locking requires one system confirmation dialog, which
  Android imposes and no app can skip.
- Editing very large images: the app tries full resolution first and falls
  back to a 4096 px cap only if the phone runs out of memory.
- Videos play inline; editing is for images.

## What's new in 1.7.0

- **Video end state fixed.** A video played to the end used to freeze: no
  seeking, play/pause dead until leaving and coming back. libVLC keeps a
  finished input alive as a dead thread and silently drops every command sent
  to it. The player now reloads the file the instant it ends and parks paused
  on the last frame, so scrubbing back, frame-stepping and play all work.
- **Loop button** in the player controls, filled in the accent colour when on.
  It is a player mode, kept for every video until switched off.
- **No stretched picture on rotation while paused.** libVLC does not redraw a
  paused frame when the screen changes shape, so the old picture used to be
  stretched to the new one. The video surface is now sized to the video's own
  aspect (rotation and pixel shape included) with black bars around it, and
  the paused frame is repainted sharp at the new size.
- **Permanent speed change** in the video editor, new Speed tab: 1/16x to 16x
  on a slider with 1x in the middle, a Keep audio switch and the resulting
  length. Quality first:
  - Slowing down a whole clip with no crop, colour or trim copies every
    original frame untouched with stretched timing: no quality loss at all,
    and fast. A rotate-only edit is lossless the same way.
  - Everything else is re-encoded with at least the bits per frame the source
    used (never under 0.25 bits per pixel), High profile and VBR where the
    phone supports them. This also raises the quality of every other video
    edit.
  - Speed-ups keep one frame per slot up to 60 fps, so a 16x clip plays
    smoothly instead of at hundreds of frames per second.
  - Audio is time-stretched with its pitch kept (the same technique as
    FFmpeg's atempo), streamed to disk so even a 16x slow-down of a long clip
    never has to fit in memory. Surround is folded down to stereo.
  - Results over 12 hours are refused, since MP4 track timing overflows soon
    after.
- **Move out of a locked album without unlocking it.** Select items in a
  locked album (or the full vault), then Move out to album. After your
  fingerprint or PIN they leave the vault straight into the chosen album and
  show in the phone gallery again; the album you took them from stays locked
  with everything else in it. Picking another locked album as destination
  just moves them between hidden albums, no authentication needed. The
  destination is always another album: putting them back in the locked
  album's own folder would have them swept straight back into the vault.

## What's new in 1.4.6

- **Rotation black screen actually fixed.** The video is now rendered on a
  TextureView instead of a SurfaceView. A SurfaceView destroys and
  recreates its surface during rotation, which with the kept-alive activity
  could unbind VLC's video output (audio over black) or leave stale
  geometry (video out of frame); the previous reattach-and-nudge approach
  treated the symptom. A TextureView's backing texture survives resizes, so
  the picture keeps painting through the rotation and re-fits the aspect to
  the new bounds. Both earlier rotation bugs fall away with it.

## What's new in 1.4.5

- **Hiding a Specula recording returns you to Specula.** The targeted hide
  dialog only ever appears for deep links from outside, so once the move
  into the vault succeeds, Fotolocale now shows a short toast and closes
  its whole task, landing you back where you came from instead of
  somewhere inside Fotolocale.

## What's new in 1.4.4

- **Fixed: video went black after rotating.** Rebuilding the video surface
  per orientation (the 1.4.3 framing fix) left libVLC's picture pipeline
  unbound: it only attaches to a new surface on a playback state change, so
  audio continued over a black screen. After every surface rebuild the
  player now pause-plays at the same position; a paused video briefly plays
  one frame onto the new surface and re-pauses. Framing stays correct in
  both orientations.

## What's new in 1.4.3

- **New Specula recordings ask before appearing.** Opening a video that sits
  in a locked album (a fresh Specula recording, typically) now shows a
  targeted "hide the new recording?" dialog: hide it into the vault with one
  confirmation, or view it as-is. Previously the first tap from Specula
  could race the auto-sweep and end in "Item not found". The deep link also
  refreshes the media scan once before giving up, so a video saved seconds
  ago is found. Specula can trigger the same flow directly after saving via
  the new "lock_media" link, and the bridge now reports which albums are
  locked so Specula knows when to offer it.
- **Steady player chips.** The speed and skip chips are sized to their
  widest possible value, so cycling 0.5x to 2.0x or 5 s to 30 s no longer
  nudges the controls sideways.
- **Rotation framing fixed.** Since the activity survives rotation, the VLC
  video surface kept its old geometry and the picture could land out of
  frame after turning the phone. The surface is now rebuilt per orientation
  and the video fits correctly both ways.
- **Frame stepping.** Two small solid triangles sit above the timestamps in
  the seek bar: the left one steps exactly one frame back, the right one
  one frame forward, at the video's own frame rate, pausing playback as
  frame stepping implies.

## What's new in 1.4.2

- **Viewer chrome no longer desyncs.** The top bar and the video controls
  used to keep separate visibility states, so after swiping between videos a
  tap could hide one while showing the other, alternating forever. Both now
  follow a single state and appear and disappear together, for photos, GIFs
  and videos alike.
- **True fullscreen.** Hiding the viewer chrome now also hides the status
  and navigation bars, and the window expands to the entire panel. A swipe
  from the edge peeks the system bars; showing the chrome brings everything
  back, and the bars are always restored when leaving the viewer.
- **Compact landscape layout.** In landscape the title strip hugs the
  system bar with the back arrow and a title 20% smaller, and the info,
  edit and delete icons move into the bottom right of the video player's
  control bar. For photos, which have no bottom bar, the icons stay in the
  slim top strip.

## What's new in 1.4.1

- **Fixed: rotating the phone killed the screen you were on.** Configuration
  changes (rotation, screen size, density, dark mode) no longer recreate the
  activity, so the navigation stack and a running video survive; the layout
  simply adapts. Previously a rotation during playback rebuilt the whole app
  and landed on the album list.
- **Open With.** Fotolocale now registers as a viewer for every image and
  video mime type, so it appears in Android's Open With sheet and can be set
  as the default image viewer and video player from a file manager. The file
  opens in the full viewer (pinch zoom, VLC playback, media info); edit and
  delete stay hidden for outside files, which the sender only grants read
  access to. Opening a file this way works even before the app has been
  given media permission.

## What's new in 1.4

- **Video editing.** Videos now get the same edit button as photos. The
  editor applies brightness, contrast, saturation and every filter to all
  frames at once, supports crop (drag the corners on the preview), rotation
  in 90-degree steps, and trim: two large handles on a thumbnail timeline
  set the start and end points, and dragging between them scrubs the
  preview. Saving offers the same two paths as photos, overwrite the
  original or save a copy, for both public and hidden-album videos. Output
  is always MP4 (H.264 + AAC); rotation is written as lossless container
  metadata, audio is copied through untouched when the source is already
  AAC and re-encoded otherwise. Rendering shows a progress bar with a
  cancel button and runs fully on-device through the hardware codecs.
- **Steady transfer figures.** The vault progress bar's three counters no
  longer twitch: megabytes are shown as whole numbers rounded up, and each
  moving figure is right-aligned inside a fixed-width slot sized by its
  maximum value, so the "/ total MB" label, the percent sign and the file
  counter never shift sideways while bytes fly by.
- **Media info.** The viewer has an info button for any photo, GIF or video:
  real pixel dimensions (decoded from the file, not trusted from the index),
  megapixels and aspect ratio, exact file size, container, video and audio
  codecs, overall and per-track bitrate, frame rate, rotation, sample rate
  and channel layout, plus camera EXIF for photos (camera, exposure,
  aperture, ISO, focal length).
- **Fixed: locking an album duplicated its files.** After the system
  confirmed the delete of the originals, the app's media index refreshed
  asynchronously; for that moment a just-locked album still appeared to
  contain its originals, and the auto-sweep offered to hide those ghosts.
  Confirming copied everything into the vault a second time. Deleted items
  now leave the index instantly, and the vault refuses to store a second
  copy of an item it already holds (same album, name and size); a re-offered
  sweep completes the interrupted move instead of duplicating it.
- **Fixed: overwriting the original after editing.** The in-place write now
  goes through a truncating file descriptor (with a stream fallback), and the
  image caches are evicted after every overwrite. Previously the caches kept
  serving the pre-edit image behind the unchanged uri, so edits looked lost
  even when they had been written.
- **Real pinch zoom on photos.** Free two-finger zoom up to 8x anchored to
  the finger centroid, one-finger panning while zoomed with edge clamping,
  double-tap zooms into the tapped point, second double-tap resets. At 1x a
  swipe still turns the page.
- **Vault bridge for Specula.** A content provider guarded by a
  signature-level permission: Android grants it exclusively to apps signed
  with this repo's committed key, which is only Specula. Specula keeps its
  gallery thumbnails alive for recordings hidden in the locked Specula album
  and opens them here, behind the same fingerprint gate as opening the album
  by hand. For every other app the vault stays exactly as invisible as
  before.

## Signing and updates (read once)

The repo now contains `app/shared-signing.keystore` and every build is signed
with it, on any machine, forever. Previously each GitHub Actions run signed
with a throwaway key, which is why updates never installed over the old
version. From 1.4 onward, updates install in place with all data intact.

The move to the fixed key itself requires one last clean install, because
your currently installed build is signed with a key that no longer exists:

1. In the old app, open the Vault page and **unlock every locked album**
   (files return to the phone gallery). The vault dies with an uninstall.
2. Uninstall Fotolocale, install the 1.4 APK, re-lock your albums.

## Collaborators

Claude
