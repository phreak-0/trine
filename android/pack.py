"""Packs the Android app without the Android SDK.
usage: pack.py android.jar classes.dex out.apk versionCode versionName"""
import glob, os, re, struct, subprocess, sys, zipfile, xml.etree.ElementTree as ET
jar, dex, out, code, name = sys.argv[1:]; here = os.path.dirname(os.path.abspath(__file__)); main = here + '/app/src/main'
NS = 'http://schemas.android.com/apk/res/android'; PKG = 'app.trine'

def constants(cls):
    t = subprocess.run(['javap', '-constants', '-cp', jar, cls], capture_output=True, text=True, check=True).stdout
    return {m[1]: int(m[2]) & 0xffffffff for m in re.finditer(r'int (\w+) = (-?\d+);', t)}
ATTR, STYLE, COLOR = (constants('android.R$' + k) for k in ('attr', 'style', 'color'))
ENUM = {'launchMode': {'singleTask': 2}, 'windowSoftInputMode': {'adjustResize': 0x10}, 'configChanges': dict(locale=4, keyboard=0x10, keyboardHidden=0x20, orientation=0x80, screenLayout=0x100, uiMode=0x200, screenSize=0x400, smallestScreenSize=0x800, density=0x1000, layoutDirection=0x2000, fontScale=0x40000000), 'accessibilityEventTypes': {'typeWindowStateChanged': 32}, 'accessibilityFeedbackType': {'feedbackGeneric': 16}}
# Our own resources, in id order: (type, name)
RES = [('color', 'base'), ('drawable', 'ic_front'), ('mipmap', 'ic_launcher'), ('style', 'App')]
TYPES = ['color', 'drawable', 'mipmap', 'style']
ID = {f'{t}/{n}': 0x7f000000 | (TYPES.index(t) + 1) << 16 for t, n in RES}
u16 = lambda *a: struct.pack(f'<{len(a)}H', *a); u32 = lambda *a: struct.pack(f'<{len(a)}I', *a)

def pool(strings):
    data, off = b'', []
    for s in strings:
        off.append(len(data)); assert len(s) < 0x8000; data += u16(len(s)) + s.encode('utf-16-le') + b'\0\0'
    data += b'\0' * (-len(data) % 4); head = 28 + 4 * len(strings)
    return u16(1, 28) + u32(head + len(data), len(strings), 0, 0, head, 0) + u32(*off) + data

def value(attr, v):
    """Android's typed form of an attribute: (type, data) or a plain string."""
    if v.startswith('@android:'):
        kind, n = v[9:].split('/'); return 1, {'style': STYLE, 'color': COLOR}[kind][n.replace('.', '_')]
    if v.startswith('@'): return 1, ID[v[1:]]
    if attr in ENUM: return 0x11, sum(ENUM[attr][x] for x in v.split('|'))
    if v in ('true', 'false'): return 0x12, 0xffffffff if v == 'true' else 0
    if re.fullmatch('#[0-9A-Fa-f]{6}', v): return 0x1d, 0xff000000 | int(v[1:], 16)
    if re.fullmatch('#[0-9A-Fa-f]{8}', v): return 0x1c, int(v[1:], 16)
    if m := re.fullmatch(r'(\d+)dp', v): return 5, int(m[1]) << 8 | 1
    if attr.startswith('viewport'): return 4, struct.unpack('<I', struct.pack('<f', float(v)))[0]
    if attr in ('versionCode', 'minSdkVersion', 'targetSdkVersion', 'compileSdkVersion', 'notificationTimeout'): return 0x10, int(v)
    return None

def compile_xml(root):
    names, strings = {}, []
    for e in root.iter():
        for k in e.attrib:
            if k.startswith('{'): names[k.split('}')[1]] = ATTR[k.split('}')[1]]
    keys = sorted(names, key=names.get)
    def s(x):
        if x not in strings: strings.append(x)
        return len(keys) + strings.index(x)
    s('android'); s(NS); body = b''; NONE = 0xffffffff
    node = lambda t, data: u16(t, 16) + u32(16 + len(data), 1, NONE) + data
    body += node(0x100, u32(s('android'), s(NS)))
    def walk(e):
        nonlocal body; attrs = []
        for k, v in e.attrib.items():
            n = k.split('}')[-1]; own = k.startswith('{'); typed = value(n, v) if own else None
            raw = NONE if typed else s(v); t, d = typed or (3, raw)
            attrs.append((names[n] if own else NONE, u32(s(NS) if own else NONE, keys.index(n) if own else s(n), raw) + u16(8) + bytes([0, t]) + u32(d)))
        attrs.sort(key=lambda a: a[0])
        body += node(0x102, u32(NONE, s(e.tag)) + u16(20, 20, len(attrs), 0, 0, 0) + b''.join(a[1] for a in attrs))
        for c in e: walk(c)
        body += node(0x103, u32(NONE, s(e.tag)))
    walk(root); body += node(0x101, u32(s('android'), s(NS)))
    data = pool(keys + strings) + u16(0x180, 8) + u32(8 + 4 * len(keys), *[names[k] for k in keys]) + body
    return u16(3, 8) + u32(8 + len(data)) + data

