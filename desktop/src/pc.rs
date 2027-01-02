//! Lets a linked phone see and use this computer: the screen, the mouse, the keyboard and the user's files.
//! Nothing here runs unless the user switched it on in this window. There is no way to run a command.
//!
//! Screen and input go straight to the display server: Hyprland, Sway and similar through their Wayland
//! protocols, everything else through X11. No extra program is needed.

use std::ffi::{c_char, c_int, c_long, c_uint, c_ulong, c_void, CString};
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom, Write};
use std::os::fd::{AsRawFd, FromRawFd};
use std::os::unix::net::UnixStream;
use std::path::{Component, Path, PathBuf};
use std::process::{Command, Stdio};
use std::ptr::null_mut;
use std::thread::sleep;
use std::time::{Duration, UNIX_EPOCH};

type Res<T> = Result<T, String>;

pub struct Shot {
    pub width: usize,
    pub height: usize,
    /// Blue, green, red, unused; rows from the top.
    pub pixels: Vec<u8>,
}

impl Shot {
    /// An uncompressed picture that the window turns into a small JPEG.
    pub fn bmp(self) -> Vec<u8> {
        let mut b = Vec::with_capacity(54 + self.pixels.len());
        b.extend(b"BM");
        b.extend((54 + self.pixels.len() as u32).to_le_bytes());
        b.extend([0; 4]);
        b.extend(54u32.to_le_bytes());
        b.extend(40u32.to_le_bytes());
        b.extend((self.width as i32).to_le_bytes());
        b.extend((-(self.height as i32)).to_le_bytes());
        b.extend(1u16.to_le_bytes());
        b.extend(32u16.to_le_bytes());
        b.extend([0; 24]);
        b.extend(self.pixels);
        b
    }
}

/// One thing to do. Places are parts of the screen, from 0 to 1.
#[derive(Debug, PartialEq)]
pub enum Act {
    Move(f64, f64),
    Click(f64, f64, u8, u32),
    Drag(f64, f64, f64, f64),
    /// From one place to another in so many milliseconds, so that people can follow it.
    Glide(f64, f64, f64, f64, u64),
    Scroll(f64, f64, i32),
    Type(String),
    Key(Vec<String>),
    /// Closes the window in front, the way this desktop does it.
    Close,
}

/// "click 0 0.5 0.25 left 2", "drag 0 x y x y", "scroll 0 x y 3", "key 0 ctrl+c", "type 0" and the text on the next lines.
/// The number after the word is the screen.
pub fn parse(body: &str) -> Res<(usize, Act)> {
    let bad = || "This action is not known.".to_string();
    let (head, text) = body.split_once('\n').unwrap_or((body, ""));
    let w: Vec<&str> = head.split(' ').collect();
    let at = |i: usize| -> Res<f64> {
        let v: f64 = w.get(i).and_then(|v| v.parse().ok()).ok_or_else(bad)?;
        if v.is_finite() { Ok(v.clamp(0.0, 1.0)) } else { Err(bad()) }
    };
    let screen = w.get(1).and_then(|v| v.parse().ok()).ok_or_else(bad)?;
    let act = match w[0] {
        "move" => Act::Move(at(2)?, at(3)?),
        "click" => {
            let button = match w.get(4).copied().unwrap_or("left") {
                "left" => 1,
                "middle" => 2,
                "right" => 3,
                _ => return Err(bad()),
            };
            Act::Click(at(2)?, at(3)?, button, w.get(5).and_then(|v| v.parse().ok()).unwrap_or(1u32).clamp(1, 3))
        }
        "drag" => Act::Drag(at(2)?, at(3)?, at(4)?, at(5)?),
        "glide" => Act::Glide(at(2)?, at(3)?, at(4)?, at(5)?, w.get(6).and_then(|v| v.parse().ok()).unwrap_or(400u64).min(1500)),
        "scroll" => Act::Scroll(at(2)?, at(3)?, w.get(4).and_then(|v| v.parse::<i32>().ok()).ok_or_else(bad)?.clamp(-30, 30)),
        "close" => Act::Close,
        "type" if text.chars().count() <= 5000 => Act::Type(text.replace('\r', "")),
        "key" => {
            let k: Vec<String> = w.get(2).ok_or_else(bad)?.to_lowercase().split('+').map(str::to_string).collect();
            if k.is_empty() || k.len() > 5 || k.iter().any(|k| key(k).is_none()) {
                return Err(format!("The key “{}” is not known.", w[2]));
            }
            Act::Key(k)
        }
        _ => return Err(bad()),
    };
    Ok((screen, act))
}

/// Linux key number and X11 name of a key.
fn key(name: &str) -> Option<(u32, String)> {
    const ROWS: [(&str, u32); 4] = [("1234567890-=", 2), ("qwertyuiop[]", 16), ("asdfghjkl;'`", 30), ("\\zxcvbnm,./", 43)];
    let mut c = name.chars();
    if let (Some(k), None) = (c.next(), c.next()) {
        let (row, first) = ROWS.iter().find(|(r, _)| r.contains(k))?;
        let x = match k {
            '-' => "minus", '=' => "equal", '[' => "bracketleft", ']' => "bracketright", ';' => "semicolon", '\'' => "apostrophe",
            '`' => "grave", '\\' => "backslash", ',' => "comma", '.' => "period", '/' => "slash",
            _ => return Some((first + row.find(k)? as u32, k.to_string())),
        };
        return Some((first + row.find(k)? as u32, x.into()));
    }
    let (n, x) = match name {
        "ctrl" | "control" => (29, "Control_L"),
        "shift" => (42, "Shift_L"),
        "alt" => (56, "Alt_L"),
        "super" | "win" | "meta" | "cmd" => (125, "Super_L"),
        "enter" | "return" => (28, "Return"),
        "tab" => (15, "Tab"),
        "esc" | "escape" => (1, "Escape"),
        "space" => (57, "space"),
        "backspace" => (14, "BackSpace"),
        "delete" | "del" => (111, "Delete"),
        "insert" => (110, "Insert"),
        "home" => (102, "Home"),
        "end" => (107, "End"),
        "pageup" => (104, "Prior"),
        "pagedown" => (109, "Next"),
        "up" => (103, "Up"),
        "down" => (108, "Down"),
        "left" => (105, "Left"),
        "right" => (106, "Right"),
        "plus" => (13, "plus"),
        "mute" => (113, "XF86AudioMute"),
        "volumedown" => (114, "XF86AudioLowerVolume"),
        "volumeup" => (115, "XF86AudioRaiseVolume"),
        "nextsong" => (163, "XF86AudioNext"),
        "playpause" => (164, "XF86AudioPlay"),
        "lastsong" => (165, "XF86AudioPrev"),
        _ => {
            let n: u32 = name.strip_prefix('f')?.parse().ok().filter(|n| (1..=12).contains(n))?;
            return Some((if n < 11 { 58 + n } else { 76 + n }, format!("F{n}")));
        }
    };
    Some((n, x.into()))
}

fn modifier(name: &str) -> u32 {
    match name {
        "shift" => 1,
        "ctrl" | "control" => 4,
        "alt" => 8,
        "super" | "win" | "meta" | "cmd" => 64,
        _ => 0,
    }
}

const NONE: &str = "This desktop does not let other programs see or use the screen. It works on Hyprland, Sway and other wlroots desktops, and on any desktop with X11. On KDE or GNOME, choose the X11 session when you sign in.";

/// How many screens there are, or why it cannot work here.
pub fn check() -> Res<usize> {
    if wayland() {
        let w = Way::open()?;
        return if w.global("zwlr_screencopy_manager_v1").is_some() && w.global("zwlr_virtual_pointer_manager_v1").is_some() && w.global("zwp_virtual_keyboard_manager_v1").is_some() && !w.outputs.is_empty() {
            Ok(w.outputs.len())
        } else {
            Err(NONE.into())
        };
    }
    X::open().map(|x| x.screens.len())
}

/// `bare` leaves the mouse out, for when the phone draws it.
pub fn shot(screen: usize, bare: bool) -> Res<Shot> {
    if wayland() { Way::open()?.shot(screen, bare) } else { X::open()?.on(screen).shot() }
}

