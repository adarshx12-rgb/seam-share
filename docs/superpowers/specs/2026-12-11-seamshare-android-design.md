# SeamShare: design (v1, Android phone to phone)

Date: 2026-12-11 (approved by the owner the same day).

Status: built, awaiting the two-phone check (docs/manual-checklist.md)

## Intent

Sharing something between two nearby devices should feel like the Iron Man
workshop scene: grab a thing, throw it, and it appears on the other screen.
No opening a site, no picking from a share list, no accepting dialogs every
time. The owner has two Android phones and wants phone to phone to feel this
way first; computers come later.

## Goals

- Send text, links, images, videos and any file between two Android phones on
  the same Wi-Fi.
- From inside any app: one tap on a floating orb, one upward fling, done.
- The receiving phone shows the item arriving through a portal without the
  user opening anything.
- Both phones keep a visible shelf of what was sent and received.
- A hologram look (dark glass, cyan line art, portal ring) at a decent first
  pass. Visual refinement is a later round.

## Non-goals for v1

- Desktop / laptop app (planned next; the wire protocol is chosen to make it easy).
- iPhone.
- Sharing across different networks or over the internet.
- Live wallpaper. The owner said the medium need not be a wallpaper.
- Resuming interrupted transfers.
- Play Store release. The app is installed directly onto the two phones.

## Anti-goals

- Anyone on the same Wi-Fi being able to drop content onto the phone unasked.
- Needing to open the app, or keep it open, in order to receive.
- A per-transfer "accept?" prompt between phones that already know each other.

## Constraints (from Android)

- Only the focused foreground app can read the clipboard (Android 10+). A
  background service or wallpaper cannot. So the clipboard is read only after
  the user taps the orb, by a screen that has focus.
- A wallpaper cannot capture drags; the launcher gets them too. This is why
  the orb and overlay replaced the wallpaper idea.
- Background work needs a foreground service with a permanent notification.
- Some phone makers kill background services aggressively; onboarding must
  ask for the battery-optimisation exemption.
- The build machine (Windows 11) has no JDK, Android SDK or adb yet.

## Approaches considered

1. **Native Android, Kotlin + Jetpack Compose (chosen).** The hard parts are
   all Android-specific: floating overlay, foreground service, clipboard
   rules, local network discovery. Native reaches them directly.
2. **Flutter.** One codebase that could later cover desktop, but every hard
   part above would still be written natively behind plugins, and overlay
   windows in Flutter are awkward. More moving parts for no v1 gain.
3. **Browser web app.** Rejected by the owner: having to open a site removes
   the convenience, and it cannot receive in the background.

The owner chose "a real app" and the orb interaction; the Kotlin/Compose
choice is the designer's call.

## How it works

### Pieces

- **Onboarding screen.** Opened once from the app icon. Names the device
  (defaults to the phone model), asks for: draw over other apps,
  notifications, battery-optimisation exemption. Has an on/off switch for the
  whole thing.
- **Background service.** Runs while SeamShare is on. Owns discovery, the
  receiving server, the orb, and the arrival overlay. Its notification has a
  "Turn off" action.
- **Orb.** A small glowing circle in an overlay window, draggable, snaps to
  the left or right screen edge, remembers its position. Dims when no other
  SeamShare device is on the network. Tap opens the Stage.
- **Stage.** A full-screen see-through activity over whatever app was open.
  Launched by the orb tap (allowed from the background because the app holds
  the overlay permission). Because it has focus, it may read the clipboard.
- **Arrival overlay.** A non-focusable overlay the service shows when
  something is received.
- **Shelf.** The history list, shown inside the Stage.

### Sending

```
        ◯ Pixel 7            <- portal(s) for nearby phones
      (  portal  )

   ┌────────────────────┐
   │ "meet at 6, gate 2"│    <- card: what is on the clipboard
   └────────────────────┘
          ↑ fling

   [ + Files ]   [ Shelf ]
```

1. User copies something, or doesn't, and taps the orb.
2. Stage opens. If the clipboard holds text, a link or an image, it appears
   as a card. "+ Files" opens the system picker (photos, videos, any files,
   multi-select); the picked items become a card (a stack if several).
3. Trusted phones that are nearby appear as portals along the top. With one
   there is one portal and any upward fling sends to it. With several, the
   card goes to the portal closest to the fling direction. A "New device"
   node opens the branch view for phones not yet trusted (see Trust).
4. On fling the card flies into the portal, the portal shows progress for
   large items, then the Stage closes itself. Tapping outside or pressing
   Back closes the Stage without sending.
5. SeamShare is also in Android's Share menu: sharing from any app opens the
   Stage with that item already loaded as the card.

### Receiving

1. The service accepts the transfer from a trusted (or just-allowed) phone.
2. If the screen is on and unlocked: a portal opens at the top of the screen
   over the current app and the item drops out as a card.
   - Text: shown on the card and copied to the clipboard automatically.
   - Link: card with Open and Copy; copied automatically.
   - Image / video: thumbnail card, tap opens it. Saved to the gallery under
     `Pictures/SeamShare` or `Movies/SeamShare`.
   - Other files: name and size card, tap opens it. Saved to
     `Download/SeamShare`.
   The card leaves after about 6 seconds, or when swiped away.
3. If the screen is off or locked: a normal notification instead, with the
   same tap actions.
4. Every item lands on the Shelf either way.

### Shelf

