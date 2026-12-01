#!/usr/bin/env python3
"""Test CalDAV MOVE using isolated temporary collections and a temporary event."""
import pathlib
import shlex
import time
import urllib.parse
import uuid
import base64
import glob
import os
import subprocess
from collections import Counter
from datetime import datetime, timezone
from caldav_probe import DAV, CAL, propfind, find_href, same_origin, successful_properties
from yandex_check import request

values = {}
for line in pathlib.Path('.env').read_text(encoding='utf-8').splitlines():
    key, sep, value = line.partition('=')
    if sep and key.strip() in ('LOGIN', 'PASSWORD'):
        values[key.strip()] = shlex.split(value)[0]
login, password = values['LOGIN'], values['PASSWORD']
base = 'https://caldav.yandex.ru/'
principal = same_origin(base, find_href(propfind(base, login, password, 0, '<d:current-user-principal/>'), DAV + 'current-user-principal'))
home = same_origin(base, find_href(propfind(principal, login, password, 0, '<c:calendar-home-set/>'), CAL + 'calendar-home-set'))
prefix = 'CalDavTaskMoveTest' + uuid.uuid4().hex
names = [prefix + 'A', prefix + 'B']
created = []
uid = str(uuid.uuid4())

def find(name):
    root = propfind(home, login, password, 1, '<d:displayname/>')
    matches = [same_origin(base, x.findtext(DAV+'href')) for x in root.findall(DAV+'response') if any(p.findtext(DAV+'displayname') == name for p in successful_properties(x))]
    if len(matches) > 1: raise RuntimeError('Ambiguous temporary collection')
    return matches[0] if matches else None

