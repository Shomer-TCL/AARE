# AARE in the Shomer ROM

AARE (`com.shomer.aare`) is a privileged app signed with the platform key. It shows a launcher and the chosen apps on a hidden display, streamed to the car over USB Android Auto. Nothing in this folder changes the ROM image by itself. These are the files and settings the ROM build adds. Provision the `AARE` module and the matching
`com.shomer.settings` app together. The source namespace `net.prototux.aare` is not the package ID.

## Files

- `Android.bp`: installs `AARE.apk` (the release build, unsigned or production-signed) as `/system/priv-app/AARE` with `certificate: "platform"`.
- `privapp-permissions-com.shomer.aare.xml`: goes to `/system/etc/permissions/`. It grants the privileged permissions AARE asks for. With `ro.control_privapp_permissions=enforce` the phone will not boot if one is missing.
- `android.software.activities_on_secondary_displays.xml`: goes to `/system/etc/permissions/`. It turns multi-display on (Android Go builds leave it off).

## Settings

- Apps on the car display must be resizable. Set `force_resizable_activities` to 1 once at boot, for example in an init `.rc`:

  ```
  on property:sys.boot_completed=1
      exec - system system -- /system/bin/settings put global force_resizable_activities 1
  ```

  The same default can also go in a SettingsProvider overlay (`def_force_resizable_activities` where the device has it).
- Closing the flip must not stop the car picture. A framework overlay with `config_lidControlsSleep` = `false` is the clean fix. Without it, AARE wakes the phone again when the screen goes off (DEVICE_POWER). That fallback is untested.
- The keyguard freezes the car picture. AARE turns it off while a car is connected (DISABLE_KEYGUARD) and turns it back on when the car goes. Nothing else is needed, unless a secure lock (a PIN) is set: then the keyguard can't be turned off this way.
- Nothing is needed for the mock location: AARE grants itself the app op (MANAGE_APP_OPS_MODES) while it feeds the car's GPS.

## Runtime permissions (pre-granted by the ROM)

AARE never asks for runtime permissions and has no screen to ask from, so the ROM must grant them. Without them the car's call screen, answer/hang-up buttons and caller names fail quietly. Put this file in `/system/etc/default-permissions/` (for example `default-permissions-com.shomer.aare.xml`, installed with a `prebuilt_etc` that has `sub_dir: "default-permissions"`):

```xml
<?xml version="1.0" encoding="utf-8"?>
<exceptions>
    <exception package="com.shomer.aare">
        <!-- call state, answer and end calls from the car -->
        <permission name="android.permission.READ_PHONE_STATE" fixed="false" />
        <permission name="android.permission.ANSWER_PHONE_CALLS" fixed="false" />
        <!-- the caller's number in the phone-state broadcast -->
        <permission name="android.permission.READ_CALL_LOG" fixed="false" />
        <!-- caller name, number type and photo on the car screen -->
        <permission name="android.permission.READ_CONTACTS" fixed="false" />
    </exception>
</exceptions>
```

The default grants are applied on the first boot of a new image (or after a fingerprint change). Check with `adb shell dumpsys package com.shomer.aare` that the four show `granted=true` under runtime permissions.

The manifest also lists ACCESS_FINE_LOCATION and ACCESS_COARSE_LOCATION, but AARE does not read the phone's location: the car's GPS feed only needs the mock-location app op above, so no location grant is needed.

## Choosing the car apps

shomer-settings has a "Car apps" page. It reads and writes the list through AARE's provider (`content://com.shomer.aare.carapps/apps`), which is guarded by `com.shomer.aare.permission.CAR_APPS` (signature|privileged). Until something is picked, the navigation apps installed on the phone show: com.shomer.maps, Organic Maps and OsmAnd (Waze and Google Maps only when picked).

## First setup and device verification

Use the Android 11 Shomer image and a wired USB Android Auto head unit you are authorized to test.
Check that the system image contains the `AARE` module, that the packaged application ID is
`com.shomer.aare`, and that the privileged-permission XML sits on the same partition as the APK.
AARE has no phone launcher icon. Select apps in **Settings → Car apps**, then connect the USB accessory
and accept the normal device prompt if Android shows one. A new image requires fresh package-owned
USB and app preferences; the ROM build does not copy another package's state.

Check the hidden display, focus/input, audio, calls, and reconnect/flip behavior on a physical test
Flip 2 and a compatible head unit. Emulator installation, provider access denial, and simulated protocol
sessions do not verify these hardware paths. Source/CI does not provision, sign, flash, or release the ROM.
