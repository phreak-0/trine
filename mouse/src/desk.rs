//! What surrounds the mouse: finding the desktop, the on and off switch, the stop key and the window in front.

use std::fs;
use std::io::Write;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, SystemTime};

/// Switched off by itself after this long without use.
const REST: Duration = Duration::from_secs(30 * 60);
pub const STOP_KEY: &str = "Super + Shift + Escape";

pub fn home() -> PathBuf {
    std::env::var_os("HOME").map(PathBuf::from).unwrap_or_else(|| "/".into())
}

fn newest(dir: &Path, ok: impl Fn(&Path) -> bool) -> Option<PathBuf> {
    let l = fs::read_dir(dir).ok()?.flatten().map(|e| e.path()).filter(|p| ok(p));
    l.max_by_key(|p| fs::metadata(p).and_then(|m| m.modified()).unwrap_or(SystemTime::UNIX_EPOCH))
}

/// Claude starts add-ons with an almost empty environment, so the desktop has to be found.
pub fn find() {
    let set = |k: &str, v: &Path| std::env::set_var(k, v);
    let empty = |k: &str| std::env::var_os(k).is_none_or(|v| v.is_empty());
    if empty("XDG_RUNTIME_DIR") {
        let uid = fs::metadata("/proc/self").map(|m| m.uid()).unwrap_or(1000);
        set("XDG_RUNTIME_DIR", &PathBuf::from(format!("/run/user/{uid}")));
    }
    let run = PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR").unwrap());
    if empty("HYPRLAND_INSTANCE_SIGNATURE") {
        if let Some(p) = newest(&run.join("hypr"), |p| p.join(".socket.sock").exists()) {
            set("HYPRLAND_INSTANCE_SIGNATURE", Path::new(p.file_name().unwrap()));
        }
    }
    if empty("WAYLAND_DISPLAY") && empty("DISPLAY") {
        let socket = |p: &Path| {
            let n = p.file_name().unwrap_or_default().to_string_lossy().to_string();
            n.starts_with("wayland-") && !n.ends_with(".lock") && std::os::unix::net::UnixStream::connect(p).is_ok()
        };
        if let Some(p) = newest(&run, socket) {
            set("WAYLAND_DISPLAY", Path::new(p.file_name().unwrap()));
        } else if let Some(p) = newest(Path::new("/tmp/.X11-unix"), |_| true) {
            std::env::set_var("DISPLAY", p.file_name().unwrap().to_string_lossy().replace('X', ":"));
        }
    }
    if empty("DBUS_SESSION_BUS_ADDRESS") && run.join("bus").exists() {
        std::env::set_var("DBUS_SESSION_BUS_ADDRESS", format!("unix:path={}", run.join("bus").display()));
    }
}

fn switch() -> PathBuf {
    PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR").unwrap_or_else(|| "/tmp".into())).join("claude-mouse.on")
}

/// On for this login only, and only after the user switched it on.
pub fn is_on() -> bool {
    let used = fs::symlink_metadata(switch()).ok().filter(|m| m.is_file()).and_then(|m| m.modified().ok());
    used.is_some_and(|t| t.elapsed().unwrap_or_default() < REST)
}

/// Keeps it on. Never switches it on: the file has to be there already.
pub fn used() {
    if let Ok(f) = fs::OpenOptions::new().write(true).open(switch()) {
        let _ = f.set_modified(SystemTime::now());
    }
}

pub fn turn(on: bool) {
    let _ = fs::remove_file(switch());
    if on {
        if let Err(e) = fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(switch()).and_then(|mut f| f.write_all(b"on")) {
            eprintln!("It could not be switched on: {e}");
            return;
        }
        let key = stop_key();
        say("Claude can use your mouse", &format!("{}It switches off after 30 minutes without use.", if key { format!("Stop: {STOP_KEY}. ") } else { "Stop: run “claude-mouse off”. ".into() }));
    } else {
        say("Claude's mouse is off", "It cannot see or touch your screen now.");
    }
}

pub fn say(title: &str, text: &str) {
    println!("{title}. {text}");
    let _ = Command::new("notify-send").args(["-a", "Claude Mouse", title, text]).stdout(Stdio::null()).stderr(Stdio::null()).status();
}

fn hyprctl(args: &[&str]) -> Option<String> {
    let o = Command::new("hyprctl").args(args).stderr(Stdio::null()).stdin(Stdio::null()).output().ok()?;
    o.status.success().then(|| String::from_utf8_lossy(&o.stdout).trim().to_string())
}