pub fn act(screen: usize, a: &Act) -> Res<()> {
    if *a == Act::Close {
        if wayland() && hypr("/dispatch killactive").is_some_and(|t| t.trim() == "ok") {
            return Ok(());
        }
        return act(screen, &Act::Key(vec!["alt".into(), "f4".into()]));
    }
    if wayland() { Way::open()?.act(screen, a) } else { X::open()?.on(screen).act(a) }
}

/// The screen that has the focus, where a new window opens. Not every desktop tells.
pub fn active() -> Option<usize> {
    if !wayland() {
        return X::open().ok()?.active();
    }
    let t = hypr("/monitors")?;
    let name = focused(&t)?;
    let mut w = Way::open().ok()?;
    let list = w.outputs.clone();
    let mut ids = Vec::new();
    for o in list {
        let version = w.globals.iter().find(|g| g.0 == o)?.2;
        ids.push(w.bind_name(o, "wl_output", version.min(4)).ok()?);
    }
    let e = w.sync().ok()?.into_iter().find(|e| e.code == 4 && ids.contains(&e.object) && e.text(0) == name)?;
    ids.iter().position(|i| *i == e.object)
}

/// Asks Hyprland something.
fn hypr(ask: &str) -> Option<String> {
    let at = PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR")?).join("hypr").join(std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")?).join(".socket.sock");
    let mut s = UnixStream::connect(at).ok()?;
    s.set_read_timeout(Some(Duration::from_secs(1))).ok()?;
    s.write_all(ask.as_bytes()).ok()?;
    let mut t = String::new();
    s.read_to_string(&mut t).ok()?;
    Some(t)
}

/// "Monitor DP-1 (ID 0):" and, further down, "focused: yes".
fn focused(t: &str) -> Option<&str> {
    let mut name = None;
    for l in t.lines() {
        if let Some(r) = l.strip_prefix("Monitor ") {
            name = r.split(' ').next();
        } else if l.trim() == "focused: yes" {
            return name;
        }
    }
    None
}

fn wayland() -> bool {
    std::env::var_os("WAYLAND_DISPLAY").is_some_and(|v| !v.is_empty())
}

const FRAME: u64 = 12;

/// How far along it is at each step: quick at first, slow at the end, like a hand.
fn glide(ms: u64) -> impl Iterator<Item = f64> {
    let n = (ms / FRAME).max(1);
    (1..=n).map(move |i| 1.0 - (1.0 - i as f64 / n as f64).powi(3))
}

fn pause(ms: u64) {
    sleep(Duration::from_millis(ms));
}

/// How many typing mistakes lie between two words. Two letters in the wrong order count as one.
fn typos(a: &str, b: &str) -> usize {
    let (a, b): (Vec<char>, Vec<char>) = (a.chars().collect(), b.chars().collect());
    if a.len().abs_diff(b.len()) > 2 {
        return 9;
    }
    let mut d = vec![vec![0; b.len() + 1]; a.len() + 1];
    for i in 0..=a.len() {
        for j in 0..=b.len() {
            d[i][j] = if i == 0 || j == 0 {
                i + j
            } else {
                let same = (a[i - 1] != b[j - 1]) as usize;
                let mut n = (d[i - 1][j] + 1).min(d[i][j - 1] + 1).min(d[i - 1][j - 1] + same);
                if i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1] {
                    n = n.min(d[i - 2][j - 2] + 1);
                }
                n
            };
        }
    }
    d[a.len()][b.len()]
}

/// Runs a command that the user said yes to, in their own folder. Gives its exit code and the end of what it printed.
#[allow(dead_code)]
pub fn run(home: &Path, tmp: &Path, line: &str) -> Res<String> {
    use std::os::unix::{fs::OpenOptionsExt, process::CommandExt};
    let _ = fs::create_dir_all(tmp);
    // A file and not a pipe: a program that stays open in the background would hold a pipe for ever.
    let at = tmp.join(format!("run-{}", now()));
    let out = fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&at).map_err(|e| e.to_string())?;
    let twin = out.try_clone().map_err(|e| e.to_string())?;
    let mut c = Command::new("sh").arg("-c").arg(line).current_dir(home).env_remove("ANTHROPIC_API_KEY").stdin(Stdio::null()).stdout(out).stderr(twin).process_group(0).spawn().map_err(|e| e.to_string())?;
    let from = std::time::Instant::now();
    let code = loop {
        if let Some(s) = c.try_wait().map_err(|e| e.to_string())? {
            break s.code().map_or("stopped".to_string(), |c| c.to_string());
        }
        if from.elapsed() > Duration::from_secs(60) {
            let _ = Command::new("kill").args(["-KILL", "--", &format!("-{}", c.id())]).status();
            let _ = c.wait();
            break "stopped after 60 seconds".into();
        }
        pause(15);
    };
    pause(20);
    let b = fs::read(&at).unwrap_or_default();
    let _ = fs::remove_file(&at);
    let t = String::from_utf8_lossy(&b[b.len().saturating_sub(12000)..]).trim().to_string();
    Ok(format!("{code}\n{t}"))
}

/// Opens an installed app by the name it has in the menu.
/// A "=" in front wants the exact name, or its beginning.
#[allow(dead_code)] // Claude Mouse has its own
pub fn open_app(home: &Path, name: &str) -> Result<String, String> {
    // A "?" only asks whether it is there.
    let (only, name) = (name.starts_with('?'), name.trim_start_matches('?'));
    let (exact, name) = (name.starts_with('='), name.trim_start_matches('=').trim());
    let want = name.to_lowercase();
    let mut dirs = vec![home.join(".local/share")];
    dirs.extend(std::env::var("XDG_DATA_DIRS").unwrap_or_default().split(':').filter(|d| !d.is_empty()).map(PathBuf::from));
    dirs.extend(["/usr/local/share", "/usr/share", "/var/lib/flatpak/exports/share"].map(PathBuf::from));
    dirs.push(home.join(".local/share/flatpak/exports/share"));
    let mut best: Option<(u8, PathBuf, String)> = None;
    let mut near: Option<(usize, PathBuf, String)> = None;
    for e in dirs.iter().filter_map(|d| fs::read_dir(d.join("applications")).ok()).flatten().flatten() {
        let p = e.path();
        if p.extension().is_none_or(|x| x != "desktop") {
            continue;
        }
        let t = fs::read_to_string(&p).unwrap_or_default();
        let part = t.split("\n[").next().unwrap_or("");
        let get = |k: &str| part.lines().find_map(|l| l.strip_prefix(k)).unwrap_or("").trim().to_string();
        let (title, id) = (get("Name="), p.file_stem().unwrap_or_default().to_string_lossy().to_lowercase());
        if title.is_empty() || get("NoDisplay=") == "true" || get("Hidden=") == "true" {
            continue;
        }
        let low = title.to_lowercase();
        let score = if low == want { 3 } else if id == want || low.starts_with(&want) { 2 } else if low.contains(&want) && !exact { 1 } else { 0 };
        if score == 0 {
            let far = [low.as_str(), low.split(' ').next().unwrap_or(""), id.as_str()].iter().filter(|t| t.chars().next() == want.chars().next()).map(|t| typos(t, &want)).min().unwrap_or(9);
            if want.chars().count() > 4 && far <= 1 + (want.chars().count() > 7) as usize && near.as_ref().is_none_or(|b| far < b.0) {
                near = Some((far, p, title));
            }
        } else if score > best.as_ref().map_or(0, |b| b.0) {
            best = Some((score, p, title));
        }
    }
    let Some((_, path, title)) = best.or(near.map(|n| (0, n.1, n.2))).filter(|_| !want.is_empty()) else { return Err(format!("No installed app is called “{name}”.")) };
    if only {
        return Ok(title);
    }
    let id = path.file_name().unwrap().to_string_lossy().to_string();
    let quiet = |c: &mut Command| c.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).status().is_ok_and(|s| s.success());
    if quiet(Command::new("gio").arg("launch").arg(&path)) || quiet(Command::new("gtk-launch").arg(&id)) {
        return Ok(title);
    }
    Err(format!("{title} could not be opened from here."))
}

