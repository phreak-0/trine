"""Splits the X11 screen of DISPLAY into two monitors side by side."""
import ctypes as c
class M(c.Structure): _fields_ = [('name', c.c_ulong), ('primary', c.c_int), ('automatic', c.c_int), ('noutput', c.c_int)] + [(n, c.c_int) for n in ('x', 'y', 'width', 'height', 'mwidth', 'mheight')] + [('outputs', c.c_void_p)]
x, r = c.CDLL('libX11.so.6'), c.CDLL('libXrandr.so.2'); P = c.c_void_p; x.XOpenDisplay.restype = P; x.XDefaultRootWindow.restype = c.c_ulong; x.XInternAtom.restype = c.c_ulong
class R(c.Structure): _fields_ = [('t', c.c_ulong), ('ct', c.c_ulong), ('ncrtc', c.c_int), ('crtcs', P), ('noutput', c.c_int), ('outputs', c.POINTER(c.c_ulong))]
d = P(x.XOpenDisplay(None)); root = c.c_ulong(x.XDefaultRootWindow(d)); w, h = x.XDisplayWidth(d, 0) // 2, x.XDisplayHeight(d, 0)
r.XRRGetScreenResources.restype = c.POINTER(R); res = r.XRRGetScreenResources(d, root); out = (c.c_ulong * 1)(res.contents.outputs[0])
keep = x.XSetCloseDownMode(d, 1)
for i, n in enumerate((b'left', b'right')):
    m = M(x.XInternAtom(d, n, 0), 0, 0, 1 - i, i * w, 0, w, h, 300, 200, c.cast(out, P)); r.XRRSetMonitor(d, root, c.byref(m))
x.XSync(d, 0)
