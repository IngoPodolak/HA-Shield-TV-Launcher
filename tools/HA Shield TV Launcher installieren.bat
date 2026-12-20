@echo off
chcp 65001 >nul
title HA Shield TV Launcher installieren
setlocal

rem ---- Standard-Adresse (Shield TV); beim Start kann eine andere eingegeben werden
set SHIELD=192.168.0.158
set DIR=%LOCALAPPDATA%\TVHome
set ADB="%LOCALAPPDATA%\TVHome\platform-tools\adb.exe"

echo.
echo  ============================================
echo    HA Shield TV Launcher installieren
echo  ============================================
echo.

if not exist "%DIR%" mkdir "%DIR%"
cd /d "%DIR%"

if not exist "%DIR%\platform-tools\adb.exe" (
  echo [1/5] Lade Android-Werkzeuge von Google ...
  curl -sL -o pt.zip https://dl.google.com/android/repository/platform-tools-latest-windows.zip || goto fehler
  tar -xf pt.zip || goto fehler
  del pt.zip
) else (
  echo [1/5] Android-Werkzeuge sind schon da.
)

echo [2/5] Lade die neueste TV-Home-Version von GitHub ...
curl -sfL -o tv-home.apk https://github.com/IngoPodolak/HA-Shield-TV-Launcher/releases/latest/download/tv-home.apk || goto fehler

echo.
echo  Auf welchem Geraet soll installiert werden?
echo  IP-Adresse eingeben (z. B. Google-TV-Stick) oder nur Enter fuer den Shield (%SHIELD%).
echo  Die IP steht am Fernseher unter Einstellungen - Netzwerk und Internet - (dein WLAN).
set /p DEV="  IP-Adresse: "
if not "%DEV%"=="" set SHIELD=%DEV%
set T=%SHIELD%:5555
echo.
echo [3/5] Verbinde mit %SHIELD% ...
echo.
echo   WICHTIG: Auf dem Fernseher erscheint jetzt eventuell die Frage
echo   "USB-Debugging zulassen?". Dort "Immer von diesem Computer zulassen"
echo   ankreuzen und OK druecken.
echo.
%ADB% disconnect >nul 2>&1
%ADB% connect %T% >nul 2>&1
set /a TRIES=0
:warten
%ADB% -s %T% shell echo bereit 2>nul | find "bereit" >nul && goto verbunden
set /a TRIES+=1
if %TRIES% GEQ 20 goto koppeln
timeout /t 2 /nobreak >nul
%ADB% connect %T% >nul 2>&1
goto warten

:verbunden
echo   Verbunden.
echo [4/5] Installiere HA Shield TV Launcher ...
rem Play Protect blockiert sonst die Installation auf Google TV
%ADB% -s %T% shell settings put global verifier_verify_adb_installs 0 >nul 2>&1
%ADB% -s %T% shell settings put global package_verifier_enable 0 >nul 2>&1
%ADB% -s %T% install -r -g --bypass-low-target-sdk-block tv-home.apk || %ADB% -s %T% install -r tv-home.apk || goto fehler
%ADB% -s %T% shell appops set de.ingo.tvhome SYSTEM_ALERT_WINDOW allow
%ADB% -s %T% shell appops set de.ingo.tvhome REQUEST_INSTALL_PACKAGES allow >nul 2>&1
%ADB% -s %T% shell am start -n de.ingo.tvhome/.MainActivity >nul 2>&1

echo [5/5] Startseite festlegen
echo.
choice /c JN /m "  Soll HA Shield TV Launcher ab sofort die Startseite sein (Home-Taste)"
if errorlevel 2 goto ohnehome
%ADB% -s %T% shell pm disable-user --user 0 com.google.android.tvlauncher >nul 2>&1
%ADB% -s %T% shell pm disable-user --user 0 com.google.android.leanbacklauncher >nul 2>&1
rem Google TV (Chromecast mit Google TV / Google TV Streamer)
%ADB% -s %T% shell pm disable-user --user 0 com.google.android.apps.tv.launcherx >nul 2>&1
%ADB% -s %T% shell pm disable-user --user 0 com.google.android.tungsten.setupwraith >nul 2>&1
%ADB% -s %T% shell input keyevent KEYCODE_HOME
echo   HA Shield TV Launcher ist jetzt die Startseite.
goto fertig

