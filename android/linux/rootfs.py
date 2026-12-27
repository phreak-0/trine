"""Makes the small Linux base for the phone from an official Debian slim image.
usage: rootfs.py debian-slim.tar.gz out.tgz"""
import gzip, io, posixpath, re, sys, tarfile
src, out = sys.argv[1:]
DROP = re.compile(r'^(usr/share/(doc|man|locale|info|lintian|bug|common-licenses|perl5|debconf|bash-completion|zsh|pam|pam-configs|zoneinfo|menu|polkit-1|systemd|initramfs-tools|gcc|gdb|keyrings)|var/(lib|cache|log)|usr/lib/(apt|systemd|udev|tmpfiles\.d|sysusers\.d|dpkg|init|modules-load\.d|python3)|usr/(sbin|libexec|games|src)|etc/(systemd|apt|cron\.daily|init\.d|rc.\.d|dpkg|logrotate\.d|kernel|update-motd\.d)|dev|usr/lib/[^/]+/(perl-base|gconv|security))/.|usr/bin/(perl|apt|dpkg|deb)|usr/lib/[^/]+/lib(apt|db-5|systemd|udev|unistring|icu|gnutls|p11|sqlite)')
i = tarfile.open(src); z = gzip.GzipFile(out, 'wb', 9, mtime=0); o = tarfile.open(fileobj=z, mode='w', format=tarfile.GNU_FORMAT)
keep, n = set(), 0
def clean(m):
    m.uid = m.gid = m.mtime = 0; m.uname = m.gname = ''; m.pax_headers = {}; m.mode &= 0o777
    if m.isdir(): m.mode |= 0o700
    return m
for m in i:
    p = posixpath.normpath(m.name)
    if p == '.' or DROP.search(p) or m.isdev() or m.isfifo(): continue
    m.name = p
    if m.issym():  # every link stays inside the tree
        t = m.linkname
        if t.startswith('/'): t = posixpath.relpath(t.lstrip('/') or '.', posixpath.dirname(p) or '.')
        assert not posixpath.normpath(posixpath.join(posixpath.dirname(p), t)).startswith('..'), p
        m.linkname = t
    if m.islnk() and m.linkname not in keep: continue
    keep.add(p); n += 1; o.addfile(clean(m), i.extractfile(m) if m.isreg() else None)
def add(p, text=None, mode=0o644):
    if p in keep: return
    m = tarfile.TarInfo(p); m.mode = mode
    if text is None: m.type = tarfile.DIRTYPE; o.addfile(m)
    else: b = text.encode(); m.size = len(b); o.addfile(m, io.BytesIO(b))
for d in ('root', 'tmp', 'proc', 'sys', 'dev', 'opt', 'opt/trine', 'etc/ssl', 'etc/ssl/certs', 'usr/local', 'usr/local/bin'): add(d, None, 0o755)
# The helpers "open the browser" with this; Trine then shows the page.
add('usr/local/bin/xdg-open', '#!/bin/sh\nprintf \'%s\\n\' "$1" > /tmp/open-url\n', 0o755)
o.close(); z.close(); print(n, 'entries')
