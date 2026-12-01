#!/usr/bin/env python3
"""Integrate location glue and keep CN1's generated app-shell cache coherent."""
import hashlib, json, re, shutil, sys
from pathlib import Path
web = Path(sys.argv[1])
index = web / 'index.html'
source = index.read_text()
icons = Path(__file__).resolve().parent.parent / 'branding/icons/generated/web'
if not icons.is_dir():
    raise SystemExit('Brand icons missing; run java -Djava.awt.headless=true client/tools/ExportIcons.java from repository root')
shutil.copytree(icons, web / 'icons', dirs_exist_ok=True)
shutil.copyfile(icons / 'favicon.ico', web / 'favicon.ico')
source = re.sub(r'<link\s+rel="apple-touch-icon"[^>]*>', '', source)
icon_links = '''<link rel="icon" href="favicon.ico" sizes="16x16 32x32 48x48">
<link rel="icon" type="image/png" sizes="32x32" href="icons/favicon-32.png">
<link rel="apple-touch-icon" sizes="180x180" href="icons/apple-touch-icon.png">
<meta name="theme-color" content="#202124">
<style>:root{--cn1-splash-background:#202124;--cn1-splash-text:#F3F3F1;--cn1-splash-accent:#EAC23F;}</style>
'''
source = source.replace('</head>', icon_links + '</head>', 1)
manifest_path = web / 'manifest.json'
manifest = json.loads(manifest_path.read_text())
manifest.update(theme_color='#202124', background_color='#202124')
manifest['icons'] = [
    {'src': f'icons/icon{suffix}-{size}.png', 'sizes': f'{size}x{size}',
     'type': 'image/png', 'purpose': purpose}
    for suffix, purpose in [('', 'any'), ('-maskable', 'maskable')]
    for size in [192, 512]
]
manifest_path.write_text(json.dumps(manifest, indent=2) + '\n')
assert '<head>' in source
index.write_text(source.replace('<head>', '<head><script src="account-link.js"></script><script src="login-keyboard.js"></script>', 1))
worker = web / 'sw.js'
source = worker.read_text()
pattern = r'self\.cn1Pwa = (\{.*?\});'
match = re.search(pattern, source, re.S)
if not match:
    raise SystemExit('Pinned CN1 worker metadata missing; refusing an incoherent app-shell cache')
metadata = json.loads(match.group(1))
metadata['assets'] = sorted(set(metadata['assets'] + ['account-link.js', 'login-keyboard.js', 'favicon.ico']
                                + ['icons/' + p.name for p in icons.iterdir() if p.is_file()]))
digest = hashlib.sha256()
for asset in metadata['assets']:
    digest.update(asset.encode())
    digest.update((web / asset).read_bytes())
metadata['version'] = digest.hexdigest()
worker.write_text(source[:match.start(1)] + json.dumps(metadata, indent=2) + source[match.end(1):])
