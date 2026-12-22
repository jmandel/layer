Changing phone settings without opening Settings.

Read first and keep the old value: settings get system|secure|global <key>. Find a key: settings list system | grep -i bright (also secure, global).
- Dark theme: cmd uimode night yes|no|auto
- Brightness: settings put system screen_brightness_mode 0 ; settings put system screen_brightness 0-255
- Screen timeout: settings put system screen_off_timeout <ms>
- Volume: cmd media_session volume --stream 3 --set <n> (3 media, 2 ring, 4 alarm; --get shows the range)
- Wi-Fi: svc wifi enable|disable ; cmd wifi status. Bluetooth: svc bluetooth enable|disable. Data: svc data enable|disable
  Turning off the network cuts you off from a cloud model. Do it last, or not at all.
- Text size: settings put system font_scale 1.15. Animations: settings put global window_animation_scale 0.5 (also transition_animation_scale, animator_duration_scale)
- Do not disturb: cmd notification set_dnd priority|off
- App permissions: pm grant|revoke <package> android.permission.<NAME> ; cmd appops get|set <package> <OP> allow|ignore|foreground
- Default apps: cmd role get-role-holders android.app.role.BROWSER (also DIALER, SMS, HOME, ASSISTANT)
- Anything else: open(target "com.android.settings") and use its search.
Read the value back afterwards. Tell the owner what changed, and from what.
