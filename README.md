# SimBridge

SimBridge lets a paired Android phone view messages and send SMS through a gateway phone's SIM.

## Install

Download **SimBridge.apk** from the [latest GitHub release](https://github.com/yuriboyka01/Sim-Bridge/releases/latest) and install the same APK on both phones. On the phone with the SIM, choose gateway mode, grant the requested SMS permissions, and start the gateway. Use the pairing QR in Setup on the client phone. If you are updating from an older build, pair the phones again.

On the client, open **Messages** to view recent SMS and copy OTPs. Tap a phone number to open its conversation, or choose **New message** to start composing. If the gateway exposes two SIMs, select the SIM before sending. The message status updates when the gateway reports the send result.

## Publish an APK

The [Android build and release workflow](https://github.com/yuriboyka01/Sim-Bridge/actions/workflows/android.yml) runs Java and messaging tests and builds an APK on pull requests and pushes to `main`.

Set these two repository Actions secrets once in **Settings → Secrets and variables → Actions**. Use the same signing key for each release to preserve Android upgrade compatibility.

| Secret | Value |
| --- | --- |
| `SIMBRIDGE_KS_BASE64` | Base64 encoding of the existing `simbridge.keystore`, with the `simbridge` alias |
| `SIMBRIDGE_KS_PASS` | Password used for the keystore and signing key |

After updating `versionCode` and `versionName` in `AndroidManifest.xml`, run the workflow on `main` from the Actions tab, or push a matching tag such as `v3.2.0`. A successful run publishes the signed APK and its SHA-256 checksum under Releases.
