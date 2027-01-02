//! Trine desktop shell.
//!
//! Serves the interface to one private window on 127.0.0.1, stores chats on
//! disk, relays requests to AI providers through the system `curl`, and runs
//! the official AI command-line tools the user has signed in to.

#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

use std::collections::{HashMap, VecDeque};
use std::fs;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

mod pc;

const INDEX: &str = include_str!("../../ui/index.html");
const CSS: &str = include_str!("../../ui/app.css");
const CORE: &str = include_str!("../../ui/core.js");
const SKILLS: &str = include_str!("../../ui/skills.js");
const WORKER: &str = include_str!("../../ui/worker.js");
const APP: &str = include_str!("../../ui/app.js");
const SETUP: &str = include_str!("../../ui/setup.sh");
const DEEPSEEK: &str = include_str!("../../ui/deepseek.yml");
const FONT: &[u8] = include_bytes!("../../ui/text.woff");
const ICON: &str = include_str!("../../ui/icon.svg");

const CSP: &str = "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; \
connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";
const MAX_BODY: usize = 256 * 1024 * 1024;
const LINK_PORT: u16 = 47616;
/// Where a phone waits for this computer.
const PHONE_PORT: u16 = 47617;
const LINK_BODY: usize = 24 * 1024 * 1024;
const LINK_WAITING: usize = 16;
const BACK_IDLE: Duration = Duration::from_secs(90);

struct State {
    token: String,
    port: u16,
    dir: PathBuf,
    jobs: Mutex<HashMap<String, Arc<Mutex<Child>>>>,
    /// A started Claude that waits for its question, so that the next step does not wait for the start.
    spare: Mutex<Option<(String, Child, Instant)>>,
    windows: AtomicUsize,
    seen_window: AtomicBool,
    link: Link,
    local: Mutex<Option<Local>>,
    local_starting: Mutex<()>,
    /// A Claude that stays open for a whole task, with its name for the next message.
    talk: Mutex<Option<Talk>>,
    /// The user allows a linked phone to use this computer.
    control: AtomicBool,
    /// A page without a window runs, for the phone.
    back: AtomicBool,
}

/// Mailbox between a linked phone and the app window. Messages are encrypted
/// end to end by the two interfaces; this process never sees the contents.
#[derive(Default)]
struct Link {
    on: AtomicBool,
    listening: AtomicBool,
    count: AtomicUsize,
    inbox: Mutex<VecDeque<(String, Vec<u8>)>>,
    /// Tells the phone which computer this is.
    id: Mutex<String>,
    /// Phones that this computer is connected to right now.
    phones: Mutex<Vec<IpAddr>>,
    arrived: Condvar,
    replies: Mutex<HashMap<String, TcpStream>>,
    /// The phone may still reach this computer when the window is closed.
    stay: AtomicBool,
    used: Mutex<Option<Instant>>,
    /// When a phone last asked for this computer, and where the linked phone was.
    asked: Mutex<Option<Instant>>,
    phone: Mutex<Option<IpAddr>>,
    dial: AtomicUsize,
    dialed: Mutex<Option<Instant>>,
}

fn main() {
    let dir = data_dir();
    if let Err(e) = fs::create_dir_all(dir.join("tmp")) {
        eprintln!("Trine cannot create its data folder {}: {e}", dir.display());
        std::process::exit(1);
    }
    restrict(&dir, 0o700);

    match std::env::args().nth(1).as_deref() {
        Some("--install") => return install(),
        Some("--version") => return println!("Trine {}", env!("CARGO_PKG_VERSION")),
        Some("--help") => {
            return println!(
                "Trine {}\n\n  trine             open the app\n  trine --install   add Trine to the app launcher (Linux)\n  trine --version\n\nSet TRINE_BROWSER to choose the browser engine used for the window.",
                env!("CARGO_PKG_VERSION")
            )
        }
        _ => {}
    }

    // After an update the new version goes on where the old one was, with the same window.
    let resume = std::env::var(RESUME).ok().filter(|t| t.len() >= 32);
    std::env::remove_var(RESUME);
    let _ = PROGRAM.set(std::env::current_exe().unwrap_or_default());

    // Already running? Open another window on the same instance.
    if resume.is_some() {
    } else if let Some((port, token)) = running_instance(&dir) {
        open_app(&format!("http://127.0.0.1:{port}/?k={token}"));
        return;
    }

    let listener = TcpListener::bind(("127.0.0.1", 47615))
        .or_else(|_| TcpListener::bind(("127.0.0.1", 0)))
        .expect("could not open a local port");
    let port = listener.local_addr().expect("local address").port();
    let state = Arc::new(State {
        token: resume.clone().unwrap_or_else(random_token),
        port,
        dir,
        jobs: Mutex::new(HashMap::new()),
        spare: Mutex::new(None),
        talk: Mutex::new(None),
        windows: AtomicUsize::new(0),
        seen_window: AtomicBool::new(resume.is_some()),
        link: Link::default(),
        local: Mutex::new(None),
        local_starting: Mutex::new(()),
        control: AtomicBool::new(false),
        back: AtomicBool::new(false),
    });
    clear_tmp(&state.dir);
    let _ = write_private(&state.dir.join("session"), format!("{port}\n{}", state.token).as_bytes());

    let url = format!("http://127.0.0.1:{port}/?k={}", state.token);
    if resume.is_some() {
        if std::env::var_os("TRINE_NO_WINDOW").is_none() {
            let s = state.clone();
            thread::spawn(move || quit_when_closed(s));
        }
    } else if std::env::var_os("TRINE_NO_WINDOW").is_some() {
        println!("{url}");
        let _ = io::stdout().flush();
    } else {
        open_app(&url);
        let s = state.clone();
        thread::spawn(move || quit_when_closed(s));
    }

    for conn in listener.incoming().flatten() {
        let s = state.clone();
        thread::spawn(move || {
            let _ = handle(conn, &s);
        });
    }
}

/// Exit shortly after the last window closes. For a linked phone this program goes on, without a page and without work.
fn quit_when_closed(s: Arc<State>) {
    let mut empty_since: Option<Instant> = None;
    let (mut resting, mut told) = (false, false);
    loop {
        thread::sleep(Duration::from_secs(1));
        if !s.seen_window.load(Ordering::SeqCst) || s.windows.load(Ordering::SeqCst) > 0 {
            empty_since = None;
            resting = false;
            continue;
        }
        if empty_since.get_or_insert_with(Instant::now).elapsed() > Duration::from_secs(6) {
            let stays = s.link.on.load(Ordering::SeqCst) && s.link.stay.load(Ordering::SeqCst);
            if stays && (resting || app_browser().is_some()) {
                if !resting {
                    for (_, job) in s.jobs.lock().unwrap().drain() {
                        let _ = job.lock().unwrap().kill();
                    }
                    local_stop(&s);
                }
                if !told {
                    tell("Trine still answers your phone", "To change that, open Trine, then Settings, Your phone.");
                }
                (resting, told) = (true, true);
                continue;
            }
            for (_, job) in s.jobs.lock().unwrap().drain() {
                let _ = job.lock().unwrap().kill();
            }
            clear_tmp(&s.dir);
            let _ = fs::remove_file(s.dir.join("session"));
            local_stop(&s);
            std::process::exit(0);
        }
    }
}

// ---------------------------------------------------------------- HTTP

struct Request {
    method: String,
    path: String,
    headers: HashMap<String, String>,
    body: Vec<u8>,
}

impl Request {
    fn header(&self, name: &str) -> &str {
        self.headers.get(name).map(String::as_str).unwrap_or("")
    }
}

