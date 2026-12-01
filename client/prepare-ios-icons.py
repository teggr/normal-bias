#!/usr/bin/env python3
"""Apply the approved size-specific icon family to a generated local Xcode project."""
import json
from pathlib import Path
import shutil
import struct
import sys

project = Path(sys.argv[1]).resolve()
source = next((root / 'branding/icons/generated/ios/AppIcon.appiconset'
               for root in Path(__file__).resolve().parents
               if (root / 'branding/icons/generated/ios/AppIcon.appiconset/Contents.json').is_file()), None)
target = project.parent / 'NormalBias-src/Images.xcassets/AppIcon.appiconset'
if not project.is_dir() or not target.is_dir():
    raise SystemExit('Expected pinned NormalBias Xcode project and app-icon catalog')
if source is None:
    raise SystemExit('Approved icon catalog missing; run the icon exporter in the repository first')
catalog = json.loads((source / 'Contents.json').read_text())
for entry in catalog['images']:
    image = source / entry['filename']
    size = round(float(entry['size'].split('x')[0]) * int(entry['scale'][:-1]))
    data = image.read_bytes()
    if data[:8] != b'\x89PNG\r\n\x1a\n' or struct.unpack('>II', data[16:24]) != (size, size):
        raise SystemExit(f'Invalid icon dimensions: {image}')
shutil.copytree(source, target, dirs_exist_ok=True)
print(f'Applied {len(catalog["images"])} approved app-icon slots to {target}')
