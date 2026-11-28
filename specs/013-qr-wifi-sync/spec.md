# Spec 013: Share by code, Wi-Fi sync and groups

**Plan for Dustin:** `plan/qr-wifi-sync/plan.md` in the project files (diagrams and screenshots).
**Builds on:** [spec 011, share by tap](../011-share-by-tap/spec.md). Applies only to "this phone only".

## User stories

- **US1 Pair by code.** Dustin shares a list by showing a QR code; Alex scans it with "scan code"
  and joins over the Wi-Fi they share. Same invite, tiles and answers as a tap.
- **US2 Wi-Fi sync.** Paired phones on the same Wi-Fi catch up by themselves, with the app open or
  closed.
- **US3 Paired phones.** Settings › paired phones lists each paired phone, its groups and last sync,
  with **unpair**; and each group with its lists and members.
- **US4 Groups.** A group is a set of people sharing several lists. Sharing any list in it invites
  to all of it; a list put in the group later reaches every member by itself.

## Requirements

- **FR-1301** The code holds the sharer's Ed25519 and X25519 public keys, a 128-bit one-time secret
  and its private IPv4 address and port. A new code for every connection tried, and every 5 minutes.
- **FR-1302** The secret is mixed into the Noise XX prologue; the scanner accepts only the keys in
  the code. A mismatch on either side ends the session before anything about a list is sent.
- **FR-1303** Tiles appear on both phones as an optional check; the sharer still confirms "add …".
- **FR-1304** The scanner connects only to private (site-local or link-local) addresses.
- **FR-1305** On Wi-Fi, both sides drop any phone that isn't a saved peer right after the handshake;
  the answering phone sends no name until it knows the other. Wi-Fi never carries a new share.
- **FR-1306** Unpair deletes the peer's keys and removes it from lists and groups this phone started.
- **FR-1307** Background: WorkManager, unmetered Wi-Fi, battery not low, on shared wall-clock slots
  every 15 minutes, 90 seconds each; nothing scheduled without a peer and a shared list.
- **FR-1308** Records keep their hybrid clocks and signatures (spec 011 FR-805); transport uses
  Noise counter nonces; replayed sessions fail at the handshake.
- **FR-1309** Keys stay sealed by the Android Keystore (spec 011 FR-801).
- **FR-1310** A list's starter puts it in a group with a signed tag; the tag only counts from the
  list's starter. Members already in the group are added to the list.
- **FR-1311** A sync sends lists the other phone lacks when both are in them; a phone adopts such a
  list only when its signed roster holds both phones.
- **FR-1312** The group's starter may remove people from any list in the group.

## Tasks

- [x] Q001 `LinkMode`, `PairingCode`, framed streams, `WifiSlots` in `:core:share`, with tests
- [x] Q002 Unpair (`ShareStore.deletePeer`, `ShareEngine.unpair`)
- [x] Q003 Groups: tag, `groups()`, `addToGroup`, `removeFromGroup`, group invites, adopting lists
- [x] Q004 `CodePairing`, `WifiSync` (NSD), `WifiSyncScheduler` and worker
- [x] Q005 Pages: share by code, scan code, group step, put in a group, paired phones; menu entries
- [x] Q006 Screenshot tests, light and dark (`CodePairingScreenshotTest`)
- [ ] Q007 Measure NSD discovery and background slots under Doze on two real phones

![Pairing](diagram_pairing.png)
![Security](diagram_security.png)
![Background](diagram_background.png)
![Groups](diagram_groups.png)
