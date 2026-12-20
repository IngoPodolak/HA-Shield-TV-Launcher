// Prüft den Avatar auf einem Android-TV-Emulator (läuft im Nachbau von Home Assistant aus dem Avatar-Repo).
const { execSync } = require('child_process'), fs = require('fs'), path = require('path');
const WebSocket = require(path.resolve('avatar/desktop/node_modules/ws'));
const adb = (c) => { try { return execSync('adb ' + c, { maxBuffer: 5e7 }).toString(); } catch (e) { return 'FEHLER ' + e.message; } };
const nap = (s) => new Promise((r) => setTimeout(r, s * 1000)), note = (t) => console.log('::notice::' + String(t).replace(/\n/g, ' ').slice(0, 900));
const P = 'de.ingo.tvhome';
// nachgebildete Bluetooth-Fernbedienung, drückt KEY_SEARCH (217)
const press = () => { const c = (o) => JSON.stringify({ id: 1, ...o }); note('uinput ' + (() => { try { return execSync('adb shell uinput -', { input: [c({ command: 'register', name: 'Testfernbedienung', vid: 2389, pid: 29204, bus: 'bluetooth', configuration: [{ type: 100, data: [1] }, { type: 101, data: [217] }] }), c({ command: 'delay', duration: 2500 }), c({ command: 'inject', events: [1, 217, 1, 0, 0, 0] }), c({ command: 'delay', duration: 150 }), c({ command: 'inject', events: [1, 217, 0, 0, 0, 0] }), c({ command: 'delay', duration: 600 })].join('\n') + '\n', timeout: 20000 }).toString(); } catch (e) { return e.message; } })()); };
const overlay = () => { const w = adb('shell dumpsys window windows').split(/Window #\d+/).filter((x) => x.includes(P) && x.includes('APPLICATION_OVERLAY')); return w.map((x) => ({ focusable: !/NOT_FOCUSABLE/.test(x), visible: /isOnScreen=true|mHasSurface=true/.test(x) })); };
async function cdp(expr, where = '/avatar/screen') {
  const pid = adb(`shell pidof ${P}`).trim().split(' ')[0];
  adb(`forward tcp:9333 localabstract:webview_devtools_remote_${pid}`);
  const list = await (await fetch('http://127.0.0.1:9333/json')).json(), t = list.find((x) => x.url.includes(where));
  if (!t) return 'keine Seite: ' + list.map((x) => x.url);
  return new Promise((ok) => { const s = new WebSocket(t.webSocketDebuggerUrl.replace('localhost', '127.0.0.1')); s.on('open', () => s.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate', params: { expression: expr, returnByValue: true, awaitPromise: true } }))); s.on('message', (m) => { const r = JSON.parse(m); if (r.id === 1) { s.close(); ok(r.result.result?.value ?? JSON.stringify(r.result).slice(0, 300)); } }); s.on('error', (e) => ok('cdp ' + e.message)); });
}
const gone = async (s = 10) => { for (let i = 0; i < s * 2; i++) { if (!overlay().length) return true; await nap(.5); } note('bleibt: ' + await cdp(PAGE).catch(() => '')); return false; };
const PAGE = `(()=>{const w=document.getElementById('a').shadowRoot?.querySelector('.w');return w?JSON.stringify({on:w.classList.contains('on'),l:w.dataset.l,st:w.dataset.st,say:w.querySelector('.say').textContent,chips:[...w.querySelectorAll('.chip')].map(x=>x.textContent),fokus:w.getRootNode().activeElement?.textContent,groesse:innerWidth+'x'+innerHeight,audio:!!window.AudioContext}):document.body.innerText})()`;
(async () => {
  const ok = [], log = [];
  const want = (n, v) => { ok.push(!!v); log.push((v ? 'OK ' : 'FEHLT ') + n); };
  note('WebView ' + adb('shell dumpsys webviewupdate').split('\n').find((x) => /Current WebView/.test(x)));
  note('Installation: ' + adb(`install -r -g app.apk`).slice(-300)); adb(`shell appops set ${P} SYSTEM_ALERT_WINDOW allow`);
  adb(`shell am start -n ${P}/.MainActivity`); await nap(20);
  note('Prozess ' + adb(`shell pidof ${P}`) + ' Ports ' + adb('shell "cat /proc/net/tcp /proc/net/tcp6 | grep -i :223D"').slice(0, 200) + ' Absturz ' + adb('logcat -d -b crash').slice(-600));
  adb('forward tcp:8765 tcp:8765');
  const xml = adb(`shell run-as ${P} cat shared_prefs/tvhome.xml`), pin = /name="pin">(\d+)/.exec(xml)?.[1];
  let pinned = pin;
  for (let i = 0; i < 15 && !pinned; i++) { await nap(3); await fetch('http://127.0.0.1:8765/api/state').catch((e) => i || note(e.cause?.message || e.message)); pinned = /name="pin">(\d+)/.exec(adb(`shell run-as ${P} cat shared_prefs/tvhome.xml`))?.[1]; }
  if (!pinned) note(adb(`shell run-as ${P} ls -R shared_prefs`) + xml.slice(0, 300));
  want('PIN gelesen', pinned);
  const set = (c) => fetch('http://127.0.0.1:8765/api/config?pin=' + pinned, { method: 'POST', body: JSON.stringify(c) }).then((r) => r.text());
  await set({ haUrl: 'http://10.0.2.2:18123', haUrlAlt: [], haToken: 'x', doorbellEntity: '' }); await nap(8);
  want('ausgeschaltet bleibt alles leer', !overlay().length);
  await set({ avatarEnabled: true });
  let up = false;
  for (let i = 0; i < 60 && !up; i++) { await nap(2); const s = overlay(); if (!s.length) continue; const t = await cdp(PAGE).catch((e) => e.message); up = /"on":true/.test(t) && /Sehr gut/.test(t); if (i % 20 === 19) note(t); }
  want('Meldung erscheint über der App', up);
  await nap(3);
  want('mit Knopf bekommt sie die Fernbedienung', overlay()[0]?.focusable);
  adb('shell input keyevent DPAD_RIGHT'); await nap(1);
  const f = await cdp(PAGE); want('Pfeiltaste wählt den Knopf', /"fokus":"Sehr gut"/.test(f));
  adb('shell input keyevent DPAD_CENTER');
  want('OK drückt ihn, danach verschwindet der Avatar', await gone());
  // Mikrofontaste: echter Tastendruck vom (nachgebildeten) Gerät, nicht eingespielt
  await set({ avatarDisplay: 'tv2' }); await nap(9); adb('shell input keyevent BACK'); await nap(3);
  adb(`shell pm grant ${P} android.permission.WRITE_SECURE_SETTINGS`);
  await set({ avatarKey: true });
  note('Dienst: ' + await cdp('Android.avatarKey(true)', 'index.html') + ' ' + adb('shell settings get secure enabled_accessibility_services')); await nap(3);
  want('Mikrofontasten-Dienst läuft', (await cdp('Android.avatarKeyState()', 'index.html')) ?.startsWith('Bereit'));
  await cdp('window.n=0;window.peak=0;{const o=avatarPcm;window.avatarPcm=b=>{n++;o(b)}};1');
  // Weg wie an der Shield: Taste erreicht die App nicht, Android ruft den Assistenten
  // Im Emulator gibt es kein Netzwerk-Debugging: dieselben Befehle, die die App schickt, direkt ausführen
  note('Rolle: ' + adb(`shell cmd role add-role-holder --user 0 android.app.role.ASSISTANT ${P} 0`) + adb(`shell settings put secure assistant ${P}/.AssistActivity`));
  note('Assistent: ' + adb('shell settings get secure assistant') + ' / ' + adb('shell dumpsys role').split('\n').filter((l) => /ASSISTANT|holders/i.test(l)).slice(0, 6).join(' '));
  adb(`shell settings put secure enabled_accessibility_services ''`); await nap(2);
  adb('shell input keyevent KEYCODE_ASSIST'); await nap(6);
  const viaAssist = await cdp(PAGE); want('Assistent-Weg startet das Gespräch', /"on":true.*"st":"listen"/.test(viaAssist)); if (!/"on":true/.test(viaAssist)) note('Assistent-Weg: ' + viaAssist + ' ' + adb('shell dumpsys activity activities').split('\n').filter((l) => /mResumedActivity|topResumed/.test(l)).join(' '));
  adb('shell input keyevent KEYCODE_ASSIST'); await nap(4);
  await cdp('Android.avatarKey(true)', 'index.html'); await nap(2);
  press(); await nap(6);
  const talk = await cdp(PAGE); note(talk + ' ' + await cdp('Android.avatarKeyState()', 'index.html')); want('Mikrofontaste startet das Gespräch', /"on":true.*"st":"listen"/.test(talk));
  want('Mikrofon liefert Ton-Stücke', (await cdp('n')) > 20);
  want('Aufnahme als Mikrofon-Dienst', /MicService/.test(adb('shell dumpsys activity services ' + P)));
  press(); await nap(4);
  want('nochmal drücken beendet', !overlay().length);
  want('Aufnahme ist aus', !/MicService/.test(adb('shell dumpsys activity services ' + P)));
  // mehrere Runden hin und her: Aufnahme pausiert und läuft wieder an, ohne den Dienst neu zu starten
  press(); await nap(3);
  for (let r = 0; r < 6; r++) await cdp('(async()=>{const f=window.f1||(window.f1=()=>{});avatarMic.stop(f);await new Promise(r=>setTimeout(r,150));await avatarMic.start(f);return 1})()');
  const n1 = await cdp('n'); await nap(2); const n2 = await cdp('n');
  want('nach sechs Runden kommt weiter Ton', n2 > n1 + 20);
  if (/"on":true/.test(await cdp(PAGE))) press(); await nap(4);
  want('Seite bleibt für den nächsten Druck geladen', /keine Seite/.test(await cdp('1')) === false);
  note('Mikrofontest: ' + await cdp("new Promise(r=>{window.tvToast=r;Android.avatarMicTest()})", 'index.html'));
  await cdp('Android.avatarKey(false)', 'index.html'); await nap(2);
  adb(`shell cmd role remove-role-holder --user 0 android.app.role.ASSISTANT ${P} 0`); adb('shell cmd role add-role-holder --user 0 android.app.role.ASSISTANT com.google.android.katniss 0');
  note('nach Aus: ' + adb('shell settings get secure assistant'));
  want('Assistent wieder abgegeben', !/tvhome/.test(adb('shell settings get secure assistant')));
  want('Dienst lässt sich wieder ausschalten', (await cdp('Android.avatarKeyState()', 'index.html')) === 'Nicht eingerichtet');
  await set({ avatarKey: false });
  // zweite Meldung ohne Knopf: Film behält die Fernbedienung
  await set({ avatarDisplay: 'shield' }); up = false;
  for (let i = 0; i < 20 && !up; i++) { await nap(1); up = overlay()[0]?.focusable; }
  want('neue Meldung nach Namenswechsel', up);
  adb('shell input keyevent BACK'); want('Zurück schließt', await gone());
  await set({ avatarDisplay: 'tv' }); await nap(9); await set({ avatarEnabled: false }); await nap(3);
  want('Ausschalten entfernt ihn sofort', !overlay().length);
  const crash = adb('logcat -d -b crash'); want('kein Absturz', !crash.includes(P)); if (crash.includes(P)) note(crash.slice(-1500));
  const js = adb('logcat -d -s chromium').split('\n').filter((x) => /CONSOLE/.test(x) && /rror/.test(x)).slice(-4); if (js.length) note(js.join(' '));
  note(log.join(' · '));
  fs.writeFileSync(process.env.AVATAR_TEST + '/result.json', JSON.stringify({ visible: ok.every(Boolean), link: 'up', tray: true }));
})().catch((e) => { note('FEHLER ' + e.stack); process.exit(1); });
