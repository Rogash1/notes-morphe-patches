# Jibon's Notes patches

Morphe patches that run Samsung Notes on Android devices not made by Samsung, tested on a Redmi Pad 2 with Samsung Notes 4.4.48.15.

Add them to Morphe: https://morphe.software/add-source?github=jibon-k/notes-morphe-patches

## Features

- Samsung Notes installs and runs without One UI, including notes, handwriting, the pen toolbar and the colour picker.
- An active pen works like an S Pen, and fingers can draw and scroll.
- The pen's buttons run actions such as undo, eraser, pen colour or page scroll on single, double and long press. Learn buttons in Settings records any pen's two buttons.
- Import PDF, Insert PDF and audio files, Import notes and Save as file use the system file picker (and the file managers it lists) instead of Samsung My Files.
- Note text can use any system font or your own imported .ttf/.otf fonts (Font button in the text toolbar).
- Notes back up to a folder you choose and can be imported back.
- Notes sync between devices through a shared folder (experimental).
- Notes sync with Samsung Cloud after signing in to a Samsung account on Samsung's web page.
- Samsung Analytics, crash reports, usage surveys, marketing uploads and the Play review prompt are turned off.
- Optional: hide the Samsung account features and turn off their background services.
- The app is named "Notes" with its own icon and accent colour, both changeable when patching.
- Optional, on BOOX E-Ink tablets: the firmware draws the live pen ink, so it no longer trails the pen.

## Screenshots

<table>
  <tr>
    <td><img src="docs/screenshots/side-menu.png" height="416" alt="Side menu with Local backup and sync"></td>
    <td><img src="docs/screenshots/backup-sync.png" height="416" alt="Local backup and sync"></td>
  </tr>
  <tr>
    <td>Side menu with Local backup and sync</td>
    <td>Local backup and sync</td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/settings.png" height="321" alt="Settings with Pen button actions"></td>
    <td><img src="docs/screenshots/pen-buttons.png" height="321" alt="Pen button actions with learned buttons"></td>
  </tr>
  <tr>
    <td>Settings with Pen button actions</td>
    <td>Pen button actions with learned buttons</td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/pen-actions.png" height="520" alt="Actions for a pen button"></td>
    <td><img src="docs/screenshots/note-menu.png" height="520" alt="Note menu with finger drawing"></td>
  </tr>
  <tr>
    <td>Actions for a pen button</td>
    <td>Note menu with finger drawing</td>
  </tr>
</table>

## Samsung phones

On a Samsung phone the official Samsung Notes is a system app, so the patched app can't install over it. Turn on Morphe's **Clone app** patch when patching. It installs the patched Notes next to the official one, as `com.samsung.android.app.notes.morphe`.

## Local backup and sync

Backup to folder adds a Local backup row at the bottom of the side menu. Back up now saves every note that changed since the last backup as an `.sdocx` file, the same file Samsung Notes shares, in a folder you pick. Import from backup adds the notes from that folder that the app doesn't have, for instance after a reinstall or on a new device, and leaves the notes it already has alone.

Folder sync is on by default. It uses a second folder that every device shares. Each device writes its list of notes and every changed note into that folder, then brings in the other devices' new notes, edits and deletions. It runs when you tap Sync now and each time the app opens. When the same note was edited on two devices, both versions are kept and one shows up as a copy.

The app doesn't move the folder between devices itself. Use [Syncthing](https://syncthing.net) to keep the sync folder the same on your phone, tablet and PC, and every device with these patches can sync its notes through it.

## Note fonts

Note fonts adds a **Font** button to the text toolbar, after the font size. Select text (or place the cursor before typing) and pick a font. Each font in the list is shown in its own style. **Default** returns the text to the normal font.

**Import font…** opens the system file picker: choose a `.ttf` or `.otf` file. Notes copies it into its own storage, so it's only used inside Notes and not installed on the device, then lists it under its file name. Long-press an imported font in the list to remove it.

Things to know:

- A note keeps the font's name, not the font. On another device the text shows in that font only if the device has it: system fonts are on most Android phones, an imported font has to be imported there too. Otherwise the text shows in the default font.
- If text set to an imported font still shows in the default font right after importing (for example a note synced from another device), close and reopen Notes.

## Samsung Cloud sync

Samsung account sign-in is on by default. Open Settings > Sync with Samsung Cloud and sign in on Samsung's page; Notes then syncs with Samsung Cloud like on a Samsung phone, and Samsung account in the same screen shows the account and signs out.

This works on Samsung phones too. Notes keeps its own sign-in and doesn't use the account signed in on the phone, because Samsung's account app only works with Samsung's own Notes app.

If you don't want Samsung Cloud at all, turn off Samsung account sign-in and turn on Hide Samsung account features and Turn off Samsung cloud components when patching.

## BOOX native ink

On a BOOX E-Ink tablet, Samsung Notes' ink goes through the normal Android drawing path and trails the pen by several millimetres, even in the Ultrafast refresh mode. The optional **BOOX native ink** patch hands the live ink to the BOOX firmware, which draws it straight from the digitizer like BOOX's own Notes app.

- While the firmware draws, it keeps the pen's touch events from the app, so the patch reads the pen straight from the digitizer, as the Onyx SDK does, and passes each stroke on to Samsung Notes. Notes records, renders and saves every stroke as usual. The firmware ink only covers the moment of writing: when the pen rests (0.8 s by default) or leaves the page, Samsung's own rendering replaces it.
- It is used for the pen tool, with the pen's colour, width and type (fountain pen, pencil, marker), and for the area eraser, which shows a white trail at the eraser's width until Samsung's result replaces it. The line eraser (removes whole lines), selection, text, highlighter and effect pens draw as before, and so do finger and pen-button input. A finger touch hands the screen back at once, so scrolling and zooming work as usual.
- It only runs on BOOX devices. On anything else, or after any error, Notes behaves as if the patch weren't applied.
- It calls the pen functions BOOX firmware adds to Android directly; no Onyx SDK or library is bundled.

