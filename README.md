# HA Shield TV Launcher – eigene Startseite für den NVIDIA Shield TV

Eine schlichte Startseite im Stil von Dock- und Listen-Layouts über schönen Landschaftsfotos, mit Home-Assistant-Anbindung:

- **Apps** als Dock (unten) oder als große Liste (links), Reihenfolge frei wählbar
- **Türkamera** live auf der Startseite, **Klingel-Popup** über jeder App (auch mitten im Film)
- **Wohnzimmerlicht**: an/aus, dimmen, Lichtfarbe (warm–kalt) und Farben
- **Deckenventilator**: an/aus und Stufe
- **Spülmaschine und Backofen**: Restlaufzeit und Endzeit, nur sichtbar wenn sie laufen
- **Avatar** (abschaltbar): die sprechende Figur der Integration [Avatar](https://github.com/IngoPodolak/Avatar) über jeder App, für Meldungen und Gespräche mit dem Mikrofon der Fernbedienung; Ansicht fest oder von Home Assistant gewählt (Einstellungen → Avatar). Auf Wunsch startet die Mikrofontaste das Gespräch; dafür richtet der Launcher einen Bedienungshilfen-Dienst ein, der nur diese Taste abfängt. Live-Gespräch (Gemini) oder nacheinander lässt sich auch aus Home Assistant umstellen: Ereignis `tv_launcher_command` mit `command: talk_live` bzw. `talk_normal`, `wake_on`, `wake_off` Läuft ein Film oder Musik, meldet der Launcher das der Avatar-Integration (ab 0.4.31): Sprachlautsprecher im selben Raum überhören dann das Aktivierungswort, bis Pause ist oder die Mikrofontaste gedrückt wird (dann fünf Minuten lang nicht).
- **Optionen**: Layout, Material (klar, Milchglas, dunkel), Fokus-Stil, Uhr, Schriftgröße
- **Hintergrund**: 20 eingebaute Fotos, eigene Fotos vom Handy oder Bing Bild des Tages, fest oder wechselnd
- **Art Mode**: blendet nach einer Weile alles aus und zeigt nur das Foto und die Uhr

Bedienung: Steuerkreuz und OK. **OK gedrückt halten** öffnet Zusatzfunktionen (App verschieben oder entfernen, Licht direkt schalten).

## Installation (einmalig, vom PC aus)

1. Auf dem Shield: Einstellungen → Geräteeinstellungen → Info → 7× auf „Build“ tippen.
   Dann Geräteeinstellungen → Entwickleroptionen → **Netzwerk-Debugging** einschalten. Die IP-Adresse steht dort.
2. Auf dem PC die [Android Platform Tools](https://developer.android.com/tools/releases/platform-tools) entpacken
   und `tv-home.apk` aus den [Releases](../../releases/latest) in denselben Ordner legen.
3. Im Ordner ein Terminal öffnen und ausführen (IP anpassen; beim ersten Verbinden auf dem Fernseher „Zulassen“ wählen):

```
adb connect 192.168.1.50
adb install -r tv-home.apk
adb shell appops set de.ingo.tvhome SYSTEM_ALERT_WINDOW allow
adb shell pm disable-user --user 0 com.google.android.tvlauncher
```

Die dritte Zeile erlaubt das Klingel-Popup. Die vierte macht HA Shield TV Launcher zur Startseite (die Original-Startseite wird nur deaktiviert, nicht gelöscht).

## Einrichten

Auf dem Fernseher: Einstellungen (Zahnrad) → **Am Handy einrichten** → QR-Code scannen.
Dort Home-Assistant-Adresse und Token eintragen, Geräte auswählen, Apps sortieren und eigene Fotos hochladen.

## Updates

Einstellungen → **Nach Update suchen**. Beim ersten Mal fragt Android, ob HA Shield TV Launcher Apps installieren darf.

## Update aus Home Assistant

Der Launcher meldet seine Version als Sensor `sensor.tv_launcher_<gerät>` (Attribute: installierte und neueste Version, Ergebnis des letzten Updates). Ein Update startest du mit dem Ereignis `tv_launcher_command`:

```yaml
action: event.fire
data:
  event_type: tv_launcher_command
  event_data:
    command: update   # oder check
    device: shield    # optional, sonst alle Fernseher
```

Ohne Rückfrage installiert er nur, wenn das Netzwerk-Debugging an ist; sonst erscheint der Android-Installationsdialog am Fernseher.

## TV-Kamera: USB-Webcam im Heimnetz

Eine am Shield angesteckte Webcam wird auf Wunsch zur Netzwerkkamera (ONVIF und RTSP). Einschalten unter *Einstellungen → TV-Kamera (USB-Webcam)*:

- **Bei Bedarf**: Die Kamera läuft nur, solange jemand zuschaut.
- **Immer an**: Die Kamera läuft durchgehend und meldet Personen, Haustiere und Bewegung. Die Erkennung läuft auf dem Shield, nichts geht ins Internet.
- **Kamera sperren** schaltet sie sofort ab. Aus Home Assistant geht das mit dem Ereignis `tv_launcher_command` und `command: camera_off` bzw. `camera_on`.

Die gewählte Auflösung läuft nur, solange jemand den großen Stream ansieht. Sonst nimmt die App 720p mit wenigen Bildern pro Sekunde, damit der Fernseher flüssig bleibt. Für Dauerbetrieb mit offenem Stream (UniFi Protect) sind 1080p sinnvoller als 4K.

*Zugangsdaten anzeigen* nennt Adresse, Benutzer und Passwort; das Passwort wird auf dem Gerät zufällig erzeugt.

- **Home Assistant**: am Fernseher *In Home Assistant einbinden* drücken (oder die Integration *ONVIF* von Hand hinzufügen, Port 8000). Bild, Person, Haustier und Bewegung erscheinen als Entitäten.
- **UniFi Protect**: Kameras anderer Hersteller zulassen, dann die Kamera übernehmen. Personenmeldungen verschickt sie als ONVIF-Ereignisse im selben Format wie Reolink (`PeopleDetect`, `DogCatDetect`). Protect hält den Stream dauerhaft offen, die Kamera bleibt dort also an, bis sie gesperrt wird.

Auflösung bis 4K, soweit Webcam, USB-Anschluss und Android sie anbieten; sonst nimmt die App die nächstkleinere. Der Stream enthält keinen Ton. Direkt lesbar sind `rtsp://…:8554/main` und `/sub`.

Erkennungsmodell: SSDLite MobileDet (COCO) aus [google-coral/test_data](https://github.com/google-coral/test_data), Apache-Lizenz 2.0.

## Zurück zur Original-Startseite

```
adb shell pm enable com.google.android.tvlauncher
adb uninstall de.ingo.tvhome
```
