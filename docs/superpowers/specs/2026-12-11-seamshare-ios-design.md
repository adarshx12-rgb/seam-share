# SeamShare for iPhone: design (draft)

Date: 2026-12-11. Status: planned, to start once the Android build is
ready. The owner has no Mac and no iPhone of their own, but can borrow a
friend's iPhone at that point, and requires that an Android phone and an
iPhone can share with each other in both directions. Building will use a
cloud Mac (GitHub Actions for compiling, a rented Mac for simulator work);
how the app gets onto the friend's iPhone (Apple's paid programme with
TestFlight, or a free Apple ID with 7-day sideloading from Windows) is
decided when work starts. The questions at the end stay open until then. The cosmos look and the
text-selection menu entry described here carry over to the Android app. This is a separate app from the Android one, built after the
Android build works. It speaks the same wire protocol, so an iPhone and an
Android phone can share with each other.

## What the owner asked for

1. A sharing app in its own right, not a wallpaper.
2. After selecting or copying text, a SeamShare portal option appears beside
   Copy / Select All. Tapping it shows the branch of nearby devices; one more
   tap sends.
3. To convert or otherwise work on a file, the user taps the tools button at
   the branch node and the app opens.
4. The app itself looks like empty space: a cosmos with particles drifting
   about, moving the way they do in the owner's reference video
   (`C:\Users\ADARSH\Downloads\Telegram Desktop\video_2026-12-11_13-49-48.mp4`).
   Received files appear in that space and the user can open, save or delete
   them.

## What iOS allows, and what that changes

iOS is much stricter than Android about what one app may do inside another.
These are platform rules, not choices.

| Wish | iOS rule | What we build instead |
|---|---|---|
| Portal option beside Copy / Select All in any app | An app cannot add its own item to another app's text menu. | The system `Share…` item in that same menu opens the share sheet; SeamShare is in it (and can be pinned first). Tapping it shows the portal and branch. So: select, `Share…`, SeamShare, tap a device. |
| A faster path for copied text | An app may be run from a Shortcut, Back Tap, the Action Button or a Control Centre button. | A `Send clipboard` action: copy, then double-tap the back of the phone (or press the Action Button) and the portal sheet opens with the clipboard as the card. |
| Floating orb over other apps | Not possible on iOS. | None. The share sheet and the `Send clipboard` action replace it. |
| Receive without opening the app | A backgrounded app is suspended and cannot listen on the network. | v1 receives only while SeamShare is open on the receiving iPhone. Waking it from the background needs Apple push notifications, which means a paid developer account and a small server; that is a later step. |
| Tools button opens the app from the share sheet | A share extension may not reliably open its own app. | Tools that are quick (image compress and convert, PDF merge, zip) run inside the share sheet itself; video compression shows `Open SeamShare to finish` and continues in the app. |

## How it works

- **Share sheet extension.** Appears for text, links, images, videos and any
  file. Shows the card, portals for trusted devices, the `New device` branch
  and the `Tools` node, the same model as the Android Stage. One tap on a
  portal sends and closes the sheet. Large videos are handed to the main app
  to send, because extensions have a small memory limit.
- **Send clipboard action.** An App Intent exposed to Shortcuts, Back Tap,
  the Action Button and Control Centre.
- **The app (cosmos).** Full-screen dark space with drifting particles.
  Items sent and received float in it as objects, newest nearest the centre.
  Tap an item: Open, Save (Photos or Files), Delete, Send again. This is the
  iPhone's Shelf. While this screen is open the phone is discoverable and
  receives; an arriving item enters through a portal.
- **Tools.** The same list as Android. On iPhone these use the system's own
  PDF, image and video frameworks, so no extra libraries.
- **Trust.** Identical to Android: trusted list, branch view for new
  devices, `Just this once` / `Always trust` / `Block`, `Visible to new
  devices`.
- **Under the hood.** Swift and SwiftUI. Bonjour service `_seamshare._tcp`,
  HTTP `POST /pair` and `POST /send`, P-256 key agreement and HMAC-SHA256
  signatures exactly as in the Android `:core` module. Minimum iOS 17.

## The cosmos look

The reference video has not been analysed yet; the owner said visual design
comes after the build works. At that stage frames will be pulled from the
video and the particle motion matched. Unless the owner says otherwise the
same cosmos becomes the look of the Android app's Stage and Shelf too, so
both platforms feel like one product.

## Questions for the owner

1. **Is there a Mac to build on?** iPhone apps can only be compiled with
   Xcode on macOS, and this project's machine is Windows. Without a Mac the
   route is a cloud Mac build (GitHub Actions) plus Apple's paid developer
   programme (about $99 a year) to install through TestFlight.
2. **Is "receives only while the app is open" acceptable for the first
   iPhone version?** The alternative needs the paid programme and a small
   always-on server for push notifications.