// ---------------------------------------------------------------- Wayland

struct Way {
    s: UnixStream,
    next: u32,
    globals: Vec<(u32, String, u32)>,
    outputs: Vec<u32>,
}

struct Event {
    object: u32,
    code: u16,
    data: Vec<u8>,
}

impl Event {
    fn u(&self, i: usize) -> u32 {
        self.data.get(i * 4..i * 4 + 4).map(|b| u32::from_ne_bytes(b.try_into().unwrap())).unwrap_or(0)
    }
    fn text(&self, at: usize) -> String {
        let n = self.u(at) as usize;
        self.data.get(at * 4 + 4..(at * 4 + 4 + n).saturating_sub(1)).map(|b| String::from_utf8_lossy(b).into()).unwrap_or_default()
    }
}

/// Builds the arguments of one request.
#[derive(Default)]
struct Args(Vec<u8>);

impl Args {
    fn u(mut self, v: u32) -> Self {
        self.0.extend(v.to_ne_bytes());
        self
    }
    fn i(self, v: i32) -> Self {
        self.u(v as u32)
    }
    fn fixed(self, v: f64) -> Self {
        self.i((v * 256.0) as i32)
    }
    fn text(mut self, t: &str) -> Self {
        self = self.u(t.len() as u32 + 1);
        self.0.extend(t.as_bytes());
        self.0.push(0);
        while self.0.len() % 4 != 0 {
            self.0.push(0);
        }
        self
    }
}

fn args() -> Args {
    Args::default()
}

const WIDE: u32 = 65535;

