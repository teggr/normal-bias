#!/usr/bin/env python3
"""Exercise a built image with disposable data; no registry push or deployment."""
import argparse
import hashlib
import json
from pathlib import Path
import secrets
import subprocess
import time
import urllib.error
import urllib.request
import uuid

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--engine', default='docker', choices=['docker', 'podman'])
parser.add_argument('--image', required=True)
args = parser.parse_args()
name = 'normalbias-container-check-' + uuid.uuid4().hex[:12]
volume = name + '-data'
repo = Path(__file__).resolve().parent.parent


def engine(*command, input=None):
    return subprocess.run([args.engine, *command], input=input, text=True,
                          capture_output=True, check=True).stdout.strip()


def container_origin():
    port = engine('port', name, '8080/tcp').splitlines()[0].rsplit(':', 1)[1]
    return 'http://127.0.0.1:' + port


def request(path, method='GET', body=None, headers=None):
    req = urllib.request.Request(origin + path, data=body, method=method, headers=headers or {})
    try:
        response = urllib.request.urlopen(req, timeout=8)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return response.status, response.read()


def ready():
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        try:
            if request('/up') == (200, b''):
                return
        except (OSError, urllib.error.URLError):
            pass
        time.sleep(1)
    raise RuntimeError('Container did not become ready within 120 seconds')


try:
    engine('volume', 'create', volume)
    engine('run', '--rm', '--user', '0:0', '--entrypoint', 'sh',
           '-v', volume + ':/var/lib/normal-bias', args.image, '-c',
           'chown 0:0 /var/lib/normal-bias && chmod 0755 /var/lib/normal-bias')
    engine('run', '-d', '--name', name, '-p', '127.0.0.1::8080',
           '-v', volume + ':/var/lib/normal-bias',
           '-e', 'NORMALBIAS_ARTWORK_BACKGROUND_ENABLED=false', args.image)
    origin = container_origin()
    ready()
    assert engine('exec', name, 'id', '-u') == '0'
    assert request('/up', 'HEAD') == (200, b'')
    assert request('/api/tracks')[0] == 401
    for asset in ['index.html', 'login-keyboard.js', 'worker.js']:
        expected = repo / 'target/container/web' / asset
        assert request('/' + asset) == (200, expected.read_bytes()), asset
    assert request('/')[0] == 200
    password = secrets.token_urlsafe(24)
    engine('exec', '-i', name, 'java', '-jar', '/app/api.jar', 'admin',
           'bootstrap', 'owner', '--data-dir=/var/lib/normal-bias', '--password-stdin',
           input=password + '\n')
    status, body = request('/api')
    discovery = json.loads(body)
    assert status == 200 and discovery['authRequired'] is True
    login = discovery['_links']['device-login']['href']
    status, body = request(login, 'POST', json.dumps({'username': 'owner', 'password': password}).encode(),
                           {'Content-Type': 'application/json'})
    assert status == 200
    bearer = {'Authorization': 'Bearer ' + json.loads(body)['token']}
    tone = (repo / 'api/src/test/resources/tone.mp3').read_bytes()
    status, body = request('/api', headers=bearer)
    assert status == 200
    check = json.loads(body)['_links']['check-upload']['href'] + '?sha256=' + hashlib.sha256(tone).hexdigest()
    assert request(check, headers=bearer) == (204, b'')
    status, body = request('/api/tracks?filename=synthetic.mp3', 'POST', tone,
                           {**bearer, 'Content-Type': 'audio/mpeg'})
    assert status == 201
    assert request(check, headers=bearer) == (200, b'')
    track = json.loads(body)
    grant_link = track['_links']['playback-grant']['href']
    status, body = request(grant_link, 'POST', headers=bearer)
    assert status == 200
    audio_link = json.loads(body)['_links']['audio']['href']
    assert request(audio_link, headers={'Range': 'bytes=0-31'}) == (206, tone[:32])
    engine('stop', '--time', '60', name)
    engine('start', name)
    origin = container_origin()
    ready()
    # The same durable session, catalogue and immutable audio survive restart.
    status, body = request('/api/tracks', headers=bearer)
    assert status == 200
    assert json.loads(body)['total'] == 1
    assert request(check, headers=bearer) == (200, b'')
    assert request(audio_link, headers={'Range': 'bytes=32-63'}) == (206, tone[32:64])
    print('PASS: root-owned data volume, web assets, readiness, auth, admin socket, hash preflight, upload, scoped Range and restart persistence')
finally:
    subprocess.run([args.engine, 'rm', '-f', name], capture_output=True)
    subprocess.run([args.engine, 'volume', 'rm', volume], capture_output=True)