def resource_table():
    x = ET.parse(main + '/res/values/styles.xml').getroot(); style = x.find('style')
    strings = ['res/ic_front.xml', 'res/ic_launcher.xml']; res_value = lambda t, d: u16(8) + bytes([0, t]) + u32(d)
    simple = lambda key, t, d: u16(8, 0) + u32(key) + res_value(t, d)
    items = sorted((ATTR[i.get('name').split(':')[1]], value('', i.text)) for i in style)
    parent = STYLE[style.get('parent').split(':')[1].replace('.', '_')]
    entry = {'color': simple(0, *value('', x.find('color').text)), 'drawable': simple(1, 3, 0), 'mipmap': simple(2, 3, 1),
             'style': u16(16, 1) + u32(3, parent, len(items)) + b''.join(u32(a) + res_value(*v) for a, v in items)}
    chunks = b''
    for i, t in enumerate(TYPES, 1):
        chunks += u16(0x202, 16) + u32(20) + bytes([i, 0, 0, 0]) + u32(1, 0)
        config = u32(64) + b'\0' * 60; head = 20 + len(config)
        chunks += u16(0x201, head) + u32(head + 4 + len(entry[t])) + bytes([i, 0, 0, 0]) + u32(1, head + 4) + config + u32(0) + entry[t]
    types, keys = pool(TYPES), pool([n for _, n in RES])
    size = 288 + len(types) + len(keys) + len(chunks)
    package = u16(0x200, 288) + u32(size, 0x7f) + PKG.encode('utf-16-le').ljust(256, b'\0') + u32(288, len(TYPES), 288 + len(types), len(RES), 0) + types + keys + chunks
    table = pool(strings) + package
    return u16(2, 12) + u32(12 + len(table), 1) + table

man = ET.parse(main + '/AndroidManifest.xml').getroot(); a = lambda k: f'{{{NS}}}{k}'
man.set('package', PKG); man.set(a('versionCode'), code); man.set(a('versionName'), name)
man.insert(0, ET.Element('uses-sdk', {a('minSdkVersion'): '26', a('targetSdkVersion'): '28'}))
for k in ('activity', 'service'):
    for act in man.iter(k): act.set(a('name'), PKG + act.get(a('name')))

z = zipfile.ZipFile(out, 'w')
def put(path, data, store=False):
    i = zipfile.ZipInfo(path, (2026, 1, 1, 0, 0, 0)); i.compress_type = 0 if store else 8; i.external_attr = 0o644 << 16
    if store:  # Android maps the table straight from the file, so it must sit on a 4-byte boundary
        pad = -(z.fp.tell() + 30 + len(path) + 4) % 4; i.extra = struct.pack('<HH', 0xd935, pad) + b'\0' * pad
    z.writestr(i, data)
put('resources.arsc', resource_table(), True)
put('AndroidManifest.xml', compile_xml(man))
put('classes.dex', open(dex, 'rb').read())
put('res/ic_front.xml', compile_xml(ET.parse(main + '/res/drawable/ic_front.xml').getroot()))
put('res/ic_launcher.xml', compile_xml(ET.parse(main + '/res/mipmap-anydpi-v26/ic_launcher.xml').getroot()))
for n in ('index.html', 'app.css', 'core.js', 'skills.js', 'worker.js', 'app.js', 'icon.svg', 'text.woff'): put('assets/' + n, open(f'{here}/../ui/{n}', 'rb').read())
for n in ('proot', 'loader', 'phone.sh', 'trash.sh', 'rootfs.bin', 'engine.bin', 'apk-tool.bin', 'exe.sh'): put('assets/' + n, open(f'{here}/linux/{n}', 'rb').read(), n.endswith('.bin'))
z.close()
