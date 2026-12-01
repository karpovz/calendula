#!/usr/bin/env python3
"""Read-only CalDAV discovery probe. Credentials are entered interactively."""
import base64
import getpass
import http.client
import sys
import urllib.parse
import xml.etree.ElementTree as ET

DAV = "{DAV:}"
CAL = "{urn:ietf:params:xml:ns:caldav}"
MAX_RESPONSE = 2 * 1024 * 1024


def propfind(url, username, password, depth, properties):
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != "https" or not parts.hostname or parts.username:
        raise ValueError("Only HTTPS URLs without embedded credentials are supported")
    connection = http.client.HTTPSConnection(parts.hostname, parts.port, timeout=20)
    path = urllib.parse.urlunsplit(("", "", parts.path or "/", parts.query, ""))
    auth = base64.b64encode(f"{username}:{password}".encode()).decode()
    body = ('<?xml version="1.0" encoding="utf-8"?>'
            '<d:propfind xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">'
            '<d:prop>' + properties + '</d:prop></d:propfind>')
    try:
        connection.request("PROPFIND", path, body, {"Authorization": "Basic " + auth,
                           "Depth": str(depth), "Content-Type": "application/xml; charset=utf-8"})
        response = connection.getresponse()
        raw = response.read(MAX_RESPONSE + 1)
        if len(raw) > MAX_RESPONSE:
            raise ValueError("Response exceeds 2 MiB")
        if response.status != 207:
            raise ValueError(f"PROPFIND failed: HTTP {response.status}")
        if b"<!DOCTYPE" in raw.upper() or b"<!ENTITY" in raw.upper():
            raise ValueError("XML declarations with entities are forbidden")
        return ET.fromstring(raw)
    finally:
        connection.close()


def successful_properties(response):
    for propstat in response.findall(DAV + "propstat"):
        status = propstat.findtext(DAV + "status", "")
        if len(status.split()) >= 2 and status.split()[1] == "200":
            prop = propstat.find(DAV + "prop")
            if prop is not None:
                yield prop


def find_href(root, name):
    for response in root.findall(DAV + "response"):
        for prop in successful_properties(response):
            href = prop.findtext(name + "/" + DAV + "href")
            if href:
                return href
    raise ValueError(f"Property {name} was not returned successfully")


def same_origin(base, href):
    result = urllib.parse.urljoin(base, href)
    left, right = urllib.parse.urlsplit(base), urllib.parse.urlsplit(result)
    if right.scheme != "https" or (left.hostname, left.port or 443) != (right.hostname, right.port or 443):
        raise ValueError("Server returned an address on a different origin")
    return result


def discover(url, username, password):
    principal_xml = propfind(url, username, password, 0, "<d:current-user-principal/>")
    principal = same_origin(url, find_href(principal_xml, DAV + "current-user-principal"))
    home_xml = propfind(principal, username, password, 0, "<c:calendar-home-set/>")
    home = same_origin(principal, find_href(home_xml, CAL + "calendar-home-set"))
    collections = propfind(home, username, password, 1,
                           "<d:resourcetype/><c:supported-calendar-component-set/>")
    result = []
    for response in collections.findall(DAV + "response"):
        for prop in successful_properties(response):
            if prop.find(DAV + "resourcetype/" + CAL + "calendar") is not None:
                components = prop.find(CAL + "supported-calendar-component-set")
                result.append(sorted(c.get("name", "") for c in components) if components is not None else None)
    return result


def main():
    url = input("CalDAV URL [https://caldav.yandex.ru/]: ").strip() or "https://caldav.yandex.ru/"
    username = input("Login: ").strip()
    password = getpass.getpass("App password: ")
    try:
        result = discover(url, username, password)
        print(f"Calendar collections: {len(result)}")
        for index, components in enumerate(result, 1):
            print(f"{index}: " + (", ".join(components) if components is not None else "component types not reported"))
    except (OSError, ValueError, ET.ParseError) as exc:
        print(f"Discovery failed: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