impl Way {
    fn open() -> Res<Way> {
        let gone = |_| "The desktop could not be reached.".to_string();
        let name = PathBuf::from(std::env::var_os("WAYLAND_DISPLAY").unwrap_or_default());
        let path = if name.is_absolute() { name } else { PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR").unwrap_or_default()).join(name) };
        let s = UnixStream::connect(path).map_err(gone)?;
        s.set_read_timeout(Some(Duration::from_secs(4))).map_err(gone)?;
        s.set_write_timeout(Some(Duration::from_secs(4))).map_err(gone)?;
        let mut w = Way { s, next: 2, globals: Vec::new(), outputs: Vec::new() };
        let registry = w.id();
        w.send(1, 1, args().u(registry))?;
        for e in w.sync()? {
            if e.object == registry && e.code == 0 {
                let name = e.text(1);
                let version = e.data.len().checked_sub(4).map(|n| u32::from_ne_bytes(e.data[n..].try_into().unwrap())).unwrap_or(1);
                if name == "wl_output" {
                    w.outputs.push(e.u(0));
                }
                w.globals.push((e.u(0), name, version));
            }
        }
        Ok(w)
    }

    fn id(&mut self) -> u32 {
        self.next += 1;
        self.next - 1
    }

    fn global(&self, name: &str) -> Option<(u32, u32)> {
        self.globals.iter().find(|g| g.1 == name).map(|g| (g.0, g.2))
    }

    fn message(object: u32, code: u16, a: &Args) -> Vec<u8> {
        let mut m = object.to_ne_bytes().to_vec();
        m.extend((((a.0.len() as u32 + 8) << 16) | code as u32).to_ne_bytes());
        m.extend(&a.0);
        m
    }

    fn send(&mut self, object: u32, code: u16, a: Args) -> Res<()> {
        self.s.write_all(&Self::message(object, code, &a)).map_err(|e| e.to_string())
    }

    /// The same, with an open file beside it.
    fn send_file(&mut self, object: u32, code: u16, a: Args, f: &File) -> Res<()> {
        let m = Self::message(object, code, &a);
        let mut part = Iov { base: m.as_ptr() as *mut c_void, len: m.len() };
        let mut control = Control { len: std::mem::size_of::<usize>() + 12, level: 1, kind: 1, fd: f.as_raw_fd(), pad: 0 };
        let h = MsgHdr { name: null_mut(), name_len: 0, iov: &mut part, iov_len: 1, control: &mut control as *mut _ as *mut c_void, control_len: std::mem::size_of::<Control>(), flags: 0 };
        // SAFETY: every pointer above lives until the call returns, and the layouts are those of 64-bit Linux.
        let n = unsafe { sendmsg(self.s.as_raw_fd(), &h, 0) };
        if n == m.len() as isize { Ok(()) } else { Err("The desktop closed the connection.".into()) }
    }

    fn event(&mut self) -> Res<Event> {
        let lost = |_| "The desktop did not answer.".to_string();
        let mut h = [0u8; 8];
        self.s.read_exact(&mut h).map_err(lost)?;
        let word = u32::from_ne_bytes(h[4..].try_into().unwrap());
        let mut data = vec![0; ((word >> 16) as usize).saturating_sub(8)];
        self.s.read_exact(&mut data).map_err(lost)?;
        let e = Event { object: u32::from_ne_bytes(h[..4].try_into().unwrap()), code: word as u16, data };
        if e.object == 1 && e.code == 0 {
            return Err(format!("The desktop refused this: {}", e.text(2)));
        }
        Ok(e)
    }

    /// Waits until everything sent so far has been handled.
    fn sync(&mut self) -> Res<Vec<Event>> {
        let done = self.id();
        self.send(1, 0, args().u(done))?;
        let mut l = Vec::new();
        loop {
            let e = self.event()?;
            if e.object == done {
                return Ok(l);
            }
            l.push(e);
        }
    }

    fn bind_name(&mut self, name: u32, kind: &str, version: u32) -> Res<u32> {
        let id = self.id();
        // The registry is the first object that open() made.
        self.send(2, 0, args().u(name).text(kind).u(version).u(id))?;
        Ok(id)
    }

    fn bind(&mut self, kind: &str, most: u32) -> Res<(u32, u32)> {
        let (name, version) = self.global(kind).ok_or(NONE)?;
        let v = version.min(most);
        Ok((self.bind_name(name, kind, v)?, v))
    }

    fn output(&mut self, screen: usize) -> Res<u32> {
        let name = *self.outputs.get(screen).or(self.outputs.first()).ok_or(NONE)?;
        self.bind_name(name, "wl_output", 1)
    }

    fn shot(mut self, screen: usize, bare: bool) -> Res<Shot> {
        let (shm, _) = self.bind("wl_shm", 1)?;
        let output = self.output(screen)?;
        let (manager, _) = self.bind("zwlr_screencopy_manager_v1", 1)?;
        let frame = self.id();
        self.send(manager, 0, args().u(frame).i(!bare as i32).u(output))?;
        let (format, width, height, stride) = loop {
            let e = self.event()?;
            match (e.object == frame, e.code) {
                (true, 0) => break (e.u(0), e.u(1) as usize, e.u(2) as usize, e.u(3) as usize),
                (true, 3) => return Err("The screen could not be read. Is it locked or off?".into()),
                _ => {}
            }
        };
        if width == 0 || height == 0 || width > 20000 || height > 20000 || stride < width * 4 || stride > width * 8 {
            return Err("The screen uses a format that Trine does not know.".into());
        }
        let size = stride * height;
        let mut file = memory(size)?;
        let (pool, buffer) = (self.id(), self.id());
        self.send_file(shm, 0, args().u(pool).i(size as i32), &file)?;
        self.send(pool, 0, args().u(buffer).i(0).i(width as i32).i(height as i32).i(stride as i32).u(format))?;
        self.send(frame, 0, args().u(buffer))?;
        let mut upside_down = false;
        loop {
            let e = self.event()?;
            match (e.object == frame, e.code) {
                (true, 1) => upside_down = e.u(0) & 1 == 1,
                (true, 2) => break,
                (true, 3) => return Err("The screen could not be read. Is it locked or off?".into()),
                _ => {}
            }
        }
        let mut raw = vec![0; size];
        file.seek(SeekFrom::Start(0)).and_then(|_| file.read_exact(&mut raw)).map_err(|e| e.to_string())?;
        let mut pixels = Vec::with_capacity(width * height * 4);
        for y in 0..height {
            let y = if upside_down { height - 1 - y } else { y };
            pixels.extend(&raw[y * stride..y * stride + width * 4]);
        }
        match format {
            0 | 1 | 0x3432_5241 | 0x3432_5258 => {}
            0x3432_4241 | 0x3432_4258 => pixels.chunks_exact_mut(4).for_each(|p| p.swap(0, 2)),
            0x3033_5241 | 0x3033_5258 | 0x3033_4241 | 0x3033_4258 => {
                let red_first = format & 0xFF00 == 0x5200;
                for p in pixels.chunks_exact_mut(4) {
                    let v = u32::from_ne_bytes(p.try_into().unwrap());
                    let (low, mid, high) = ((v >> 2) as u8, (v >> 12) as u8, (v >> 22) as u8);
                    p.copy_from_slice(&if red_first { [low, mid, high, 0] } else { [high, mid, low, 0] });
                }
            }
            _ => return Err("The screen uses a format that Trine does not know.".into()),
        }
        Ok(Shot { width, height, pixels })
    }

    fn act(mut self, screen: usize, a: &Act) -> Res<()> {
        match a {
            Act::Type(t) => return self.write(t),
            Act::Key(k) => return self.press(k),
            _ => {}
        }
        let (seat, _) = self.bind("wl_seat", 1)?;
        let output = self.output(screen)?;
        let (manager, version) = self.bind("zwlr_virtual_pointer_manager_v1", 2)?;
        let p = self.id();
        if version >= 2 {
            self.send(manager, 2, args().u(seat).u(output).u(p))?;
        } else {
            self.send(manager, 0, args().u(seat).u(p))?;
        }
        self.sync()?;
        pause(12);
        match *a {
            Act::Close => {}
            Act::Move(x, y) => self.go(p, x, y)?,
            Act::Click(x, y, b, times) => {
                self.go(p, x, y)?;
                pause(25);
                for _ in 0..times {
                    self.button(p, b, true)?;
                    pause(25);
                    self.button(p, b, false)?;
                    pause(45);
                }
            }
            Act::Glide(x, y, to_x, to_y, ms) => {
                for k in glide(ms) {
                    self.go(p, x + (to_x - x) * k, y + (to_y - y) * k)?;
                    pause(FRAME);
                }
            }
            Act::Drag(x, y, to_x, to_y) => {
                self.go(p, x, y)?;
                pause(25);
                self.button(p, 1, true)?;
                for i in 1..=16 {
                    let k = i as f64 / 16.0;
                    self.go(p, x + (to_x - x) * k, y + (to_y - y) * k)?;
                    pause(16);
                }
                self.button(p, 1, false)?;
            }
            Act::Scroll(x, y, n) => {
                self.go(p, x, y)?;
                pause(12);
                for _ in 0..n.abs() {
                    let (t, d) = (now(), n.signum());
                    self.send(p, 5, args().u(0))?;
                    self.send(p, 7, args().u(t).u(0).fixed(15.0 * d as f64).i(d))?;
                    self.send(p, 4, args())?;
                    pause(8);
                }
            }
            Act::Type(_) | Act::Key(_) => {}
        }
        self.sync()?;
        pause(20);
        self.send(p, 8, args())?;
        self.sync().map(|_| ())
    }

    fn go(&mut self, p: u32, x: f64, y: f64) -> Res<()> {
        let part = |v: f64| (v * (WIDE - 1) as f64) as u32;
        self.send(p, 1, args().u(now()).u(part(x)).u(part(y)).u(WIDE).u(WIDE))?;
        self.send(p, 4, args())
    }

    fn button(&mut self, p: u32, b: u8, down: bool) -> Res<()> {
        self.send(p, 2, args().u(now()).u([272, 274, 273][b as usize - 1]).u(down as u32))?;
        self.send(p, 4, args())
    }

    fn keyboard(&mut self, map: &str) -> Res<u32> {
        let (seat, _) = self.bind("wl_seat", 1)?;
        let (manager, _) = self.bind("zwp_virtual_keyboard_manager_v1", 1)?;
        let k = self.id();
        self.send(manager, 0, args().u(seat).u(k))?;
        let mut f = memory(map.len() + 1)?;
        f.write_all(map.as_bytes()).map_err(|e| e.to_string())?;
        self.send_file(k, 0, args().u(1).u(map.len() as u32 + 1), &f)?;
        self.sync()?;
        pause(20);
        Ok(k)
    }

    fn tap(&mut self, k: u32, code: u32) -> Res<()> {
        self.send(k, 1, args().u(now()).u(code).u(1))?;
        self.sync()?;
        pause(3);
        self.send(k, 1, args().u(now()).u(code).u(0))?;
        self.sync()?;
        pause(3);
        Ok(())
    }

    /// Text gets a keyboard layout of its own, with one key for each character, so every language works.
    fn write(mut self, t: &str) -> Res<()> {
        let mut rest: Vec<char> = t.chars().collect();
        while !rest.is_empty() {
            let (set, n) = keys_for(&rest);
            let k = self.keyboard(&layout(&set))?;
            for c in rest.drain(..n) {
                self.tap(k, set.iter().find(|x| x.0 == c).unwrap().1)?;
            }
            self.send(k, 3, args())?;
        }
        self.sync().map(|_| ())
    }

    fn press(mut self, names: &[String]) -> Res<()> {
        let k = self.keyboard("xkb_keymap {\nxkb_keycodes { include \"evdev+aliases(qwerty)\" };\nxkb_types { include \"complete\" };\nxkb_compat { include \"complete\" };\nxkb_symbols { include \"pc+us+inet(evdev)\" };\n};\n")?;
        let mut mask = 0;
        let codes: Vec<u32> = names.iter().filter_map(|n| key(n)).map(|k| k.0).collect();
        for (n, c) in names.iter().zip(&codes) {
            self.send(k, 1, args().u(now()).u(*c).u(1))?;
            mask |= modifier(n) | (n == "plus") as u32;
            self.send(k, 2, args().u(mask).u(0).u(0).u(0))?;
            self.sync()?;
        }
        pause(25);
        for c in codes.iter().rev() {
            self.send(k, 1, args().u(now()).u(*c).u(0))?;
        }
        self.send(k, 2, args().u(0).u(0).u(0).u(0))?;
        self.sync()?;
        pause(20);
        self.send(k, 3, args())?;
        self.sync().map(|_| ())
    }
}

/// A physical key for each character, and how many characters fit on one layout. Programs also look at which
/// key it is: a space on the Escape key is lost in some browsers. So only keys that write something are used.
fn keys_for(t: &[char]) -> (Vec<(char, u32)>, usize) {
    let mut free = (2..=13).chain(16..=27).chain(30..=41).chain(43..=53);
    let mut set: Vec<(char, u32)> = vec![];
    for (i, c) in t.iter().take(200).enumerate() {
        if set.iter().any(|x| x.0 == *c) {
            continue;
        }
        let code = match c {
            '\n' => 28,
            '\t' => 15,
            ' ' => 57,
            _ => match free.next() {
                Some(k) => k,
                None => return (set, i),
            },
        };
        set.push((*c, code));
    }
    (set, t.len().min(200))
}

fn layout(set: &[(char, u32)]) -> String {
    let sym = |c: char| match c {
        '\n' => "Return".to_string(),
        '\t' => "Tab".to_string(),
        ' ' => "space".to_string(),
        c => format!("U{:04X}", c as u32),
    };
    let mut codes = String::new();
    let mut syms = String::new();
    for (c, k) in set {
        codes += &format!("<K{k}> = {};\n", k + 8);
        syms += &format!("key <K{k}> {{ [ {} ] }};\n", sym(*c));
    }
    format!("xkb_keymap {{\nxkb_keycodes \"trine\" {{\nminimum = 8;\nmaximum = 255;\n{codes}}};\nxkb_types \"trine\" {{ include \"complete\" }};\nxkb_compatibility \"trine\" {{ include \"complete\" }};\nxkb_symbols \"trine\" {{\n{syms}}};\n}};\n")
}

fn now() -> u32 {
    std::time::SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u32).unwrap_or(0)
}

