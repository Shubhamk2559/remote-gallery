# Remote Gallery
1. Relay: deploy `relay/` on Render or Koyeb (`npm install`, `npm start`). URL: wss://your-app.example
2. APK: push this folder to GitHub, open Actions > APK, download the `apk` artifact.
   Local alternative (JDK 17, Android SDK, Gradle 8.9): `gradle :app:assembleRelease`
3. Phone B: enter relay URL > Create pairing QR. Phone A: scan it. Phone B: tap Approve.

Test: deny permissions; browse, search, play, download; Stop from the notification mid-transfer; turn network off and on.
The release APK is debug-signed (sideload testing only). Use your own keystore before distributing.

## Deploying the relay
Render: new Web Service, root `relay`, Docker runtime, health check `/health`. TLS is provided by Render; use the `wss://` form of its URL.

## Using it
Long-press items to select several, then Save. A pairing code expires after 5 minutes unless approved; a one-time session ends after 1 hour. "Always allow" trusts one device for 30 days; sharing must stay on, and "Forget trusted device" removes it.

## Security limitations
- One shared AES-256-GCM key per session, carried in the QR: anyone who sees it can request access (B must still approve). No forward secrecy.
- Device A is identified only by its self-reported model name. There is no persistent device identity or paired-device list.
- The relay sees IP addresses, timing and sizes, not content.
- Viewed media stays in A's app cache until overwritten or cleared.

## Testing report
| Check | Result |
|---|---|
| `node --check relay/server.js` | Run locally, passed |
| Relay health check, unit tests, APK build, signature | In the CI workflow, not yet run |
| Two-device flow, permissions, reconnect | Not tested |

## Not implemented
Resume after app restart or disconnect (only timed-out chunks are retried), list pagination (5,000 cap), streaming playback, background download manager, settings and device screens.
