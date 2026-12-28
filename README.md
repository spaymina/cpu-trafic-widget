### Use

Top floating window instead of a widget (rooted Android devices only).

`su -c "appops set sk.sysmonitor.app SYSTEM_ALERT_WINDOW allow"`

Android 7

`su -c "/system/bin/am startservice --ez overlay true sk.sysmonitor.app/sk.gpswidget.app.SysMonitorService"`

`su -c "dumpsys deviceidle whitelist +sk.sysmonitor.app"`

Android 8+

`su -c "/system/bin/am start-foreground-service --ez overlay true sk.sysmonitor.app/sk.gpswidget.app.SysMonitorService"`

Floating right up

`su -c "/system/bin/am start-foreground-service --ez overlay true --es pos top_right -n sk.sysmonitor.app/sk.gpswidget.app.SysMonitorService"`

### Visual

<img width="300" height="600" alt="sysplusgpswidget" src="https://github.com/user-attachments/assets/d6b26799-21de-4a18-9c97-777819e6bb1c" />
