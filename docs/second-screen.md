# A second screen from Android ("2Э"): what a Play app can do

Research note, December 2026. No code yet. On a computer, luchd's `mirror <tv> virtual` gives the TV a second monitor,
and the presentation app's full-screen mode goes there. This note asks what the phone can do the same way, with no
system permissions.

## What the platform allows

**Virtual display flags** ([DisplayManager][dm]):

- `VIRTUAL_DISPLAY_FLAG_PRESENTATION` (API 19) puts the display in the presentation category. No permission is needed.
- `VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY` (API 20): "only show this display's own content". No permission is needed.
- `VIRTUAL_DISPLAY_FLAG_PUBLIC`: "a public virtual display that isn't restricted to own-content only implicitly creates
  an auto-mirroring display". `AUTO_MIRROR` needs `CAPTURE_VIDEO_OUTPUT`, which is "reserved for use by system
  components", "alternatively, an appropriate `MediaProjection`". So a public display that mirrors needs the capture
  question, as the screen does today (`Sender`, `ScreenCapture`).
- Without `PUBLIC`, a display is private: "only the owner of a private virtual display and the apps that are already
  on that display are allowed to place windows upon it".
- `SECURE` needs `CAPTURE_SECURE_VIDEO_OUTPUT` (system only). Secure windows, such as a bank app or DRM video, show
  black on any display we make.
- `FLAG_TRUSTED` is a system API and needs `ADD_TRUSTED_DISPLAY`. Only a trusted display gets system decorations (a
  launcher, a taskbar) and the keyboard. AOSP ([multi-display][aosp]) gives the reason: "a malicious app could create
  a virtual off-screen display with which to execute an activity".

**Putting other apps on it** ([setLaunchDisplayId][ao], API 26): "an app can launch activities on public displays or
displays where the app already has activities". AOSP's `ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay` is
stricter for every display an app makes, because none is trusted. Its comment: "limit launching on untrusted displays
because their contents can be read from Surface by apps that created them". There:

- the activity must declare `allowEmbedded` ("disallow launch on virtual display for not-embedded activity");
- launching another app's activity needs `ACTIVITY_EMBEDDING`, which is signature or privileged.

So PowerPoint, Google Slides or a PDF viewer cannot be started on a display Luch made. MediaProjection changes nothing
here: its display is still untrusted.

**Our own content** ([Presentation][pr], API 17): a dialog on another display, with its own context and resources. It
cannot go on the display of the app's top visible task. On Android 16 it may also go on built-in displays. Showing a
`Presentation` on our own `PRESENTATION | OWN_CONTENT_ONLY` display needs no permission and no capture question.

**Android 16 connected displays** ([connected displays][cd]): a phone plugged into a monitor starts "a blank desktop
session" on it. The page describes a display cable. It says nothing of wireless or app-made displays, and a Play app
cannot start that session on a display it made.

## What Luch can offer from a phone

A second screen for **Luch's own content**, not a desktop:

- A presenter: Luch makes a `PRESENTATION | OWN_CONTENT_ONLY` virtual display at the TV's size, draws onto the input
  surface of the encoder that `ScreenCapture` and the sinks already use, and shows a `Presentation` on it. The
  presentation holds the slide at full quality, drawn by PdfRenderer at the TV's size, with laser and ink drawn by the
  phone itself. That works on every way, Cast, AirPlay, Miracast and DLNA too, not only Luch. The phone's screen keeps
  the notes, the next slide, the timer and the page buttons. No capture question, and no other app's window can show.
- The same display could hold Luch's own player, with the phone as a remote. The sink-side work is the same.

What it cannot be: another app's full-screen mode on the TV (PowerPoint's presenter view, a game's second screen).
For office files the screen stays mirrored, with the file opened in an app on the phone, as `SharePlan`'s `MIRROR`
does now.

Work: a capture source next to `ScreenCapture` that owns its VirtualDisplay instead of a projection (the encoder,
`ScreenFeed`, sinks and ladder are reused). Then a presenter Activity and its Presentation (PdfRenderer, ink and laser
from `Ink`), and a `Present` entry in the share sheet and the gallery. That is about one to two weeks, plus a day per
way to check on real TVs. Cast and AirPlay sinks take the size as given. Miracast takes the mode the sink agreed.

[dm]: https://developer.android.com/reference/android/hardware/display/DisplayManager
[ao]: https://developer.android.com/reference/android/app/ActivityOptions#setLaunchDisplayId(int)
[pr]: https://developer.android.com/reference/android/app/Presentation
[cd]: https://developer.android.com/develop/ui/compose/layouts/adaptive/support-connected-displays
[aosp]: https://source.android.com/docs/core/display/multi_display/displays
