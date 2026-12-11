# SeamShare: two-phone checklist

This is the hands-on check for SeamShare v1. You need two Android phones, called **A** and **B** here, and a Windows PC with the project built. Tick each box as it passes. If a check fails, write what you saw under it.

The automated tests cover the rules, but nobody has run the app on a real phone yet. So this list is the first real test.

## Setup

1. **USB debugging.** On each phone, open Settings → About phone and tap *Build number* seven times. Then go to Settings → System → Developer options and turn on *USB debugging*. Plug the phone into the PC and accept the "Allow USB debugging?" question on the phone.
2. **Find the phones.** In a terminal in the project folder, run `adb devices`. Each phone shows as a serial number followed by `device`.
3. **Same Wi-Fi.** Connect both phones to the same Wi-Fi network. A guest network often blocks phones from seeing each other, so use the main one.
4. **Build and install.** Build with `.\gradlew.bat :app:assembleDebug`, then install on each phone:
   `adb -s <serial> install -r app\build\outputs\apk\debug\app-debug.apk`
5. **Permissions.** Open SeamShare on each phone and:
   - give each phone a **different** device name and tap *Save* (one check further down uses the same name on purpose);
   - allow *Draw over other apps*, *Notifications* and *Battery optimisation off*;
   - on Android 17 phones, also allow *Local network*;
   - turn on *SeamShare is on*.
6. **Logs (optional).** Run `adb -s <serial> logcat -s SeamShare SeamService SeamDiscovery SeamStage SeamPrompt SeamArrival` to see what the app is doing. The logs never show what you copied or sent.

## Task 7: storage, discovery and the background service

- [ ] Within 10 seconds, each phone's *Nearby* list shows the other.
- [ ] The notification "SeamShare is on" appears, with a *Turn off* action.
- [ ] Rename one phone and tap *Save*: the other phone's list shows the new name.
- [ ] Turn *Visible to new devices* off on one phone: the other shows it as `(hidden)`.
- [ ] Turn Wi-Fi off on A: within 30 seconds A leaves B's list. Turn it back on: A comes back.
- [ ] Tap *Turn off* in A's notification: the notification goes, A's switch shows off, and B's list empties.
- [ ] Turn A on again, then restart A **without opening the app**: the notification comes back after you unlock.
- [ ] Open the app twice, or flip the switch quickly: there is still only one notification, and nothing crashes.
- [ ] If you have one, test on a phone with Android 10–13 as well as one with Android 14 or newer. They find each other in different ways.
- [ ] On an Android 10–13 phone, flip *Visible to new devices* quickly several times: the other phone shows it again within about 15 seconds.
- [ ] Join a Wi-Fi that has no internet while mobile data is on: the phones still list each other, and sending works.
- [ ] `adb shell bmgr backupnow dev.seamshare` says the app is not eligible for backup, or that nothing was backed up.
- [ ] After `adb install -r` of a new build with SeamShare on, the "SeamShare is on" notification comes back without opening the app.

## Task 8: saving what arrives, clipboard and notifications

Send from A to B with the Stage (see Task 10 for how). Lock B first (screen off).

- [ ] Send a text, then a link, then a file whose name has a space in it. B shows **three** notifications, each starting `From <A's name>`.
- [ ] Unlock B and paste into any text field: you get the link (the last text item that arrived).
- [ ] In the Files app, the file is in `Download/SeamShare` with exactly the same size as on A, and nowhere else.
- [ ] Lock B again, send a link again and tap its notification: the browser opens it after you unlock.
- [ ] Send with B unlocked and in use: no notification appears, and the clipboard is still set.
- [ ] Rename A and send again: B's *Trusted devices* list shows the new name.

## Task 9: the orb

- [ ] The orb floats over the home screen, and over another app once you open one.
- [ ] Touches next to the orb reach the app underneath. Typing in another app works normally, and the orb never takes the keyboard.
- [ ] Drag the orb across the middle and let go: it glides to the nearer edge. It cannot go under the status bar or the navigation bar.
- [ ] Turn SeamShare off and on: the orb comes back at the same edge and height.
- [ ] Rotate the phone both ways: the orb stays fully on screen, clear of the bars.
- [ ] With the other phone's SeamShare on, the orb pulses slowly (about every 2 seconds). Turn the other phone's SeamShare off: within 30 seconds the orb dims and stops pulsing.
- [ ] With `adb logcat -s SeamShare` running, a tap prints `orb tap` and a drag prints nothing.
- [ ] With TalkBack on, the orb reads "SeamShare", and a double-tap opens the Stage.
- [ ] Open and close the Stage about 10 times: the orb comes back every time.

