#!/usr/bin/env python3
"""Integration smoke test with a temporary calendar; no private data is printed."""
import pathlib
import re
import shlex
import subprocess
import time
import urllib.parse
import uuid
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta, timezone
from caldav_probe import DAV, CAL, propfind, find_href, same_origin, successful_properties
from yandex_check import request

values = {}
for line in pathlib.Path('.env').read_text(encoding='utf-8').splitlines():
    key, sep, value = line.partition('=')
    if sep and key.strip() in ('LOGIN', 'PASSWORD'):
        values[key.strip()] = shlex.split(value)[0]

def adb(*args):
    return subprocess.run(['adb', *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout

def foreground():
    state = adb('shell', 'dumpsys', 'activity', 'activities').decode(errors='replace')
    if not any('topResumedActivity=' in line and 'ru.caldavtask/.MainActivity' in line for line in state.splitlines()):
        raise RuntimeError('App is not in foreground; device input stopped')

def dump():
    adb('shell', 'uiautomator', 'dump', '/data/local/tmp/caldavtask-alarm-ui.xml')
    try:
        return ET.fromstring(adb('exec-out', 'cat', '/data/local/tmp/caldavtask-alarm-ui.xml'))
    finally:
        adb('shell', 'rm', '/data/local/tmp/caldavtask-alarm-ui.xml')

def tap(node):
    bounds = list(map(int, re.findall(r'\d+', node.get('bounds', ''))))
    if len(bounds) != 4 or bounds[2] <= bounds[0] or bounds[3] <= bounds[1]:
        raise RuntimeError('UI element is not visible')
    foreground()
    adb('shell', 'input', 'tap', str((bounds[0]+bounds[2])//2), str((bounds[1]+bounds[3])//2))

base = 'https://caldav.yandex.ru/'
login, password = values['LOGIN'], values['PASSWORD']
principal = same_origin(base, find_href(propfind(base, login, password, 0, '<d:current-user-principal/>'), DAV + 'current-user-principal'))
home = same_origin(base, find_href(propfind(principal, login, password, 0, '<c:calendar-home-set/>'), CAL + 'calendar-home-set'))
name = 'CalDavTaskAlarmTest' + uuid.uuid4().hex
requested = urllib.parse.urljoin(home.rstrip('/') + '/', uuid.uuid4().hex + '/')
body = ('<?xml version="1.0"?><c:mkcalendar xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:set><d:prop><d:displayname>' + name + '</d:displayname><c:supported-calendar-component-set><c:comp name="VEVENT"/></c:supported-calendar-component-set></d:prop></d:set></c:mkcalendar>').encode()
status, _, _ = request(requested, login, password, 'MKCALENDAR', body, {'Content-Type': 'application/xml'})
if status not in (200, 201, 204):
    raise RuntimeError('Temporary calendar creation failed')
actual = None
event_url = None
def find_calendar():
    listing = propfind(home, login, password, 1, '<d:displayname/>')
    matches = [same_origin(base, item.findtext(DAV+'href')) for item in listing.findall(DAV+'response') if any(p.findtext(DAV+'displayname') == name for p in successful_properties(item))]
    if len(matches) > 1: raise RuntimeError('More than one matching temporary calendar')
    return matches[0] if matches else None

try:
    for attempt in range(10):
        actual = find_calendar()
        if actual is not None: break
        time.sleep(1)
    if actual is None: raise RuntimeError('Unable to identify temporary calendar')
    uid = str(uuid.uuid4())
    event_url = urllib.parse.urljoin(actual.rstrip('/') + '/', uid + '.ics')
    now = datetime.now(timezone.utc)
    start = '20300101'
    end = '20300102'
    stamp = now.strftime('%Y%m%dT%H%M%SZ')
    event = ('BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//CalDavTask//Test//EN\r\nBEGIN:VEVENT\r\nUID:' + uid + '\r\nDTSTAMP:' + stamp + '\r\nSUMMARY:CalDavTask series test\r\nDTSTART;VALUE=DATE:' + start + '\r\nDTEND;VALUE=DATE:' + end + '\r\nRRULE:FREQ=DAILY;COUNT=3\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n').encode()
    status, _, _ = request(event_url, login, password, 'PUT', event, {'Content-Type':'text/calendar; charset=utf-8', 'If-None-Match':'*'})
    if status not in (200, 201, 204): raise RuntimeError('Temporary event creation failed')
    foreground()
    root = dump()
    saved = next((n for n in root.iter('node') if ' — https://' in n.get('text', '')), None)
    if saved is not None:
        tap(saved); time.sleep(1); root = dump()
    refresh = next((n for n in root.iter('node') if n.get('text', '') in ('Обновить', 'Refresh')), None)
    if refresh is None: raise RuntimeError('Collection refresh is not visible')
    tap(refresh); time.sleep(5)
    target = None
    for _ in range(8):
        root = dump()
        target = next((n for n in root.iter('node') if name in n.get('text', '') and n.get('bounds') != '[0,0][0,0]'), None)
        if target is not None: break
        foreground(); adb('shell', 'input', 'swipe', '500', '2100', '500', '700', '400'); time.sleep(0.5)
    if target is None: raise RuntimeError('Temporary calendar not visible')
    tap(target); time.sleep(8)
    remote_listing = propfind(actual, login, password, 1, '<d:getetag/>')
    hrefs = [x.findtext(DAV+'href') for x in remote_listing.findall(DAV+'response') if (x.findtext(DAV+'href') or '').endswith(uid + '.ics')]
    if len(hrefs) != 1: raise RuntimeError('Test event not found')
    control = None
    for _ in range(8):
        root = dump()
        control = next((n for n in root.iter('node') if n.get('text', '') in ('Удалить одно повторение', 'Remove one occurrence')), None)
        if control is not None: break
        foreground(); adb('shell', 'input', 'swipe', '500', '2100', '500', '700', '400'); time.sleep(0.5)
    if control is None: raise RuntimeError('Occurrence control not visible')
    tap(control); time.sleep(1); root = dump()
    field = next((n for n in root.iter('node') if n.get('class', '').endswith('EditText')), None)
    if field is None: raise RuntimeError('Occurrence date input missing')
    tap(field); foreground(); adb('shell', 'input', 'keyevent', 'KEYCODE_MOVE_END')
    for _ in range(10): foreground(); adb('shell', 'input', 'keyevent', 'KEYCODE_DEL')
    foreground(); adb('shell', 'input', 'text', '2030-01-02')
    foreground(); adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
    root = dump()
    confirm = next((n for n in root.iter('node') if n.get('text', '') in ('Удалить', 'Delete')), None)
    if confirm is None: raise RuntimeError('Occurrence confirmation missing')
    tap(confirm); time.sleep(8)
    status, _, result = request(event_url, login, password, 'GET')
    print('Android single occurrence deletion reached CalDAV:', status == 200 and b'EXDATE;VALUE=DATE:20300102' in result)
finally:
    if actual is None:
        for attempt in range(10):
            actual = find_calendar()
            if actual is not None: break
            time.sleep(1)
    if event_url is not None:
        for attempt in range(6):
            status, etag, _ = request(event_url, login, password, 'GET')
            if status != 404: break
            time.sleep(1)
        if status == 200 and etag:
            status, _, _ = request(event_url, login, password, 'DELETE', headers={'If-Match':etag})
            print('Temporary event cleanup HTTP:', status)
    if actual is not None:
        listing = propfind(actual, login, password, 1, '<d:getetag/>')
        if len(listing.findall(DAV+'response')) != 1:
            raise RuntimeError('Temporary calendar is not empty; cleanup stopped')
        status, _, _ = request(actual, login, password, 'DELETE')
        print('Temporary calendar cleanup HTTP:', status)
        if status not in (200, 204): raise RuntimeError('Temporary calendar cleanup failed')
        if actual is not None:
            try:
                foreground()
                root = dump()
                back = next((n for n in root.iter('node') if n.get('text', '') in ('Назад', 'Back')), None)
                if back is not None: tap(back); time.sleep(1)
                root = dump()
                refresh = next((n for n in root.iter('node') if n.get('text', '') in ('Обновить', 'Refresh')), None)
                if refresh is not None:
                    tap(refresh); time.sleep(8)
                    print('Temporary calendar removed from Android list')
            except Exception:
                print('Android reminder cleanup could not be verified')