fn read_request(stream: &TcpStream, max_body: usize) -> io::Result<Request> {
    let bad = |m: &str| io::Error::new(io::ErrorKind::InvalidData, m.to_string());
    let mut r = BufReader::new(stream);
    let mut line = String::new();
    r.by_ref().take(16 * 1024).read_line(&mut line)?;
    let mut parts = line.split_whitespace();
    let method = parts.next().ok_or_else(|| bad("empty request"))?.to_string();
    let target = parts.next().ok_or_else(|| bad("no path"))?;
    let path = target.split('?').next().unwrap_or("/").to_string();
    let mut headers = HashMap::new();
    loop {
        let mut h = String::new();
        if r.by_ref().take(64 * 1024).read_line(&mut h)? == 0 || h.trim().is_empty() {
            break;
        }
        if headers.len() > 100 {
            return Err(bad("too many headers"));
        }
        if let Some((k, v)) = h.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    let len: usize = headers.get("content-length").and_then(|v| v.parse().ok()).unwrap_or(0);
    if len > max_body {
        return Err(bad("body too large"));
    }
    let mut body = Vec::new();
    r.take(len as u64).read_to_end(&mut body)?;
    if body.len() != len {
        return Err(bad("incomplete body"));
    }
    Ok(Request { method, path, headers, body })
}

fn reply(mut s: &TcpStream, status: &str, kind: &str, body: &[u8]) -> io::Result<()> {
    write!(
        s,
        "HTTP/1.1 {status}\r\nContent-Type: {kind}\r\nContent-Length: {}\r\nCache-Control: no-store\r\n\
Content-Security-Policy: {CSP}\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n",
        body.len()
    )?;
    s.write_all(body)?;
    s.flush()
}

fn answer(s: &TcpStream, r: Result<Vec<u8>, String>) -> io::Result<()> {
    match r {
        Ok(b) => reply(s, "200 OK", "application/octet-stream", &b),
        Err(m) => reply(s, "500 Internal Server Error", "text/plain; charset=utf-8", m.as_bytes()),
    }
}

/// Undoes encodeURIComponent.
fn unescape(t: &str) -> String {
    let (mut out, mut b) = (Vec::new(), t.bytes());
    while let Some(c) = b.next() {
        let pair = if c == b'%' { b.next().zip(b.next()) } else { None };
        match pair.and_then(|(x, y)| u8::from_str_radix(std::str::from_utf8(&[x, y]).ok()?, 16).ok()) {
            Some(v) => out.push(v),
            None => out.push(c),
        }
    }
    String::from_utf8_lossy(&out).into()
}

fn start_stream(mut s: &TcpStream, upstream_status: u16) -> io::Result<()> {
    write!(
        s,
        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nCache-Control: no-store\r\n\
X-Content-Type-Options: nosniff\r\nX-Upstream-Status: {upstream_status}\r\nConnection: close\r\n\r\n"
    )?;
    s.flush()
}

fn handle(stream: TcpStream, s: &Arc<State>) -> io::Result<()> {
    stream.set_nodelay(true)?;
    let req = read_request(&stream, MAX_BODY)?;
    let text = "text/plain; charset=utf-8";

    // Only this machine, by its literal address: blocks DNS-rebinding pages.
    if req.header("host") != format!("127.0.0.1:{}", s.port) {
        return reply(&stream, "403 Forbidden", text, b"wrong host");
    }
    if req.method == "GET" && req.path == "/text.woff" {
        return reply(&stream, "200 OK", "font/woff", FONT);
    }
    if req.method == "GET" {
        let asset = match req.path.as_str() {
            "/" => Some((INDEX, "text/html; charset=utf-8")),
            "/app.css" => Some((CSS, "text/css; charset=utf-8")),
            "/core.js" => Some((CORE, "text/javascript; charset=utf-8")),
            "/skills.js" => Some((SKILLS, "text/javascript; charset=utf-8")),
            "/worker.js" => Some((WORKER, "text/javascript; charset=utf-8")),
            "/app.js" => Some((APP, "text/javascript; charset=utf-8")),
            "/icon.svg" => Some((ICON, "image/svg+xml")),
            _ => None,
        };
        if let Some((body, kind)) = asset {
            return reply(&stream, "200 OK", kind, body.as_bytes());
        }
    }
    // Everything else needs the per-launch secret that only our window has.
    if !same(req.header("x-trine-token"), &s.token) {
        return reply(&stream, "403 Forbidden", text, b"bad token");
    }

    match (req.method.as_str(), req.path.as_str()) {
        ("GET", "/api/skills") => reply(&stream, "200 OK", text, pc::skills(&home()).as_bytes()),
        ("GET", "/api/talks") => reply(&stream, "200 OK", text, format!("{}\n{}", s.dir.join("tmp").join("cli").display(), pc::talks(&home())).as_bytes()),
        ("POST", "/api/talks/read") => answer(&stream, pc::talk(&home(), &String::from_utf8_lossy(&req.body))),
        ("POST", "/api/skills/read") => answer(&stream, pc::skill(&home(), &String::from_utf8_lossy(&req.body))),
        ("POST", "/api/pc/on") => answer(&stream, pc::check().map(|n| {
            s.control.store(true, Ordering::SeqCst);
            n.to_string().into_bytes()
        })),
        ("POST", "/api/pc/off") => {
            s.control.store(false, Ordering::SeqCst);
            reply(&stream, "200 OK", text, b"")
        }
        ("POST", path) if path.starts_with("/api/pc/") => {
            // Opening a program and running a command that the user said yes to need no look at the screen.
            if !s.control.load(Ordering::SeqCst) && !matches!(path, "/api/pc/app" | "/api/pc/run") {
                return reply(&stream, "403 Forbidden", text, b"Control of this computer is off.");
            }
            let body = String::from_utf8_lossy(&req.body);
            let on = |h: &str| !req.header(h).is_empty();
            answer(&stream, match &path["/api/pc/".len()..] {
                "screen" => {
                    let (n, more) = body.split_once(' ').unwrap_or((&body, ""));
                    pc::shot(n.parse().unwrap_or(0), more == "bare").map(pc::Shot::bmp)
                }
                "where" => Ok(pc::active().map_or("-1".into(), |n| n.to_string()).into_bytes()),
                "app" => pc::open_app(&home(), &body).map(String::into_bytes),
                "run" => pc::run(&home(), &s.dir.join("tmp"), &body).map(String::into_bytes),
                "act" => pc::parse(&body).and_then(|(n, a)| pc::act(n, &a)).map(|_| Vec::new()),
                "list" => pc::list(&home(), &body).map(String::into_bytes),
                "size" => pc::size(&home(), &body).map(String::into_bytes),
                "read" => body.split_once('\n').ok_or_else(String::new).and_then(|(n, p)| pc::read(&home(), p, n.parse().unwrap_or(0))),
                "write" => pc::write(&home(), &s.dir.join("tmp"), req.header("x-id"), &unescape(req.header("x-name")), &req.body, on("x-first"), on("x-last")).map(String::into_bytes),
                _ => Err("not found".into()),
            })
        }
        ("GET", "/api/alive") => alive(&stream, s),
        ("GET", "/api/shortcut") => reply(&stream, "200 OK", text, b"no"),
        ("GET", "/api/ping") => reply(&stream, "200 OK", text, b"trine"),
        ("GET", "/api/clis") => {
            let found: Vec<&str> = ["claude", "codex", "agy", "dsh"].into_iter().filter(|n| find_program(n).is_some()).collect();
            reply(&stream, "200 OK", text, found.join("\n").as_bytes())
        }
        ("POST", "/api/http") => relay_http(&stream, s, &req),
        ("POST", "/api/cli") => relay_cli(&stream, s, &req),
        ("POST", "/api/setup") => match open_setup(&s.dir, req.header("x-cli")) {
            Ok(()) => reply(&stream, "200 OK", text, b""),
            Err(m) => reply(&stream, "500 Internal Server Error", text, m.as_bytes()),
        },
        ("POST", "/api/signin") => sign_in(&stream, s, &req),
        ("POST", "/api/link/on") => match link_on(s, &String::from_utf8_lossy(&req.body)) {
            Ok(address) => reply(&stream, "200 OK", text, address.as_bytes()),
            Err(e) => reply(&stream, "500 Internal Server Error", text, e.to_string().as_bytes()),
        },
        ("GET", "/api/link/info") => {
            let ago = |t: &Mutex<Option<Instant>>| t.lock().unwrap().map_or(-1, |t| t.elapsed().as_secs() as i64);
            let ip = s.link.phone.lock().unwrap().map(|p| p.to_string()).unwrap_or_default();
            reply(&stream, "200 OK", text, format!("{} {} {}", ago(&s.link.asked), ago(&s.link.used), ip).as_bytes())
        }
        ("POST", "/api/link/stay") => {
            s.link.stay.store(req.body == b"1", Ordering::SeqCst);
            reply(&stream, "200 OK", text, b"")
        }
        ("POST", "/api/link/off") => {
            s.link.on.store(false, Ordering::SeqCst);
            s.link.replies.lock().unwrap().clear();
            s.link.inbox.lock().unwrap().clear();
            reply(&stream, "200 OK", text, b"")
        }
        ("GET", "/api/update") => reply(&stream, "200 OK", text, if can_update() { b"linux" } else { b"" }),
        ("POST", "/api/update") => update(&stream, s, &req),
        ("POST", "/api/restart") => {
            reply(&stream, "200 OK", text, b"")?;
            restart(s)
        }
        ("POST", "/api/tell") => {
            let body = String::from_utf8_lossy(&req.body).to_string();
            let (title, more) = body.split_once('\n').unwrap_or((&body, ""));
            tell(title, more);
            reply(&stream, "200 OK", text, b"")
        }
        ("GET", "/api/link/next") => link_next(&stream, s),
        ("POST", "/api/link/send") => link_send(&stream, s, &req),
        ("GET", "/api/local") => reply(&stream, "200 OK", "application/json", local_info(s).as_bytes()),
        ("POST", "/api/local/get") => local_get(&stream, s, &req),
        ("POST", "/api/local/start") => {
            let body = String::from_utf8_lossy(&req.body).to_string();
            let (file, context) = body.split_once('\n').unwrap_or((&body, "8192"));
            match local_start(s, file, context.parse().unwrap_or(8192)) {
                Ok(j) => reply(&stream, "200 OK", "application/json", j.as_bytes()),
                Err(m) => reply(&stream, "500 Internal Server Error", text, m.as_bytes()),
            }
        }
        ("POST", "/api/local/stop") => {
            local_stop(s);
            reply(&stream, "200 OK", text, b"")
        }
        ("POST", "/api/local/remove") => {
            let file = String::from_utf8_lossy(&req.body).to_string();
            if model_name(&file) {
                if s.local.lock().unwrap().as_ref().is_some_and(|l| l.file == file) {
                    local_stop(s);
                }
                let _ = fs::remove_file(s.dir.join("models").join(&file));
                let _ = fs::remove_file(s.dir.join("models").join(file + ".part"));
            }
            reply(&stream, "200 OK", text, b"")
        }
        ("POST", "/api/cancel") => {
            let id = String::from_utf8_lossy(&req.body).to_string();
            if let Some(job) = s.jobs.lock().unwrap().remove(&id) {
                let _ = job.lock().unwrap().kill();
            }
            reply(&stream, "200 OK", text, b"")
        }
        ("POST", "/api/open") => {
            let url = String::from_utf8_lossy(&req.body).to_string();
            if !url.starts_with("https://") || url.chars().any(|c| c.is_control() || c.is_whitespace() || c == '"') {
                return reply(&stream, "400 Bad Request", text, b"only https links can be opened");
            }
            open_default(&url);
            reply(&stream, "200 OK", text, b"")
        }
        (method, path) if path.starts_with("/api/data/") => {
            let name = &path["/api/data/".len()..];
            let Some(file) = data_file(&s.dir, name) else {
                return reply(&stream, "400 Bad Request", text, b"bad name");
            };
            match method {
                "GET" => match fs::read(&file) {
                    Ok(b) => reply(&stream, "200 OK", "application/json", &b),
                    Err(_) => reply(&stream, "204 No Content", text, b""),
                },
                "PUT" => match write_private(&file, &req.body) {
                    Ok(()) => reply(&stream, "200 OK", text, b""),
                    Err(e) => reply(&stream, "500 Internal Server Error", text, e.to_string().as_bytes()),
                },
                "DELETE" => {
                    let _ = fs::remove_file(&file);
                    reply(&stream, "200 OK", text, b"")
                }
                _ => reply(&stream, "405 Method Not Allowed", text, b""),
            }
        }
        _ => reply(&stream, "404 Not Found", text, b"not found"),
    }
}

/// Each window holds this open; when it drops, the window is gone.
fn alive(mut stream: &TcpStream, s: &Arc<State>) -> io::Result<()> {
    start_stream(stream, 200)?;
    s.windows.fetch_add(1, Ordering::SeqCst);
    s.seen_window.store(true, Ordering::SeqCst);
    while stream.write_all(b".").and_then(|_| stream.flush()).is_ok() {
        thread::sleep(Duration::from_secs(2));
    }
    s.windows.fetch_sub(1, Ordering::SeqCst);
    Ok(())
}

// ---------------------------------------------------------------- providers

/// Body format: `METHOD URL\n`, then header lines, a blank line, then the payload.
fn relay_http(stream: &TcpStream, s: &Arc<State>, req: &Request) -> io::Result<()> {
    let text = "text/plain; charset=utf-8";
    let Some(split) = req.body.windows(2).position(|w| w == b"\n\n") else {
        return reply(stream, "400 Bad Request", text, b"malformed request");
    };
    let head = String::from_utf8_lossy(&req.body[..split]).to_string();
    let payload = &req.body[split + 2..];
    let mut lines = head.lines();
    let (method, url) = lines.next().unwrap_or("").split_once(' ').unwrap_or(("", ""));
    if !matches!(method, "GET" | "POST") || !url_allowed(url) {
        return reply(stream, "400 Bad Request", text, b"This address is not allowed. Use https, or http on your own machine or network.");
    }

    // Keys travel to curl over stdin, never on the command line.
    let mut config = format!(
        "url = {}\nrequest = {}\nproto = \"=http,https\"\ngloboff\nsilent\nshow-error\nno-buffer\ninclude\nhttp1.1\n\
suppress-connect-headers\nconnect-timeout = 15\nheader = \"Expect:\"\n",
        quote(url), quote(method)
    );
    for h in lines {
        config.push_str(&format!("header = {}\n", quote(h)));
    }
    let id = req.header("x-job").to_string();
    let mut tmp = None;
    if !payload.is_empty() {
        let f = s.dir.join("tmp").join(random_token());
        write_private(&f, payload)?;
        config.push_str(&format!("data-binary = {}\n", quote(&format!("@{}", f.display()))));
        tmp = Some(f);
    }

    let mut cmd = Command::new(find_program("curl").unwrap_or_else(|| "curl".into()));
    cmd.args(["-q", "--config", "-"]);
    let result = run_job(stream, s, &id, cmd, config.as_bytes(), true);
    if let Some(f) = tmp {
        let _ = fs::remove_file(f);
    }
    result
}

/// "fast" is the small model, "swift" the large one with little thinking.
/// A model that the user picked by name.
fn chosen(tier: &str) -> Option<&str> {
    tier.strip_prefix("m:").filter(|m| !m.is_empty() && m.len() < 64 && !m.starts_with('-') && m.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b)))
}

