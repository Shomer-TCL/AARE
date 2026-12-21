# Shomer AARE

The wired car launcher for the Shomer Android 11 ROM on the TCL Flip 2. It runs selected apps
on a secondary Android display and projects that display to a compatible wired Android Auto head
unit. This fork is not the upstream feature set: do not rely on upstream release builds, wireless
support, or upstream compatibility reports for this ROM.

## Setup

AARE has no phone launcher icon. In the Shomer image, open **Settings → Car apps** to choose which
apps appear in the car. Connect the phone with a data-capable USB cable to an authorized head unit.
On a fresh image, Android may ask which app should handle the USB accessory. An emulator cannot
verify the physical device, connection, display or audio path.

## ROM integration

- App package `com.shomer.aare`, Android 11 (API 30), intended for the Flip 2 ARMv7 ROM. The source
  namespace `net.prototux.aare` is kept and is not the installed package.
- Include Soong module `AARE` in the image product package list. It installs `AARE.apk` in
  `/system/priv-app/AARE/`, signed by the ROM's platform key.
- Put `privapp-permissions-com.shomer.aare.xml` and the secondary-display feature XML on the same
  system partition. See [ROM integration](rom/README.md) for the display and power requirements.
- Pre-grant READ_PHONE_STATE, ANSWER_PHONE_CALLS, READ_CALL_LOG and READ_CONTACTS with a
  `/system/etc/default-permissions/` file: AARE never asks for them. The XML is in
  [ROM integration](rom/README.md#runtime-permissions-pre-granted-by-the-rom).
- Include compatible `com.shomer.settings` from the same platform signer for the Car apps UI.
  Its provider contract is `content://com.shomer.aare.carapps`, protected by
  `com.shomer.aare.permission.CAR_APPS` (signature|privileged). No default dialer role is required.
- A fresh installation uses its own package-private data and USB grants. Build and provision it
  manually; nothing in this repository updates an installed ROM or copies another package's data.

## Build and test

Use JDK 21, Android SDK 37 and the checked-in Gradle wrapper:

```bash
./gradlew :aap:test :app:testDebugUnitTest :app:assembleDebug
```

Tests include a synthetic local head-unit session. CI also checks the built APK's runtime identity
and installs it on a disposable Android 11 emulator, where an unprivileged caller must not read the
car-apps provider. This is not a projection or Flip 2 hardware test. All release preparation and
ROM signing are manual; CI does not use release credentials or publish anything.

## License

Based on [AARE by prototux and contributors](https://github.com/prototux/AARE). See [LICENSE](LICENSE).