/// A file that exists only in memory, to share with the desktop.
fn memory(size: usize) -> Res<File> {
    // SAFETY: a plain call with a constant name; the new descriptor belongs to the File from here on.
    let f = unsafe {
        let fd = memfd_create(c"trine".as_ptr(), 1);
        if fd < 0 {
            return Err("Not enough memory.".into());
        }
        File::from_raw_fd(fd)
    };
    f.set_len(size as u64).map_err(|e| e.to_string())?;
    Ok(f)
}

#[repr(C)]
struct Iov {
    base: *mut c_void,
    len: usize,
}
#[repr(C)]
struct MsgHdr {
    name: *mut c_void,
    name_len: u32,
    iov: *mut Iov,
    iov_len: usize,
    control: *mut c_void,
    control_len: usize,
    flags: c_int,
}
#[repr(C)]
struct Control {
    len: usize,
    level: c_int,
    kind: c_int,
    fd: c_int,
    pad: c_int,
}

extern "C" {
    fn sendmsg(fd: c_int, m: *const MsgHdr, flags: c_int) -> isize;
    fn memfd_create(name: *const c_char, flags: c_uint) -> c_int;
    fn dlopen(name: *const c_char, flags: c_int) -> *mut c_void;
    fn dlsym(lib: *mut c_void, name: *const c_char) -> *mut c_void;
}

// ---------------------------------------------------------------- X11

#[repr(C)]
struct XImage {
    width: c_int,
    height: c_int,
    offset: c_int,
    format: c_int,
    data: *const u8,
    byte_order: c_int,
    unit: c_int,
    bit_order: c_int,
    pad: c_int,
    depth: c_int,
    stride: c_int,
    bits: c_int,
    red: c_ulong,
}

type Dpy = *mut c_void;

#[repr(C)]
struct Monitor {
    number: c_int,
    x: i16,
    y: i16,
    width: i16,
    height: i16,
}

/// The few functions of libX11 and libXtst that are needed, loaded only when used.
struct X {
    d: Dpy,
    root: c_ulong,
    /// Where each screen is: left, top, width, height.
    screens: Vec<[c_int; 4]>,
    now: [c_int; 4],
    close: unsafe extern "C" fn(Dpy) -> c_int,
    get_image: unsafe extern "C" fn(Dpy, c_ulong, c_int, c_int, c_uint, c_uint, c_ulong, c_int) -> *mut XImage,
    destroy_image: unsafe extern "C" fn(*mut XImage) -> c_int,
    sync: unsafe extern "C" fn(Dpy, c_int) -> c_int,
    symbol: unsafe extern "C" fn(*const c_char) -> c_ulong,
    code: unsafe extern "C" fn(Dpy, c_ulong) -> u8,
    symbol_of: unsafe extern "C" fn(Dpy, u8, c_uint, c_uint) -> c_ulong,
    map: unsafe extern "C" fn(Dpy, c_int, c_int, *const c_ulong, c_int) -> c_int,
    motion: unsafe extern "C" fn(Dpy, c_int, c_int, c_int, c_ulong) -> c_int,
    button: unsafe extern "C" fn(Dpy, c_uint, c_int, c_ulong) -> c_int,
    key: unsafe extern "C" fn(Dpy, c_uint, c_int, c_ulong) -> c_int,
}

/// The default handler would end the whole app.
unsafe extern "C" fn ignore(_: Dpy, _: *mut c_void) -> c_int {
    0
}

impl Drop for X {
    fn drop(&mut self) {
        let _door = DOOR.lock().unwrap_or_else(|e| e.into_inner());
        // SAFETY: the display was opened by open() and is closed once.
        unsafe { (self.close)(self.d) };
    }
}

/// Xlib keeps lists that all connections share. Opening, closing and the extensions go one at a time, or its memory breaks.
static DOOR: std::sync::Mutex<()> = std::sync::Mutex::new(());

impl X {
    fn open() -> Res<X> {
        let _door = DOOR.lock().unwrap_or_else(|e| e.into_inner());
        // SAFETY: the names and types are those of Xlib and XTest, and every pointer is checked before use.
        unsafe {
            let x = dlopen(c"libX11.so.6".as_ptr(), 2);
            let t = dlopen(c"libXtst.so.6".as_ptr(), 2);
            if x.is_null() || t.is_null() {
                return Err("Install libX11 and libXtst to control this computer.".into());
            }
            macro_rules! f {
                ($lib:expr, $name:literal) => {{
                    let p = dlsym($lib, $name.as_ptr());
                    if p.is_null() {
                        return Err(NONE.into());
                    }
                    std::mem::transmute(p)
                }};
            }
            let threads: unsafe extern "C" fn() -> c_int = f!(x, c"XInitThreads");
            static ONCE: std::sync::Once = std::sync::Once::new();
            ONCE.call_once(|| {
                threads();
            });
            let handler: unsafe extern "C" fn(unsafe extern "C" fn(Dpy, *mut c_void) -> c_int) -> *mut c_void = f!(x, c"XSetErrorHandler");
            let open: unsafe extern "C" fn(*const c_char) -> Dpy = f!(x, c"XOpenDisplay");
            let root: unsafe extern "C" fn(Dpy) -> c_ulong = f!(x, c"XDefaultRootWindow");
            let number: unsafe extern "C" fn(Dpy) -> c_int = f!(x, c"XDefaultScreen");
            let width: unsafe extern "C" fn(Dpy, c_int) -> c_int = f!(x, c"XDisplayWidth");
            let height: unsafe extern "C" fn(Dpy, c_int) -> c_int = f!(x, c"XDisplayHeight");
            let mut it = X {
                d: null_mut(), root: 0, screens: Vec::new(), now: [0; 4],
                close: f!(x, c"XCloseDisplay"), get_image: f!(x, c"XGetImage"), destroy_image: f!(x, c"XDestroyImage"), sync: f!(x, c"XSync"),
                symbol: f!(x, c"XStringToKeysym"), code: f!(x, c"XKeysymToKeycode"), symbol_of: f!(x, c"XkbKeycodeToKeysym"), map: f!(x, c"XChangeKeyboardMapping"),
                motion: f!(t, c"XTestFakeMotionEvent"), button: f!(t, c"XTestFakeButtonEvent"), key: f!(t, c"XTestFakeKeyEvent"),
            };
            handler(ignore);
            let d = open(std::ptr::null());
            if d.is_null() {
                std::mem::forget(it);
                return Err(NONE.into());
            }
            it.d = d;
            it.root = root(d);
            it.now = [0, 0, width(d, number(d)), height(d, number(d))];
            // Several monitors form one big picture here. This library knows where each one is.
            let m = dlopen(c"libXinerama.so.1".as_ptr(), 2);
            if !m.is_null() {
                let ask = dlsym(m, c"XineramaQueryScreens".as_ptr());
                if !ask.is_null() {
                    let ask: unsafe extern "C" fn(Dpy, *mut c_int) -> *const Monitor = std::mem::transmute(ask);
                    let free: unsafe extern "C" fn(*const Monitor) -> c_int = f!(x, c"XFree");
                    let mut n = 0;
                    let list = ask(d, &mut n);
                    if !list.is_null() {
                        for i in std::slice::from_raw_parts(list, n.max(0) as usize) {
                            let r = [i.x as c_int, i.y as c_int, i.width as c_int, i.height as c_int];
                            // Two monitors with the same picture count as one.
                            if r[2] > 0 && r[3] > 0 && !it.screens.contains(&r) {
                                it.screens.push(r);
                            }
                        }
                        free(list);
                    }
                }
            }
            if it.screens.is_empty() {
                it.screens.push(it.now);
            }
            it.now = it.screens[0];
            Ok(it)
        }
    }