fn dsh_home() -> PathBuf {
    std::env::var_os("DSH_HOME").filter(|h| !h.is_empty()).map_or_else(|| home().join(".dsh"), PathBuf::from)
}

/// How DeepSeek Harness is signed in. Only the names in its file matter here, never the values.
fn deepseek_by() -> Option<&'static str> {
    let saved = fs::read_to_string(dsh_home().join(".credentials.yaml")).unwrap_or_default();
    let has = |name: &str| saved.lines().any(|l| l.trim_start().trim_start_matches(['"', '\'']).starts_with(name));
    if has("deepseek-account-platform/default") {
        Some("deepseek-account")
    } else if has("DEEPSEEK_API_KEY") || std::env::var_os("DEEPSEEK_API_KEY").is_some_and(|k| !k.is_empty()) {
        Some("deepseek-official")
    } else {
        None
    }
}

/// Turns off what a tool reports about itself. Each has its own way.
fn no_reports(cmd: &mut Command, name: &str) {
    match name {
        "claude" => {
            for k in ["DISABLE_TELEMETRY", "DISABLE_ERROR_REPORTING", "DISABLE_FEEDBACK_COMMAND", "CLAUDE_CODE_DISABLE_FEEDBACK_SURVEY", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"] {
                cmd.env(k, "1");
            }
        }
        "codex" => {
            cmd.args(["-c", "analytics.enabled=false"]);
        }
        "dsh" => {
            cmd.env("DSH_TELEMETRY_DISABLED", "1");
        }
        _ => {}
    }
}

fn claude_args(cmd: &mut Command, tier: &str) {
    cmd.args(["-p", "--output-format", "stream-json", "--include-partial-messages", "--verbose", "--no-session-persistence", "--strict-mcp-config", "--tools", "",
        "--thinking-display", "summarized", "--model", chosen(tier).unwrap_or(if tier == "fast" { "haiku" } else { "opus" }), "--effort", if tier == "fast" || tier == "swift" { "low" } else { "medium" },
        "--system-prompt", "You are answering in Trine, a chat app where several AI models share one conversation. Answer directly, in the language of the user, with Markdown where it helps."]);
    // Without this the tool would bill an API key instead of the plan.
    cmd.env_remove("ANTHROPIC_API_KEY");
}

/// Claude's app, open between the steps of a task. Only the first step has to start it and to explain the task.
struct Talk {
    key: String,
    next: String,
    child: Arc<Mutex<Child>>,
    input: ChildStdin,
    out: BufReader<ChildStdout>,
    errors: Arc<Mutex<String>>,
    at: Instant,
}

impl Talk {
    fn new(key: String, mut child: Child) -> Talk {
        let (input, out, mut err) = (child.stdin.take().expect("stdin"), BufReader::new(child.stdout.take().expect("stdout")), child.stderr.take().expect("stderr"));
        let errors = Arc::new(Mutex::new(String::new()));
        let e = errors.clone();
        thread::spawn(move || {
            let mut b = [0u8; 2048];
            while let Ok(n @ 1..) = err.read(&mut b) {
                let mut e = e.lock().unwrap();
                if e.len() < 20_000 {
                    e.push_str(&String::from_utf8_lossy(&b[..n]));
                }
            }
        });
        Talk { key, next: String::new(), child: Arc::new(Mutex::new(child)), input, out, errors, at: Instant::now() }
    }

    fn end(self) {
        let mut c = self.child.lock().unwrap();
        let _ = c.kill();
        let _ = c.wait();
    }
}

/// One step of a task. The body holds two lines: everything, for a Claude that starts now, and only what is new, for the open one.
fn talk_step(mut stream: &TcpStream, s: &Arc<State>, req: &Request, program: &Path, cwd: &Path, tier: &str, track: bool) -> io::Result<()> {
    let text = "text/plain; charset=utf-8";
    let key = format!("{tier}{track}");
    let cut = req.body.iter().position(|b| *b == b'\n').map_or(req.body.len(), |i| i + 1);
    let (all, new) = req.body.split_at(cut);
    let prev = req.header("x-prev");
    let old = s.talk.lock().unwrap().take();
    let mut open = match old {
        Some(t) if t.key == key && !prev.is_empty() && t.next == prev && new.len() > 1 && matches!(t.child.lock().unwrap().try_wait(), Ok(None)) => Some(t),
        Some(t) => {
            t.end();
            None
        }
        None => None,
    };
    loop {
        let known = open.is_some();
        let mut t = match open.take() {
            Some(t) => t,
            None => {
                let ready = s.spare.lock().unwrap().take().and_then(|(k, mut c, _)| {
                    if k == key && matches!(c.try_wait(), Ok(None)) {
                        return Some(c);
                    }
                    let _ = c.kill();
                    let _ = c.wait();
                    None
                });
                let child = match ready.map_or_else(|| start_claude(program, cwd, tier, track), Ok) {
                    Ok(c) => c,
                    Err(e) => return reply(stream, "502 Bad Gateway", text, format!("Could not start the helper program: {e}").as_bytes()),
                };
                Talk::new(key.clone(), child)
            }
        };
        let id = req.header("x-job").to_string();
        if !id.is_empty() {
            s.jobs.lock().unwrap().insert(id.clone(), t.child.clone());
        }
        let sent = t.input.write_all(if known { new } else { all }).and_then(|_| t.input.flush());
        let (mut started, mut done, mut line) = (false, false, Vec::new());
        while sent.is_ok() && !done {
            line.clear();
            if !matches!(t.out.read_until(b'\n', &mut line), Ok(1..)) {
                break;
            }
            if !started {
                started = true;
                start_stream(stream, 200)?;
            }
            if stream.write_all(&line).and_then(|_| stream.flush()).is_err() {
                break;
            }
            done = line.starts_with(b"{\"type\":\"result\"") || line.windows(15).any(|w| w == b"\"type\":\"result\"");
        }
        s.jobs.lock().unwrap().remove(&id);
        if done {
            t.next = req.header("x-live").to_string();
            t.at = Instant::now();
            *s.talk.lock().unwrap() = Some(t);
            rest(s);
            return Ok(());
        }
        let message = t.errors.lock().unwrap().trim().to_string();
        t.end();
        if started {
            return Ok(());
        }
        // It closed while nobody asked anything, so this step begins with a new one.
        if known {
            continue;
        }
        thread::sleep(Duration::from_millis(30));
        return reply(stream, "502 Bad Gateway", text, if message.is_empty() { "No answer was received.".into() } else { tail(&message, 600) }.as_bytes());
    }
}

/// Closes the open one when nothing was asked for two minutes.
fn rest(s: &Arc<State>) {
    let s = s.clone();
    thread::spawn(move || {
        thread::sleep(Duration::from_secs(121));
        let old = s.talk.lock().unwrap().take_if(|t| t.at.elapsed() > Duration::from_secs(120));
        if let Some(t) = old {
            t.end();
        }
    });
}

fn start_claude(program: &Path, cwd: &Path, tier: &str, track: bool) -> io::Result<Child> {
    let mut cmd = Command::new(program);
    cmd.current_dir(cwd);
    if !track {
        no_reports(&mut cmd, "claude");
    }
    claude_args(&mut cmd, tier);
    cmd.args(["--input-format", "stream-json"]);
    hide_console(&mut cmd);
    cmd.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn()
}

/// Pictures for ChatGPT's tool, which wants files. Each is a line like "jpg:base64" before the question.
fn pictures(cwd: &Path, body: &[u8], n: usize) -> io::Result<(Vec<PathBuf>, usize)> {
    let (mut files, mut at) = (Vec::new(), 0);
    for i in 0..n.min(6) {
        let end = at + body[at..].iter().position(|b| *b == b'\n').unwrap_or(0);
        let Some(b) = body[at..end].strip_prefix(b"jpg:").or(body[at..end].strip_prefix(b"png:")) else { break };
        let p = cwd.join(format!("p{}-{i}.{}", std::time::UNIX_EPOCH.elapsed().map_or(0, |d| d.as_nanos()), String::from_utf8_lossy(&body[at..at + 3])));
        write_private(&p, &from64(b))?;
        files.push(p);
        at = end + 1;
    }
    Ok((files, at))
}

fn from64(t: &[u8]) -> Vec<u8> {
    let (mut out, mut hold, mut bits) = (Vec::with_capacity(t.len() * 3 / 4), 0u32, 0);
    for c in t {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            _ => continue,
        };
        hold = hold << 6 | v as u32;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((hold >> bits) as u8);
        }
    }
    out
}