The last 50 items sent and received, newest first, each marked with direction
and the other phone's name. Tap: open or copy. Long-press: send again, or
delete. Deleting from the Shelf does not delete saved files.

### Trust

Decided by the owner: trusted devices are one fling; new devices are reached
through a branch view and need an Allow on both phones.

- Both phones must have SeamShare installed and switched on.
- **Trusted devices.** Each phone keeps a trusted list. Trusted phones show
  as portals on the Stage and transfers between them need no prompt. The
  list is managed in onboarding/settings (remove a device at any time).
- **New devices.** Tapping the portal area's "New device" node grows a
  tree-branch view: lines branching out from the portal to every untrusted
  SeamShare phone on the network. Tapping a branch end sends a request.
  - The sender confirms "Share with <name>?" and the receiver sees
    "Allow <name> to share with this phone?".
  - The receiver's choices: **Just this once**, **Always trust**, **Block**.
    "Always trust" adds each phone to the other's trusted list. "Just this
    once" accepts only the item being sent. Block is remembered and silences
    that device from then on.
  - Nothing is transferred, not even a preview of the content, until the
    receiver allows.
- **Office protection (designer's additions).** A "Visible to new devices"
  switch (on by default) hides the phone from other people's branch view
  when off; trusted devices still work. An unknown device may raise at most
  one request prompt per minute; further requests are dropped.
- Requests from blocked devices, and sends from devices that are neither
  trusted nor just allowed, are refused.

### Tools (added by the owner on 2026-12-11)

The owner's intent: converting, compressing and merging files should not need
a website. It happens on the Stage, in one tap, and the result can be flung
straight to another phone.

- A `Tools` node sits on the Stage's portal row next to `New device`. It is
  lit only when the card holds files a tool can work on. Tapping it grows a
  branch with one end per tool that fits the card.
- Tapping a tool runs it on the phone (nothing is uploaded anywhere) and the
  card becomes the result, showing the new name and the size before and
  after. The user then flings as usual. So: tap `Tools`, tap the tool, fling.
- A `Save` button appears for a result card, to keep it on this phone
  without sending (same folders as received items).
- Tools in v1:
  - Images: `Compress`, `To JPEG`, `To PNG`, `To PDF` (several images become
    one PDF, one per page).
  - PDFs: `Merge PDF` (two or more PDFs, or PDFs mixed with images, in card
    order), `Shrink PDF` (one PDF; pages are re-saved as images, so text is
    no longer selectable — the tool says so).
  - Videos: `Compress video` (720p).
  - Any files: `Zip`.
- Not in v1: Word / Excel / PowerPoint to PDF and back (needs a server or a
  very large library), reordering pages, splitting PDFs, password-protected
  PDFs, choosing quality levels.
- Placement is the designer's reading of "a button at the node": it is on
  the main portal row rather than inside the `New device` branch, so it also
  works when sending to trusted phones. Visual treatment is deferred with the
  rest of the design pass.

### Under the hood

- **Discovery:** each phone advertises and browses the mDNS service
  `_seamshare._tcp` (Android NSD), with its device id, name and protocol
  version. Devices are identified by a random id generated at install.
- **Transfer:** each phone runs a small HTTP server (Ktor) on a random port,
  bound to the Wi-Fi interface.
  - `POST /pair`: sender's id and name; answered after the receiver
    chooses once / always / block. A shared secret is generated here; it is
    kept for "always" and discarded after the single item for "once".
  - `POST /send`: item metadata (kind, name, size, mime type) plus the body
    streamed straight to disk; text and links travel as a small JSON body.
    Every request carries a signature made with the pair's shared secret.
  HTTP was chosen so a desktop app can speak the same protocol later.
- **Storage:** trusted and blocked devices and Shelf entries in a small local database
  (Room). Received files written through MediaStore.
- **Android versions:** minimum Android 10 (API 29), targeting the current
  release.

## Known limits accepted for v1

- Requests are authenticated but the content is not encrypted in transit.
  Acceptable on a home Wi-Fi; encryption is a follow-up before any wider use.
- A dropped connection mid-transfer fails that item; the sender sees a failed
  state on the Shelf and can send again.
- Some public or office Wi-Fi networks block devices from seeing each other;
  SeamShare will show no portals there.

## Testing

- Protocol and transfer logic are plain Kotlin with unit tests that run two
  endpoints against each other on one machine (pairing, signature refusal,
  text, large file streaming, interrupted transfer).
- Shelf and trust storage have unit tests.
- Overlay, clipboard, discovery and animations are checked by hand on the two
  phones against a written checklist in the repo.

## Left to the builder

- Module and package layout; Gradle setup; installing JDK, Android SDK and
  adb on the Windows machine.
- Exact foreground-service type and the permission list per Android version.
- Signature scheme details (HMAC over metadata is sufficient).
- Animation implementation (Compose Canvas suggested) and exact timings.
- Handling of the arrival overlay when several items arrive close together
  (a stacked card is fine).

## Designer's calls for the owner to check

1. Received content shows in an overlay over any app, plus the Shelf, instead
   of on a wallpaper.
2. v1 is phone to phone only; the computer app is the next project.
3. Received text and links are copied to the clipboard automatically.
4. Trust follows the owner's model (trusted list, branch view, Allow on both
   phones). Added by the designer: "Just this once" vs "Always trust", the
   "Visible to new devices" switch, and the one-prompt-per-minute limit.
5. Native Kotlin/Compose; minimum Android 10.
6. SeamShare also appears in the Android Share menu.
7. No encryption of content in v1.
