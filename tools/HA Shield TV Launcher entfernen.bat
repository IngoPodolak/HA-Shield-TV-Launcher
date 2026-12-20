@echo off
chcp 65001 >nul
title HA Shield TV Launcher entfernen
set SHIELD=192.168.0.158
set ADB="%LOCALAPPDATA%\TVHome\platform-tools\adb.exe"
if not exist %ADB% (
  echo Die Android-Werkzeuge fehlen. Bitte zuerst "HA Shield TV Launcher installieren.bat" einmal starten.
  pause
  exit /b 1
)
set /p DEV="IP-Adresse des Geraets (Enter = Shield %SHIELD%): "
if not "%DEV%"=="" set SHIELD=%DEV%
echo Stelle die Original-Startseite wieder her und entferne HA Shield TV Launcher ...
%ADB% connect %SHIELD%:5555 >nul 2>&1
%ADB% -s %SHIELD%:5555 shell pm enable com.google.android.tvlauncher >nul 2>&1
%ADB% -s %SHIELD%:5555 shell pm enable com.google.android.leanbacklauncher >nul 2>&1
%ADB% -s %SHIELD%:5555 shell pm enable com.google.android.apps.tv.launcherx >nul 2>&1
%ADB% -s %SHIELD%:5555 shell pm enable com.google.android.tungsten.setupwraith >nul 2>&1
rem Fire-TV-Optimierung rueckgaengig machen: Animationen und Dienste zurueck
%ADB% -s %SHIELD%:5555 shell settings put global window_animation_scale 1 >nul 2>&1
%ADB% -s %SHIELD%:5555 shell settings put global transition_animation_scale 1 >nul 2>&1
%ADB% -s %SHIELD%:5555 shell settings put global animator_duration_scale 1 >nul 2>&1
for %%P in (
  com.amazon.device.sale.service
  com.amazon.hedwig
  com.amazon.bueller.notification
  com.amazon.device.messaging
  com.amazon.kindle.cms
  com.amazon.tv.csapp
  com.amazon.advertisingidsettings
  com.amazon.appmanager.poppy
) do %ADB% -s %SHIELD%:5555 shell pm enable %%P >nul 2>&1
%ADB% -s %SHIELD%:5555 uninstall de.ingo.tvhome
%ADB% -s %SHIELD%:5555 shell input keyevent KEYCODE_HOME
echo Fertig. Das Geraet hat wieder seine normale Startseite und Einstellungen.
pause