/// Starts a Claude that waits for its question, for up to a minute.
fn keep_spare(s: &Arc<State>, program: &Path, cwd: &Path, tier: &str, track: bool) {
    let key = format!("{tier}{track}");
    let mut spare = s.spare.lock().unwrap();
    if let Some((t, c, at)) = spare.as_mut() {
        if *t == key && matches!(c.try_wait(), Ok(None)) {
            *at = Instant::now();
            return;
        }
        let _ = c.kill();
        let _ = c.wait();
    }
    *spare = start_claude(program, cwd, tier, track).ok().map(|c| (key, c, Instant::now()));
    let s = s.clone();
    thread::spawn(move || loop {
        thread::sleep(Duration::from_secs(20));
        let mut spare = s.spare.lock().unwrap();
        let Some((_, c, at)) = spare.as_mut() else { return };
        if at.elapsed() > Duration::from_secs(60) {
            let _ = c.kill();
            let _ = c.wait();
            *spare = None;
            return;
        }
    });
}

/// Runs an official CLI the user installed and signed in to themselves.
fn relay_cli(stream: &TcpStream, s: &Arc<State>, req: &Request) -> io::Result<()> {
    let text = "text/plain; charset=utf-8";
    let name = req.header("x-cli");
    let Some(program) = (match name {
        "claude" | "codex" | "agy" | "dsh" => find_program(name),
        _ => None,
    }) else {
        return reply(stream, "404 Not Found", text, format!("{name} is not installed").as_bytes());
    };
    // An empty folder, so the tool has none of the user's files around it.
    let cwd = s.dir.join("tmp").join("cli");
    fs::create_dir_all(&cwd)?;
    let tier = req.header("x-tier").to_string();
    // The user can allow the reports of one tool under Privacy.
    let track = !req.header("x-track").is_empty();
    let ready = name == "claude" && req.header("x-input") == "json";
    if ready && !req.header("x-warm").is_empty() {
        keep_spare(s, &program, &cwd, &tier, track);
        return reply(stream, "200 OK", text, b"");
    }
    if ready && !req.header("x-live").is_empty() {
        return talk_step(stream, s, req, &program, &cwd, &tier, track);
    }
    if ready {
        let spare = s.spare.lock().unwrap().take();
        let child = spare.and_then(|(t, mut c, _)| {
            if t == format!("{tier}{track}") && matches!(c.try_wait(), Ok(None)) {
                return Some(c);
            }
            let _ = c.kill();
            let _ = c.wait();
            None
        });
        if !req.header("x-next").is_empty() {
            let (s, program, cwd, tier) = (s.clone(), program.clone(), cwd.clone(), tier.clone());
            thread::spawn(move || {
                // The one that answers now comes first.
                thread::sleep(Duration::from_millis(250));
                keep_spare(&s, &program, &cwd, &tier, track);
            });
        }
        if let Some(child) = child {
            return run_child(stream, s, req.header("x-job"), child, &req.body, false);
        }
    }
    let mut cmd = Command::new(program);
    cmd.current_dir(&cwd);
    if !track {
        no_reports(&mut cmd, name);
    }
    let (pics, from) = pictures(&cwd, &req.body, if name == "codex" { req.header("x-images").parse().unwrap_or(0) } else { 0 })?;
    let prompt = String::from_utf8_lossy(&req.body[from..]).to_string();
    let mut stdin = prompt.as_bytes();
    match name {
        "claude" => {
            claude_args(&mut cmd, &tier);
            if req.header("x-input") == "json" {
                cmd.args(["--input-format", "stream-json"]);
            }
        }
        "codex" => {
            cmd.arg("exec");
            for p in &pics {
                cmd.arg("--image").arg(p);
            }
            cmd.args(["--skip-git-repo-check", "--sandbox", "read-only", "--json", "-c", "model_reasoning_summary=\"auto\"", "-c",
                if tier == "fast" || tier == "swift" { "model_reasoning_effort=\"low\"" } else { "model_reasoning_effort=\"medium\"" }]);
            if let Some(m) = chosen(&tier) {
                cmd.args(["-m", m]);
            }
            cmd.arg("-");
        }
        "dsh" => {
            let Some(by) = deepseek_by() else {
                return reply(stream, "502 Bad Gateway", text, b"DeepSeek is not signed in.");
            };
            let model = if tier == "fast" { "deepseek-flash" } else { "deepseek-v4-pro" };
            let patch = s.dir.join(format!("{model}.yml"));
            write_private(&patch, DEEPSEEK.replace("PROVIDER", by).replace("MODEL", model).as_bytes())?;
            cmd.args(["--profile", "headless", "--patch"]).arg(&patch).args(["--json", "--permission-mode", "read-only", "--approval-policy", "never"]);
        }
        _ => {
            cmd.args(["-p", &prompt, "--output-format", "stream-json"]);
            if let Some(m) = chosen(&tier) {
                cmd.args(["--model", m]);
            }
            stdin = b"";
        }
    }
    let done = run_job(stream, s, req.header("x-job"), cmd, stdin, false);
    for p in pics {
        let _ = fs::remove_file(p);
    }
    done
}

/// Starts the tool's own sign-in, which opens the company's page, and waits
/// for it. With `X-Check`, only reports whether it is signed in.
fn sign_in(stream: &TcpStream, s: &Arc<State>, req: &Request) -> io::Result<()> {
    let text = "text/plain; charset=utf-8";
    let check = !req.header("x-check").is_empty();
    let name = req.header("x-cli");
    if name == "dsh" && check {
        return reply(stream, "200 OK", text, if deepseek_by().is_some() { b"yes" } else { b"no" });
    }
    let args: &[&str] = match (name, check) {
        ("claude", true) => &["auth", "status"],
        ("claude", false) => &["auth", "login"],
        ("codex", true) => &["login", "status"],
        ("codex", false) => &["login"],
        _ => return reply(stream, "400 Bad Request", text, b"unknown"),
    };
    let Some(program) = find_program(name) else {
        return reply(stream, "404 Not Found", text, b"not installed");
    };
    let mut cmd = Command::new(program);
    no_reports(&mut cmd, name);
    cmd.args(args).env_remove("ANTHROPIC_API_KEY").stdin(if check { Stdio::null() } else { Stdio::piped() }).stdout(Stdio::null()).stderr(Stdio::null());
    hide_console(&mut cmd);
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => return reply(stream, "502 Bad Gateway", text, e.to_string().as_bytes()),
    };
    // Keep the input open: some versions treat a closed one as "cancel".
    let _input = child.stdin.take();
    let child = Arc::new(Mutex::new(child));
    let id = req.header("x-job").to_string();
    s.jobs.lock().unwrap().insert(id.clone(), child.clone());
    let deadline = Instant::now() + Duration::from_secs(if check { 20 } else { 600 });
    let ok = loop {
        if let Some(status) = child.lock().unwrap().try_wait()? {
            break status.success();
        }
        if Instant::now() > deadline {
            let _ = child.lock().unwrap().kill();
        }
        thread::sleep(Duration::from_millis(150));
    };
    s.jobs.lock().unwrap().remove(&id);
    reply(stream, "200 OK", text, if ok { b"yes" } else { b"no" })
}

/// Opens a terminal that installs the official helper and signs in, in plain view.
fn open_setup(dir: &Path, name: &str) -> Result<(), String> {
    if !matches!(name, "claude" | "codex" | "agy" | "dsh") {
        return Err("unknown".into());
    }
    let script = dir.join("setup.sh");
    write_private(&script, SETUP.as_bytes()).map_err(|e| e.to_string())?;
    let own = std::env::var("TERMINAL").unwrap_or_default();
    let known: [(&str, &[&str]); 11] = [
        ("kitty", &[]), ("foot", &[]), ("alacritty", &["-e"]), ("ghostty", &["-e"]), ("wezterm", &["start", "--"]), ("konsole", &["-e"]),
        ("ptyxis", &["--"]), ("gnome-terminal", &["--"]), ("xfce4-terminal", &["-x"]), ("terminator", &["-x"]), ("xterm", &["-e"]),
    ];
    let preferred = known.iter().filter(|t| own.ends_with(t.0)).chain(known.iter());
    for (terminal, before) in preferred {
        let Some(program) = find_program(terminal) else { continue };
        let mut c = Command::new(program);
        c.args(*before).arg("bash").arg(&script).arg(name).arg(dir.join(format!("{name}.path")));
        if spawn_detached(c) {
            return Ok(());
        }
    }
    Err(format!("No terminal app was found. Open one and run: bash {} {name} {}", script.display(), dir.join(format!("{name}.path")).display()))
}

// ---------------------------------------------------------------- phone link

fn link_on(s: &Arc<State>, id: &str) -> io::Result<String> {
    if id.len() >= 6 && id.len() <= 40 && id.bytes().all(|b| b.is_ascii_alphanumeric()) {
        *s.link.id.lock().unwrap() = id.into();
    }
    if !s.link.listening.load(Ordering::SeqCst) {
        let listener = TcpListener::bind(("0.0.0.0", LINK_PORT))?;
        s.link.listening.store(true, Ordering::SeqCst);
        link_find(s);
        link_seek(s);
        let s = s.clone();
        thread::spawn(move || {
            for conn in listener.incoming().flatten() {
                if !s.link.on.load(Ordering::SeqCst) || s.link.count.load(Ordering::SeqCst) >= LINK_WAITING {
                    continue; // dropping the connection closes it
                }
                let s = s.clone();
                s.link.count.fetch_add(1, Ordering::SeqCst);
                thread::spawn(move || {
                    let _ = link_receive(conn, &s);
                    s.link.count.fetch_sub(1, Ordering::SeqCst);
                });
            }
        });
    }
    s.link.on.store(true, Ordering::SeqCst);
    Ok(format!("{}:{LINK_PORT}", own_address()))
}

/// Connecting a UDP socket sends nothing; it only picks the outgoing address.
fn own_address() -> Ipv4Addr {
    let a = UdpSocket::bind("0.0.0.0:0").and_then(|u| u.connect("192.0.2.1:9").and_then(|_| u.local_addr()));
    match a.map(|a| a.ip()) {
        Ok(IpAddr::V4(ip)) => ip,
        _ => Ipv4Addr::LOCALHOST,
    }
}

const MDNS: Ipv4Addr = Ipv4Addr::new(224, 0, 0, 251);

