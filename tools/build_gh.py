"""Builds the Trip Report page for GitHub / the Android app from the Apps Script Index.html.
   python3 build_gh.py <Index.html> <out.html>
   Adds: install links (manifest, icons), and an adapter so google.script.run calls go to the web app's doPost (Api.gs)."""
import sys
API = 'https://34-143-242-183.sslip.io/trip/exec'
src = open(sys.argv[1], encoding='utf-8').read()
HEAD = '''    <title>DSBER Trip Report</title>
    <link rel="manifest" href="manifest.json">
    <meta name="theme-color" content="#0d2a5c">
    <link rel="icon" href="trip-192.png">
    <meta name="mobile-web-app-capable" content="yes">
    <link rel="apple-touch-icon" href="trip-apple.png">
    <meta name="apple-mobile-web-app-capable" content="yes">
    <meta name="apple-mobile-web-app-title" content="Trip Report">
    <meta name="apple-mobile-web-app-status-bar-style" content="default">
    <link rel="preconnect" href="https://34-143-242-183.sslip.io">
    <link rel="preconnect" href="https://script.googleusercontent.com">
    <script>
    /* Outside Apps Script (GitHub, the Android app) there is no google.script.run: the same calls go to the web app's
       doPost (Api.gs) as fetch requests. Inside Apps Script this does nothing. window.TRIP_API can point somewhere else. */
    (function () {
      if (window.google && google.script && google.script.run) return;
      var API = window.TRIP_API || '%s';
      window.TRIP_API = API;
      if (window.AndroidTrip) { try { localStorage.setItem('fleet:installDone', '1'); } catch (e) {} }   // the Android app is the install
      function call(fn, args, ok, fail) {
        fetch(API, { method: 'POST', headers: { 'Content-Type': 'text/plain;charset=utf-8' }, body: JSON.stringify({ fn: fn, args: args }) })
          .then(function (r) { if (!r.ok) throw new Error('Server ' + r.status); return r.json(); })
          .then(function (j) { if (j && j.ok) { if (ok) ok(j.v); } else { throw new Error((j && j.error) || 'Server error'); } })
          .catch(function (e) { if (fail) fail(e instanceof Error ? e : new Error(String(e))); });
      }
      function runner(ok, fail) {
        return new Proxy({}, { get: function (_, name) {
          if (name === 'withSuccessHandler') return function (f) { return runner(f, fail); };
          if (name === 'withFailureHandler') return function (f) { return runner(ok, f); };
          if (name === 'withUserObject') return function () { return runner(ok, fail); };
          return function () { call(String(name), Array.prototype.slice.call(arguments), ok, fail); };
        } });
      }
      window.google = window.google || {}; google.script = google.script || {}; google.script.run = runner(null, null);
      if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch(function () {});
    })();
    </script>
''' % API
base = '    <base target="_top">\n'
assert src.count(base) == 1
assert '<title>' not in src.split('</head>')[0], 'page already has a title'
out = src.replace(base, HEAD)
# Android app: tell the background GPS service which truck and status to track (it keeps sending with the screen off)
hook = "plate = newPlate || ''; status = newStatus || '';"
assert out.count(hook) == 1
out = out.replace(hook, hook + " try { if (window.AndroidTrip) AndroidTrip.sync(plate, status, window.TRIP_API || ''); } catch (eApp) {}")
# the guide button: open the manual from the server, not the old Apps Script address
import re
out = re.sub(r'https://script\.google\.com/macros/s/[A-Za-z0-9_-]+/exec', API.replace('/exec', ''), out)
open(sys.argv[2], 'w', encoding='utf-8').write(out)
print('ok', len(out))
