# Prüft die TV-Kamera auf einem Android-Emulator: Bild, Ton-freie Streams, ONVIF, Personenmeldung, Sperren.
import subprocess, time, re, os, json, urllib.request, threading
P = 'de.ingo.tvhome'; os.makedirs('out', exist_ok=True); ok = []
def sh(c, t=60):
    try: return subprocess.run(c, shell=True, capture_output=True, timeout=t).stdout.decode(errors='replace')
    except subprocess.TimeoutExpired: return 'ZEIT'
def adb(c, t=60): return sh('adb ' + c, t)
N = []
def note(t): N.append(str(t).replace('\n', ' ')[:500]); print(N[-1], flush=True)  # GitHub zeigt nur zehn Hinweise je Schritt, daher am Ende gesammelt
def want(n, v): ok.append((n, bool(v))); print(('OK ' if v else 'FEHLT ') + n, flush=True)
note(adb('install -r -g app.apk', 200)[-200:]); adb(f'shell appops set {P} SYSTEM_ALERT_WINDOW allow')
adb(f'shell am start -n {P}/.MainActivity'); time.sleep(20)
for p in (8765, 8000, 8554): adb(f'forward tcp:{p} tcp:{p}')
def prefs(f): return adb(f'shell run-as {P} cat shared_prefs/{f}.xml')
pin = None
for i in range(20):
    m = re.search(r'name="pin">(\d+)', prefs('tvhome'))
    if m: pin = m[1]; break
    try: urllib.request.urlopen('http://127.0.0.1:8765/api/state', timeout=5)
    except Exception: pass
    time.sleep(3)
want('PIN', pin)
def cfg(**c): return urllib.request.urlopen(urllib.request.Request(f'http://127.0.0.1:8765/api/config?pin={pin}', json.dumps(c).encode()), timeout=10).read()
def front(): adb('shell input keyevent HOME'); time.sleep(1); adb(f'shell am start -n {P}/.MainActivity'); time.sleep(4)
def log(): return '\n'.join(l for l in adb('logcat -d').split('\n') if 'webcam' in l.lower() and P in l or 'AndroidRuntime' in l)[-1500:]
def rtsp(path, out, pw, t=30):
    r = subprocess.run(['ffmpeg', '-y', '-loglevel', 'warning', '-rtsp_transport', 'tcp', '-i', f'rtsp://tv:{pw}@127.0.0.1:8554/{path}', '-t', '6', '-c', 'copy', out], capture_output=True, timeout=t); return r.stderr.decode()[-300:]
def probe(f): return sh(f'ffprobe -v error -count_packets -show_entries stream=codec_name,profile,width,height,nb_read_packets,duration -of csv=p=0 {f}').strip()
closed = lambda: not re.search(r':1F40 [0-9A-F]+:0000 0A', adb('shell "cat /proc/net/tcp /proc/net/tcp6"').upper())
want('aus: Ports zu', closed())
cfg(webcam='demand', webcamRes='2160', webcamFps=30, webcamMbit=0); front(); time.sleep(4)
pw = (re.search(r'name="pass">(\w+)', prefs('webcam')) or [None, ''])[1]
want('Dienst läuft', 'CamService' in adb(f'shell dumpsys activity services {P}'))
cam = lambda: P in (re.search(r'(?s)Active Camera Clients:(.*?)(Allowed user|== Camera)', adb('shell dumpsys media.camera')) or ['', ''])[1]
want('ohne Zuschauer ist die Kamera aus', not cam())
try: note('main: ' + rtsp('main', 'out/main.mp4', pw) + ' ' + probe('out/main.mp4'))
except Exception as e: note('main ' + repr(e))
want('großer Stream', os.path.exists('out/main.mp4') and 'h264' in probe('out/main.mp4'))
try: note('sub: ' + rtsp('sub', 'out/sub.mp4', pw) + ' ' + probe('out/sub.mp4'))
except Exception as e: note('sub ' + repr(e))
want('kleiner Stream', 'h264' in probe('out/sub.mp4'))
sh('ffmpeg -y -loglevel error -sseof -1 -i out/main.mp4 -frames:v 1 out/main.jpg; ffmpeg -y -loglevel error -sseof -1 -i out/sub.mp4 -frames:v 1 out/sub.jpg')
note(adb('shell dumpsys media.camera | grep -A5 "Active Camera Clients"')); time.sleep(14); want('nach dem Zuschauen geht sie wieder aus', not cam())
# ONVIF-Ereignisse wie bei einer Reolink: PullPoint-Abo, Person muss von der Kamera gemeldet werden
events = []
def listen():
    try:
        from onvif import ONVIFCamera
        c = ONVIFCamera('127.0.0.1', 8000, 'tv', pw); c.create_events_service(); info = c.devicemgmt.GetDeviceInformation(); note('ONVIF: ' + str(info))
        s = c.create_pullpoint_service() if hasattr(c, 'create_pullpoint_service') else None
        import datetime
        end = time.time() + 60
        while time.time() < end:
            m = s.PullMessages({'Timeout': datetime.timedelta(seconds=5), 'MessageLimit': 20})
            for n in m.NotificationMessage:
                from lxml import etree
                x = etree.tostring(n.Message._value_1).decode(); topic = etree.tostring(n.Topic).decode() if hasattr(n.Topic, 'tag') else str(n.Topic)
                v = re.search(r'Name="(?:State|IsMotion)" Value="(\w+)"', x); events.append((str(topic), v and v[1]))
    except Exception as e: note('Ereignisse: ' + repr(e))