/// Adds the stop key to the running Hyprland. Nothing is written to its settings. Newer versions want Lua.
fn stop_key() -> bool {
    let Ok(me) = std::env::current_exe() else { return false };
    let run = format!("'{}' off", me.display());
    if run.contains(['"', '\\', ',', ';', '\n']) || run.matches('\'').count() != 2 {
        return false;
    }
    hyprctl(&["keyword", "bind", &format!("SUPER SHIFT,Escape,exec,{run}")]).as_deref() == Some("ok")
        || hyprctl(&["eval", &format!("hl.bind(\"SUPER + SHIFT + Escape\", hl.dsp.exec_cmd(\"{run}\"))")]).as_deref() == Some("ok")
}

/// Where the mouse is, when Hyprland can tell.
pub fn cursor() -> Option<(f64, f64)> {
    let t = hyprctl(&["cursorpos"])?;
    let (x, y) = t.split_once(',')?;
    Some((x.trim().parse().ok()?, y.trim().parse().ok()?))
}

/// The kind of the window in front, in small letters.
pub fn front() -> Option<String> {
    hyprctl(&["activewindow"])?.lines().find_map(|l| l.trim().strip_prefix("class: ").map(str::to_lowercase))
}

/// Places where typed text would run commands or open secrets.
pub fn closed(class: &str) -> Option<&'static str> {
    const TERMINALS: [&str; 16] = ["foot", "kitty", "alacritty", "wezterm", "ghostty", "konsole", "terminal", "ptyxis", "xterm", "urxvt", "terminator", "tilix", "yakuake", "guake", "blackbox", "st-256color"];
    const SECRETS: [&str; 7] = ["keepass", "bitwarden", "1password", "polkit", "pinentry", "seahorse", "kwallet"];
    if TERMINALS.iter().any(|t| class.contains(t)) {
        Some("A terminal is in front, and this add-on never types there, because that would run commands. Ask the user to run it, or bring another window to the front.")
    } else if SECRETS.iter().any(|t| class.contains(t)) {
        Some("A window for passwords is in front. Leave it to the user.")
    } else {
        None
    }
}

/// Opens an installed app by the name it has in the menu.
pub fn open_app(name: &str) -> Result<String, String> {
    let want = name.trim().to_lowercase();
    let mut dirs = vec![home().join(".local/share")];
    dirs.extend(std::env::var("XDG_DATA_DIRS").unwrap_or_default().split(':').filter(|d| !d.is_empty()).map(PathBuf::from));
    dirs.extend(["/usr/local/share", "/usr/share", "/var/lib/flatpak/exports/share"].map(PathBuf::from));
    dirs.push(home().join(".local/share/flatpak/exports/share"));
    let (mut best, mut near): (Option<(u8, PathBuf, String)>, Vec<String>) = (None, vec![]);
    for e in dirs.iter().filter_map(|d| fs::read_dir(d.join("applications")).ok()).flatten().flatten() {
        let p = e.path();
        if p.extension().is_none_or(|x| x != "desktop") {
            continue;
        }
        let t = fs::read_to_string(&p).unwrap_or_default();
        let part = t.split("\n[").next().unwrap_or("");
        let get = |k: &str| part.lines().find_map(|l| l.strip_prefix(k)).unwrap_or("").trim().to_string();
        let (title, id) = (get("Name="), p.file_stem().unwrap_or_default().to_string_lossy().to_lowercase());
        if title.is_empty() || get("NoDisplay=") == "true" || get("Hidden=") == "true" || id == "claude-mouse" {
            continue;
        }
        let low = title.to_lowercase();
        let score = if low == want { 3 } else if id == want || low.starts_with(&want) { 2 } else if low.contains(&want) { 1 } else { 0 };
        if score > 0 && !near.contains(&title) {
            near.push(title.clone());
        }
        if score > best.as_ref().map_or(0, |b| b.0) {
            best = Some((score, p, title));
        }
    }
    let Some((_, path, title)) = best.filter(|_| !want.is_empty()) else { return Err(format!("No installed app is called “{name}”.")) };
    let id = path.file_name().unwrap().to_string_lossy().to_string();
    let quiet = |c: &mut Command| c.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).status().is_ok_and(|s| s.success());
    if quiet(Command::new("gio").arg("launch").arg(&path)) || quiet(Command::new("gtk-launch").arg(&id)) {
        near.retain(|n| *n != title);
        return Ok(format!("Opened {title}.{}", if near.is_empty() { String::new() } else { format!(" Similar names: {}.", near.iter().take(6).cloned().collect::<Vec<_>>().join(", ")) }));
    }
    Err(format!("{title} could not be opened from here. Use the menu on the screen."))
}
