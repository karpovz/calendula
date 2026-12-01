#!/usr/bin/env python3
"""Move one isolated test event through Android; clean only verified test resources."""
import pathlib
import re
import shlex
import subprocess
import time
import urllib.parse
import uuid
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from caldav_probe import DAV, CAL, propfind, find_href, same_origin, successful_properties
from yandex_check import request

values = {}
for line in pathlib.Path('.env').read_text(encoding='utf-8').splitlines():
    key, sep, value = line.partition('=')
    if sep and key.strip() in ('LOGIN', 'PASSWORD'):
        values[key.strip()] = shlex.split(value)[0]
login, password = values['LOGIN'], values['PASSWORD']

def adb(*args):
    return subprocess.run(['adb', *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout
def foreground():
    state = adb('shell', 'dumpsys', 'activity', 'activities').decode(errors='replace')
    if not any('topResumedActivity=' in x and 'ru.caldavtask/.MainActivity' in x for x in state.splitlines()):
        raise RuntimeError('App not foreground; input stopped')
def dump():
    adb('shell', 'uiautomator', 'dump', '/data/local/tmp/caldavtask-move.xml')
    try: return ET.fromstring(adb('exec-out', 'cat', '/data/local/tmp/caldavtask-move.xml'))
    finally: adb('shell', 'rm', '/data/local/tmp/caldavtask-move.xml')
def tap(node):
    b = list(map(int, re.findall(r'\d+', node.get('bounds', ''))))
    if len(b) != 4 or b[2] <= b[0] or b[3] <= b[1]: raise RuntimeError('Control not visible')
    foreground(); adb('shell', 'input', 'tap', str((b[0]+b[2])//2), str((b[1]+b[3])//2))
def find_ui(predicate, scroll=False):
    for _ in range(8 if scroll else 1):
        root = dump()
        node = next((n for n in root.iter('node') if predicate(n.get('text', '')) and n.get('bounds') != '[0,0][0,0]'), None)
        if node is not None: return node
        if scroll:
            foreground(); adb('shell', 'input', 'swipe', '500', '2100', '500', '700', '400'); time.sleep(0.5)
    return None

base = 'https://caldav.yandex.ru/'
principal = same_origin(base, find_href(propfind(base, login, password, 0, '<d:current-user-principal/>'), DAV+'current-user-principal'))
home = same_origin(base, find_href(propfind(principal, login, password, 0, '<c:calendar-home-set/>'), CAL+'calendar-home-set'))
prefix = 'CalDavTaskMoveUi' + uuid.uuid4().hex
names = [prefix+'A', prefix+'B']; created = []; calendars = []; uid = str(uuid.uuid4()); queued = False; finished = False
def find_calendar(name):
    root = propfind(home, login, password, 1, '<d:displayname/>')
    matches = [same_origin(base, x.findtext(DAV+'href')) for x in root.findall(DAV+'response') if any(p.findtext(DAV+'displayname') == name for p in successful_properties(x))]
    if len(matches) > 1: raise RuntimeError('Ambiguous test calendar')
    return matches[0] if matches else None
def resources(calendar):
    root = propfind(calendar, login, password, 1, '<d:getetag/>')
    return [same_origin(base, x.findtext(DAV+'href')) for x in root.findall(DAV+'response') if same_origin(base, x.findtext(DAV+'href')).rstrip('/') != calendar.rstrip('/')]

try:
    for name in names:
        path = urllib.parse.urljoin(home.rstrip('/')+'/', uuid.uuid4().hex+'/')
        xml = ('<?xml version="1.0"?><c:mkcalendar xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:set><d:prop><d:displayname>'+name+'</d:displayname><c:supported-calendar-component-set><c:comp name="VEVENT"/></c:supported-calendar-component-set></d:prop></d:set></c:mkcalendar>').encode()
        status, _, _ = request(path, login, password, 'MKCALENDAR', xml, {'Content-Type':'application/xml'})
        if status not in (200, 201, 204): raise RuntimeError('Cannot create test calendar')
        created.append(name)
    for name in names:
        found = None
        for _ in range(12):
            found = find_calendar(name)
            if found: break
            time.sleep(1)
        if not found: raise RuntimeError('Test calendar not discoverable')
        calendars.append(found)
    source = urllib.parse.urljoin(calendars[0].rstrip('/')+'/', uid+'.ics')
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    event = ('BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//CalDavTask//Test//EN\r\nBEGIN:VEVENT\r\nUID:'+uid+'\r\nDTSTAMP:'+stamp+'\r\nSUMMARY:CalDavTask move UI test\r\nDTSTART;VALUE=DATE:20300101\r\nDTEND;VALUE=DATE:20300102\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n').encode()
    for attempt in range(8):
        status, _, _ = request(source, login, password, 'PUT', event, {'Content-Type':'text/calendar; charset=utf-8','If-None-Match':'*'})
        if status != 404: break
        time.sleep(2)
    if status not in (200, 201, 204): raise RuntimeError('Cannot create test event (HTTP %s)' % status)
    foreground(); root = dump()
    saved = next((n for n in root.iter('node') if ' — https://' in n.get('text', '')), None)
    if saved is not None: tap(saved); time.sleep(1)
    root = dump()
    back = next((n for n in root.iter('node') if n.get('text', '') in ('Назад', 'Back')), None)
    if back is not None: tap(back); time.sleep(1)
    refresh = find_ui(lambda text: text in ('Обновить', 'Refresh'))
    if refresh is None: raise RuntimeError('Refresh control missing')
    tap(refresh); time.sleep(5)
    source_button = find_ui(lambda text: names[0] in text, scroll=True)
    if source_button is None: raise RuntimeError('Source calendar not visible')
    tap(source_button); time.sleep(8)
    move = find_ui(lambda text: text in ('Перенести', 'Move'), scroll=True)
    if move is None: raise RuntimeError('Move control not visible')
    tap(move); time.sleep(1)
    target = find_ui(lambda text: text == names[1], scroll=True)
    if target is None: raise RuntimeError('Target calendar not visible')
    tap(target); queued = True
    stable = 0
    for _ in range(10):
        time.sleep(3)
        source_items = resources(calendars[0]); target_items = resources(calendars[1])
        if not source_items and len(target_items) == 1:
            status, _, data = request(target_items[0], login, password, 'GET')
            if status == 200 and ('UID:'+uid).encode() in data:
                stable += 1
            else: stable = 0
        else: stable = 0
        if stable >= 2: break
    foreground(); adb('shell', 'input', 'swipe', '500', '500', '500', '2100', '400'); time.sleep(1)
    refresh = find_ui(lambda text: text in ('Обновить', 'Refresh'))
    if refresh is not None: tap(refresh); time.sleep(5)
    root = dump()
    pending = any(n.get('text', '').startswith(('Перенос события:', 'Перенос требует внимания.', 'Moving event', 'Move needs attention')) for n in root.iter('node'))
    finished = stable >= 2 and not pending
    print('Android event move verified on CalDAV:', finished)
    print('Last observed source/destination resource counts:', len(source_items), len(target_items))
    if not finished:
        try:
            root = dump()
            labels = [n.get('text', '') for n in root.iter('node')]
            for label in ('Перенос события: ожидание проверки копии.', 'Перенос события: удаление исходника после проверки копии.', 'Moving event: waiting to verify the copy.', 'Moving event: removing the source after verifying the copy.'):
                if label in labels: print('Transfer phase:', label)
            print('Copy verification needs attention:', any(x.startswith(('Перенос требует внимания. Не удалось проверить копию', 'Move needs attention. The destination copy')) for x in labels))
            print('Source change needs attention:', any(x.startswith(('Перенос требует внимания. Исходник изменился', 'Move needs attention. The source changed')) for x in labels))
            print('Transfer still pending:', any(x.startswith(('Перенос события:', 'Moving event')) for x in labels))
        except Exception:
            print('Transfer state could not be read')
finally:
    if queued and not finished:
        try:
            foreground(); adb('shell', 'input', 'swipe', '500', '500', '500', '2100', '400'); time.sleep(1)
            stop = find_ui(lambda text: text in ('Остановить перенос', 'Stop transfer'))
            if stop is None: raise RuntimeError('Move cannot be stopped automatically')
            tap(stop); time.sleep(1)
            root = dump()
            confirmations = [n for n in root.iter('node') if n.get('text', '') in ('Остановить перенос', 'Stop transfer')]
            if len(confirmations) < 2: raise RuntimeError('Stop confirmation missing')
            confirm = max(confirmations, key=lambda n: list(map(int, re.findall(r'\d+', n.get('bounds', ''))))[1])
            tap(confirm); time.sleep(2); queued = False
        except Exception:
            print('Test transfer needs manual review; temporary calendars retained')
    if not queued or finished:
        for name in created:
            calendar = None
            for _ in range(12):
                calendar = find_calendar(name)
                if calendar: break
                time.sleep(1)
            if not calendar:
                print('Temporary calendar not found for cleanup:', name); continue
            found = resources(calendar)
            safe = True
            for href in found:
                status, etag, data = request(href, login, password, 'GET')
                if status != 200 or not etag or ('UID:'+uid).encode() not in data:
                    safe = False; break
            if not safe:
                print('Cleanup stopped: unexpected or unreadable resource'); continue
            for href in found:
                status, etag, _ = request(href, login, password, 'GET')
                if status == 200 and etag: request(href, login, password, 'DELETE', headers={'If-Match':etag})
            if not resources(calendar):
                status, _, _ = request(calendar, login, password, 'DELETE')
                print('Temporary calendar cleanup HTTP:', status)
            else: print('Cleanup stopped: test calendar still contains data')