    /// By the window with the focus, or else by the mouse.
    fn active(&self) -> Option<usize> {
        if self.screens.len() < 2 {
            return Some(0);
        }
        // SAFETY: as in open(); every pointer is to a local value.
        unsafe {
            let x = dlopen(c"libX11.so.6".as_ptr(), 2);
            macro_rules! f {
                ($lib:expr, $name:literal) => {{
                    let p = dlsym($lib, $name.as_ptr());
                    if p.is_null() {
                        return None;
                    }
                    std::mem::transmute(p)
                }};
            }
            let focus: unsafe extern "C" fn(Dpy, *mut c_ulong, *mut c_int) -> c_int = f!(x, c"XGetInputFocus");
            let place: unsafe extern "C" fn(Dpy, c_ulong, c_ulong, c_int, c_int, *mut c_int, *mut c_int, *mut c_ulong) -> c_int = f!(x, c"XTranslateCoordinates");
            let shape: unsafe extern "C" fn(Dpy, c_ulong, *mut c_ulong, *mut c_int, *mut c_int, *mut c_uint, *mut c_uint, *mut c_uint, *mut c_uint) -> c_int = f!(x, c"XGetGeometry");
            let mouse: unsafe extern "C" fn(Dpy, c_ulong, *mut c_ulong, *mut c_ulong, *mut c_int, *mut c_int, *mut c_int, *mut c_int, *mut c_uint) -> c_int = f!(x, c"XQueryPointer");
            let (mut w, mut n, mut a, mut b, mut p, mut q) = (0, 0, 0, 0, 0, 0);
            let (mut r, mut c, mut u, mut v, mut k, mut m) = (0, 0, 0, 0, 0, 0);
            focus(self.d, &mut w, &mut n);
            // A window of one dot only catches the keys for its program.
            let real = w > 1 && w != self.root && shape(self.d, w, &mut r, &mut p, &mut q, &mut u, &mut v, &mut k, &mut m) != 0 && u > 50 && v > 50;
            if !real || place(self.d, w, self.root, u as c_int / 2, v as c_int / 2, &mut a, &mut b, &mut c) == 0 {
                mouse(self.d, self.root, &mut r, &mut c, &mut a, &mut b, &mut p, &mut q, &mut k);
            }
            self.screens.iter().position(|s| a >= s[0] && a < s[0] + s[2] && b >= s[1] && b < s[1] + s[3])
        }
    }

    fn on(mut self, screen: usize) -> X {
        self.now = *self.screens.get(screen).unwrap_or(&self.screens[0]);
        self
    }

    fn shot(&self) -> Res<Shot> {
        let [left, top, w, h] = self.now;
        // SAFETY: the picture is checked before it is read, and only its own rows are read.
        unsafe {
            let i = (self.get_image)(self.d, self.root, left, top, w as c_uint, h as c_uint, !0, 2);
            if i.is_null() {
                return Err("The screen could not be read.".into());
            }
            let (width, height, stride) = ((*i).width as usize, (*i).height as usize, (*i).stride as usize);
            let ok = (*i).bits == 32 && (*i).byte_order == 0 && !(*i).data.is_null() && stride >= width * 4;
            let mut pixels = Vec::with_capacity(width * height * 4);
            if ok {
                for y in 0..height {
                    pixels.extend(std::slice::from_raw_parts((*i).data.add(y * stride), width * 4));
                }
            }
            (self.destroy_image)(i);
            if ok { Ok(Shot { width, height, pixels }) } else { Err("The screen uses a format that Trine does not know.".into()) }
        }
    }

    fn flush(&self, ms: u64) {
        // SAFETY: the display is open for as long as self.
        unsafe { (self.sync)(self.d, 0) };
        pause(ms);
    }

    fn go(&self, x: f64, y: f64) {
        let [left, top, w, h] = self.now;
        // SAFETY: as above, for this and the calls below.
        unsafe { (self.motion)(self.d, -1, left + (x * (w - 1) as f64) as c_int, top + (y * (h - 1) as f64) as c_int, 0) };
    }

    fn click(&self, b: u32, times: u32) {
        for _ in 0..times {
            unsafe { (self.button)(self.d, b, 1, 0) };
            self.flush(12);
            unsafe { (self.button)(self.d, b, 0, 0) };
            self.flush(30);
        }
    }

    fn hold(&self, code: u32, down: bool) {
        unsafe { (self.key)(self.d, code, down as c_int, 0) };
    }

    fn act(&self, a: &Act) -> Res<()> {
        match a {
            Act::Move(x, y) => self.go(*x, *y),
            Act::Click(x, y, b, n) => {
                self.go(*x, *y);
                self.flush(20);
                self.click(*b as u32, *n);
            }
            Act::Glide(x, y, to_x, to_y, ms) => {
                for k in glide(*ms) {
                    self.go(x + (to_x - x) * k, y + (to_y - y) * k);
                    self.flush(FRAME);
                }
            }
            Act::Drag(x, y, to_x, to_y) => {
                self.go(*x, *y);
                self.flush(20);
                unsafe { (self.button)(self.d, 1, 1, 0) };
                for i in 1..=16 {
                    let k = i as f64 / 16.0;
                    self.go(x + (to_x - x) * k, y + (to_y - y) * k);
                    self.flush(16);
                }
                unsafe { (self.button)(self.d, 1, 0, 0) };
            }
            Act::Scroll(x, y, n) => {
                self.go(*x, *y);
                self.flush(10);
                for _ in 0..n.abs() {
                    self.click(if *n > 0 { 5 } else { 4 }, 1);
                }
            }
            Act::Key(names) => {
                let mut codes = Vec::new();
                for n in names {
                    let name = CString::new(key(n).ok_or(NONE)?.1).map_err(|_| NONE)?;
                    let c = unsafe { (self.code)(self.d, (self.symbol)(name.as_ptr())) };
                    if c == 0 {
                        return Err(format!("This keyboard has no key “{n}”."));
                    }
                    codes.push(c as u32);
                }
                codes.iter().for_each(|c| self.hold(*c, true));
                self.flush(20);
                codes.iter().rev().for_each(|c| self.hold(*c, false));
            }
            Act::Type(t) => self.write(t),
            Act::Close => {}
        }
        self.flush(20);
        Ok(())
    }

    fn write(&self, t: &str) {
        let shift = unsafe { (self.code)(self.d, 0xFFE1) } as u32;
        // A key that this keyboard does not use borrows each character that has no key.
        let spare = (8..=255u8).rev().find(|c| (0..4).all(|l| unsafe { (self.symbol_of)(self.d, *c, 0, l) } == 0));
        for c in t.chars() {
            let sym: c_ulong = match c {
                '\n' => 0xFF0D,
                '\t' => 0xFF09,
                c if (c as u32) < 0x100 => c as c_ulong,
                c => 0x0100_0000 | c as c_ulong,
            };
            let code = unsafe { (self.code)(self.d, sym) };
            let level = (0..2).find(|l| code != 0 && unsafe { (self.symbol_of)(self.d, code, 0, *l) } == sym);
            match (level, spare) {
                (Some(l), _) => {
                    if l == 1 {
                        self.hold(shift, true);
                    }
                    self.hold(code as u32, true);
                    self.hold(code as u32, false);
                    if l == 1 {
                        self.hold(shift, false);
                    }
                    self.flush(4);
                }
                (None, Some(k)) => {
                    unsafe { (self.map)(self.d, k as c_int, 1, &sym, 1) };
                    self.flush(40);
                    self.hold(k as u32, true);
                    self.hold(k as u32, false);
                    self.flush(40);
                }
                _ => {}
            }
        }
        if let Some(k) = spare {
            unsafe { (self.map)(self.d, k as c_int, 1, &0, 1) };
        }
    }
}

#[allow(dead_code)]
const _: () = assert!(std::mem::size_of::<c_long>() == 8);

// ---------------------------------------------------------------- files

/// A place inside the user's own folder. Hidden folders, which hold keys and passwords, are never shown.
fn place(home: &Path, path: &str) -> Res<PathBuf> {
    let no = || "Trine can only open your own files, and no hidden folders.".to_string();
    let home = home.canonicalize().map_err(|_| no())?;
    let path = path.trim().trim_start_matches("~/").trim_start_matches('~');
    let full = home.join(path).canonicalize().map_err(|_| "There is no such file.".to_string())?;
    let inside = full.strip_prefix(&home).map_err(|_| no())?;
    if inside.components().any(|c| !matches!(c, Component::Normal(n) if !n.to_string_lossy().starts_with('.'))) {
        return Err(no());
    }
    Ok(full)
}

