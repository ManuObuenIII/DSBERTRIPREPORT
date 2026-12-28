"""Coordinator contact = whoever pressed START DUTY in the dashboard (COORDINATOR DUTY tab), not the shift hours.
   python3 coord_duty_patch.py <file> [<file> ...]
   Patches whichever it is given: the Trip Report page (Index.html / index.html / app.html), Code.gs, Api.gs.
   Safe to run twice: a file already patched is left alone."""
import sys

MARK = 'getCoordDuty'

# ---------- the page ----------
OLD_APPLY = "try { Coord.set(data.coordinators || []); } catch (e) {}"
NEW_APPLY = "try { Coord.set(data.coordinators || [], data.coordDuty); } catch (e) {}"

OLD_HEAD = """        var Coord = (function () {
          var list = [], timer = null, shown = '';
          function onDuty(now) {
            var h = now.getHours() + now.getMinutes() / 60;
            for (var i = 0; i < list.length; i++) {
              var c = list[i], f = c.from, t = c.to;
              if (f === t || (f < t ? (h >= f && h < t) : (h >= f || h < t))) return c;
            }
            return list[0] || null;
          }
"""
NEW_HEAD = """        var Coord = (function () {
          var list = [], timer = null, shown = '';
          var duty = null, dutyAt = 0, DUTY_STALE_MS = 6 * 3600000;   // duty: names who pressed START DUTY in the dashboard (getCoordDuty)
          function toks(s) {
            s = String(s || '').toUpperCase();
            try { s = s.normalize('NFD').replace(/[\\u0300-\\u036f]/g, ''); } catch (e) {}
            return s.replace(/[^A-Z0-9 ]+/g, ' ').split(' ').filter(Boolean);
          }
          function sameName(a, b) {
            a = toks(a); b = toks(b);
            if (!a.length || !b.length) return false;
            var s = a.length <= b.length ? a : b, l = s === a ? b : a;
            return s.every(function (t) { return l.indexOf(t) !== -1; });
          }
          function bySchedule(now, arr) {
            var h = now.getHours() + now.getMinutes() / 60;
            for (var i = 0; i < arr.length; i++) {
              var c = arr[i], f = c.from, t = c.to;
              if (f === t || (f < t ? (h >= f && h < t) : (h >= f || h < t))) return c;
            }
            return null;
          }
          /* Only a coordinator who has pressed START DUTY (and not END DUTY) is shown. Nobody on duty, or the server has not
             said for 6 hours -> no coordinator button, Sir Manu only. Two on duty at a shift change -> the one whose hours it is. */
          function onDuty(now) {
            if (!duty || !duty.length || now.getTime() - dutyAt > DUTY_STALE_MS) return null;
            var on = list.filter(function (c) { return duty.some(function (n) { return sameName(c.name, n); }); });
            if (!on.length) return null;
            return bySchedule(now, on) || on[0];
          }
          function setDuty(d) {
            if (!d || !Array.isArray(d.names)) return;
            duty = d.names; dutyAt = Number(d.at) || Date.now();
            try { localStorage.setItem('fleet:coordDuty', JSON.stringify({ names: duty, at: dutyAt })); } catch (e) {}
            render();
          }
          function pollDuty() {
            if (document.hidden || (typeof navigator !== 'undefined' && navigator.onLine === false)) return;
            try { serverT(15000, 'getCoordDuty').then(setDuty, function () {}); } catch (e) {}
          }
          try { var saved = JSON.parse(localStorage.getItem('fleet:coordDuty') || 'null'); if (saved && Array.isArray(saved.names)) { duty = saved.names; dutyAt = Number(saved.at) || 0; } } catch (e) {}
"""

OLD_SET = """            set: function (arr) {
              list = (arr || []).filter(function (c) { return c && c.name; });
              render();
              if (!timer) timer = setInterval(render, 60000);   // switches by itself at 6 AM / 6 PM
            },
"""
NEW_SET = """            set: function (arr, d) {
              list = (arr || []).filter(function (c) { return c && c.name; });
              if (d && Array.isArray(d.names) && (Number(d.at) || 0) >= dutyAt) { duty = d.names; dutyAt = Number(d.at) || Date.now(); }
              render();
              if (!timer) {
                timer = setInterval(render, 60000);
                setInterval(pollDuty, 120000);   // START DUTY / END DUTY in the dashboard shows here within 2 minutes
                document.addEventListener('visibilitychange', function () { if (!document.hidden) pollDuty(); });
                if (!d) pollDuty();
              }
            },
            setDuty: setDuty,
"""

# ---------- Code.gs ----------
OLD_RULES = "  master.rules = STATUS_RULES;"
NEW_RULES = "  master.coordDuty = getCoordDuty();   // fresh every time (not from the master cache)\n  master.rules = STATUS_RULES;"
GS_APPEND = """

/* -------------------------------------------------------------------- */
/* Coordinators on duty = pressed START DUTY in the dashboard (DB_ID ->  */
/* tab "COORDINATOR DUTY": A date, B username, C name, D start duty,     */
/* E end duty, F hours, G note) and have not pressed END DUTY. The app   */
/* shows only these coordinators' contact. A shift left open for more    */
/* than 20 hours (or marked NO END DUTY) does not count.                 */
/* -------------------------------------------------------------------- */
var COORD_DUTY_SHEET = "COORDINATOR DUTY";
var COORD_DUTY_MAX_HOURS = 20;
function getCoordDuty() {
  var out = { at: Date.now(), names: [] };
  try {
    var sh = SpreadsheetApp.openById(DB_ID).getSheetByName(COORD_DUTY_SHEET);
    if (!sh || sh.getLastRow() < 2) return out;
    var last = sh.getLastRow(), first = Math.max(2, last - 79), now = out.at, seen = {};
    sh.getRange(first, 1, last - first + 1, 7).getValues().forEach(function (r) {
      var st = r[3] instanceof Date ? r[3].getTime() : 0, en = r[4] instanceof Date ? r[4].getTime() : 0;
      var name = String(r[2] || r[1] || "").trim().toUpperCase();
      if (!st || !name || en) return;
      if (String(r[6] || "").toUpperCase().indexOf("NO END DUTY") !== -1) return;
      if (now - st > COORD_DUTY_MAX_HOURS * 3600000 || st > now + 600000) return;
      if (!seen[name]) { seen[name] = 1; out.names.push(name); }
    });
  } catch (e) {}
  return out;
}
"""

# ---------- Api.gs ----------
OLD_API = "'getChatVoice', "
NEW_API = "'getChatVoice', 'getCoordDuty', "


def swap(src, old, new, what):
    assert src.count(old) == 1, 'expected exactly one "%s" (%d found)' % (what, src.count(old))
    return src.replace(old, new)


for path in sys.argv[1:]:
    src = open(path, encoding='utf-8').read()
    if MARK in src:
        print('already patched', path); continue
    if 'var Coord = (function () {' in src:
        out = swap(src, OLD_APPLY, NEW_APPLY, 'Coord.set call')
        out = swap(out, OLD_HEAD, NEW_HEAD, 'Coord head')
        out = swap(out, OLD_SET, NEW_SET, 'Coord.set')
    elif 'function getInitialAppData()' in src:
        out = swap(src, OLD_RULES, NEW_RULES, 'master.rules') + GS_APPEND
    elif 'var API_FUNCTIONS = [' in src:
        out = swap(src, OLD_API, NEW_API, 'API list')
    else:
        raise SystemExit('do not know this file: ' + path)
    open(path, 'w', encoding='utf-8').write(out)
    print('patched', path, len(src), '->', len(out))
