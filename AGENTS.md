# AGENTS.md

Guidelines for coding agents working in this repository.

## Project Structure

- `app/` — Android application (`dev.local.permissiontester`, Kotlin + Jetpack Compose, `minSdk = 23`, `targetSdk = 36`).
  - `MainActivity.kt` — UI entry point, permission requests, file/media pickers, and local report export.
  - `Checks.kt` — Runtime permission, file/media URI, and notification-listener status checks (`collectPermissionResults`).
  - `Records.kt` — Readers and gzip + AES-GCM packet packers for call logs, SMS, contacts, location, notifications, and selected files.
  - `Live.kt` — Pairing link parser (`parsePairing`), viewer verification, and live sharing controls (`LivePanel`).
  - `PairingStore.kt` — `SharedPreferences`-backed storage for approved permanent pairings and resource sharing preferences, plus `SyncUiState` `StateFlow`.
  - `SyncService.kt` — Foreground `dataSync` service that monitors network connectivity (`ConnectivityManager.NetworkCallback`) and syncs snapshots and approved resource feeds whenever online.
  - `BootReceiver.kt` — Restarts `SyncService` on `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` when a permanent pairing is saved.
- `dashboard/` — Next.js (Pages Router, TypeScript/ESM) viewer dashboard.
  - `lib/auth.mjs` — Firebase ID token verification, HMAC session/permanent token issuance & verification (`PERMANENT_EXPIRY = 9999999999999`), and Pusher/TURN connection config.
  - `lib/session.ts` — Room creation, joining, WebRTC signaling helpers, and `localStorage` persistence for paired devices.
  - `lib/packet.mjs` — AES-GCM decryption and schema validation for snapshots, gzipped record chunks, and one-off items.
  - `pages/api/session.js` & `pages/api/report.js` — Stateless API endpoints that authenticate callers and forward encrypted payloads over Pusher.
  - `pages/index.tsx` & `components/Room.tsx` — Admin sign-in UI, device list, and live/offline device data views.

## Environment & Commands

### Android (`app/`)
Load the local toolchain before running Gradle:
```bash
source .tools/env
```

- Run unit tests:
  ```bash
  source .tools/env && gradle test --offline
  ```
- Build APKs (`personal` and `debug`):
  ```bash
  source .tools/env && gradle assemblePersonal assembleDebug --offline
  ```
- Output APKs are written under `app/build/outputs/apk/`.

### Dashboard (`dashboard/`)
- Run unit tests:
  ```bash
  node dashboard/test.mjs
  ```
- Typecheck and production build:
  ```bash
  cd dashboard && npx tsc --noEmit && npm run build
  ```

## Conventions & Constraints

- **End-to-end encryption**: AES-GCM keys are generated on the client and carried in the URL fragment (`#...`). Never store or log decryption keys or plaintext device data on the server.
- **Explicit user consent**: Device data is only collected and synced after the phone owner grants Android permissions and explicitly approves pairing and resource toggles. Preserve revocation controls on both Android (`SyncService.stop`) and the dashboard (`Unpair device`).
- **Build variants**: `app/build.gradle.kts` defines `basic` (`BuildConfig.BASIC = true`, excluding `READ_CALL_LOG` and `READ_SMS`) and `personal`/`debug` (`BuildConfig.BASIC = false`). Keep both variants compiling and passing tests.
- **Testing**: Always run `node dashboard/test.mjs`, `cd dashboard && npx tsc --noEmit`, and `source .tools/env && gradle test --offline` after changes.
