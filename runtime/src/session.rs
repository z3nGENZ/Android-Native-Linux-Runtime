//! Terminal session manager.
//!
//! A *session* is a long-running guest process (usually a shell) started
//! by ANLR. Sessions are recorded as JSON Lines in
//! `<state_dir>/sessions.jsonl` so the Android app, the CLI and the
//! native runtime all see the same registry, and so sessions survive an
//! app restart (the guest processes are children of the app/shell that
//! started them, not of the registry).

use std::io;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::rootfs::{json_escape, json_string};

/// How a session's guest process was launched.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    /// PRoot (ptrace compatibility layer, no root needed).
    Rootless,
    /// Direct chroot via `su` (root required).
    Rooted,
}

impl Mode {
    pub fn as_str(&self) -> &'static str {
        match self {
            Mode::Rootless => "rootless",
            Mode::Rooted => "rooted",
        }
    }

    pub fn from_str(s: &str) -> Option<Mode> {
        match s {
            "rootless" => Some(Mode::Rootless),
            "rooted" => Some(Mode::Rooted),
            _ => None,
        }
    }
}

/// One recorded terminal session.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Session {
    /// Unique id, `"<started_unix>-<pid>"`.
    pub id: String,
    /// Human-readable name given by the user / app.
    pub name: String,
    /// Host pid of the guest process (the `proot` or `su` process).
    pub pid: u32,
    /// Execution mode used to start it.
    pub mode: Mode,
    /// The guest command (argv inside the rootfs).
    pub command: Vec<String>,
    /// Unix timestamp (seconds) when the session was started.
    pub started_unix: u64,
}

/// Encode a session as one JSON line (no trailing newline).
pub fn encode_session(s: &Session) -> String {
    let command: Vec<String> = s
        .command
        .iter()
        .map(|c| format!("\"{}\"", json_escape(c)))
        .collect();
    format!(
        "{{\"id\":\"{}\",\"name\":\"{}\",\"pid\":{},\"mode\":\"{}\",\"command\":[{}],\"started_unix\":{}}}",
        json_escape(&s.id),
        json_escape(&s.name),
        s.pid,
        s.mode.as_str(),
        command.join(","),
        s.started_unix
    )
}

/// Decode one JSON line produced by [`encode_session`].
pub fn decode_session(line: &str) -> Option<Session> {
    Some(Session {
        id: json_string(line, "id")?,
        name: json_string(line, "name")?,
        pid: json_u64(line, "pid")? as u32,
        mode: Mode::from_str(&json_string(line, "mode")?)?,
        command: json_string_array(line, "command")?,
        started_unix: json_u64(line, "started_unix")?,
    })
}

/// Extract a `"key": <number>` field from flat JSON text.
fn json_u64(text: &str, key: &str) -> Option<u64> {
    let needle = format!("\"{}\"", key);
    let key_at = text.find(&needle)?;
    let rest = &text[key_at + needle.len()..];
    let colon = rest.find(':')?;
    let rest = rest[colon + 1..].trim_start();
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    if digits.is_empty() {
        None
    } else {
        digits.parse().ok()
    }
}

/// Extract a `"key": ["a", "b"]` string-array field from flat JSON text.
fn json_string_array(text: &str, key: &str) -> Option<Vec<String>> {
    let needle = format!("\"{}\"", key);
    let key_at = text.find(&needle)?;
    let rest = &text[key_at + needle.len()..];
    let open = rest.find('[')?;
    let close = rest.find(']')?;
    if close < open {
        return None;
    }
    let inner = &rest[open + 1..close];
    let mut out = Vec::new();
    let mut current = String::new();
    let mut in_string = false;
    let mut chars = inner.chars();
    while let Some(c) = chars.next() {
        if in_string {
            match c {
                '"' => {
                    out.push(current.clone());
                    current.clear();
                    in_string = false;
                }
                '\\' => match chars.next()? {
                    '"' => current.push('"'),
                    '\\' => current.push('\\'),
                    'n' => current.push('\n'),
                    'r' => current.push('\r'),
                    't' => current.push('\t'),
                    '/' => current.push('/'),
                    _ => return None,
                },
                c => current.push(c),
            }
        } else if c == '"' {
            in_string = true;
        }
    }
    if in_string {
        return None;
    }
    Some(out)
}

fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Registry of sessions persisted under a state directory.
#[derive(Debug, Clone)]
pub struct SessionManager {
    /// Directory holding `sessions.jsonl` (e.g. `~/.anlr`).
    pub state_dir: PathBuf,
}

impl SessionManager {
    pub fn new(state_dir: PathBuf) -> Self {
        SessionManager { state_dir }
    }

    /// Path of the JSONL sessions file.
    pub fn sessions_file(&self) -> PathBuf {
        self.state_dir.join("sessions.jsonl")
    }

    /// Start a new session: spawn `argv` (a fully prepared host argv —
    /// e.g. from [`crate::proot::ProotPlan::argv`] or
    /// [`crate::rooted::chroot_argv`]) detached from our stdio, record
    /// it, and return the recorded session.
    pub fn start(&self, name: &str, mode: Mode, argv: &[String]) -> io::Result<Session> {
        if argv.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "cannot start a session with an empty argv",
            ));
        }
        std::fs::create_dir_all(&self.state_dir)?;
        let child = Command::new(&argv[0])
            .args(&argv[1..])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()?;
        let pid = child.id();
        // The session must outlive this handle: forget the Child so we
        // never wait on or reap it from here. The pid stays reachable
        // through the registry (list/kill).
        std::mem::forget(child);
        let started = now_unix();
        // The guest command recorded is the full host argv: that is what
        // identifies the process on the host (e.g. in /proc scanning).
        let session = Session {
            id: format!("{}-{}", started, pid),
            name: name.to_string(),
            pid,
            mode,
            command: argv.to_vec(),
            started_unix: started,
        };
        self.append(&session)?;
        Ok(session)
    }

    fn append(&self, session: &Session) -> io::Result<()> {
        use std::io::Write;
        let mut file = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(self.sessions_file())?;
        writeln!(file, "{}", encode_session(session))
    }

    /// All sessions ever recorded (alive or not).
    pub fn read_all(&self) -> io::Result<Vec<Session>> {
        let path = self.sessions_file();
        if !path.exists() {
            return Ok(Vec::new());
        }
        let text = std::fs::read_to_string(path)?;
        Ok(text.lines().filter_map(decode_session).collect())
    }

    /// Recorded sessions whose process is still alive.
    pub fn list(&self) -> io::Result<Vec<Session>> {
        Ok(self
            .read_all()?
            .into_iter()
            .filter(|s| pid_alive(s.pid))
            .collect())
    }

    /// Terminate the session with the given id (SIGTERM via the `kill`
    /// command, explicit argv) and drop it from the registry.
    /// Returns `true` if a matching session was found.
    pub fn kill(&self, id: &str) -> io::Result<bool> {
        let sessions = self.read_all()?;
        let target = match sessions.iter().find(|s| s.id == id) {
            Some(s) => s.clone(),
            None => return Ok(false),
        };
        if pid_alive(target.pid) {
            let status = Command::new("kill")
                .arg("-TERM")
                .arg(target.pid.to_string())
                .status()?;
            if !status.success() {
                return Err(io::Error::new(
                    io::ErrorKind::Other,
                    format!("kill -TERM {} failed (status {})", target.pid, status),
                ));
            }
        }
        let remaining: Vec<&Session> = sessions.iter().filter(|s| s.id != id).collect();
        let mut text = String::new();
        for s in remaining {
            text.push_str(&encode_session(s));
            text.push('\n');
        }
        std::fs::write(self.sessions_file(), text)?;
        Ok(true)
    }
}

/// Is `pid` a live process on this host?
pub fn pid_alive(pid: u32) -> bool {
    std::path::Path::new(&format!("/proc/{}", pid)).exists()
}
