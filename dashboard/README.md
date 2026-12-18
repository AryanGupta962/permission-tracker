# Permission Tester 1.4 · Private sessions

The Next.js dashboard supports up to five separate phone invitations per open viewer tab. Each invitation connects one owner to one signed-in viewer. Create separate Firebase users for your team. There is no shared device directory or historical feed. A phone owner must approve a new session for each recipient.

## Configure the deployment

1. In Firebase, create a project and register a web app. Enable Authentication → Email/Password. Create each viewer account under Authentication → Users. Copy the viewer UIDs and verify the identities separately. Only list the people you trust. No Firestore, Realtime Database, Storage or Analytics is needed.
2. Create a Pusher Channels application. Leave client events, caching, debug logging and webhooks off. Use its App Keys settings.
3. Import the dashboard directory into Vercel. For a full repository import select **dashboard** as Root Directory. For the standalone dashboard archive, use the extracted root. Choose the Next.js preset and Node 24. Use the regular Next.js build, with server functions enabled.
4. Set the variables below in Vercel, using the names in [.env.example](.env.example). Keep secrets out of source control. Redeploy after configuring them. The two NEXT_PUBLIC variables are browser configuration, compiled during the build.
5. Add the production hostname to the Firebase Authentication authorized domains. Use HTTPS on the standard port. Test using the production URL. Protect API quotas with rate limits in Vercel Firewall. Do not log authorization headers, request bodies, URL fragments or invitation links.

| Variable | Value |
| --- | --- |
| NEXT_PUBLIC_FIREBASE_API_KEY | Firebase web app apiKey |
| NEXT_PUBLIC_FIREBASE_PROJECT_ID | Firebase projectId |
| VIEWER_UIDS | Comma-separated Firebase user UIDs, no quotes |
| PUSHER_APP_ID, PUSHER_KEY, PUSHER_SECRET, PUSHER_CLUSTER | Values for the same Channels application |
| TURN_URLS, TURN_SECRET | Optional comma-separated TURN URLs and matching coturn REST shared secret. Use a managed compatible service for restrictive mobile networks. Leave both blank for direct ICE testing. |

No separately maintained application server is needed. Next.js verifies the Firebase ID token using Google's account lookup, checks the project and UID allowlist and signs 15-minute invitations. Pusher carries encrypted connection negotiation and encrypted permission reports. Private entries and live calls travel over WebRTC. A TURN relay may be required when direct internet connections fail. Without TURN some phone networks cannot connect. STUN uses Google's public STUN service. Connections can expose network addresses to peers and intermediaries.

## Pair and test

1. The viewer signs in. Compare the displayed Firebase UID through a trusted separate channel. Use **Copy private invitation** once per phone and send it privately. Do not reuse a link. Use **Pair phone** for another owner. Keep the viewer tab visible after connection.
2. The owner pastes the full link into **Live dashboard** in the updated Android app. Check the exact domain before tapping **Check viewer on this site**. Confirm the UID and pairing ID with the intended recipient. Reject unfamiliar links. Use a supported current browser and automatic device time.
3. Choose either **Share these permission states** or **Open private session in browser**. Opening the invitation directly in a browser also works for private sessions. Private sessions run in the browser on the phone, separately from the APK. The owner selects **Approve & join** and the viewer selects **Accept session**. No input is enabled on joining.
4. Test with synthetic content first. Copy one permitted SMS excerpt or call record before opening the sharing session, or type it in the form. Review the preview and remove codes, financial details and other people's private data. **Approve & send this item** shares only that entry. The app never queries the inbox or call log. Browser location uses a single user-requested reading with an accuracy estimate. It may use GPS, Wi-Fi or another available location source. Previewing does not send it.
5. Verify **Withdraw item** clears it remotely. Otherwise it clears after 60 seconds or earlier at disconnect. Each new item replaces the previous one. Camera and microphone each have a separate start and stop control on the participant's own device. The other participant cannot turn them on. For audio playback some browsers require tapping the video player. Close sessions before switching from one private call to another.
6. Test **End session**, tab hiding, network disconnection and 15-minute expiry. Both participants should see the session close and media stop. Lost network detection is asynchronous. When notification access is tested, only its permission status is shared. Check timing and device information are included in the permission report. No notification titles, package names, bodies or histories are sent.
7. The separate permission-report mode sends an approved set of statuses every 10 seconds. Its download button exports only the diagnostic report. Backgrounding the phone app or changing the approved set ends sending. The last snapshot clears on a received stop signal or after about 25 seconds without a fresh packet. An in-flight request can still finish.

## Security and retention boundaries

- There is no private-content database, recording, replay endpoint, browser storage of private items or private-item export. Report and session API responses and the viewer HTML use no-store. Static CSS and scripts may be cached. Firebase retains its authentication accounts and service providers may keep connection metadata. Browser sign-in state uses memory.
- Invitations contain an expiring bearer token and AES key in the URL fragment. Anyone with a copy may attempt to join or read permission reports. Check the domain and identity independently. Clear invitation copies from messages and clipboard where possible. The page strips its fragment on load. The operator must trust the deployed browser code.
- Ending a session closes the current connection, releases tracks and removes the shared content from the UI. It cannot erase screenshots, clipboard history, downloaded diagnostic reports or copies a recipient made. Browser and OS memory management cannot guarantee forensic erasure.
- No server-side session database means no global single-use token registry. An invitation can remain cryptographically valid up to expiry. Ending the active session discards the viewer's room and keys. Rejoining a fresh viewer requires a new invitation and phone approval. Removing a UID stops new server authorizations after deployment. It cannot cut an already established peer connection. End it locally.
- This is a proof of concept. A viewer cannot remotely browse a phone, invoke sensors or read private records. The owner should end the browser session directly. Closing the APK alone does not close a browser call.

## Development

Use Node 24, run `npm ci`, `node test.mjs` and `npm run build`. For development copy .env.example to .env.local and run `npm run dev`. Browser pairing across devices requires HTTPS. Run the device checklist above on two networks with real provider credentials before relying on the deployment.
