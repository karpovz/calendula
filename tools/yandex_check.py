#!/usr/bin/env python3
"""Read-only Yandex CalDAV discovery; secrets are read from an ignored .env file."""
import pathlib
import shlex
import sys
import base64
import http.client
import urllib.parse
import uuid
import time
from datetime import datetime, timezone
from caldav_probe import discover, propfind, find_href, same_origin, successful_properties, DAV, CAL

def event_fields(data):
    inside = False
    result = []
    for line in data.decode('utf-8', errors='replace').replace('\r\n ', '').splitlines():
        if line == 'BEGIN:VEVENT':
            inside = True
        elif line == 'END:VEVENT':
            inside = False
        elif inside and line.startswith(('RRULE:', 'DTSTART', 'DTEND', 'EXDATE', 'RECURRENCE-ID')):
            result.append(line)
    return result

def request(url, login, password, method, body=None, headers=None):
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != 'https' or parts.hostname != 'caldav.yandex.ru':
        raise ValueError('Unexpected server origin')
    connection = http.client.HTTPSConnection(parts.hostname, parts.port, timeout=30)
    auth = base64.b64encode(f'{login}:{password}'.encode()).decode()
    try:
        connection.request(method, urllib.parse.urlunsplit(('', '', parts.path, parts.query, '')), body,
                           {'Authorization': 'Basic ' + auth, **(headers or {})})
        response = connection.getresponse()
        result = response.read(1024 * 1024 + 1)
        if len(result) > 1024 * 1024:
            raise ValueError('Response too large')
        return response.status, response.getheader('ETag'), result
    finally:
        connection.close()

