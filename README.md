# Remote Two v8.1 — WebRTC screen, audio, input and clipboard session

- App: **Remote Two**
- Android application ID: `com.remote.two`
- Minimum Android: API 26 (Android 8.0)
- Target SDK: 35
- Version: `0.8.1` (versionCode 8)

## v8 changes

### v8.1 CI correction

The supplied GitHub Actions run failed during `flutter analyze` on two nullable `MutableData` transaction callback accesses in `session_coordinator.dart`. Both callbacks now abort safely when the transaction value is null before reading `.value`. The three curly-brace style notices reported in `home_screen.dart` and `remote_session_transport.dart` have also been corrected. The supplied run did not reach the Android APK build. This patch has not been rerun through GitHub Actions yet.

- **Live screen video:** the approved host requests MediaProjection consent, starts a visible Android foreground service with `mediaProjection|microphone` types, then uses `getDisplayMedia()` from `flutter_webrtc` to add a screen video track to the WebRTC peer connection. The requester receives the track and renders it in the remote-view panel.
- **Two-way microphone audio:** both devices request microphone permission and add audio tracks to the same peer connection. This is microphone-to-microphone communication; it does not capture Android internal/system playback audio.
- **Remote pointer input:** tap, long-press and swipe gestures on the received video are mapped from the displayed video rectangle to the received frame dimensions and sent over the ordered WebRTC DataChannel. Existing AccessibilityService session authorization is retained.
- **Clipboard synchronization:** an explicit switch must be enabled on both devices. Plain text only, maximum 100 KB per update, sampled while the app screen is active. Received clipboard content is written to the local clipboard. Android may restrict clipboard reads while the app is backgrounded; this is not a background clipboard daemon.
- **Negotiation order:** the approved host is the SDP offerer so its screen and microphone tracks are included in the initial offer. The requester adds its microphone track before creating the answer.
- **Session safety:** each received input/clipboard packet is checked against the approved session, participant UIDs and expiry. The client also watches session state and closes the peer connection when the session is closed or expires. Disconnect attempts to close the Firebase session and revoke the local input lease.
- **Firebase signaling rules:** `database.rules.json` now assigns the offer to the host and the answer to the requester, matching the v8 negotiation flow.
- **Foreground service:** `flutter_background` maintains the approved screen-sharing session with a persistent notification and the declared Android foreground-service types. It is stopped when the WebRTC session closes.
- **TURN configuration:** optional TURN values can be supplied at build time using `--dart-define=TURN_URL=... --dart-define=TURN_USERNAME=... --dart-define=TURN_CREDENTIAL=...`. Use short-lived TURN credentials from your own TURN service; do not put permanent secrets in a public repository.

## Connect two devices

1. Install Remote Two on both devices and sign in/register each device.
2. On the host, enable Remote Two in Android Accessibility settings.
3. On the requester, enter the host Firebase UID and request a support session.
4. On the host, review the incoming request and explicitly approve it.
5. On the host, enter/keep the approved session ID and tap **Connect as approved host**. Android displays its screen-capture consent prompt; approve it. Grant microphone permission when asked.
6. On the requester, enter the same session ID and tap **Connect as requester**. Grant microphone permission.
7. When the peer connection is established, the remote screen appears in the video panel. Tap, long-press and swipe on the video to send input. Use the keyboard/navigation controls for text and supported actions.
8. Enable Clipboard synchronization on **both** devices if wanted. Disable it when finished. Disconnect to close the session and revoke the local input lease.

The host's screen capture is visible to the user through Android's system MediaProjection consent and a persistent Remote Two foreground-service notification. Microphone permission is requested before the combined microphone/MediaProjection foreground service starts. Do not remove Android's consent prompt, accessibility disclosure, or screen-capture notification.

## Important limitations — read before deployment

- The app uses STUN by default. STUN alone does not guarantee connectivity across all mobile carriers, symmetric NATs, firewalls or enterprise networks. Deploy and configure TURN for reliable reachability; the archive cannot include a live TURN service or credentials.
- Two-way audio here means microphone audio between the two devices. It does not transmit the host device's internal/system audio.
- Clipboard synchronization is plain text only and depends on Android clipboard foreground/privacy behaviour. It is not guaranteed while either app is backgrounded or the device is locked.
- Android AccessibilityService input is limited by Android's supported accessibility APIs. Secure fields, protected screens, games, custom canvases and some apps may reject remote input. Ordinary apps cannot inject unrestricted system-wide hardware key events.
- Touch mapping is based on the received video dimensions and the contain-fit display area. Device-specific rotation, cutouts and unusual display scaling still require physical-device validation.
- Anonymous Firebase auth is prototype identity, not trusted device enrollment. Harden authentication, database rules and abuse controls before public deployment. Test the supplied rules in the Firebase Rules Emulator and never make the database public.
- File transfer, unattended access, internal system-audio capture and overlay controls are intentionally not included.

## Build and verification

```bash
flutter pub get
flutter analyze
flutter build apk --debug
```

The GitHub Actions workflow runs dependency resolution, Dart analysis and a debug APK build on push/PR/manual dispatch. **The nullable callback and style fixes are applied, but the corrected archive has not yet been rerun through GitHub Actions or compiled/tested on two physical Android devices.** Flutter/Dart/Android SDK tooling is not installed here, so I cannot honestly promise zero build errors or claim that live video/audio negotiation works on every Android 8–16 device. Run the workflow and test a host/requester pair before treating this as release-ready.

## RustDesk reference

RustDesk Flutter/Android code was used only as an architectural reference. This project remains `com.remote.two` and does not bundle the RustDesk Rust engine, FFI or protocol implementation. Review upstream licensing before reusing upstream code.


## Android build toolchain (CI fix)

The CI workflow pins Flutter 3.50.1 and uses Android Gradle Plugin 9.3.1 with Gradle 9.5.0. Kotlin compilation uses AGP built-in Kotlin; the legacy `org.jetbrains.kotlin.android` plugin has been removed. Java 17 remains configured in GitHub Actions.
