# AARE in the Shomer ROM

AARE is a privileged app signed with the platform key. It shows a launcher and the chosen apps on a hidden display, streamed to the car over USB Android Auto. Nothing in this folder changes the ROM image by itself. These are the files and settings the ROM build adds.

## Files

- `Android.bp`: installs `AARE.apk` (the release build, unsigned or production-signed) as `/system/priv-app/AARE` with `certificate: "platform"`.
- `privapp-permissions-net.prototux.aare.xml`: goes to `/system/etc/permissions/`. It grants the privileged permissions AARE asks for. With `ro.control_privapp_permissions=enforce` the phone will not boot if one is missing.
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

## Choosing the car apps

shomer-settings has a "Car apps" page. It reads and writes the list through AARE's provider (`content://net.prototux.aare.carapps/apps`), which is guarded by `net.prototux.aare.permission.CAR_APPS` (signature|privileged). Until something is picked, the navigation apps installed on the phone show: Waze, Google Maps, OsmAnd, Organic Maps and com.shomer.maps.

## Certificate

AARE downloads Android Auto's certificate on its own and renews it about once a day after boot and after each drive, never while a car is connected. It has no UI. INTERNET is used only for this.
