# Cloud device sync

The dashboard uses the same Firebase web app for Authentication and Firestore. Use the existing public API key and project ID from the dashboard environment. The production project is `permission-tracker-709f3`, with its default Standard database in Delhi (`asia-south2`). The feature works on Spark without Cloud Functions, a service account or paid backups.

## Sign in from any device

1. Sign in with your Firebase email and password on any trusted browser or device.
2. Your paired device list is automatically encrypted client-side (AES-GCM with a PBKDF2-SHA256 key derived from your password and a per-user random salt) and synced to `deviceVaults/{uid}` in Firestore.
3. On reload, the browser keeps you signed in and caches a non-extractable key in IndexedDB. Signing out clears the cached key on that browser while keeping your paired devices safely stored in Firestore.
4. Any previously saved local pairings are migrated automatically to Firestore on your next sign-in (up to five devices). Legacy recovery-code backups (`version: 1`) remain supported.
5. **Note on password resets:** Because encryption happens purely on the client, Firestore never stores your password or decryption key. If you change your Firebase password, enter the previous password when prompted to unlock an existing backup.

Phone reports, records and media stay end-to-end encrypted and are never stored in Firestore. Whenever the phone is online, it pushes fresh encrypted updates live over Pusher (every ~20 seconds).

## Deploy Firestore rules

```sh
npx firebase-tools deploy --only firestore:rules --project permission-tracker-709f3
```

## Verification

Run from the repository root using Node 24. The emulator test uses a demo project, synthetic accounts and the repository's `firestore.rules`. It requires a Java runtime supported by the Firebase CLI.

```sh
node dashboard/test.mjs
npx firebase-tools emulators:exec --only firestore --project demo-permission-tracker "node dashboard/firestore.test.mjs"
```