/// Listens for phones that ask for Trine, and connects to them. The connection goes out from here,
/// so that a firewall which blocks everything coming in is not in the way.
fn link_find(s: &Arc<State>) {
    // Firewalls usually let questions for names on the local network in. The other port is for networks that drop those.
    for socket in [shared_udp(5353), UdpSocket::bind(("0.0.0.0", LINK_PORT))].into_iter().flatten() {
        let s = s.clone();
        thread::spawn(move || {
            let _ = socket.set_read_timeout(Some(Duration::from_secs(20)));
            let mut b = [0u8; 1500];
            loop {
                // Again and again, because the network can change. A second time does no harm.
                let _ = socket.join_multicast_v4(&MDNS, &own_address());
                let Ok((n, from)) = socket.recv_from(&mut b) else {
                    thread::sleep(Duration::from_millis(200));
                    continue;
                };
                if s.link.on.load(Ordering::SeqCst) && asks_for_trine(&b[..n]) && near(from.ip()) {
                    *s.link.asked.lock().unwrap() = Some(Instant::now());
                    link_call(&s, from.ip(), true);
                }
            }
        });
    }
}

fn asks_for_trine(b: &[u8]) -> bool {
    b.len() > 12 && b[2] & 0x80 == 0 && b[12..].windows(19).any(|w| w.eq_ignore_ascii_case(b"\x06_trine\x04_tcp\x05local\0"))
}

fn near(ip: IpAddr) -> bool {
    matches!(ip, IpAddr::V4(a) if a.is_private() || a.is_link_local() || a.is_loopback())
}

/// Other programs listen on this port too, so it has to be shared.
#[cfg(target_os = "linux")]
fn shared_udp(port: u16) -> io::Result<UdpSocket> {
    use std::os::fd::FromRawFd;
    extern "C" {
        fn socket(domain: i32, kind: i32, protocol: i32) -> i32;
        fn setsockopt(fd: i32, level: i32, name: i32, value: *const i32, len: u32) -> i32;
        fn bind(fd: i32, address: *const u8, len: u32) -> i32;
    }
    // SAFETY: plain calls with valid pointers and their real sizes; the socket belongs to UdpSocket from here on.
    unsafe {
        let fd = socket(2, 2 | 0o2000000, 0);
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let u = UdpSocket::from_raw_fd(fd);
        setsockopt(fd, 1, 2, &1, 4);
        let mut a = [0u8; 16];
        a[..2].copy_from_slice(&2u16.to_ne_bytes());
        a[2..4].copy_from_slice(&port.to_be_bytes());
        if bind(fd, a.as_ptr(), 16) != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(u)
    }
}
#[cfg(not(target_os = "linux"))]
fn shared_udp(_: u16) -> io::Result<UdpSocket> {
    Err(io::Error::from(io::ErrorKind::Unsupported))
}

/// Keeps two connections open to a phone, ready for its next questions, until it hangs up.
/// A phone that asks has no connection left. What this side still holds is then dead, and is replaced.
fn link_call(s: &Arc<State>, ip: IpAddr, asked: bool) {
    let mut phones = s.link.phones.lock().unwrap();
    let mut last = s.link.dialed.lock().unwrap();
    if asked && last.is_none_or(|t| t.elapsed() > Duration::from_millis(1500)) {
        s.link.dial.fetch_add(1, Ordering::SeqCst);
        phones.clear();
    }
    let turn = s.link.dial.load(Ordering::SeqCst);
    let here = phones.iter().filter(|p| **p == ip).count();
    if phones.len() >= 8 {
        return;
    }
    let here = if phones.is_empty() { 0 } else { here };
    if here < 2 {
        *last = Some(Instant::now());
    }
    for _ in here..2 {
        phones.push(ip);
        let s = s.clone();
        thread::spawn(move || {
            // A phone in use can be away for a moment, for example while its Wi-Fi changes.
            let mut missed = 0;
            while s.link.on.load(Ordering::SeqCst) && s.link.dial.load(Ordering::SeqCst) == turn {
                if link_wait(&s, ip, turn) {
                    missed = 0;
                    continue;
                }
                missed += 1;
                if missed > 12 || s.link.used.lock().unwrap().is_none_or(|t| t.elapsed() > Duration::from_secs(40)) {
                    break;
                }
                thread::sleep(Duration::from_millis(400));
            }
            let mut p = s.link.phones.lock().unwrap();
            if s.link.dial.load(Ordering::SeqCst) != turn {
                return;
            }
            if let Some(i) = p.iter().position(|p| *p == ip) {
                p.swap_remove(i);
            }
        });
    }
}

/// One connection. True when it was used, or only grew old.
fn link_wait(s: &Arc<State>, ip: IpAddr, turn: usize) -> bool {
    let Ok(c) = TcpStream::connect_timeout(&SocketAddr::new(ip, PHONE_PORT), Duration::from_secs(2)) else { return false };
    let name: String = fs::read_to_string("/proc/sys/kernel/hostname").unwrap_or_default().trim().chars().filter(|c| c.is_ascii_alphanumeric() || " ._-".contains(*c)).take(40).collect();
    let hello = format!("TRINE 1 {} {}\n", s.link.id.lock().unwrap(), if name.is_empty() { "Computer" } else { &name });
    if c.set_nodelay(true).and_then(|_| c.set_read_timeout(Some(Duration::from_secs(1)))).and_then(|_| (&c).write_all(hello.as_bytes())).is_err() {
        return false;
    }
    for _ in 0..90 {
        match c.peek(&mut [0]) {
            Ok(0) => return false,
            Ok(_) => {
                if s.link.count.load(Ordering::SeqCst) >= LINK_WAITING {
                    return true;
                }
                let s = s.clone();
                s.link.count.fetch_add(1, Ordering::SeqCst);
                thread::spawn(move || {
                    let _ = link_receive(c, &s);
                    s.link.count.fetch_sub(1, Ordering::SeqCst);
                });
                return true;
            }
            Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {
                if !s.link.on.load(Ordering::SeqCst) || s.link.dial.load(Ordering::SeqCst) != turn {
                    return false;
                }
            }
            Err(_) => return false,
        }
    }
    true
}

fn link_receive(stream: TcpStream, s: &Arc<State>) -> io::Result<()> {
    let peer = stream.peer_addr().ok().map(|a| a.ip());
    stream.set_nodelay(true)?;
    stream.set_read_timeout(Some(Duration::from_secs(15)))?;
    stream.set_write_timeout(Some(Duration::from_secs(15)))?;
    let req = read_request(&stream, LINK_BODY)?;
    let mut replies = s.link.replies.lock().unwrap();
    replies.retain(|_, c| !hung_up(c));
    if req.method != "POST" || req.path != "/link" || replies.len() >= LINK_WAITING {
        drop(replies);
        return reply(&stream, "404 Not Found", "text/plain", b"");
    }
    let id = random_token();
    replies.insert(id.clone(), stream);
    drop(replies);
    *s.link.used.lock().unwrap() = Some(Instant::now());
    if let Some(ip) = peer.filter(|ip| near(*ip) && !ip.is_loopback()) {
        let mut p = s.link.phone.lock().unwrap();
        if *p != Some(ip) {
            *p = Some(ip);
            let _ = fs::write(s.dir.join("phone"), ip.to_string());
        }
    }
    s.link.inbox.lock().unwrap().push_back((id.clone(), req.body));
    s.link.arrived.notify_one();
    // A window that was just closed still counts for a moment.
    for _ in 0..20 {
        if s.windows.load(Ordering::SeqCst) == 0 {
            open_back(s);
            break;
        }
        thread::sleep(Duration::from_millis(200));
        if !s.link.inbox.lock().unwrap().iter().any(|m| m.0 == id) {
            break;
        }
    }
    // Nobody read it. The phone then says so, instead of waiting for nothing.
    for _ in 0..35 {
        if !s.link.inbox.lock().unwrap().iter().any(|m| m.0 == id) {
            return Ok(());
        }
        thread::sleep(Duration::from_millis(200));
    }
    s.link.inbox.lock().unwrap().retain(|m| m.0 != id);
    let waiting = s.link.replies.lock().unwrap().remove(&id);
    match waiting {
        Some(c) => reply(&c, "503 Service Unavailable", "text/plain", b""),
        None => Ok(()),
    }
}

/// Not every network carries the question of the phone. This computer therefore also looks where the phone was before.
fn link_seek(s: &Arc<State>) {
    if let Some(ip) = fs::read_to_string(s.dir.join("phone")).ok().and_then(|t| t.trim().parse().ok()).filter(|ip| near(*ip)) {
        *s.link.phone.lock().unwrap() = Some(ip);
    }
    let s = s.clone();
    thread::spawn(move || {
        let mut n = 0u32;
        loop {
            thread::sleep(Duration::from_secs(3));
            n = n.wrapping_add(1);
            let busy = s.windows.load(Ordering::SeqCst) > 0 || s.link.used.lock().unwrap().is_some_and(|t| t.elapsed() < Duration::from_secs(600));
            let ip = *s.link.phone.lock().unwrap();
            if let (true, true, Some(ip)) = (s.link.on.load(Ordering::SeqCst), busy || n % 5 == 0, ip) {
                link_call(&s, ip, false);
            }
        }
    });
}

fn hung_up(c: &TcpStream) -> bool {
    let _ = c.set_nonblocking(true);
    let gone = match c.peek(&mut [0]) {
        Ok(n) => n == 0,
        Err(e) => e.kind() != io::ErrorKind::WouldBlock,
    };
    let _ = c.set_nonblocking(false);
    gone
}

/// The page that answers the phone, without a window. It ends when the phone is done or a real window opens.
fn open_back(s: &Arc<State>) {
    if !s.link.stay.load(Ordering::SeqCst) || s.back.swap(true, Ordering::SeqCst) {
        return;
    }
    let s = s.clone();
    thread::spawn(move || {
        if let Some(b) = app_browser() {
            let mut c = Command::new(b);
            c.arg("--headless=new").arg(format!("--user-data-dir={}", s.dir.join("back").display()));
            c.args(["--no-first-run", "--no-default-browser-check", "--disable-extensions", "--disable-sync", "--disable-background-networking", "--disable-gpu", "--mute-audio"]);
            c.arg(format!("http://127.0.0.1:{}/?k={}&back=1", s.port, s.token));
            hide_console(&mut c);
            if let Ok(mut child) = c.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).spawn() {
                let mut both = 0;
                while matches!(child.try_wait(), Ok(None)) {
                    thread::sleep(Duration::from_secs(1));
                    both = if s.windows.load(Ordering::SeqCst) > 1 { both + 1 } else { 0 };
                    let idle = s.link.used.lock().unwrap().is_none_or(|t| t.elapsed() > BACK_IDLE);
                    let done = idle && s.link.replies.lock().unwrap().values().all(hung_up);
                    if both > 3 || done || !s.link.on.load(Ordering::SeqCst) || !s.link.stay.load(Ordering::SeqCst) {
                        let _ = child.kill();
                        let _ = child.wait();
                        break;
                    }
                }
            }
        }
        // Its last connection is noticed within two seconds.
        thread::sleep(Duration::from_millis(2500));
        s.back.store(false, Ordering::SeqCst);
        if s.windows.load(Ordering::SeqCst) == 0 && !s.link.inbox.lock().unwrap().is_empty() {
            open_back(&s);
        }
    });
}

