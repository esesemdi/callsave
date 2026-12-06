# callsave

Automatically records every phone call on Android (built for a Moto G Play 2024, Android 14).

## What it is and isn't

callsave is not a phone app. It doesn't replace your dialer, never asks to become the default
Phone app, and has no screen of its own during calls. Your normal Phone app handles every call.

callsave runs as a small background service that only reacts to the phone's call state:

- call connects (in call) -> start recording
- call ends (idle) -> stop recording, then label it with the number and contact name from the call log

The rest of the time it does nothing.

## Setup on the phone

1. Install `callsave.apk` from the latest release.
2. Open callsave, tap Allow permissions and allow everything.
3. Tap App info, then the three dots at the top right, then Allow restricted settings.
   (Android 14 requires this for apps installed outside the Play Store.)
4. Go back, tap Accessibility, find "callsave call recorder" and turn it on.
5. Tap Remove battery limits.
6. Make a test call and play it back. If the other person is silent or quiet, open Settings in
   the app, pick another audio source and test again.

## Signing secrets (repo Settings -> Secrets and variables -> Actions)

| Secret | Value |
| --- | --- |
| `SIGNING_KEYSTORE_BASE64` | the keystore file, base64 encoded on one line |
| `SIGNING_STORE_PASSWORD` | keystore password |
| `SIGNING_KEY_ALIAS` | `callsave` |
| `SIGNING_KEY_PASSWORD` | key password (same as the keystore password) |

Without these the build still works but uses a throwaway debug key, and updates won't install
over each other.

## Recording quality

Android 10+ blocks normal apps from the call audio stream. callsave records through the
microphone with accessibility privileges, so your voice is always clear and the other side
depends on the phone. A recording marked "No audio detected" means Android silenced the mic.