## Task 10: the Stage, the card and sending

Pair A and B first with *Always trust* (see Task 11).

- [ ] Copy a sentence in any app, then tap the orb. The Stage opens over that app with the sentence on the card. Fling the card up into B's portal: the Stage closes, and pasting on B gives the sentence.
- [ ] Copy a web address, then tap the orb: B receives it as a link (it opens in the browser).
- [ ] Clear the clipboard, then tap the orb: the hint `Copy something or add files` shows, and `+ Files` still works.
- [ ] `+ Files` with three photos: three files arrive in `Pictures/SeamShare` on B.
- [ ] A video over 300 MB: the portal ring fills as it goes, and the file arrives with the same size.
- [ ] In the gallery, Share → SeamShare: the Stage opens with that photo (and its thumbnail) on the card.
- [ ] A slow drag, or a drag downwards, springs back and sends nothing.
- [ ] Back, and a tap on the dark area around the card, close the Stage without sending. The orb comes back.
- [ ] Turn off B's Wi-Fi in the middle of a big video: A's Stage flashes red and closes within about 35 seconds. A's Shelf shows the send as `Failed`, and B has no half-written file.
- [ ] Rotate during a big send: it carries on, and the Stage closes at the end.
- [ ] Press Back during a big send: the file still arrives.
- [ ] Select text in any app: `SeamShare` is in the menu and opens the Stage with that text.
- [ ] With no trusted phone nearby, the Stage says `No trusted phones nearby`.
- [ ] Tap a portal (instead of flinging) with a card ready: the card flies in and is sent.

## Task 11: new devices and the Allow prompt

Clear SeamShare's data on both phones first (Settings → Apps → SeamShare → Storage → Clear storage), then set them up again.

- [ ] A's Stage shows `No trusted phones nearby`.
- [ ] Tap `New device`: B is at the end of a line from the node. Tap it: `Share with <B>?` appears.
- [ ] Tap `Share`: A shows `Waiting for <B>…`. B (unlocked) shows the Allow card at the top, and the keyboard of the app underneath still works. B has received nothing yet.
- [ ] Tap `Just this once` on B: the item arrives. Neither phone lists the other under *Trusted devices*.
- [ ] Try again and tap `Always trust`: both phones list each other. B is now a portal on A, and A on B, and sending either way asks nothing.
- [ ] After clearing data again, tap `Block` on B: A shows `<B> declined`, B lists A as blocked, and further requests from A show nothing on B.
- [ ] Turn *Visible to new devices* off on B (not paired): B leaves A's branch view within 30 seconds.
- [ ] Ignore a request for 60 seconds: A shows `No answer`. Trying again at once shows `<B> declined`, with no prompt on B.
- [ ] With B locked, the request arrives as a notification with the three answers. `Just this once` and `Always trust` ask you to unlock first (Android 12 and newer); `Block` works from the lock screen.
- [ ] Swipe the card or the notification away: A shows `No answer`.
- [ ] Let B's screen time out while the card is up: the question moves to a notification.
- [ ] Take away B's *Draw over other apps* permission: requests come as notifications.
- [ ] With TalkBack on, each end of the branch reads the phone's name and the action "Share".

## Task 12: the arrival card

A sends, B receives.

- [ ] With B unlocked inside another app (a scrolling list, say), send a text: a ring opens at the top of B, and a card shows `From <A>`, the text and `Copied`. It goes away after about 6 seconds, and the app underneath can be scrolled and tapped the whole time.
- [ ] Send a link: the card shows the site, the address, `Open` and `Copy`. `Open` opens the browser, and `Copy` shows `Copied`.
- [ ] Send a photo: a thumbnail appears, then the name. A tap opens it in the gallery.
- [ ] Send three photos as one card: B shows one card with `3 items`, and a tap opens the Shelf.
- [ ] Swipe a card sideways: it goes at once.
- [ ] Lock B and send a text: a notification appears. Unlock B: no card shows.
- [ ] With a card up, press the power button: after unlocking, the card is gone and no notification was added.
- [ ] Send a file type that no app opens (for example `.xyz`) and tap the card: it says `No app can open this`, and nothing crashes.
- [ ] With TalkBack on, an arrival is read out once, as `From <A>: …`.
- [ ] With an Allow prompt up on B, send from a trusted phone: the arrival goes to a notification and does not cover the prompt.

## Task 13: the Shelf

After the transfers above:

