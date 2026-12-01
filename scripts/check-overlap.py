#!/usr/bin/env python3
"""Two real container processes, shared SQLite volume, controlled routing and graceful drain."""
import argparse
import concurrent.futures
import hashlib
import http.client
import json
from pathlib import Path
import secrets
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--engine', choices=['docker', 'podman'], default='docker')
parser.add_argument('--image', required=True)
args = parser.parse_args()
repo = Path(__file__).resolve().parent.parent
prefix = 'normalbias-overlap-' + uuid.uuid4().hex[:12]
volume = prefix + '-data'
names = [prefix + '-old', prefix + '-new']
origins = {}
route = None
failures = []
stop_probe = threading.Event()


def engine(*command, input=None):
    return subprocess.run([args.engine, *command], input=input, text=True, capture_output=True, check=True).stdout.strip()


def request(origin, path, method='GET', body=None, headers=None):
    try:
        response = urllib.request.urlopen(urllib.request.Request(origin + path, data=body, method=method, headers=headers or {}), timeout=10)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return response.status, response.read()


def ready(name):
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        try:
            if request(origins[name], '/up') == (200, b''):
                return
        except (OSError, urllib.error.URLError):
            pass
        time.sleep(.2)
    raise RuntimeError('Readiness timeout for ' + name)


def start(name):
    engine('run', '-d', '--name', name, '-p', '127.0.0.1::8080', '-v', volume + ':/var/lib/normal-bias',
           '-e', 'NORMALBIAS_ARTWORK_BACKGROUND_ENABLED=false', '-e', 'SERVER_SHUTDOWN=graceful',
           '-e', 'SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=30s', args.image)
    port = engine('port', name, '8080/tcp').splitlines()[0].rsplit(':', 1)[1]
    origins[name] = 'http://127.0.0.1:' + port
    ready(name)


def probe():
    while not stop_probe.is_set():
        try:
            status, _ = request(route, '/api')
            if status != 200:
                failures.append(status)
        except Exception as error:
            failures.append(type(error).__name__)
        stop_probe.wait(.03)


try:
    engine('volume', 'create', volume)
    old, new = names
    start(old)
    password = secrets.token_hex(20)
    engine('exec', '-i', old, 'java', '-jar', '/app/api.jar', 'admin', 'bootstrap', 'owner',
           '--data-dir=/var/lib/normal-bias', '--password-stdin', input=password + '\n')
    status, body = request(origins[old], '/api/auth/device-sessions', 'POST',
                           json.dumps({'username': 'owner', 'password': password}).encode(), {'Content-Type': 'application/json'})
    assert status == 200
    bearer = {'Authorization': 'Bearer ' + json.loads(body)['token']}
    # Original synthetic fixture, repeated to keep a real audio response in flight.
    tone = (repo / 'api/src/test/resources/tone.mp3').read_bytes() * 2048
    upload = http.client.HTTPConnection('127.0.0.1', int(origins[old].rsplit(':', 1)[1]), timeout=120)
    upload.putrequest('POST', '/api/tracks?filename=synthetic-overlap.mp3')
    for key, value in {**bearer, 'Content-Type': 'audio/mpeg', 'Content-Length': str(len(tone))}.items():
        upload.putheader(key, value)
    upload.endheaders()
    upload.send(tone[:65536])
    route = origins[old]
    thread = threading.Thread(target=probe, daemon=True)
    thread.start()
    # New migrations/recovery must not mistake the old process's upload for abandoned work.
    start(new)
    assert request(origins[old], '/up')[0] == 200
    assert request(origins[new], '/api/tracks', headers=bearer)[0] == 200
    upload.send(tone[65536:])
    response = upload.getresponse()
    assert response.status == 201, response.status
    track = json.loads(response.read())
    upload.close()
    grant_link = track['_links']['playback-grant']['href']
    status, body = request(origins[new], grant_link, 'POST', headers=bearer)
    assert status == 200
    audio = json.loads(body)['_links']['audio']['href']
    stream = urllib.request.urlopen(origins[old] + audio, timeout=60)
    assert stream.status == 200
    digest = hashlib.sha256()
    digest.update(stream.read(32768))
    # Both are healthy before routing moves; old request remains on the old instance.
    route = origins[new]
    with concurrent.futures.ThreadPoolExecutor() as pool:
        stopping = pool.submit(engine, 'stop', '--time', '60', old)
        while True:
            chunk = stream.read(32768)
            if not chunk:
                break
            digest.update(chunk)
            time.sleep(.002)
        stream.close()
        stopping.result(timeout=65)
    assert digest.hexdigest() == hashlib.sha256(tone).hexdigest()
    assert request(origins[new], audio, headers={'Range': 'bytes=32-63'}) == (206, tone[32:64])
    # Abrupt death releases an upload lease; another startup cleans only abandoned staging.
    engine('start', old)
    ready(old)
    abandoned = http.client.HTTPConnection('127.0.0.1', int(origins[old].rsplit(':', 1)[1]), timeout=20)
    abandoned.putrequest('POST', '/api/tracks?filename=abandoned.mp3')
    for key, value in {**bearer, 'Content-Type': 'audio/mpeg', 'Content-Length': str(len(tone))}.items():
        abandoned.putheader(key, value)
    abandoned.endheaders()
    abandoned.send(tone[:65536])
    deadline = time.monotonic() + 5
    while not engine('exec', old, 'ls', '/var/lib/normal-bias/music/staging'):
        assert time.monotonic() < deadline
        time.sleep(.05)
    engine('kill', '--signal', 'KILL', old)
    abandoned.close()
    assert request(origins[new], '/api/tracks', headers=bearer)[0] == 200
    engine('start', old)
    ready(old)
    assert engine('exec', old, 'ls', '/var/lib/normal-bias/music/staging') == ''
    # A job started through one process is visible through the other process.
    status, body = request(origins[old], '/api/inspections?mode=quick', 'POST', headers=bearer)
    assert status == 202
    run = json.loads(body)
    assert request(origins[new], '/api/inspections/' + run['id'], headers=bearer)[0] == 200
    # Shared admin transport and revocation on replacement, no new database writer.
    users = json.loads(engine('exec', new, 'java', '-jar', '/app/api.jar', 'admin', 'users', '--data-dir=/var/lib/normal-bias'))
    assert users['total'] == 1
    assert request(origins[new], '/api/tracks', headers=bearer)[0] == 200
    assert request(origins[new], '/api/auth/session', 'DELETE', headers=bearer)[0] == 200
    assert request(origins[new], audio, headers={'Range': 'bytes=0-31'})[0] == 401
    stop_probe.set()
    thread.join(timeout=12)
    assert not failures, failures
    print('PASS: shared SQLite across two processes; startup during upload; both healthy before switch; continuous discovery; active audio drains; session/grant continuity; crash recovery; shared inspection; peer admin and revocation')
finally:
    stop_probe.set()
    for name in names:
        subprocess.run([args.engine, 'rm', '-f', name], capture_output=True)
    subprocess.run([args.engine, 'volume', 'rm', volume], capture_output=True)
