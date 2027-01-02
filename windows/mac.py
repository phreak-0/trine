"""Puts Trine.app together on any system. usage: python3 mac.py version arm64-program amd64-program out.tar.gz"""
import io, os, struct, sys, tarfile, time
from PIL import Image

version, arm, intel, out = sys.argv[1:5]
here = os.path.dirname(os.path.abspath(__file__))


def both(intel, arm):
    """One file for both kinds of Mac. Each part starts on a 16 KB line, as Apple's own tool does it."""
    parts, at, head, body = [(0x01000007, 3, intel), (0x0100000C, 0, arm)], 1 << 14, struct.pack('>II', 0xCAFEBABE, 2), b''
    for kind, sub, data in parts:
        head += struct.pack('>IIIII', kind, sub, at, len(data), 14)
        body += data + b'\0' * (-len(data) % (1 << 14))
        at = (1 << 14) + len(body)
    return head.ljust(1 << 14, b'\0') + body


icon = Image.open(os.path.join(here, 'trine.ico'))
icon.size = (256, 256)
# Icons on a Mac have some air around them.
page = Image.new('RGBA', (1024, 1024))
page.paste(icon.convert('RGBA').resize((824, 824), Image.LANCZOS), (100, 100))
icns = io.BytesIO()
page.save(icns, 'ICNS')

plist = f'''<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleName</key><string>Trine</string>
<key>CFBundleDisplayName</key><string>Trine</string>
<key>CFBundleIdentifier</key><string>app.trine.mac</string>
<key>CFBundleExecutable</key><string>Trine</string>
<key>CFBundleIconFile</key><string>Trine</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
<key>CFBundleShortVersionString</key><string>{version}</string>
<key>CFBundleVersion</key><string>{version}</string>
<key>LSMinimumSystemVersion</key><string>12.0</string>
<key>LSArchitecturePriority</key><array><string>arm64</string><string>x86_64</string></array>
<key>LSUIElement</key><true/>
<key>NSLocalNetworkUsageDescription</key><string>To connect Trine on your phone with this Mac.</string>
</dict></plist>
'''
# The program goes on by itself, so that opening Trine again shows its window again.
start = '#!/bin/sh\nnohup "$(dirname "$0")/trine-app" >/dev/null 2>&1 &\n'
files = [('Trine.app/Contents/Info.plist', plist.encode(), 0o644), ('Trine.app/Contents/PkgInfo', b'APPL????', 0o644), ('Trine.app/Contents/MacOS/Trine', start.encode(), 0o755),
         ('Trine.app/Contents/MacOS/trine-app', both(open(intel, 'rb').read(), open(arm, 'rb').read()), 0o755), ('Trine.app/Contents/Resources/Trine.icns', icns.getvalue(), 0o644)]
with tarfile.open(out, 'w:gz', format=tarfile.USTAR_FORMAT) as t:
    for d in ['Trine.app', 'Trine.app/Contents', 'Trine.app/Contents/MacOS', 'Trine.app/Contents/Resources']:
        i = tarfile.TarInfo(d + '/')
        i.type, i.mode, i.mtime = tarfile.DIRTYPE, 0o755, int(time.time())
        t.addfile(i)
    for name, data, mode in files:
        i = tarfile.TarInfo(name)
        i.size, i.mode, i.mtime = len(data), mode, int(time.time())
        t.addfile(i, io.BytesIO(data))
