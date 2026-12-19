# Using Luch

## With luch-linux

Install [luch-linux](https://github.com/Luch-stream/luch-linux) on the computer, then:

```sh
luchctl list                       # receivers on the network
luchctl mirror "<TV name>"          # mirror a monitor (also: window, virtual, fast)
luchctl stop "<TV name>"
```

On the TV, **OK** shows or hides the statistics (latency, bitrate, frames, decoder) and **Back** ends the session. The latency
lab (luch-linux, `docs/latency-lab.md`) measures the whole way from the computer's screen to the TV's with a phone
filming both at 240 fps; the receiver then draws its own pattern in the corner ([PROTOCOL.md](../PROTOCOL.md), section 4j).

To switch Luch off on a TV or a projector, open it and choose **Quit Luch**, the last row of its settings, then
confirm. Everything stops until Luch is opened again, or until the next start of the TV where *Receive in the
background* is on.

## A phone as the computer's webcam and microphone

A phone or tablet with Luch offers its camera and microphone to a computer it is paired with (luch-linux:
`luchctl camera`, its `docs/camera.md`; [PROTOCOL.md](../PROTOCOL.md), section 4q). On the computer they are a webcam
and a microphone that every program lists; the phone is asked only when a program opens one.

The first time, the phone shows a notification: **Allow**, **Always allow** for this computer, or **Deny**. While the
camera or the microphone is used, a notification says so and has **Stop**; tapping it opens the picture as the
computer gets it, with **Switch camera**, **Torch**, **Zoom** and **Stop** (a change made there is told to the
computer as its own would be).

In Luch's settings, *Camera for computers*:

- switches the offer off;
- *The microphone only, no camera*: computers get the microphone and never the picture;
- *Camera*: the lens for a computer that names none (the phone's choice, back or front); a computer that used one
  gets it again;
- *Largest picture* (1080p, 720p, 480p) and *Highest frame rate* (30, 24, 15): caps over what a computer asks;
- *Start without asking*: the paired computers that get the camera at once;
- *Computers with a decision*: those that start without asking or are never given it; one picked is asked about
  again from then on.

Android lets an app open the camera only while it is on the screen or from a tap, so "without asking" needs one of:
Luch open on the phone, or *Display over other apps* granted to Luch (then it starts from the background; Luch shows
a small mark in the corner while it does). Otherwise the phone shows a notification to tap, and the camera starts
with that tap.

## From an Android phone

The same APK on a phone is also a sender. It opens on three pages under a bar (a rail on a tablet), dark or light as
the system is:

- **TVs**: the TVs around, each with **Show screen** (the phone's screen, with its sound on Android 10+) and its
  photos, the way it is reached and what that can do; **Other ways…** lists every way to it and what each is for.
  What this phone shows now, with Stop.
- **Gallery**: the phone's own photos and videos by day and by album. A tap shows the original file on the chosen TV
  (a 4K video plays as 4K, a photo at the TV's resolution); a swipe in the full screen view turns the TV, and the TV's
  remote turns the phone's view. A video has play, pause, ±10 s, seek, speed, sound track and subtitles on the phone;
  photos have a slideshow and zoom (two fingers on the phone, OK and the arrows on the remote; the TV draws the part
  seen sharp from the original, and a HEIC goes as it is to a TV that reads it). A long press picks several to show together. The github and F-Droid builds read the
  library with Android's photo and video permission (on Android 14 the person may allow only some); the Play build,
  and anyone who would rather not give it, chooses files in the system's photo picker instead.
- **Settings**, with the phone as a receiver itself. **Quit Luch** at their end, and on the receiver's notification,
  stops everything (what is shown, the receiver and its notification) until Luch is opened again, or until the next
  start of the phone where *Receive in the background* is on.
- **Show on TV** in any app's share sheet sends photos, a video or a sound, a PDF or a link to the TV in its own
  quality (the TV fetches the file from the phone over the local network); the notification turns photos and pages
  and pauses a video.

A TV that was never paired shows a code to type on the phone, once.
