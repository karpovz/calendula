#!/usr/bin/env python3
"""Smoke test on a connected device. Never print credentials or UI contents."""
import pathlib
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET

values = {}
for line in pathlib.Path('.env').read_text(encoding='utf-8').splitlines():
    key, sep, value = line.partition('=')
    if sep and key.strip() in ('LOGIN', 'PASSWORD'):
        values[key.strip()] = shlex.split(value)[0]

def adb(*args):
    return subprocess.run(['adb', *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout

def input_if_active(*args):
    state = adb('shell', 'dumpsys', 'activity', 'activities').decode(errors='replace')
    active = next((line for line in state.splitlines() if 'topResumedActivity=' in line), '')
    if 'ru.caldavtask/.MainActivity' not in active:
        raise RuntimeError('Application is not the foreground activity; input stopped')
    adb('shell', 'input', *args)

input_if_active('tap', '150', '540')
input_if_active('text', shlex.quote(values['LOGIN']))
input_if_active('keyevent', 'KEYCODE_BACK')
input_if_active('tap', '150', '730')
input_if_active('text', shlex.quote(values['PASSWORD']))
input_if_active('keyevent', 'KEYCODE_BACK')
input_if_active('tap', '150', '900')
time.sleep(8)
adb('shell', 'uiautomator', 'dump', '/data/local/tmp/caldavtask-ui.xml')
try:
    root = ET.fromstring(adb('exec-out', 'cat', '/data/local/tmp/caldavtask-ui.xml'))
    labels = [node.get('text', '') for node in root.iter('node')]
    connected = any('Календари и списки задач' in label or 'Calendars and task lists' in label for label in labels)
    print('Application opened collection screen:', connected)
    print('Login form still visible:', any(label in ('Логин', 'Login') for label in labels))
finally:
    adb('shell', 'rm', '/data/local/tmp/caldavtask-ui.xml')