/// "d or f, size, time, name" for each entry.
pub fn list(home: &Path, path: &str) -> Res<String> {
    let mut out = String::new();
    for e in fs::read_dir(place(home, path)?).map_err(|e| e.to_string())?.flatten().take(3000) {
        let name = e.file_name().to_string_lossy().to_string();
        let Ok(m) = fs::metadata(e.path()) else { continue };
        if name.starts_with('.') || name.contains(['\n', '\t']) || !(m.is_dir() || m.is_file()) {
            continue;
        }
        let t = m.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map(|d| d.as_millis()).unwrap_or(0);
        out += &format!("{}\t{}\t{t}\t{name}\n", if m.is_dir() { 'd' } else { 'f' }, m.len());
    }
    Ok(out)
}

pub fn size(home: &Path, path: &str) -> Res<String> {
    let p = place(home, path)?;
    let m = fs::metadata(&p).map_err(|e| e.to_string())?;
    if !m.is_file() {
        return Err("This is not a file.".into());
    }
    Ok(format!("{}\t{}", m.len(), p.file_name().unwrap_or_default().to_string_lossy()))
}

pub fn read(home: &Path, path: &str, from: u64) -> Res<Vec<u8>> {
    let mut f = File::open(place(home, path)?).map_err(|e| e.to_string())?;
    let mut b = Vec::new();
    f.seek(SeekFrom::Start(from)).and_then(|_| f.take(768 * 1024).read_to_end(&mut b)).map_err(|e| e.to_string())?;
    Ok(b)
}

fn downloads(home: &Path) -> PathBuf {
    let named = fs::read_to_string(home.join(".config/user-dirs.dirs")).ok().and_then(|t| {
        t.lines().find_map(|l| l.strip_prefix("XDG_DOWNLOAD_DIR=")).map(|v| v.trim_matches('"').replace("$HOME", &home.to_string_lossy()))
    });
    named.map(PathBuf::from).filter(|p| p.is_dir()).unwrap_or_else(|| home.join("Downloads"))
}

/// Adds a piece to a file that the phone sends. The last piece gives it its name in Downloads.
pub fn write(home: &Path, tmp: &Path, id: &str, name: &str, bytes: &[u8], first: bool, last: bool) -> Res<String> {
    if id.is_empty() || !id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') || id.len() > 40 {
        return Err("bad id".into());
    }
    fs::create_dir_all(tmp).map_err(|e| e.to_string())?;
    let part = tmp.join(format!("{id}.in"));
    let mut f = fs::OpenOptions::new().create(first).write(true).append(!first).truncate(first).open(&part).map_err(|e| e.to_string())?;
    f.write_all(bytes).map_err(|e| e.to_string())?;
    if !last {
        return Ok(String::new());
    }
    drop(f);
    let name: String = name.chars().filter(|c| !c.is_control() && !"/\\:*?\"<>|".contains(*c)).collect();
    let name = name.trim().trim_start_matches('.');
    let name = if name.is_empty() { "File" } else { name };
    let to = downloads(home);
    fs::create_dir_all(&to).map_err(|e| e.to_string())?;
    let (stem, end) = match name.rfind('.') {
        Some(i) if i > 0 => name.split_at(i),
        _ => (name, ""),
    };
    for n in 1..1000 {
        let file = if n == 1 { name.to_string() } else { format!("{stem} {n}{end}") };
        let p = to.join(&file);
        if fs::OpenOptions::new().write(true).create_new(true).open(&p).is_ok() {
            fs::rename(&part, &p).or_else(|_| fs::copy(&part, &p).and_then(|_| fs::remove_file(&part))).map_err(|e| e.to_string())?;
            return Ok(file);
        }
    }
    Err("The file could not be saved in Downloads.".into())
}

// ---------------------------------------------------------------- Claude Code skills

/// The skills that the user already has in Claude Code.
pub fn skills(home: &Path) -> String {
    let Ok(l) = fs::read_dir(home.join(".claude/skills")) else { return String::new() };
    let mut n: Vec<String> = l.flatten().filter(|e| e.path().join("SKILL.md").is_file()).map(|e| e.file_name().to_string_lossy().to_string()).filter(|n| !n.contains('\n')).collect();
    n.sort();
    n.join("\n")
}

pub fn skill(home: &Path, name: &str) -> Res<Vec<u8>> {
    if name.is_empty() || name.starts_with('.') || name.contains(['/', '\\']) {
        return Err("bad name".into());
    }
    let mut b = Vec::new();
    File::open(home.join(".claude/skills").join(name).join("SKILL.md")).and_then(|f| f.take(400_000).read_to_end(&mut b)).map_err(|e| e.to_string())?;
    Ok(b)
}

