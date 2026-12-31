# Android + cloud integration: audit and plan

Audited at `2aa5813` on `development` (31 Dec 2026). `main` is not modified.

## Audit

**Android** (four files in `app/src/main/java/rga`, Compose, ZXing, OkHttp; minSdk 29, targetSdk 35)
- Works by source reading only: live relay pairing by QR, owner approval, browse, thumbnails, download, foreground sharing service.
- No navigation, ViewModels, WorkManager, Coil or Media3. UI is one screen plus a grid.
- Shares the whole media library (first 5,000 items); no album selection.
- The pairing QR carries the session AES key. It must not become the reusable group invitation.
- Not connected to `cloud/`. Never verified on a real device.

**Backend** (`cloud/`, Node, SQLite)
- Present: signed requests with replay check, join/approve/remove, invite rotation, per-viewer grants, resumable hashed upload, cursor paging, Range, quota.
- Found and fixed in this stage: any public key type was accepted (now P-256 only); members could not leave; no way to hand a gallery key to a viewer; media only on local disk.
- Still open: replay nonces are in memory (a restart reopens a 2 minute window); rate limit is shared behind a proxy; SQLite needs a persistent, backed-up disk; no retention policy; setup secret can create more than one group.

An earlier note, `docs/DEVELOPMENT_AUDIT.md` (commit `3d83af8`), was removed by a later ZIP upload. Uploading ZIPs over the branch can silently delete work.

## Design

- **Group:** "NURTURE" is a display name. Joining needs the random invite, then owner approval. Viewing needs a separate grant from each source device.
- **Invitation QR (planned):** `rgc1|<https server>|<invite>|<owner fingerprint>`. No key material.
- **Identity:** P-256 signing key per device (Android Keystore). Separate P-256 key-agreement key; minSdk 29 has no Keystore ECDH, so store it encrypted by a Keystore AES key.
- **Media:** AES-256-GCM, 256 KiB chunks (`CloudCrypto.kt`). Thumbnail and original are separate objects. Names, dates and albums go in encrypted `meta`.
- **Key exchange:** the source device wraps its gallery key to each approved viewer and signs it. Both people compare the key fingerprint at approval, otherwise a malicious server could swap public keys.
- **Revocation:** the server blocks access at once. It cannot erase keys or files the viewer already has. New uploads need a new key epoch.
- **Recovery:** none yet. Uninstalling a source device loses its gallery key. Do not use as the only copy.

## Stages

| # | Stage | State |
|---|---|---|
| 1 | Audit and plan | Done |
| 2 | S3-compatible storage, backend fixes and tests | Done; not run against a real provider |
| 3 | Media encryption, key wrapping, signed API client, resumable upload | Done as a library; not used by the app yet |
| 4 | Keystore keys, invitation QR, join/approve/devices screens | Written; Android build not yet run |
| 5 | Album and media selection, permissions incl. selected-photo access | Written; Android build not yet run |
| 6 | WorkManager sync: thumbnail first, encrypted metadata, pause/resume/cancel, history, notification | Engine tested; worker not yet built or run |
| 7 | Cloud gallery: Coil, Media3 with a decrypting data source, downloads, offline cache | Listing and download logic tested; screens not yet built or run |
| 8 | Five-tab UI and dashboard | Written; Android build not yet run |
| 9 | Key rotation, recovery, retention, backups | Pending |
| 10 | Two-device acceptance test on real phones | Pending |

Stages 4 to 8 are not complete until GitHub Actions builds them and they are tried on a phone.

## Known limitations of stages 4 to 8
- Revoking one viewer blocks server access but does not rotate the gallery key. Stopping sharing does create a new key.
- Downloads and cached previews are unencrypted in app-private storage.
- Automatic sync runs at most every 15 minutes, needs battery not low, and may be delayed by Android.
- Each file needs about twice its size in free space while it is encrypted.
- Files deleted on the phone stay in the cloud; only unticking removes them.
- Fingerprint comparison relies on the two people actually comparing.
- No automated tests for WorkManager scheduling, Keystore, permission dialogs or Compose screens.
- The live phone-to-phone mode is kept under Settings.