/// A message from the system.
fn tell(title: &str, more: &str) {
    let mut c = Command::new("notify-send");
    c.args(["-a", "Trine", "-i", "trine", "--", title, more]);
    spawn_detached(c);
}

fn link_next(mut stream: &TcpStream, s: &Arc<State>) -> io::Result<()> {
    let inbox = s.link.inbox.lock().unwrap();
    let (mut inbox, _) = s.link.arrived.wait_timeout_while(inbox, Duration::from_secs(20), |q| q.is_empty()).unwrap();
    // A window that was closed must not take a message with it.
    if hung_up(stream) {
        drop(inbox);
        s.link.arrived.notify_one();
        return Ok(());
    }
    let item = inbox.pop_front();
    drop(inbox);
    let Some((id, body)) = item else {
        return reply(stream, "204 No Content", "text/plain", b"");
    };
    write!(
        stream,
        "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nX-Id: {id}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
        body.len()
    )?;
    stream.write_all(&body)
}

fn link_send(stream: &TcpStream, s: &Arc<State>, req: &Request) -> io::Result<()> {
    let id = req.header("x-id");
    // Taken out while writing, so a slow phone never holds up the others.
    let taken = s.link.replies.lock().unwrap().remove(id);
    let Some(phone) = taken else {
        return reply(stream, "410 Gone", "text/plain", b"");
    };
    let sent = (|| -> io::Result<()> {
        if !req.header("x-first").is_empty() {
            start_stream(&phone, 200)?;
        }
        let mut w = &phone;
        w.write_all(&req.body)?;
        w.flush()
    })();
    if sent.is_err() {
        return reply(stream, "410 Gone", "text/plain", b"");
    }
    if req.header("x-last").is_empty() {
        s.link.replies.lock().unwrap().insert(id.to_string(), phone);
    }
    reply(stream, "200 OK", "text/plain", b"")
}

// ---------------------------------------------------------------- updates

const RESUME: &str = "TRINE_RESUME";
const RELEASES: &str = match option_env!("TRINE_TEST_RELEASES") {
    Some(t) => t,
    None => "https://github.com/phreak-0/trine/releases/download",
};
/// Where this program is. Asked for at the start, because the answer changes once the file is replaced.
static PROGRAM: std::sync::OnceLock<PathBuf> = std::sync::OnceLock::new();

fn can_update() -> bool {
    let Some(me) = PROGRAM.get() else { return false };
    let Some(folder) = me.parent() else { return false };
    let probe = folder.join(format!(".trine-{}", std::process::id()));
    let ok = cfg!(all(target_os = "linux", target_arch = "x86_64")) && fs::write(&probe, b"").is_ok();
    let _ = fs::remove_file(probe);
    ok
}

/// Gets a version from the project's own page, checks it and puts it in the place of this program.
/// The window has already checked the signature of the note that the size and checksum come from.
fn update(mut stream: &TcpStream, s: &Arc<State>, req: &Request) -> io::Result<()> {
    let body = String::from_utf8_lossy(&req.body).to_string();
    let l: Vec<&str> = body.lines().collect();
    let number = |t: &str| !t.is_empty() && t.len() < 20 && t.split('.').all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()));
    if l.len() != 3 || !number(l[0]) || !(1..200_000_000).contains(&l[1].parse::<u64>().unwrap_or(0)) || l[2].len() != 64 || !l[2].bytes().all(|b| b.is_ascii_hexdigit()) {
        return reply(stream, "400 Bad Request", "text/plain; charset=utf-8", b"This update is not valid.");
    }
    start_stream(stream, 200)?;
    let mut say = |what: &str, have: u64, total: u64| -> io::Result<()> {
        stream.write_all(format!("{{\"what\":\"{what}\",\"have\":{have},\"total\":{total}}}\n").as_bytes())?;
        stream.flush()
    };
    let part = s.dir.join(format!("update-{}.part", l[0]));
    let result = (|| -> Result<(), String> {
        for f in fs::read_dir(&s.dir).map_err(|e| e.to_string())?.flatten() {
            if f.file_name().to_string_lossy().starts_with("update-") && f.path() != part {
                let _ = fs::remove_file(f.path());
            }
        }
        fetch(s, req.header("x-job"), &format!("{RELEASES}/v{}/trine-linux.tar.gz", l[0]), &part, "the update", l[1].parse().unwrap(), l[2], &mut say)?;
        let me = PROGRAM.get().ok_or("Trine does not know where it is.")?;
        let new = me.with_file_name(".trine-new");
        let _ = fs::remove_file(&new);
        // Straight into one file, so that nothing in the archive can choose where it goes.
        let out = fs::File::create(&new).map_err(|e| format!("The folder of Trine cannot be written: {e}"))?;
        let ok = Command::new("tar").arg("xzOf").arg(&part).arg("trine").stdin(Stdio::null()).stdout(out).stderr(Stdio::null()).status().is_ok_and(|c| c.success());
        restrict(&new, 0o755);
        let says = Command::new(&new).arg("--version").stdin(Stdio::null()).output().map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string()).unwrap_or_default();
        if !ok || !(says == format!("Trine {}", l[0]) || says == format!("Trine {}.0", l[0])) {
            let _ = fs::remove_file(&new);
            return Err("The new version does not start on this computer, so the old one stays.".into());
        }
        let _ = fs::remove_file(&part);
        fs::rename(&new, me).map_err(|e| e.to_string())
    })();
    if let Err(m) = result {
        let m: String = m.chars().map(|c| if c == '"' || c == '\\' || c.is_control() { ' ' } else { c }).collect();
        stream.write_all(format!("{{\"error\":\"{m}\"}}\n").as_bytes())?;
    }
    Ok(())
}

/// Becomes the new version. The process stays the same, only the program in it changes.
#[cfg(unix)]
fn restart(s: &Arc<State>) -> io::Result<()> {
    use std::os::unix::process::CommandExt;
    let me = PROGRAM.get().cloned().unwrap_or_default();
    for (_, job) in s.jobs.lock().unwrap().drain() {
        let _ = job.lock().unwrap().kill();
    }
    local_stop(s);
    thread::sleep(Duration::from_millis(250));
    Err(Command::new(me).env(RESUME, &s.token).exec())
}
#[cfg(not(unix))]
fn restart(_: &Arc<State>) -> io::Result<()> {
    Ok(())
}

// ---------------------------------------------------------------- local AI

/// An open model running on this computer with the llama.cpp engine.
struct Local {
    child: Child,
    file: String,
    port: u16,
    key: String,
}

const ENGINE: &str = "llama-b13699";
const ENGINE_URL: &str = "https://github.com/ggml-org/llama.cpp/releases/download/b13699/llama-b13699-bin-ubuntu-vulkan-x64.tar.gz";
const ENGINE_SUM: &str = "3dcbb616e87cbca4d4c49e7e5879c3b483b7327d0c5214b9c188491157e81ba8";
const ENGINE_SIZE: u64 = 29_520_719;

fn model_name(n: &str) -> bool {
    n.len() < 128 && n.ends_with(".gguf") && !n.starts_with(['.', '-']) && n.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}

fn model_url(url: &str, file: &str) -> bool {
    let Some(rest) = url.strip_prefix("https://huggingface.co/") else { return false };
    let p: Vec<&str> = rest.split('/').collect();
    let word = |w: &str| !w.is_empty() && !w.starts_with('.') && w.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b));
    p.len() == 5 && word(p[0]) && word(p[1]) && p[2] == "resolve" && p[3] == "main" && p[4] == file
}

fn local_info(s: &State) -> String {
    let ram = fs::read_to_string("/proc/meminfo").ok().and_then(|t| t.split_whitespace().nth(1)?.parse::<u64>().ok()).unwrap_or(0) / 1024;
    let mut files = Vec::new();
    for f in fs::read_dir(s.dir.join("models")).into_iter().flatten().flatten() {
        let n = f.file_name().to_string_lossy().to_string();
        if model_name(&n) {
            files.push(format!("\"{n}\":{}", f.metadata().map(|m| m.len()).unwrap_or(0)));
        }
    }
    let on = s.local.lock().unwrap().as_ref().map(|l| l.file.clone()).unwrap_or_default();
    format!("{{\"ram\":{ram},\"free\":{},\"files\":{{{}}},\"on\":\"{on}\",\"can\":{}}}", free_space(&s.dir), files.join(","), cfg!(all(target_os = "linux", target_arch = "x86_64")))
}

/// Megabytes left where Trine keeps its files.
fn free_space(dir: &Path) -> u64 {
    let out = Command::new("df").args(["-Pk"]).arg(dir).output().map(|o| String::from_utf8_lossy(&o.stdout).to_string()).unwrap_or_default();
    out.lines().nth(1).and_then(|l| l.split_whitespace().nth(3)?.parse::<u64>().ok()).unwrap_or(0) * 1024 / 1_000_000
}

