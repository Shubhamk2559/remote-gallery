# Development branch audit

Base branch: `main`
Audit target: existing Android app and relay source.

## Current implementation verified in source

- Android app uses Kotlin and Jetpack Compose.
- QR scanning uses JourneyApps ZXing (`ScanContract` / `ScanOptions`).
- Pairing payload is currently `wss://relay|room|AES-key`.
- The AES-GCM key is embedded in the QR/pairing string. This is not suitable for a reusable group invitation.
- The relay currently supports one host and one guest per room.
- The relay forwards encrypted WebSocket frames; it has no persistent device/group database or media object storage.
- Media listing is capped at 5,000 items and is requested from the source phone over a live connection.
- There is no WorkManager sync engine, cloud media index, object storage integration, or offline cloud gallery.
- The current gallery requests thumbnails over the live connection and downloads full media before display/playback.

## Safety and architecture decisions for the next implementation

1. Keep `main` unchanged; all work happens on `development`.
2. A group label such as NURTURE is an identifier only, never a password or encryption key.
3. Use per-device identity keys and explicit approval on every source device.
4. Separate the signaling relay from durable media storage and metadata APIs.
5. Use durable object storage, authenticated short-lived transfer URLs, quota controls, and backups. Do not use ephemeral container disk for user media.
6. Use Android WorkManager for resumable, incremental sync, respecting Android background execution limits and the device owner's selected media scope.
7. Device A may browse only media already synced and authorized. A source device that has never uploaded a new item cannot make that item available while offline.
8. Do not claim end-to-end encryption unless client-side encryption, key exchange, key rotation, and recovery have been implemented and tested.

## Required verification

- Run the existing GitHub Actions APK workflow before changing application code.
- Test QR scan and pairing on two physical Android devices.
- Add automated tests for group membership, invitation expiry/revocation, device approval, upload resume, content hashes, pagination, and authorization boundaries.
- Verify debug/release APK signatures and inspect requested Android permissions.

## Current status

This document is an audit and implementation plan only. It does not claim that cloud sync, permanent groups, multi-device access, or offline gallery access have been implemented.