try:
    for name in names:
        href = urllib.parse.urljoin(home.rstrip('/')+'/', uuid.uuid4().hex+'/')
        body = ('<?xml version="1.0"?><c:mkcalendar xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:set><d:prop><d:displayname>'+name+'</d:displayname><c:supported-calendar-component-set><c:comp name="VEVENT"/></c:supported-calendar-component-set></d:prop></d:set></c:mkcalendar>').encode()
        status, _, _ = request(href, login, password, 'MKCALENDAR', body, {'Content-Type':'application/xml'})
        if status not in (200, 201, 204): raise RuntimeError('Could not create temporary calendar')
        created.append(name)
    calendars = []
    for name in names:
        for _ in range(12):
            found = find(name)
            if found: break
            time.sleep(1)
        if not found: raise RuntimeError('Temporary calendar not discoverable')
        calendars.append(found)
    source = urllib.parse.urljoin(calendars[0].rstrip('/')+'/', uid+'.ics')
    destination = urllib.parse.urljoin(calendars[1].rstrip('/')+'/', (str(uuid.uuid4()) if os.environ.get('CALDAV_CHECK_RANDOM_HREF') == '1' else uid)+'.ics')
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    body = ('BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//CalDavTask//Test//EN\r\nBEGIN:VEVENT\r\nUID:'+uid+'\r\nDTSTAMP:'+stamp+'\r\nSUMMARY:CalDavTask move test\r\nDTSTART;VALUE=DATE:20300101\r\nDTEND;VALUE=DATE:20300102\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n').encode()
    status, _, _ = request(source, login, password, 'PUT', body, {'Content-Type':'text/calendar; charset=utf-8','If-None-Match':'*'})
    if status not in (200, 201, 204): raise RuntimeError('Could not create temporary event')
    for _ in range(6):
        status, etag, source_body = request(source, login, password, 'GET')
        if status == 200 and etag: break
        time.sleep(1)
    if status != 200 or not etag: raise RuntimeError('Temporary event could not be read')
    status, _, _ = request(source, login, password, 'MOVE', headers={'Destination':destination, 'Overwrite':'F', 'If-Match':etag})
    print('MOVE HTTP:', status)
    source_status, _, _ = request(source, login, password, 'GET')
    if status in (405, 501):
        for _ in range(8):
            if source_status == 200: break
            time.sleep(1)
            source_status, _, _ = request(source, login, password, 'GET')
    destination_status, _, _ = request(destination, login, password, 'GET')
    print('Source absent:', source_status == 404, 'destination readable:', destination_status == 200)
    if status in (405, 501) and source_status == 200:
        copied, _, _ = request(destination, login, password, 'PUT', source_body, {'Content-Type':'text/calendar; charset=utf-8','If-None-Match':'*'})
        print('Conditional copy HTTP:', copied)
        if copied in (200, 201, 204):
            for _ in range(6):
                check, _, data = request(destination, login, password, 'GET')
                if check == 200: break
                time.sleep(1)
            verified = check == 200 and ('UID:'+uid).encode() in data and b'SUMMARY:CalDavTask move test' in data
            print('Copied event identity verified:', verified)
            def semantic_lines(value):
                ignored = {'DTSTAMP', 'CREATED', 'LAST-MODIFIED', 'SEQUENCE', 'PRODID'}
                unfolded = value.decode('utf-8').replace('\r\n ', '').replace('\r\n\t', '').splitlines()
                return Counter(line for line in unfolded if line.split(':',1)[0].split(';',1)[0].upper() not in ignored)
            missing = semantic_lines(source_body) - semantic_lines(data)
            print('Source properties preserved by copy:', not missing)
            print('Missing property names:', sorted({line.split(':',1)[0].split(';',1)[0] for line in missing}))
            def categories(value):
                return [line.split(':', 1)[1] for line in value.decode('utf-8').replace('\r\n ', '').splitlines() if line.split(':',1)[0].split(';',1)[0].upper() == 'CATEGORIES' and ':' in line]
            source_categories, destination_categories = categories(source_body), categories(data)
            print('Source category matches source calendar name:', source_categories == [names[0]])
            print('Destination category matches destination calendar name:', destination_categories == [names[1]])
            print('Category property headers:', [line.split(':',1)[0] for line in source_body.decode('utf-8').replace('\r\n ', '').splitlines() if line.split(':',1)[0].split(';',1)[0].upper() == 'CATEGORIES'])
            if os.environ.get('CALDAV_CHECK_MOVE_COMPARATOR') == '1':
                jars = glob.glob(str(pathlib.Path.home() / '.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/1.9.20/*/*.jar'))
                if len(jars) != 1: raise RuntimeError('Kotlin runtime unavailable')
                cp = '/tmp/caldavtask-move-probe:app/build/tmp/kotlin-classes/debug:' + jars[0]
                subprocess.run(['javac', '-cp', cp, '-d', '/tmp/caldavtask-move-probe', 'tools/MoveVerificationProbe.java'], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                payload = b'\n'.join(base64.b64encode(x) for x in (source_body, data, names[0].encode(), names[1].encode())) + b'\n'
                probe = subprocess.run(['java', '-cp', cp, 'MoveVerificationProbe'], input=payload, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                print('Application comparator accepts actual copy:', probe.stdout.strip() == b'true')
            if verified:
                deleted, _, _ = request(source, login, password, 'DELETE', headers={'If-Match':etag})
                print('Conditional source delete HTTP:', deleted)
finally:
    for name in created:
        calendar = None
        for _ in range(12):
            calendar = find(name)
            if calendar: break
            time.sleep(1)
        if not calendar:
            print('Temporary calendar could not be located for cleanup:', name)
            continue
        listing = propfind(calendar, login, password, 1, '<d:getetag/>')
        resources = [x.findtext(DAV+'href') for x in listing.findall(DAV+'response') if not same_origin(base, x.findtext(DAV+'href')).rstrip('/') == calendar.rstrip('/')]
        safe = True
        for href in resources:
            check, _, data = request(same_origin(base, href), login, password, 'GET')
            if check != 200 or ('UID:'+uid).encode() not in data:
                print('Cleanup stopped: unexpected or unreadable resource in temporary calendar')
                safe = False
                break
        if not safe: continue
        for href in resources:
            actual = same_origin(base, href)
            status, etag, _ = request(actual, login, password, 'GET')
            if status == 200 and etag: request(actual, login, password, 'DELETE', headers={'If-Match':etag})
        remaining = propfind(calendar, login, password, 1, '<d:getetag/>')
        if len(remaining.findall(DAV+'response')) == 1:
            status, _, _ = request(calendar, login, password, 'DELETE')
            print('Temporary calendar cleanup HTTP:', status)
        else: print('Cleanup stopped: temporary calendar is not empty')