threading.Thread(target=listen, daemon=True).start()
cfg(webcam='always', webcamRes='1080'); time.sleep(40)
want('immer an: Kamera läuft', cam())
mgr = urllib.request.HTTPPasswordMgrWithDefaultRealm(); mgr.add_password(None, 'http://127.0.0.1:8000/', 'tv', pw)
def snap(f):
    b = urllib.request.build_opener(urllib.request.HTTPDigestAuthHandler(mgr)).open('http://127.0.0.1:8000/snapshot.jpg', timeout=20).read(); open(f, 'wb').write(b); return len(b)
try: a = snap('out/snap.jpg'); note(f'Standbild {a}')
except Exception as e: note('Standbild ' + repr(e))
sh('ffmpeg -y -loglevel error -i out/snap.jpg -i out/main.jpg -filter_complex "[0]scale=320:-1[a];[1]scale=320:-1[b];[a][b]vstack" -q:v 9 out/k.jpg')
import base64
b = base64.b64encode(open('out/k.jpg', 'rb').read()).decode()
for k in range(0, len(b), 3000): print('::notice::BILD' + b[k:k + 3000], flush=True)
note('Ereignisse ' + str(events[-14:])); 
want('ONVIF-Ereignisse kommen an', any(v == 'true' for _, v in events))
if os.environ.get('CAM') == 'webcam0': want('Person erkannt und über ONVIF gemeldet', 'person=true an 1' in adb('logcat -d -s tvhome:I'))
# Kleiner Stream muss weiterlaufen, wenn jemand den großen öffnet und die Kamera dafür umschaltet
try:
    k = subprocess.Popen(['ffmpeg', '-y', '-loglevel', 'error', '-rtsp_transport', 'tcp', '-i', f'rtsp://tv:{pw}@127.0.0.1:8554/sub', '-t', '35', '-c', 'copy', 'out/lang.mp4'])
    time.sleep(9); rtsp('main', 'out/m2.mp4', pw, 40); k.wait(60); d = probe('out/lang.mp4'); note('durchgehend ' + d)
    want('kleiner Stream überlebt das Umschalten', float(d.split(',')[4]) > 30)
except Exception as e: note(repr(e)); want('kleiner Stream überlebt das Umschalten', False)
# Film läuft im Vordergrund: Kamera muss weiterlaufen
adb('shell am start -a android.settings.SETTINGS'); time.sleep(75)
want('läuft im Hintergrund weiter', cam())
try: rtsp('main', 'out/bg.mp4', pw); note('Hintergrund ' + probe('out/bg.mp4'))
except Exception as e: note(repr(e))
want('Bild aus dem Hintergrund', 'h264' in probe('out/bg.mp4'))
cfg(webcamPause=True); time.sleep(4); want('Sperren schaltet sofort ab', not cam())
want('gesperrt: kein Stream', '503' in rtsp('main', 'out/x.mp4', pw))
cfg(webcamPause=False); time.sleep(6); want('Freigeben schaltet wieder ein', cam())
cfg(webcam='off'); time.sleep(4); want('Aus: Kamera und Ports zu', not cam() and closed())
crash = adb('logcat -d -b crash'); want('kein Absturz', P not in crash); 
if P in crash: note(crash[-1500:])
st = [l for l in adb('logcat -d -s tvhome:I').split('\n') if 'tvhome' in l]; L = ' | '.join(l[6:14] + l.split('tvhome')[-1][2:] for l in st)
print('::notice::' + ' ## '.join(N)[:6000])
for k in range(0, min(len(L), 15000), 5000): print('::notice::LOG ' + L[k:k + 5000])
print('::notice::' + ' · '.join(('OK ' if v else 'FEHLT ') + n for n, v in ok)); raise SystemExit(0 if all(v for _, v in ok) else 1)