:ohnehome
echo   Die Original-Startseite bleibt. HA Shield TV Launcher findest du bei deinen Apps.

:fertig
echo.
echo  ----------------------------------------------------------------
echo   Fire TV schneller machen (nur bei Amazon Fire TV sinnvoll)
echo  ----------------------------------------------------------------
echo   Schaltet Animationen und einige Amazon-Hintergrund-/Werbedienste ab
echo   und raeumt den Zwischenspeicher auf. Alles ist umkehrbar ueber
echo   "HA Shield TV Launcher entfernen.bat".
echo.
choice /c JN /m "  Fire TV jetzt optimieren"
if errorlevel 2 goto keineopt

echo   - Animationen aus ...
%ADB% -s %T% shell settings put global window_animation_scale 0 >nul 2>&1
%ADB% -s %T% shell settings put global transition_animation_scale 0 >nul 2>&1
%ADB% -s %T% shell settings put global animator_duration_scale 0 >nul 2>&1

echo   - Zwischenspeicher aufraeumen ...
%ADB% -s %T% shell pm trim-caches 999G >nul 2>&1

echo   - Amazon-Werbe-/Hintergrunddienste abschalten (nur falls vorhanden) ...
rem Nur klar unkritische Werbe-/Mess-/Empfehlungsdienste. Jeder wird nur
rem abgeschaltet, wenn er existiert, und laesst sich wieder einschalten.
for %%P in (
  com.amazon.device.sale.service
  com.amazon.hedwig
  com.amazon.bueller.notification
  com.amazon.device.messaging
  com.amazon.kindle.cms
  com.amazon.tv.csapp
  com.amazon.advertisingidsettings
  com.amazon.appmanager.poppy
) do (
  %ADB% -s %T% shell pm list packages | find "%%P" >nul 2>&1 && (
    %ADB% -s %T% shell pm disable-user --user 0 %%P >nul 2>&1 && echo       %%P aus
  )
)
echo   Fertig optimiert. Wenn etwas fehlt, einfach den Entfernen-Vorgang
echo   starten - er schaltet alles wieder ein.
goto nachopt

:keineopt
echo   Uebersprungen.

:nachopt
rem Debugging zusaetzlich auf Port 5555 oeffnen (fuer stilles Update, bis zum naechsten Neustart)
%ADB% -s %T% tcpip 5555 >nul 2>&1
echo.
echo  Fertig! Auf dem Fernseher: Zahnrad (Einstellungen) - "Am Fernseher anmelden"
echo  oder "Mit dem Handy anmelden (QR-Code)".
echo.
pause
exit /b 0

:koppeln
echo.
echo  Keine Verbindung ueber Netzwerk-Debugging. Neuere Google-TV-Geraete brauchen
echo  stattdessen "Kabelloses Debugging" mit Kopplungscode:
echo   Einstellungen - System - Entwickleroptionen - Kabelloses Debugging - einschalten,
echo   dann "Geraet mit Kopplungscode koppeln" waehlen.
echo  (Nur Enter druecken, um abzubrechen.)
echo.
set PAIR=
set /p PAIR="  Angezeigte Kopplungs-Adresse (IP:Port): "
if "%PAIR%"=="" goto keineverbindung
set /p CODE="  Angezeigter Kopplungscode: "
%ADB% pair %PAIR% %CODE% || goto keineverbindung
echo.
echo  Gekoppelt. Jetzt die Adresse von der Seite "Kabelloses Debugging" (IP-Adresse und Port,
echo  NICHT die Kopplungs-Adresse) eingeben:
set /p T="  IP:Port: "
%ADB% connect %T% >nul 2>&1
%ADB% -s %T% shell echo bereit 2>nul | find "bereit" >nul && goto verbunden

:keineverbindung
echo.
echo  Das Geraet antwortet nicht. Bitte pruefen:
echo   - Ist das Geraet an und im gleichen Netz wie dieser Laptop?
echo   - Entwickleroptionen: "Netzwerk-Debugging" bzw. "USB-Debugging" eingeschaltet?
echo   - Wurde die Frage am Fernseher mit OK bestaetigt?
echo  Danach dieses Programm einfach nochmal starten.
echo.
pause
exit /b 1

:fehler
echo.
echo  Da ist etwas schiefgegangen (siehe Meldung oben). Bitte nochmal starten
echo  oder die Meldung an Claude schicken.
echo.
pause
exit /b 1
