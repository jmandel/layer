Phone settings, display, volume, Do Not Disturb, radios and default apps.

## Inspect

Verify the intended profile, read and retain the old value, change only the requested setting with `sh.run(...)` (which throws on nonzero exit), and read it back. Note that `settings get` returns the literal string `"null"` when a key is unset. Report before/after values and how to restore them.

```js
print(sh("settings list system | grep -i bright"))
print(sh.run(["settings", "get", "system", "screen_brightness_mode"]))
```

Use the key's own namespace (system, secure or global). If a command is unsupported, open Settings and search there. For permissions, AppOps and crashes see guide("app-permissions-and-health").

```js
ui.open("com.android.settings")
```

## Theme

Check and save the current mode and schedule before changing either. Verify them again after the change.

```js
print(sh("cmd uimode night"))
print(sh("cmd uimode time"))
```

For dark mode use the example below. Substitute `no` for light or `auto` for automatic mode.

```js
print(sh("cmd uimode night yes"))
print(sh("cmd uimode night"))
```

For requested custom hours verify the start and end times first.

```js
print(sh("cmd uimode time start 21:00"))
print(sh("cmd uimode time end 07:00"))
print(sh("cmd uimode night custom_schedule"))
print(sh("cmd uimode time"))
print(sh("cmd uimode night"))
```

## Display

Record the old value and verify the units before changing a single key. The example sets a one-minute timeout.

```js
print(sh("settings get system screen_off_timeout"))
print(sh("settings put system screen_off_timeout 60000"))
print(sh("settings get system screen_off_timeout"))
```

Use the same read, change and verify sequence for these keys.

- Manual brightness requires system `screen_brightness_mode` set to 0 and system `screen_brightness` in the supported range (typically 0–255). Save and restore both.
- System `font_scale` accepts steps such as 0.85, 1.0, 1.15, 1.3, 1.5, 1.8 and 2.0.
- Global `window_animation_scale`, `transition_animation_scale` and `animator_duration_scale` control different animations. To halve the duration use 0.5.

## Volume

Verify the route, range and old level before setting volume. Streams: `0` voice call, `2` ring, `3` media, `4` alarm, `5` notification. For playback controls see guide("playing-things").

```js
print(sh.run(["cmd", "media_session", "volume", "--stream", "3", "--get"]))
```

```js
sh.run(["cmd", "media_session", "volume", "--stream", "3", "--set", "4"])
print(sh.run(["cmd", "media_session", "volume", "--stream", "3", "--get"]))
```

## Battery saver & location

Read back after changing. Battery saver (`1` on, `0` off) and location master switch:

```js
print(sh.run(["settings", "get", "global", "low_power"]))
sh.run(["cmd", "power", "set-mode", "1"]) // 0 to turn off
print(sh.run(["cmd", "location", "is-location-enabled"]))
```

## Do Not Disturb

Check current rules and save the prior mode. Only silence alerts when requested. Use `off` instead of `priority` to turn Do Not Disturb off. Verify in Settings if rules override the result.

```js
print(sh("settings get global zen_mode"))
print(sh("cmd notification set_dnd priority"))
print(sh("settings get global zen_mode"))
```

## Radios

Check the active route and prior state first. Disabling connectivity can end a cloud turn. Keep a working route and respect VPN and managed policies. For Wi-Fi, VPN and Private DNS diagnostics see guide("connectivity").

```js
print(sh("cmd wifi status"))
```

For a requested Wi-Fi change, verify the result afterward (`cmd wifi set-wifi-enabled enabled|disabled` is preferred on modern Android; `svc wifi enable|disable` also works).

```js
sh.run(["cmd", "wifi", "set-wifi-enabled", "enabled"])
print(sh.run(["cmd", "wifi", "status"]))
```

For Bluetooth use `svc bluetooth enable` and verify in Bluetooth settings. For mobile data use `svc data enable` and verify connectivity. Substitute `disable` only for an intended shutdown.

```js
ui.open("android.settings.BLUETOOTH_SETTINGS")
```

## Default apps

Verify profile and role. Inspect the current holder and use Settings for requested changes. Recheck the holder afterward.

```js
print(sh("cmd role get-role-holders android.app.role.BROWSER"))
```

Other roles include DIALER, SMS, HOME and ASSISTANT.

## Standby

Confirm the package, save its prior bucket and explain possible delayed alerts. Only restrict a specifically authorized app. Restore the original bucket to undo.

```js
print(sh("am get-standby-bucket com.example.player"))
print(sh("am set-standby-bucket com.example.player restricted"))
print(sh("am get-standby-bucket com.example.player"))
```