- [ ] Open the Shelf on both phones: each lists sent (`↑`, `to <name>`) and received (`↓`, `from <name>`) items, newest first, with the right names, times and file sizes.
- [ ] On B, tap a received text: `Copied`. Paste somewhere: it is exactly that text.
- [ ] Tap a received link: `Copied`, with `Open`. `Open` opens the browser.
- [ ] Tap a received photo or file: it opens in a viewer.
- [ ] Long-press a text row → `Send again`: the Shelf closes, the text is on the card, and flinging it delivers it.
- [ ] Long-press a received photo → `Delete`: the row goes, and the photo is still in the gallery.
- [ ] Turn off A's Wi-Fi and send from B: the row shows `Failed` in red. Long-press → `Send again` puts it back on the card.
- [ ] `Send again` on a sent file that is no longer available says `File no longer available`, and the card stays as it was.
- [ ] Tap the notification of a received text: the Stage opens with the Shelf. Close the Shelf and rotate: it stays closed.
- [ ] With TalkBack on, rows read `Sent` or `Received`, and the actions menu offers `Send again` and `Delete`.

## Task 15: tools on the Stage

- [ ] With nothing on the card, `Tools` is dim and does nothing.
- [ ] Pick three photos → `Tools` → `To PDF`: the card reads `images.pdf` with the sizes. Fling: a 3-page PDF opens on the other phone.
- [ ] A 10 MB photo → `Compress`: a smaller size shows, and the JPEG that arrives opens.
- [ ] A PNG → `To JPEG`: it arrives as a `.jpg`.
- [ ] Two PDFs → `Merge PDF`: `merged.pdf` has every page, in order.
- [ ] One scanned PDF → `Shrink PDF`: it gets smaller, and the caption ends `· pages are now images`.
- [ ] A one-minute 1080p video → `Compress video`: the ring shows progress, and the result plays and is smaller. A video that is already small says `Already small` and keeps the original.
- [ ] An HDR video (most newer phones record HDR) → `Compress video`: the colours of the result look normal, not washed out.
- [ ] A PDF plus a video → only `Zip` is offered. The zip opens with both inside.
- [ ] `Save` puts the result in the right SeamShare folder (Pictures, Movies or Download) and sends nothing. `Save` greys out after `Saved`.
- [ ] Press Back while `Compress video` runs: the tool stops, and the Stage stays open with the original card.
- [ ] Press Home while a tool runs, then come back: the original card is there.
- [ ] While a tool runs, the screen does not turn off by itself.
- [ ] A password-protected PDF in `Merge PDF` shows `PDF is locked`.
- [ ] A HEIC photo → `To JPEG` keeps its orientation. A portrait photo → `Compress` stays upright.
- [ ] On an Android 10–14 phone, share a photo that SeamShare itself saved (gallery → Share → SeamShare): the Stage says `Can't take that file from another app — use + Files`. Sharing several photos where only some are refused keeps the rest and says `Some files couldn't be added — use + Files`.

## Extra checks

- [ ] Swipe SeamShare away from the recent apps, then send to that phone: it still receives.
- [ ] Restart a phone and do not open SeamShare. Send to it: it receives.
- [ ] Give both phones the **same** name: they still pair, and they show as two separate entries.
- [ ] Rename a trusted phone: within 30 seconds the other phone shows the new name.

## Look and feel (first pass)

- [ ] The Stage fades in quickly. Its portal rings turn slowly, the card has clipped corners and a soft cyan glow, and a few faint particles drift behind it.
- [ ] A flung card shrinks and fades into the portal. The lines of `New device` and `Tools` grow out from the node.
- [ ] The settings screen has a dark sky of slowly drifting cyan particles, and all its text is easy to read.
- [ ] With animations turned off (Settings → Accessibility → Remove animations), nothing turns, drifts or pulses, and everything still works.
- [ ] Captions (sizes, notes, the Shelf's details) are in a typewriter-style font and easy to read over any app.

## Known untested on a device

Nobody has checked these on a real phone yet. They are the most likely to go wrong, so give them extra attention:

- The network server (Ktor) on Android 10 (API 29).
- Starting the background service after a restart on Android 16 and 17.
- Finding nearby phones with the *Local network* permission on Android 17 (API 37).
- Opening the Stage from the orb while another app is in front (Android limits apps starting screens from the background).
- Saving received files and tool results into the phone's shared folders (MediaStore).
- `Compress video`.
- `Shrink PDF`.
- HEIC photos.
- Sending a tool's result to another app (the tools' FileProvider links).
- The new look: glow, turning rings, particles, and how smooth they are.
