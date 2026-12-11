# SimBridge

SimBridge lets a paired Android phone view messages and send SMS through a gateway phone's SIM.

## Install

Download **SimBridge.apk** from the [latest GitHub release](https://github.com/yuriboyka01/Sim-Bridge/releases/latest) and install the same APK on both phones. On the phone with the SIM, choose gateway mode, grant the requested SMS permissions, and start the gateway. Use the pairing QR in Setup on the client phone. Update both phones before using the new pairing and Bluetooth protocol. On Android 8–10, use Default for calls because the app cannot verify a calling account against an explicit SIM slot on those versions.

On the client, open **Messages** to view recent SMS and copy OTPs. Tap a phone number to open its conversation, or choose **New message** to start composing. If the gateway exposes two SIMs, select the SIM before sending. The message status updates when the gateway reports the send result.

## Verify locally

Run `./tests/e2e/e2e_verify.ps1 -Unsigned` with JDK 17, Node 24, Android SDK platform 36 and build-tools 36.1.0. It runs the host and frontend suites, verifies the APK contents, and builds the Android instrumentation APK. The device suite runs as `com.nisanth.simbridge.integration/com.nisanth.simbridge.AndroidIntegrationTests` on a disposable Android test instance with both APKs signed by the same test key.

## Publish an APK

The [Android build and release workflow](https://github.com/yuriboyka01/Sim-Bridge/actions/workflows/android.yml) builds and verifies an unsigned APK on pull requests and pushes to `main`. The release job signs the verified artifact in the `release-signing` environment.

Configure protection for `main` and release tags. Configure the `release-signing` environment to allow those refs and put the signing credentials in its environment secrets. Use the same signing key for each release to preserve Android upgrade compatibility.

| Secret | Value |
| --- | --- |
| `SIMBRIDGE_KS_BASE64` | Base64 encoding of the existing `simbridge.keystore`, with the `simbridge` alias |
| `SIMBRIDGE_KS_PASS` | Password used for the keystore and signing key |

After updating `versionCode` and `versionName` in `AndroidManifest.xml`, run the workflow on `main` from the Actions tab, or push a matching tag such as `v3.2.0`. A successful run publishes the signed APK and its SHA-256 checksum under Releases.
