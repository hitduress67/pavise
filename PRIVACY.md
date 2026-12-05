# Privacy

Pavise is a dashcam. It records video and audio from the phone it runs
on, and keeps those recordings on that phone. This file states what the
app collects, what it stores, and what leaves the device.

## What stays on the device

- Video and audio recordings. They are written to the folder you chose
  (app storage, SD card, or a folder picked with the system file picker)
  and are never uploaded anywhere.
- Locked and saved clips. Protected clips are kept out of the loop buffer
  and out of auto-delete. They are still only on the device.
- Exported clips. Export saves a copy into Movies/Pavise in shared storage,
  where gallery apps can see it and where it survives uninstalling Pavise.
  The copy is made only when you tap Export; the original stays in the
  recordings folder and the loop keeps managing it.
- The engine log, `pavise.log`, in the recording folder. It records
  recording state and errors so a failure can be diagnosed without a
  cable. It is shared only if you choose to share it from the
  Diagnostics screen.

## What the app does not do

- No analytics, no crash reporting, no advertising.
- No account, no sign-in, no cloud sync, no backup to a server.
- No background network. The app makes no network requests on its own.
- No location tracking by default. The app does not request location
  permission unless you turn on the GPS speed stamp (GitHub version only,
  see below), and it never records GPS or speed otherwise. The Play version
  never requests location at all.

## Permissions, and why each is needed

| Permission | Used for |
|---|---|
| Camera | Recording video. |
| Microphone | Recording audio alongside the video. |
| Location (GitHub version only, optional) | The GPS speed stamp, off by default. When you turn it on in Settings, the app reads GPS while recording and burns your speed and coordinates into the video next to the time. The Play version does not request this permission. |
| Notifications | The persistent recording notification and recording alerts. |
| Battery optimisation exemption | Keeping the loop running in the background overnight. Requested once, with the reason, and can be declined. In the Play build the exemption is granted from the system battery settings list instead of a one-tap request. |
| Internet | GitHub build only: the Check for updates action, only when you tap it. It asks the GitHub releases API for the latest version. The Play build does not request this permission and makes no network calls. |

Pavise does not request storage permission. It writes to its own storage
and to folders you pick yourself, and it shares clips through its own
content provider. Exporting a clip to the gallery uses the system's
MediaStore, which needs no storage permission on Android 10 and newer; on
older Android the system save picker asks you where to put the copy.

## Location, in full

The GPS speed stamp is off by default and exists only in the GitHub
version. When you turn it on, the app asks for location permission once,
reads GPS only while recording, and burns your speed and coordinates into
the video you record — that is the only place the location goes. It is
never sent anywhere, never stored in a separate file, and never read when
you are not recording. No background location is requested: the recording
service declares the location type, so access while recording is
foreground access. Turning the stamp off stops all location use. The Play
version declares no location permission and has no location code path.

## Network, in full

The only network call in the GitHub build is the update check in Settings. It
contacts `api.github.com` to compare the installed version with the
latest release, and only after you tap Check for updates. There is no
automatic check and no other network use. The Play build has no update
check and no Internet permission, so it makes no network calls at all.

## Sharing a clip

Sharing, playback and export all happen through the app, using the
standard Android share sheet. A clip leaves the phone only when you
send it somewhere yourself.

If this policy changes, it will change here first, in the same release.