fn local_get(mut stream: &TcpStream, s: &Arc<State>, req: &Request) -> io::Result<()> {
    let body = String::from_utf8_lossy(&req.body).to_string();
    let (file, url) = body.split_once('\n').unwrap_or(("", ""));
    if !model_name(file) || !model_url(url, file) {
        return reply(stream, "400 Bad Request", "text/plain; charset=utf-8", b"This model address is not allowed.");
    }
    start_stream(stream, 200)?;
    let mut say = |what: &str, have: u64, total: u64| -> io::Result<()> {
        stream.write_all(format!("{{\"what\":\"{what}\",\"have\":{have},\"total\":{total}}}\n").as_bytes())?;
        stream.flush()
    };
    let id = req.header("x-job").to_string();
    let result = (|| -> Result<(), String> {
        let models = s.dir.join("models");
        fs::create_dir_all(&models).map_err(|e| e.to_string())?;
        if !s.dir.join(ENGINE).join("llama-server").exists() {
            let part = s.dir.join("engine.part");
            fetch(s, &id, ENGINE_URL, &part, "the engine", ENGINE_SIZE, ENGINE_SUM, &mut say)?;
            let ok = Command::new("tar").arg("xzf").arg(&part).arg("-C").arg(&s.dir).status().is_ok_and(|c| c.success());
            let _ = fs::remove_file(&part);
            if !ok {
                let _ = fs::remove_dir_all(s.dir.join(ENGINE));
                return Err("The engine could not be unpacked. Is the disk full?".into());
            }
        }
        // Hugging Face states the size and checksum before it redirects to the download.
        let head = Command::new("curl").args(["-sSI", "--proto", "=https", "--max-time", "30", "--", url]).output().map_err(|e| e.to_string())?;
        let head = String::from_utf8_lossy(&head.stdout).to_string();
        let field = |k: &str| head.lines().filter_map(|l| l.split_once(':')).find(|(n, _)| n.eq_ignore_ascii_case(k)).map(|(_, v)| v.trim().trim_matches('"').to_string()).unwrap_or_default();
        let (sum, size) = (field("x-linked-etag"), field("x-linked-size").parse::<u64>().unwrap_or(0));
        if sum.len() != 64 || size == 0 {
            return Err("The model page did not answer. Check the internet connection and try again.".into());
        }
        let part = models.join(format!("{file}.part"));
        let have = fs::metadata(&part).map(|m| m.len()).unwrap_or(0);
        if (free_space(&s.dir) + 1) * 1_000_000 < size.saturating_sub(have) + 300_000_000 {
            return Err(format!("Not enough space. This model needs {:.1} GB free.", size as f64 / 1e9));
        }
        fetch(s, &id, url, &part, "the model", size, &sum, &mut say)?;
        fs::rename(&part, models.join(file)).map_err(|e| e.to_string())
    })();
    if let Err(m) = result {
        let m: String = m.chars().map(|c| if c == '"' || c == '\\' || c.is_control() { ' ' } else { c }).collect();
        stream.write_all(format!("{{\"error\":\"{m}\"}}\n").as_bytes())?;
    }
    Ok(())
}

/// Downloads with curl, continuing an earlier part, and checks the result.
#[allow(clippy::too_many_arguments)]
fn fetch(s: &State, id: &str, url: &str, to: &Path, label: &str, size: u64, sum: &str, say: &mut dyn FnMut(&str, u64, u64) -> io::Result<()>) -> Result<(), String> {
    let have = || fs::metadata(to).map(|m| m.len()).unwrap_or(0);
    if have() < size {
        let child = Command::new("curl")
            .args(["-fsSL", "--proto", "=https", "--proto-redir", "=https", "--retry", "5", "--connect-timeout", "20", "-C", "-", "-o"])
            .arg(to).args(["--", url]).stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).spawn().map_err(|e| format!("curl could not start: {e}"))?;
        let child = Arc::new(Mutex::new(child));
        s.jobs.lock().unwrap().insert(id.to_string(), child.clone());
        let code = loop {
            if let Some(c) = child.lock().unwrap().try_wait().map_err(|e| e.to_string())? {
                break c;
            }
            if say(&format!("Downloading {label}"), have(), size).is_err() {
                let _ = child.lock().unwrap().kill();
            }
            thread::sleep(Duration::from_millis(400));
        };
        if s.jobs.lock().unwrap().remove(id).is_none() {
            return Err("Stopped".into());
        }
        if !code.success() {
            return Err(format!("The download of {label} stopped. Try again and it continues from there."));
        }
    }
    let _ = say(&format!("Checking {label}"), 0, 0);
    let out = Command::new("sha256sum").arg(to).output().map_err(|e| e.to_string())?;
    if !String::from_utf8_lossy(&out.stdout).trim_start_matches('\\').starts_with(sum) {
        let _ = fs::remove_file(to);
        return Err(format!("The download of {label} was damaged. Try again."));
    }
    Ok(())
}

fn local_stop(s: &State) {
    if let Some(mut l) = s.local.lock().unwrap().take() {
        let _ = l.child.kill();
        let _ = l.child.wait();
    }
}

fn healthy(port: u16) -> bool {
    let Ok(mut c) = TcpStream::connect(("127.0.0.1", port)) else { return false };
    let _ = c.set_read_timeout(Some(Duration::from_secs(2)));
    let mut b = [0u8; 12];
    c.write_all(b"GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n").is_ok() && c.read_exact(&mut b).is_ok() && &b[9..] == b"200"
}

/// Opens the model if it is not open yet, and returns its address and the key that only Trine knows.
fn local_start(s: &State, file: &str, context: u32) -> Result<String, String> {
    let _one = s.local_starting.lock().unwrap();
    let answer = |port: u16, key: &str| format!("{{\"url\":\"http://127.0.0.1:{port}/v1\",\"key\":\"{key}\"}}");
    if let Some(l) = s.local.lock().unwrap().as_mut() {
        if l.file == file && l.child.try_wait().is_ok_and(|c| c.is_none()) {
            return Ok(answer(l.port, &l.key));
        }
    }
    local_stop(s);
    let (model, engine, log) = (s.dir.join("models").join(file), s.dir.join(ENGINE), s.dir.join("engine-log.txt"));
    if !model_name(file) || !model.is_file() || !engine.join("llama-server").exists() {
        return Err("This model is not on this computer any more. Download it again in Settings, Models.".into());
    }
    // The graphics card first. Without a working one, the processor does it.
    for cpu in [false, true] {
        let port = TcpListener::bind("127.0.0.1:0").and_then(|l| l.local_addr()).map_err(|e| e.to_string())?.port();
        let key = random_token();
        let out = fs::File::create(&log).map_err(|e| e.to_string())?;
        let mut c = Command::new(engine.join("llama-server"));
        c.arg("-m").arg(&model).args(["--host", "127.0.0.1", "--port", &port.to_string(), "-c", &context.to_string()]);
        c.args(["-np", "1", "--poll", "0", "--cache-ram", "0", "--no-ui", "--no-slots", "--offline", "--sleep-idle-seconds", "300"]);
        if cpu {
            c.args(["--device", "none"]);
        }
        let child = c.env("LLAMA_API_KEY", &key).stdin(Stdio::null()).stderr(out.try_clone().map_err(|e| e.to_string())?).stdout(out).spawn().map_err(|e| format!("The engine could not start: {e}"))?;
        *s.local.lock().unwrap() = Some(Local { child, file: file.to_string(), port, key: key.clone() });
        for _ in 0..3000 {
            if healthy(port) {
                return Ok(answer(port, &key));
            }
            match s.local.lock().unwrap().as_mut() {
                None => return Err("Stopped".into()),
                Some(l) => {
                    if l.child.try_wait().is_ok_and(|c| c.is_some()) {
                        break;
                    }
                }
            }
            thread::sleep(Duration::from_millis(100));
        }
        local_stop(s);
    }
    let said = fs::read(&log).map(|b| String::from_utf8_lossy(&b).to_string()).unwrap_or_default();
    let last = said.lines().rev().find(|l| l.contains(" E ") || l.contains("error")).or(said.lines().last()).unwrap_or("It may need more free memory.");
    Err(format!("The model could not be opened. {}", tail(last, 300)))
}

fn run_job(stream: &TcpStream, s: &Arc<State>, id: &str, mut cmd: Command, stdin: &[u8], http: bool) -> io::Result<()> {
    let text = "text/plain; charset=utf-8";
    hide_console(&mut cmd);
    match cmd.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn() {
        Ok(c) => run_child(stream, s, id, c, stdin, http),
        Err(e) => reply(stream, "502 Bad Gateway", text, format!("Could not start the helper program: {e}").as_bytes()),
    }
}

fn run_child(mut stream: &TcpStream, s: &Arc<State>, id: &str, mut child: Child, stdin: &[u8], http: bool) -> io::Result<()> {
    let text = "text/plain; charset=utf-8";
    let mut input = child.stdin.take().expect("stdin");
    let mut out = BufReader::new(child.stdout.take().expect("stdout"));
    let mut err = child.stderr.take().expect("stderr");
    let stdin = stdin.to_vec();
    thread::spawn(move || {
        let _ = input.write_all(&stdin);
    });
    let errors = thread::spawn(move || {
        let mut v = Vec::new();
        let _ = err.read_to_end(&mut v);
        String::from_utf8_lossy(&v).trim().to_string()
    });
    let child = Arc::new(Mutex::new(child));
    if !id.is_empty() {
        s.jobs.lock().unwrap().insert(id.to_string(), child.clone());
    }

    let mut started = false;
    let mut status = 200;
    if http {
        status = read_status(&mut out)?;
    }
    let mut buf = [0u8; 16 * 1024];
    let copied = (|| -> io::Result<()> {
        if status == 0 {
            return Ok(());
        }
        loop {
            let n = out.read(&mut buf)?;
            if n == 0 {
                // An HTTP reply may legitimately have an empty body.
                if http && !started {
                    started = true;
                    start_stream(stream, status)?;
                }
                return Ok(());
            }
            if !started {
                started = true;
                start_stream(stream, status)?;
            }
            stream.write_all(&buf[..n])?;
            stream.flush()?;
        }
    })();
    if copied.is_err() {
        let _ = child.lock().unwrap().kill();
    }
    let _ = child.lock().unwrap().wait();
    s.jobs.lock().unwrap().remove(id);
    let message = errors.join().unwrap_or_default();
    if !started {
        let m = if message.is_empty() { "No answer was received.".to_string() } else { tail(&message, 600) };
        return reply(stream, "502 Bad Gateway", text, m.as_bytes());
    }
    copied
}

/// Reads curl's `include` output up to the final response's blank line.
/// Returns 0 when there was no response at all.
fn read_status(out: &mut impl BufRead) -> io::Result<u16> {
    loop {
        let mut status = 0;
        let mut first = true;
        loop {
            let mut line = Vec::new();
            if out.read_until(b'\n', &mut line)? == 0 {
                return Ok(0);
            }
            let line = String::from_utf8_lossy(&line).trim_end().to_string();
            if first {
                status = line.split_whitespace().nth(1).and_then(|c| c.parse().ok()).unwrap_or(502);
                first = false;
            }
            if line.is_empty() {
                break;
            }
        }
        if status >= 200 {
            return Ok(status);
        }
    }
}