/// Where Claude Code and Codex keep their sessions on this computer.
fn talk_dirs(home: &Path) -> [(&'static str, PathBuf); 2] {
    let at = |v: &str, d: &str| std::env::var_os(v).filter(|p| !p.is_empty()).map(PathBuf::from).unwrap_or_else(|| home.join(d));
    [("claude", at("CLAUDE_CONFIG_DIR", ".claude").join("projects")), ("codex", at("CODEX_HOME", ".codex").join("sessions"))]
}

/// One line for each session, newest first: size, time and name.
#[allow(dead_code)]
pub fn talks(home: &Path) -> String {
    fn walk(dir: &Path, name: String, deep: u32, l: &mut Vec<(u128, u64, String)>) {
        for e in fs::read_dir(dir).into_iter().flatten().flatten() {
            let (Ok(t), n) = (e.file_type(), e.file_name().to_string_lossy().to_string()) else { continue };
            if n.contains('\n') || n.starts_with("agent-") {
                continue;
            }
            let full = format!("{name}/{n}");
            if t.is_dir() && deep > 0 {
                walk(&e.path(), full, deep - 1, l);
            } else if t.is_file() && deep == 0 && (n.ends_with(".jsonl") || n.ends_with(".jsonl.zst")) {
                let Ok(m) = e.metadata() else { continue };
                l.push((m.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map_or(0, |d| d.as_millis()), m.len(), full));
            }
        }
    }
    let mut l = Vec::new();
    for (name, dir) in talk_dirs(home) {
        // projects/<folder>/<session> and sessions/<year>/<month>/<day>/<session>
        walk(&dir, name.into(), if name == "claude" { 1 } else { 3 }, &mut l);
    }
    l.sort_by(|a, b| b.cmp(a));
    l.iter().take(2000).map(|(at, size, name)| format!("{size} {at} {name}\n")).collect()
}

/// What the Claude app noted about its own sessions, for those that mention a pin or a star. One on each line.
#[allow(dead_code)]
fn pins(home: &Path) -> String {
    fn walk(d: &Path, deep: u32, out: &mut String) {
        for e in fs::read_dir(d).into_iter().flatten().flatten() {
            let (Ok(t), p) = (e.file_type(), e.path()) else { continue };
            if t.is_dir() && deep > 0 {
                walk(&p, deep - 1, out);
            } else if t.is_file() && p.extension().is_some_and(|x| x == "json") && e.metadata().is_ok_and(|m| m.len() < 500_000) && out.len() < 20_000_000 {
                let t = fs::read_to_string(&p).unwrap_or_default();
                let low = t.to_lowercase();
                if low.contains("pinned") || low.contains("starred") {
                    out.push_str(&t.replace(['\n', '\r'], " "));
                    out.push('\n');
                }
            }
        }
    }
    let mut out = String::new();
    walk(&home.join(".config/Claude/claude-code-sessions"), 3, &mut out);
    out
}

/// One session, without the lines that only hold what a tool read or wrote. "names" gives the titles of Codex.
#[allow(dead_code)]
pub fn talk(home: &Path, name: &str) -> Res<Vec<u8>> {
    if name == "pins" {
        return Ok(pins(home).into_bytes());
    }
    let dirs = talk_dirs(home);
    let path = if name == "names" {
        dirs[1].1.with_file_name("session_index.jsonl")
    } else {
        let (kind, rest) = name.split_once('/').ok_or("bad name")?;
        let rest = Path::new(rest);
        if !(name.ends_with(".jsonl") || name.ends_with(".jsonl.zst")) || rest.components().any(|c| !matches!(c, Component::Normal(_))) {
            return Err("bad name".into());
        }
        dirs.iter().find(|d| d.0 == kind).ok_or("bad name")?.1.join(rest)
    };
    let f = File::open(path).map_err(|e| e.to_string())?;
    let mut out = Vec::new();
    if name.ends_with(".zst") {
        f.take(40_000_000).read_to_end(&mut out).map_err(|e| e.to_string())?;
        return Ok(out);
    }
    let mut lines = std::io::BufReader::with_capacity(1 << 16, f);
    let mut line = Vec::new();
    loop {
        line.clear();
        if std::io::BufRead::read_until(&mut lines, b'\n', &mut line).map_err(|e| e.to_string())? == 0 || out.len() > 40_000_000 {
            return Ok(out);
        }
        if keep_line(&line) {
            out.extend_from_slice(&line);
        }
    }
}

fn keep_line(l: &[u8]) -> bool {
    let has = |t: &str| l.windows(t.len()).any(|w| w == t.as_bytes());
    l.len() < 400_000 && !has("\"type\":\"tool_result\"") && !has("\"isSidechain\":true") && !has("\"type\":\"function_call") && !has("\"type\":\"file-history-snapshot\"")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_screen_with_the_focus() {
        let t = "Monitor DP-1 (ID 0):\n\t2560x1440@143.9 at 0x0\n\tfocused: no\n\nMonitor HDMI-A-1 (ID 1):\n\t1920x1080 at 2560x0\n\tactive workspace: 2 (2)\n\tfocused: yes\n";
        assert_eq!(focused(t), Some("HDMI-A-1"));
        assert_eq!(focused("unknown request"), None);
    }

    #[test]
    fn sessions_of_other_tools() {
        let home = std::env::temp_dir().join(format!("trine-talks-{}", std::process::id()));
        for (n, t) in [(".claude/projects/-home-a/one.jsonl", "{\"type\":\"user\"}\n{\"type\":\"tool_result\"}\n{\"type\":\"assistant\"}"), (".claude/projects/-home-a/agent-x.jsonl", "x"), (".claude/projects/-home-a/one/subagents/two.jsonl", "x"), (".codex/sessions/2026/12/29/rollout-1.jsonl", "y"), (".codex/session_index.jsonl", "n"), (".claude/secret.jsonl", "s")] {
            fs::create_dir_all(home.join(n).parent().unwrap()).unwrap();
            fs::write(home.join(n), t).unwrap();
        }
        let l = talks(&home);
        assert_eq!(l.lines().count(), 2, "{l}");
        assert!(l.contains(" claude/-home-a/one.jsonl\n") && l.contains(" codex/2026/12/29/rollout-1.jsonl\n"));
        assert_eq!(talk(&home, "claude/-home-a/one.jsonl").unwrap(), b"{\"type\":\"user\"}\n{\"type\":\"assistant\"}");
        assert_eq!(talk(&home, "names").unwrap(), b"n");
        for bad in ["claude/../secret.jsonl", "claude//etc/x.jsonl", "other/one.jsonl", "claude/-home-a/one", "one.jsonl", ""] {
            assert!(talk(&home, bad).is_err(), "{bad}");
        }
        fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn actions() {
        assert_eq!(parse("click 0 0.5 0.25 right 2"), Ok((0, Act::Click(0.5, 0.25, 3, 2))));
        assert_eq!(parse("click 1 7 -1"), Ok((1, Act::Click(1.0, 0.0, 1, 1))));
        assert_eq!(parse("type 0\nHi\nthere"), Ok((0, Act::Type("Hi\nthere".into()))));
        assert_eq!(parse("key 0 Ctrl+Shift+T"), Ok((0, Act::Key(vec!["ctrl".into(), "shift".into(), "t".into()]))));
        assert_eq!(parse("glide 0 0 0 1 0.5 9999"), Ok((0, Act::Glide(0.0, 0.0, 1.0, 0.5, 1500))));
        assert_eq!(glide(1).last(), Some(1.0));
        assert_eq!(parse("close 0"), Ok((0, Act::Close)));
        assert_eq!(parse("key 0 volumeup"), Ok((0, Act::Key(vec!["volumeup".into()]))));
        assert_eq!((typos("brave", "brvae"), typos("brave", "brave"), typos("firefox", "fierfox"), typos("spotify", "steam")), (1, 0, 1, 5));
        for bad in ["", "run 0 ls", "click", "click 0 NaN 1", "key 0 ctrl+nope", "scroll 0 1 1"] {
            assert!(parse(bad).is_err(), "{bad}");
        }
        assert_eq!((key("a").unwrap().0, key("m").unwrap().0, key("0").unwrap().0, key("f1").unwrap().0, key("f12").unwrap().0, key("/").unwrap().0, key("p").unwrap().0), (30, 50, 11, 59, 88, 53, 25));
    }

    #[test]
    fn commands() {
        let d = std::env::temp_dir().join(format!("trine-run-{}", std::process::id()));
        fs::create_dir_all(&d).unwrap();
        assert_eq!(run(&d, &d, "echo hi; echo no >&2; exit 3").unwrap(), "3\nhi\nno");
        let t = std::time::Instant::now();
        assert!(run(&d, &d, "sleep 5 & pwd").unwrap().starts_with("0\n/"));
        assert!(t.elapsed().as_secs() < 3);
        assert_eq!(fs::read_dir(&d).unwrap().count(), 0);
        fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn characters_use_keys_that_write() {
        let t: Vec<char> = "a b\n\tc a".chars().collect();
        let (set, n) = keys_for(&t);
        assert_eq!(n, t.len());
        assert!(set.contains(&(' ', 57)) && set.contains(&('\n', 28)) && set.contains(&('\t', 15)));
        let many: Vec<char> = (0..150).map(|i| char::from_u32(0x4e00 + i).unwrap()).collect();
        let (mut left, mut rounds) = (&many[..], 0);
        while !left.is_empty() {
            let (set, n) = keys_for(left);
            assert!(n > 0 && set.iter().all(|x| ![1, 14, 29, 42, 54, 56, 58].contains(&x.1)));
            (left, rounds) = (&left[n..], rounds + 1);
        }
        assert_eq!(rounds, 4);
    }

    #[test]
    fn files_stay_inside() {
        let home = std::env::temp_dir().join(format!("trine-pc-{}", std::process::id()));
        fs::create_dir_all(home.join("Docs/.secret")).unwrap();
        fs::create_dir_all(home.join(".ssh")).unwrap();
        fs::write(home.join("Docs/a.txt"), "hello").unwrap();
        fs::write(home.join(".ssh/id"), "key").unwrap();
        let _ = std::os::unix::fs::symlink("/etc", home.join("out"));
        let _ = std::os::unix::fs::symlink(home.join(".ssh"), home.join("keys"));
        assert_eq!(read(&home, "~/Docs/a.txt", 1).unwrap(), b"ello");
        for bad in ["/etc/passwd", "../..", "out/passwd", ".ssh/id", "keys/id", "Docs/.secret", "Docs/../.ssh/id"] {
            assert!(place(&home, bad).is_err(), "{bad}");
        }
        assert!(!list(&home, "").unwrap().contains(".ssh"));
        assert_eq!(write(&home, &home, "x1", "../a b?.txt", b"one", true, false), Ok(String::new()));
        assert_eq!(write(&home, &home, "x1", "../a b?.txt", b"two", false, true), Ok("a b.txt".into()));
        assert_eq!(write(&home, &home, "x2", "../a b?.txt", b"3", true, true), Ok("a b 2.txt".into()));
        assert_eq!(fs::read(home.join("Downloads/a b.txt")).unwrap(), b"onetwo");
        assert!(skill(&home, "../../etc").is_err());
        fs::remove_dir_all(&home).unwrap();
    }
}