Patch options: **Ink mode** and **Hand-back delay**. Ink mode *firmware* (the default) is described above. *App* has Notes feed each pen point to the E-Ink driver instead, for older firmware; current firmware shows that ink only when the pen rests.

For testing without re-patching (the setting is read each time the pen comes near the page):

```
adb shell setprop debug.booxink.mode firmware   # or: app, off
adb shell setprop debug.booxink.idle 800        # hand-back delay in ms
adb shell setprop debug.booxink.width 1.0       # scale the live ink width to match Samsung's stroke
adb logcat -s BooxNativeInk
```

The log shows which BOOX functions were found, and each arm and hand-back with the pen, width and page area. If the log says `Hidden API exemption failed` and the BOOX functions show as `-`, the firmware blocks them for apps: `adb shell settings put global hidden_api_policy 1` lifts that (`settings delete global hidden_api_policy` restores it).

Tested to patch and build against Samsung Notes 4.4.48.15; the live ink itself still needs checking on each BOOX firmware.

## Patches

<!-- PATCHES_START -->
> **[v1.0.0](https://github.com/Rogash1/notes-morphe-patches/releases/tag/v1.0.0)**&nbsp;&nbsp;•&nbsp;&nbsp;`main`&nbsp;&nbsp;•&nbsp;&nbsp;17 patches total
<details open>
<summary>📦 Samsung Notes&nbsp;&nbsp;•&nbsp;&nbsp;17 patches</summary>
<br>

**🎯 Supported versions:**

| 4.4.48.15 |
| :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [BOOX native ink](#boox-native-ink) | On BOOX E-Ink tablets, the firmware draws the live pen ink straight from the digitizer, like BOOX's own Notes app, instead of the ink trailing the pen. Samsung Notes still records and saves every stroke; its rendering takes over when the pen rests. Pen tool only. Does nothing on other devices. | • Ink mode<br>• Hand-back delay |
| [Backup to folder](#backup-to-folder) | Adds a Local backup row to the bottom of the side menu: backs up changed notes as .sdocx files to a folder you choose (any folder, including SD card or a synced folder). |  |
| [Branding](#branding) | Your own app name, the Notes pen logo as launcher icon, and an accent colour in place of Samsung's blue. | • App name<br>• Accent colour (light theme)<br>• Accent colour (dark theme) |
| [Crash fixes](#crash-fixes) | Reports no iris scanner, makes Share (PDF, image, Word...) open the app chooser, and finds the pen settings layouts, colour palettes and share provider after a package rename, and keeps Samsung Cloud sync from crashing on Samsung phones. |  |
| [Finger drawing](#finger-drawing) | Turns off "S Pen only" by default (once, at first start), so fingers can draw and scroll. Without it, the app assumes an S Pen and ignores finger input in notes. |  |
| [Folder sync](#folder-sync) | Experimental. Syncs notes with other devices through a shared folder (for example one kept in sync by Syncthing): "Sync now" in the Local backup menu, and automatically each time the app opens. |  |
| [Hide Samsung account features](#hide-samsung-account-features) | Hides Samsung Cloud sync, sign-in, sharing, Galaxy AI and note locking. |  |
| [Hide camera](#hide-camera) | Removes Insert > Camera from the editor. |  |
| [Manifest compatibility](#manifest-compatibility) | Makes One UI-only libraries optional (otherwise the install fails), gives foreground services a type (Android 14+ crashes without one) and drops multiArch. |  |
| [Note fonts](#note-fonts) | Adds a Font button to the text toolbar: system fonts for note text, and your own .ttf/.otf fonts imported into the app. |  |
| [Pen button actions](#pen-button-actions) | Lets the pen's two buttons run actions (pen, eraser, undo, colour picker, page up/down...) with single, double and long press. Set up in Settings > Pen button actions. Works with pens whose buttons send key presses (the Redmi Smart Pen sends Page Up / Page Down). | • Upper button key code<br>• Lower button key code<br>• Pen device name |
| [Samsung account sign-in](#samsung-account-sign-in) | Signs in to your Samsung account on Samsung's web page to sync with Samsung Cloud, also on Samsung phones, where the Samsung Account app doesn't serve a patched Notes. |  |
| [Samsung framework compatibility](#samsung-framework-compatibility) | Adds stand-ins for One UI framework classes and redirects calls to One UI-only methods and fields, so the app runs on non-Samsung Android. |  |
| [System file picker](#system-file-picker) | Opens the system file picker, which also lists the other file managers, wherever Notes needs Samsung My Files: Insert PDF, audio and text files, Import notes, Save as file and export. |  |
| [Treat as pen device](#treat-as-pen-device) | Turns on the app's pen features (pen toolbar, hover) on a device with an active pen that isn't a Samsung S Pen. Leave it off on devices without an active pen. |  |
| [Turn off Samsung cloud components](#turn-off-samsung-cloud-components) | Turns off the Samsung account, cloud sync, push and co-editing services. Samsung Cloud sync stops working. |  |
| [Turn off telemetry](#turn-off-telemetry) | Turns off Samsung Analytics, crash reports, usage surveys and marketing uploads, the Play review prompt, Google Meet sharing and Google Sign-In, and starts Firebase only if Samsung sync uses it. |  |

</details>

<!-- PATCHES_END -->

## Author

Jibon Krishna Joy, [GitHub](https://github.com/jibon-k)

These patches are for use with Morphe, and they are not made by or affiliated with the Morphe project or Samsung. No Samsung code is included, because the patches change an APK you provide.