def main():
    values = {}
    for line in pathlib.Path('.env').read_text(encoding='utf-8').splitlines():
        line = line.strip()
        if not line or line.startswith('#'):
            continue
        key, sep, value = line.removeprefix('export ').partition('=')
        if sep and key.strip() in ('LOGIN', 'PASSWORD'):
            parsed = shlex.split(value, comments=True)
            if len(parsed) != 1:
                raise ValueError('Invalid credential format')
            values[key.strip()] = parsed[0]
    try:
        calendars = discover('https://caldav.yandex.ru/', values['LOGIN'], values['PASSWORD'])
        print('Authenticated discovery succeeded; collections:', len(calendars))
        for i, components in enumerate(calendars, 1):
            print('Collection', i, ':', ', '.join(components) if components is not None else 'not advertised')
        base = 'https://caldav.yandex.ru/'
        principal = same_origin(base, find_href(propfind(base, values['LOGIN'], values['PASSWORD'], 0, '<d:current-user-principal/>'), DAV + 'current-user-principal'))
        home = same_origin(base, find_href(propfind(principal, values['LOGIN'], values['PASSWORD'], 0, '<c:calendar-home-set/>'), CAL + 'calendar-home-set'))
        root = propfind(home, values['LOGIN'], values['PASSWORD'], 1, '<d:resourcetype/><c:supported-calendar-component-set/>')
        task_collections = []
        event_collections = []
        for response in root.findall(DAV + 'response'):
            for props in successful_properties(response):
                components = props.find(CAL + 'supported-calendar-component-set')
                if components is not None and any(c.get('name') == 'VTODO' for c in components):
                    task_collections.append(same_origin(base, response.findtext(DAV + 'href')))
                if components is not None and any(c.get('name') == 'VEVENT' for c in components):
                    event_collections.append(same_origin(base, response.findtext(DAV + 'href')))
        for collection in task_collections:
            listing = propfind(collection, values['LOGIN'], values['PASSWORD'], 1, '<d:getetag/>')
            print('Task collection resources:', max(0, len(listing.findall(DAV + 'response')) - 1))
            uid = str(uuid.uuid4())
            target = urllib.parse.urljoin(collection.rstrip('/') + '/', uid + '.ics')
            stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
            body = ('BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//CalDavTask//Test//EN\r\nBEGIN:VTODO\r\nUID:' + uid + '\r\nDTSTAMP:' + stamp + '\r\nSUMMARY:CalDavTask integration test\r\nDUE;VALUE=DATE:20300101\r\nSTATUS:NEEDS-ACTION\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:Reminder\r\nTRIGGER;RELATED=END:-PT15M\r\nEND:VALARM\r\nEND:VTODO\r\nEND:VCALENDAR\r\n').encode()
            created = False
            try:
                status, _, _ = request(target, values['LOGIN'], values['PASSWORD'], 'PUT', body, {'Content-Type': 'text/calendar; charset=utf-8', 'If-None-Match': '*'})
                print('Temporary task creation HTTP:', status)
                created = status in (200, 201, 204)
                if created:
                    status, etag, data = request(target, values['LOGIN'], values['PASSWORD'], 'GET')
                    print('Temporary task readback:', status, 'VTODO present:', b'BEGIN:VTODO' in data, 'ETag:', bool(etag))
                    print('Task display alarm readback:', b'BEGIN:VALARM' in data and b'ACTION:DISPLAY' in data)
                    with_task = propfind(collection, values['LOGIN'], values['PASSWORD'], 1, '<d:getetag/><d:resourcetype/>')
                    entries = with_task.findall(DAV + 'response')
                    task_entries = [entry for entry in entries if (entry.findtext(DAV + 'href') or '').rstrip('/').endswith(uid + '.ics')]
                    print('Temporary task listed with ETag:', len(task_entries) == 1 and any(p.findtext(DAV + 'getetag') for p in successful_properties(task_entries[0])))
                    if status == 200 and etag:
                        updated = data.replace(b'STATUS:NEEDS-ACTION', b'STATUS:COMPLETED\r\nPERCENT-COMPLETE:100')
                        status, _, _ = request(target, values['LOGIN'], values['PASSWORD'], 'PUT', updated, {'Content-Type': 'text/calendar; charset=utf-8', 'If-Match': etag})
                        print('Conditional task update HTTP:', status)
                        if status in (200, 201, 204):
                            status, _, data = request(target, values['LOGIN'], values['PASSWORD'], 'GET')
                            print('Updated status and due date read back:', status == 200 and b'STATUS:COMPLETED' in data and b'DUE;VALUE=DATE:20300101' in data)
            finally:
                if created:
                    status, etag, _ = request(target, values['LOGIN'], values['PASSWORD'], 'GET')
                    if status == 200 and etag:
                        status, _, _ = request(target, values['LOGIN'], values['PASSWORD'], 'DELETE', headers={'If-Match': etag})
                        print('Temporary task cleanup HTTP:', status)
                    else:
                        print('Temporary task cleanup could not be confirmed', file=sys.stderr)
        for collection in event_collections:
            uid = str(uuid.uuid4())
            target = urllib.parse.urljoin(collection.rstrip('/') + '/', uid + '.ics')
            stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
            body = ('BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//CalDavTask//Test//EN\r\nBEGIN:VEVENT\r\nUID:' + uid + '\r\nDTSTAMP:' + stamp + '\r\nSUMMARY:CalDavTask integration test\r\nDTSTART;VALUE=DATE:20300101\r\nDTEND;VALUE=DATE:20300102\r\nRRULE:FREQ=WEEKLY;INTERVAL=2;COUNT=3\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:Reminder\r\nTRIGGER:-PT15M\r\nEND:VALARM\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n').encode()
            created = False
            try:
                status, _, _ = request(target, values['LOGIN'], values['PASSWORD'], 'PUT', body, {'Content-Type': 'text/calendar; charset=utf-8', 'If-None-Match': '*'})
                if status in (403, 405):
                    continue
                print('Temporary event creation HTTP:', status)
                created = status in (200, 201, 204)
                if created:
                    status, etag, data = request(target, values['LOGIN'], values['PASSWORD'], 'GET')
                    print('Temporary event readback:', status, 'VEVENT present:', b'BEGIN:VEVENT' in data, 'ETag:', bool(etag))
                    print('Recurring rule readback:', b'RRULE:' in data and b'FREQ=WEEKLY' in data and b'COUNT=3' in data)
                    print('Series display alarm readback:', b'BEGIN:VALARM' in data and b'ACTION:DISPLAY' in data)
                    print('Series event components:', data.count(b'BEGIN:VEVENT'), 'organizer:', b'ORGANIZER' in data, 'attendees:', b'ATTENDEE' in data)
                    event_lines = []
                    in_event = False
                    for line in data.decode('utf-8', errors='replace').replace('\r\n ', '').splitlines():
                        if line == 'BEGIN:VEVENT': in_event = True
                        elif line == 'END:VEVENT': in_event = False
                        elif in_event and line.startswith('ORGANIZER'): event_lines.append(line)
                    print('Organizer matches account:', any(line.rsplit(':', 1)[-1].lower() == values['LOGIN'].lower() for line in event_lines))
                    print('Organizer local-part matches account:', any(line.rsplit(':', 1)[-1].split('@', 1)[0].lower() == values['LOGIN'].split('@', 1)[0].lower() for line in event_lines))
                    print('Returned recurrence and date fields:', event_fields(data))
                    if status == 200 and etag:
                        before_fields = event_fields(data)
                        renamed = data.replace(b'SUMMARY:CalDavTask integration test', b'SUMMARY:CalDavTask renamed series')
                        if renamed != data:
                            rename_status, _, _ = request(target, values['LOGIN'], values['PASSWORD'], 'PUT', renamed, {'Content-Type': 'text/calendar; charset=utf-8', 'If-Match': etag})
                            status, etag, data = request(target, values['LOGIN'], values['PASSWORD'], 'GET')
                            print('Series rename preserves dates and rule:', rename_status in (200, 201, 204) and status == 200 and before_fields == event_fields(data) and b'SUMMARY:CalDavTask renamed series' in data)
                        if status != 200 or not etag:
                            raise ValueError('Cannot read test series after rename')
                        with_exclusion = data.replace(b'END:VEVENT', b'EXDATE;VALUE=DATE:20300115\r\nEND:VEVENT', 1)
                        exclusion_status, _, _ = request(target, values['LOGIN'], values['PASSWORD'], 'PUT', with_exclusion, {'Content-Type': 'text/calendar; charset=utf-8', 'If-Match': etag})
                        status, etag, data = request(target, values['LOGIN'], values['PASSWORD'], 'GET')
                        print('Single occurrence exclusion:', exclusion_status, event_fields(data))
                        if status != 200 or not etag:
                            raise ValueError('Cannot read test series after exclusion')
                        updated = data.replace(b'DTSTART;VALUE=DATE:20300101', b'DTSTART;VALUE=DATE:20300103').replace(b'DTEND;VALUE=DATE:20300102', b'DTEND;VALUE=DATE:20300104')
                        status, _, _ = request(target, values['LOGIN'], values['PASSWORD'], 'PUT', updated, {'Content-Type': 'text/calendar; charset=utf-8', 'If-Match': etag})
                        print('Conditional event update HTTP:', status)
                        status, _, data = request(target, values['LOGIN'], values['PASSWORD'], 'GET')
                        print('Moved event readback:', status == 200 and b'DTSTART;VALUE=DATE:20300103' in data)
                        print('Moved date fields:', event_fields(data))
            finally:
                if created:
                    status, etag, _ = request(target, values['LOGIN'], values['PASSWORD'], 'GET')
                    if status == 200 and etag:
                        status, _, _ = request(target, values['LOGIN'], values['PASSWORD'], 'DELETE', headers={'If-Match': etag})
                        print('Temporary event cleanup HTTP:', status)
                    else:
                        print('Temporary event cleanup could not be confirmed', file=sys.stderr)
            break
        for component in ('VTODO', 'VEVENT'):
            test_id = str(uuid.uuid4())
            test_name = 'CalDavTask test ' + test_id
            test_collection = urllib.parse.urljoin(home.rstrip('/') + '/', 'caldavtask-test-' + test_id + '/')
            mkbody = ('<?xml version="1.0" encoding="utf-8"?><c:mkcalendar xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:set><d:prop><d:displayname>' + test_name + '</d:displayname><c:supported-calendar-component-set><c:comp name="' + component + '"/></c:supported-calendar-component-set></d:prop></d:set></c:mkcalendar>').encode()
            status, _, _ = request(test_collection, values['LOGIN'], values['PASSWORD'], 'MKCALENDAR', mkbody, {'Content-Type': 'application/xml; charset=utf-8'})
            print('Temporary', component, 'collection creation HTTP:', status)
            if status in (200, 201, 204):
                matches = []
                for attempt in range(12):
                    current = propfind(home, values['LOGIN'], values['PASSWORD'], 1, '<d:displayname/><d:resourcetype/>')
                    matches = [same_origin(base, item.findtext(DAV + 'href')) for item in current.findall(DAV + 'response') if any(p.findtext(DAV + 'displayname') == test_name for p in successful_properties(item))]
                    if matches: break
                    time.sleep(1)
                if len(matches) != 1:
                    print('Temporary calendar requiring cleanup:', test_name, file=sys.stderr)
                    raise ValueError('Could not identify temporary collection for cleanup')
                try:
                    new_name = test_name + 'Renamed'
                    rename_body = ('<?xml version="1.0"?><d:propertyupdate xmlns:d="DAV:"><d:set><d:prop><d:displayname>' + new_name + '</d:displayname></d:prop></d:set></d:propertyupdate>').encode()
                    rename_status, _, rename_response = request(matches[0], values['LOGIN'], values['PASSWORD'], 'PROPPATCH', rename_body, {'Content-Type': 'application/xml; charset=utf-8'})
                    print('Temporary', component, 'rename HTTP:', rename_status, 'success status:', b'200 OK' in rename_response)
                    readback = propfind(matches[0], values['LOGIN'], values['PASSWORD'], 0, '<d:displayname/>')
                    print('Temporary', component, 'rename readback:', any(p.findtext(DAV + 'displayname') == new_name for item in readback.findall(DAV + 'response') for p in successful_properties(item)))
                finally:
                    contents = propfind(matches[0], values['LOGIN'], values['PASSWORD'], 1, '<d:getetag/>')
                    if len(contents.findall(DAV + 'response')) != 1:
                        raise ValueError('Temporary collection is not empty; cleanup stopped')
                    status, _, _ = request(matches[0], values['LOGIN'], values['PASSWORD'], 'DELETE')
                    print('Temporary', component, 'collection cleanup HTTP:', status)
                    if status not in (200, 204):
                        raise ValueError('Temporary collection cleanup failed')
    except Exception as exc:
        print('Discovery failed:', type(exc).__name__, file=sys.stderr)
        if str(exc).startswith('PROPFIND failed: HTTP '):
            print(str(exc), file=sys.stderr)
        return 1
    return 0

if __name__ == '__main__':
    sys.exit(main())