fn quote(v: &str) -> String {
    let clean: String = v.chars().filter(|c| !c.is_control()).collect();
    format!("\"{}\"", clean.replace('\\', "\\\\").replace('"', "\\\""))
}

/// https anywhere; plain http only on this machine or the local network.
fn url_allowed(url: &str) -> bool {
    if url.starts_with("https://") {
        return true;
    }
    let Some(rest) = url.strip_prefix("http://") else { return false };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.contains('@') {
        return false;
    }
    if authority.starts_with("[::1]") {
        return true;
    }
    let host = authority.split(':').next().unwrap_or("");
    if host == "localhost" {
        return true;
    }
    host.parse::<std::net::Ipv4Addr>().map(|ip| ip.is_loopback() || ip.is_private()).unwrap_or(false)
}

// ---------------------------------------------------------------- files

fn data_dir() -> PathBuf {
    if let Some(d) = std::env::var_os("TRINE_DATA") {
        return d.into();
    }
    #[cfg(windows)]
    {
        PathBuf::from(std::env::var_os("APPDATA").unwrap_or_else(|| ".".into())).join("Trine")
    }
    #[cfg(not(windows))]
    {
        std::env::var_os("XDG_DATA_HOME")
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .unwrap_or_else(|| home().join(".local/share"))
            .join("trine")
    }
}

#[cfg(not(windows))]
fn home() -> PathBuf {
    std::env::var_os("HOME").map(PathBuf::from).unwrap_or_else(|| ".".into())
}

fn data_file(dir: &Path, name: &str) -> Option<PathBuf> {
    let ok = !name.is_empty() && name.len() < 80 && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-');
    ok.then(|| dir.join(format!("{name}.json")))
}

/// Atomic write, readable only by the current user.
fn write_private(path: &Path, bytes: &[u8]) -> io::Result<()> {
    static N: AtomicUsize = AtomicUsize::new(0);
    let part = path.with_extension(format!("part{}", N.fetch_add(1, Ordering::Relaxed)));
    let mut options = fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut f = options.open(&part)?;
    f.write_all(bytes)?;
    f.sync_data()?;
    drop(f);
    fs::rename(&part, path)
}

#[allow(unused_variables)]
fn restrict(path: &Path, mode: u32) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(mode));
    }
}

fn clear_tmp(dir: &Path) {
    for e in fs::read_dir(dir.join("tmp")).into_iter().flatten().flatten() {
        if e.path().is_file() {
            let _ = fs::remove_file(e.path());
        }
    }
}

// ---------------------------------------------------------------- system

/// Std's hasher keys are seeded from the operating system's random source.
fn random_token() -> String {
    use std::collections::hash_map::RandomState;
    use std::hash::{BuildHasher, Hasher};
    #[cfg(unix)]
    {
        let mut b = [0u8; 24];
        if fs::File::open("/dev/urandom").and_then(|mut f| f.read_exact(&mut b)).is_ok() {
            return b.iter().map(|x| format!("{x:02x}")).collect();
        }
    }
    (0..4u64)
        .map(|i| {
            // A new thread gets freshly seeded keys instead of incremented ones.
            thread::spawn(move || {
                let mut h = RandomState::new().build_hasher();
                h.write_u64(i);
                format!("{:016x}", h.finish())
            })
            .join()
            .unwrap_or_default()
        })
        .collect()
}

fn same(a: &str, b: &str) -> bool {
    a.len() == b.len() && a.bytes().zip(b.bytes()).fold(0, |d, (x, y)| d | (x ^ y)) == 0
}

fn tail(s: &str, max: usize) -> String {
    let n = s.chars().count();
    s.chars().skip(n.saturating_sub(max)).collect()
}

fn running_instance(dir: &Path) -> Option<(u16, String)> {
    let saved = fs::read_to_string(dir.join("session")).ok()?;
    let (port, token) = saved.split_once('\n')?;
    let port: u16 = port.parse().ok()?;
    let mut c = TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), Duration::from_millis(400)).ok()?;
    c.set_read_timeout(Some(Duration::from_secs(1))).ok()?;
    write!(c, "GET /api/ping HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nX-Trine-Token: {token}\r\n\r\n").ok()?;
    let mut answer = String::new();
    c.read_to_string(&mut answer).ok()?;
    answer.ends_with("trine").then(|| (port, token.to_string()))
}

/// Finds a program on PATH, plus the per-user folders installers use.
fn find_program(name: &str) -> Option<PathBuf> {
    // The setup window writes down where an installer put the helper.
    if matches!(name, "claude" | "codex" | "agy" | "dsh") {
        if let Some(p) = fs::read_to_string(data_dir().join(format!("{name}.path"))).ok().map(PathBuf::from).filter(|p| p.is_absolute() && p.is_file()) {
            return Some(p);
        }
    }
    let mut dirs: Vec<PathBuf> = std::env::var_os("PATH").map(|p| std::env::split_paths(&p).collect()).unwrap_or_default();
    #[cfg(windows)]
    {
        if let Some(h) = std::env::var_os("USERPROFILE") {
            dirs.push(PathBuf::from(h).join(".local").join("bin"));
        }
        if let Some(a) = std::env::var_os("APPDATA") {
            dirs.push(PathBuf::from(a).join("npm"));
        }
    }
    #[cfg(not(windows))]
    for d in [".local/bin", ".npm-global/bin", ".bun/bin", ".cargo/bin"] {
        dirs.push(home().join(d));
    }
    let suffixes: &[&str] = if cfg!(windows) { &[".exe", ".cmd"] } else { &[""] };
    dirs.iter()
        .flat_map(|d| suffixes.iter().map(move |x| d.join(format!("{name}{x}"))))
        .find(|p| p.is_file())
}

/// Chromium-based browsers can show a page as a plain app window.
fn app_browser() -> Option<PathBuf> {
    if let Some(b) = std::env::var_os("TRINE_BROWSER") {
        let p = PathBuf::from(&b);
        return if p.is_file() { Some(p) } else { find_program(&b.to_string_lossy()) };
    }
    #[cfg(windows)]
    {
        for root in ["ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA"] {
            let Some(r) = std::env::var_os(root) else { continue };
            for exe in [
                r"Google\Chrome\Application\chrome.exe",
                r"Microsoft\Edge\Application\msedge.exe",
                r"BraveSoftware\Brave-Browser\Application\brave.exe",
            ] {
                let p = PathBuf::from(&r).join(exe);
                if p.is_file() {
                    return Some(p);
                }
            }
        }
        None
    }
    #[cfg(not(windows))]
    [
        "google-chrome-stable", "google-chrome", "chromium", "chromium-browser", "brave", "brave-browser",
        "microsoft-edge-stable", "microsoft-edge", "vivaldi-stable", "vivaldi", "helium-browser", "thorium-browser",
    ]
    .iter()
    .find_map(|n| find_program(n))
}

fn open_app(url: &str) {
    if let Some(b) = app_browser() {
        let mut c = Command::new(b);
        c.arg(format!("--app={url}")).arg("--window-size=1240,820");
        if spawn_detached(c) {
            return;
        }
    }
    open_default(url);
}

fn open_default(url: &str) {
    #[cfg(windows)]
    let c = {
        let mut c = Command::new("rundll32");
        c.args(["url.dll,FileProtocolHandler", url]);
        c
    };
    #[cfg(not(windows))]
    let c = {
        let mut c = Command::new("xdg-open");
        c.arg(url);
        c
    };
    if !spawn_detached(c) {
        eprintln!("Open this address in your browser: {url}");
    }
}

fn spawn_detached(mut c: Command) -> bool {
    match c.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).spawn() {
        Ok(mut child) => {
            thread::spawn(move || child.wait());
            // Give a second, short-lived instance time to hand the link over.
            thread::sleep(Duration::from_millis(150));
            true
        }
        Err(_) => false,
    }
}

#[allow(unused_variables)]
fn hide_console(cmd: &mut Command) {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
}

#[cfg(windows)]
fn install() {
    println!("On Windows, right-click trine.exe and choose Pin to Start or Pin to taskbar.");
}

#[cfg(not(windows))]
fn install() {
    let run = || -> io::Result<PathBuf> {
        let bin = home().join(".local/bin");
        let apps = home().join(".local/share/applications");
        let icons = home().join(".local/share/icons/hicolor/scalable/apps");
        for d in [&bin, &apps, &icons] {
            fs::create_dir_all(d)?;
        }
        let me = std::env::current_exe()?;
        let target = bin.join("trine");
        if me != target {
            let part = bin.join(".trine-new");
            fs::copy(&me, &part)?;
            restrict(&part, 0o755);
            fs::rename(&part, &target)?;
        }
        fs::write(icons.join("trine.svg"), ICON)?;
        fs::write(
            apps.join("trine.desktop"),
            format!(
                "[Desktop Entry]\nType=Application\nName=Trine\nComment=ChatGPT, Claude, Gemini and local AI in one place\nExec=\"{}\"\nIcon=trine\nCategories=Network;Utility;\nTerminal=false\n",
                target.display()
            ),
        )?;
        Ok(target)
    };
    match run() {
        Ok(p) => println!("Installed to {}. Trine is now in your app launcher.", p.display()),
        Err(e) => {
            eprintln!("Install failed: {e}");
            std::process::exit(1);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn urls() {
        for ok in ["https://api.openai.com/v1", "http://localhost:11434/v1", "http://127.0.0.1:1234", "http://192.168.1.4:11434", "http://[::1]:80/"] {
            assert!(url_allowed(ok), "{ok}");
        }
        for no in ["http://example.com", "file:///etc/passwd", "http://localhost@evil.com/", "http://127.0.0.1.evil.com/", "ftp://127.0.0.1"] {
            assert!(!url_allowed(no), "{no}");
        }
    }

    #[test]
    fn names_cannot_escape() {
        let d = Path::new("/x");
        assert!(data_file(d, "chat-ab12").is_some());
        for bad in ["", "../a", "a/b", "a.b", "a\\b"] {
            assert!(data_file(d, bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn config_quoting() {
        assert_eq!(quote("a\"b\\c\nurl = x"), "\"a\\\"b\\\\curl = x\"");
    }

    #[test]
    fn skips_interim_responses() {
        let mut r = io::Cursor::new(b"HTTP/1.1 103 Early\r\nLink: x\r\n\r\nHTTP/1.1 429 No\r\nA: b\r\n\r\nbody".to_vec());
        assert_eq!(read_status(&mut r).unwrap(), 429);
        let mut rest = String::new();
        r.read_to_string(&mut rest).unwrap();
        assert_eq!(rest, "body");
    }
}
