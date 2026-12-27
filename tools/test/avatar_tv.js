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
  await set({ avatarEnabled: true }); await nap(30);
  const seen = () => adb('logcat -d -s tvhome').split('\n').filter((x) => /Wiedergabe|Taste:|subscribe/.test(x)).map((x) => x.split('tvhome')[1]);
  const sent = () => { try { return fs.readFileSync('/tmp/playing.log', 'utf8').trim().split('\n'); } catch (_) { return []; } };
  note('Anfang ' + seen().join('|') + ' // ' + sent().join('|'));
  want('Zustand nach dem Verbinden gemeldet', sent().some((x) => /"playing":false/.test(x)));
  adb('shell input keyevent BACK'); await gone(20); await nap(3);
  adb(`shell am start -n ${P}/.MainActivity`); await nap(4);
  adb('shell input keyevent DPAD_DOWN');
  note('Ton an: ' + await cdp("(async()=>{const c=window.tc=new AudioContext();await c.resume();const o=c.createOscillator(),g=c.createGain();g.gain.value=.3;o.connect(g).connect(c.destination);o.start();return c.state})()", 'index.html')); await nap(6);
  note('Musik aktiv: ' + adb('shell dumpsys audio').split('\n').filter((x) => /AudioPlaybackConfiguration.*started/.test(x)).slice(0, 3).join(' '));
  want('Wiedergabe erkannt und gemeldet', /"playing":true/.test(sent().at(-1))); note(seen().join('|') + ' // ' + sent().join('|'));
  adb(`shell cmd role add-role-holder --user 0 android.app.role.ASSISTANT ${P} 0`); adb(`shell settings put secure assistant ${P}/.AssistActivity`); await nap(1);
  adb('shell input keyevent KEYCODE_ASSIST'); await nap(6);
  want('Mikrofontaste lädt den Lautsprecher ein', sent().some((x) => /"invite":300/.test(x)));
  want('Taste startet trotzdem das Gespräch', overlay().length);
  note('Film läuft weiter, Avatar offen: ' + sent().join('|'));
  adb('shell input keyevent BACK'); await gone(12); await nap(4);
  note('Ton aus: ' + await cdp("tc.close().then(()=>'zu')", 'index.html')); await nap(9);
  want('Ende gemeldet', /"playing":false/.test(sent().at(-1))); note(seen().join('|') + ' // ' + sent().join('|'));
  const crash = adb('logcat -d -b crash'); want('kein Absturz', !crash.includes(P)); if (crash.includes(P)) note(crash.slice(-1500));
  const js = adb('logcat -d -s chromium').split('\n').filter((x) => /CONSOLE/.test(x) && /rror/.test(x)).slice(-4); if (js.length) note(js.join(' '));
  note(log.join(' · '));
  fs.writeFileSync(process.env.AVATAR_TEST + '/result.json', JSON.stringify({ visible: ok.every(Boolean), link: 'up', tray: true }));
})().catch((e) => { note('FEHLER ' + e.stack); process.exit(1); });
