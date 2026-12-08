//! `anlr` — command line front-end for the Android Native Linux Runtime.
//!
//! Hand-rolled argument parsing, std-only. On Android this binary ships
//! inside the app and is driven by the Kotlin Runtime Manager; on a dev
//! machine it is the fastest way to exercise the runtime end to end.

use std::path::{Path, PathBuf};
use std::process::ExitCode;

use anlr_runtime::network;
use anlr_runtime::proot::ProotPlan;
use anlr_runtime::rooted;
use anlr_runtime::rootfs::{self, Rootfs};
use anlr_runtime::session::{Mode, SessionManager};
use anlr_runtime::storage;
use anlr_runtime::sysinfo;
use anlr_runtime::VERSION;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match run(&args) {
        Ok(()) => ExitCode::SUCCESS,
        Err(msg) => {
            eprintln!("anlr: {}", msg);
            ExitCode::FAILURE
        }
    }
}

fn run(args: &[String]) -> Result<(), String> {
    let (cmd, rest) = match args.split_first() {
        Some((c, r)) => (c.as_str(), r),
        None => {
            print_usage();
            return Ok(());
        }
    };
    match cmd {
        "doctor" => cmd_doctor(),
        "rootfs" => cmd_rootfs(rest),
        "run" => cmd_run(rest),
        "session" => cmd_session(rest),
        "dns" => cmd_dns(rest),
        "version" | "--version" | "-V" => {
            println!("anlr {}", VERSION);
            Ok(())
        }
        "help" | "--help" | "-h" => {
            print_usage();
            Ok(())
        }
        other => Err(format!("unknown command '{}' (try: anlr help)", other)),
    }
}

fn print_usage() {
    println!(
        "anlr {version} — Android Native Linux Runtime\n\
         \n\
         USAGE:\n\
         \x20   anlr doctor\n\
         \x20   anlr rootfs verify <dir>\n\
         \x20   anlr rootfs install <tarball> <dest>\n\
         \x20   anlr rootfs manifest <dir>\n\
         \x20   anlr run --rootfs <dir> [--rooted] [--qemu] -- <cmd...>\n\
         \x20   anlr session start --rootfs <dir> --name <name> [--rooted] [--qemu] -- <cmd...>\n\
         \x20   anlr session list\n\
         \x20   anlr session kill <id>\n\
         \x20   anlr dns --rootfs <dir> [--servers 1.1.1.1,8.8.8.8]\n\
         \x20   anlr version\n\
         \n\
         State directory: $ANLR_HOME or ~/.anlr",
        version = VERSION
    );
}

/// Find `cmd` on PATH; returns its full path when present.
fn which(cmd: &str) -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let candidate = dir.join(cmd);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

fn state_dir() -> PathBuf {
    if let Ok(home) = std::env::var("ANLR_HOME") {
        if !home.is_empty() {
            return PathBuf::from(home);
        }
    }
    let home = std::env::var("HOME").unwrap_or_else(|_| ".".to_string());
    PathBuf::from(home).join(".anlr")
}

fn yes_no(present: bool) -> &'static str {
    if present {
        "found"
    } else {
        "MISSING"
    }
}

fn cmd_doctor() -> Result<(), String> {
    println!("anlr doctor");
    println!("  version : {}", VERSION);
    println!("  arch    : {} (debian)", sysinfo::host_arch());
    println!("  kernel  : {}", sysinfo::kernel_version());
    println!(
        "  proot   : {} ({})",
        yes_no(which("proot").is_some()),
        which("proot")
            .map(|p| p.display().to_string())
            .unwrap_or_else(|| "not on PATH".to_string())
    );
    println!(
        "  qemu    : {} (qemu-aarch64, only needed for arm64 rootfs on non-arm64 hosts)",
        yes_no(which("qemu-aarch64").is_some())
    );
    println!(
        "  root    : {}",
        if rooted::detect_root() {
            "available (su) — rooted mode possible"
        } else {
            "not available — rootless (PRoot) mode"
        }
    );
    println!("  state   : {}", state_dir().display());
    Ok(())
}

fn cmd_rootfs(args: &[String]) -> Result<(), String> {
    let (sub, rest) = match args.split_first() {
        Some((s, r)) => (s.as_str(), r),
        None => return Err("usage: anlr rootfs <verify|install|manifest> ...".to_string()),
    };
    match sub {
        "verify" => {
            let dir = rest.first().ok_or_else(|| "usage: anlr rootfs verify <dir>".to_string())?;
            let pretty = rootfs::verify(Path::new(dir)).map_err(|e| e.to_string())?;
            println!("{}: {}", dir, pretty);
            Ok(())
        }
        "install" => {
            let tarball = rest.first().ok_or_else(|| "usage: anlr rootfs install <tarball> <dest>".to_string())?;
            let dest = rest.get(1).ok_or_else(|| "usage: anlr rootfs install <tarball> <dest>".to_string())?;
            rootfs::install_from_tarball(Path::new(tarball), Path::new(dest))
                .map_err(|e| e.to_string())?;
            let pretty = rootfs::verify(Path::new(dest)).map_err(|e| e.to_string())?;
            let rootfs = Rootfs::new("debian", PathBuf::from(dest), &sysinfo::host_arch(), "");
            // Best effort: record a manifest next to the tree contents.
            let _ = rootfs.write_manifest();
            println!("installed {} -> {} ({})", tarball, dest, pretty);
            Ok(())
        }
        "manifest" => {
            let dir = rest.first().ok_or_else(|| "usage: anlr rootfs manifest <dir>".to_string())?;
            let manifest = Path::new(dir).join("manifest.json");
            let rootfs = rootfs::read_manifest(&manifest).map_err(|e| e.to_string())?;
            println!(
                "name={} arch={} suite={} path={}",
                rootfs.name,
                rootfs.arch,
                rootfs.suite,
                rootfs.path.display()
            );
            Ok(())
        }
        other => Err(format!("unknown rootfs subcommand '{}'", other)),
    }
}

/// Parsed form of the shared `run` / `session start` flags.
struct RunFlags {
    rootfs: PathBuf,
    rooted: bool,
    qemu: bool,
    command: Vec<String>,
}

fn parse_run_flags(args: &[String], allow_name: bool) -> Result<(RunFlags, Option<String>), String> {
    let mut rootfs: Option<PathBuf> = None;
    let mut rooted_flag = false;
    let mut qemu = false;
    let mut name: Option<String> = None;
    let mut command: Vec<String> = Vec::new();
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--rootfs" => {
                i += 1;
                rootfs = Some(PathBuf::from(
                    args.get(i).ok_or_else(|| "--rootfs needs a directory".to_string())?,
                ));
            }
            "--rooted" => rooted_flag = true,
            "--qemu" => qemu = true,
            "--name" if allow_name => {
                i += 1;
                name = Some(args.get(i).ok_or_else(|| "--name needs a value".to_string())?.clone());
            }
            "--" => {
                command = args[i + 1..].to_vec();
                break;
            }
            other if other.starts_with("--") => {
                return Err(format!("unknown flag '{}'", other));
            }
            other => {
                // Bare words before `--` are treated as the command too.
                command.push(other.to_string());
            }
        }
        i += 1;
    }
    let rootfs = rootfs.ok_or_else(|| "--rootfs <dir> is required".to_string())?;
    Ok((
        RunFlags {
            rootfs,
            rooted: rooted_flag,
            qemu,
            command,
        },
        name,
    ))
}

/// Build the host argv for a guest command from parsed flags.
fn build_argv(flags: &RunFlags) -> Vec<String> {
    if flags.rooted {
        rooted::chroot_argv(&flags.rootfs, &flags.command)
    } else {
        let mut plan = ProotPlan::new(flags.rootfs.clone());
        plan.binds = storage::android_binds();
        if flags.qemu {
            plan.qemu = Some("qemu-aarch64".to_string());
        }
        plan.argv(&flags.command)
    }
}

fn cmd_run(args: &[String]) -> Result<(), String> {
    let (flags, _) = parse_run_flags(args, false)?;
    let argv = build_argv(&flags);
    exec_replace(&argv)
}

/// Replace this process with `argv` (unix `exec`), inheriting stdio.
fn exec_replace(argv: &[String]) -> Result<(), String> {
    use std::os::unix::process::CommandExt;
    if argv.is_empty() {
        return Err("empty argv".to_string());
    }
    let err = std::process::Command::new(&argv[0]).args(&argv[1..]).exec();
    Err(format!("failed to exec {}: {}", argv[0], err))
}

fn cmd_session(args: &[String]) -> Result<(), String> {
    let (sub, rest) = match args.split_first() {
        Some((s, r)) => (s.as_str(), r),
        None => return Err("usage: anlr session <start|list|kill> ...".to_string()),
    };
    let manager = SessionManager::new(state_dir());
    match sub {
        "start" => {
            let (flags, name) = parse_run_flags(rest, true)?;
            let argv = build_argv(&flags);
            let mode = if flags.rooted {
                Mode::Rooted
            } else {
                Mode::Rootless
            };
            let session = manager
                .start(name.as_deref().unwrap_or("session"), mode, &argv)
                .map_err(|e| e.to_string())?;
            println!(
                "started {} (pid {}, mode {})",
                session.id,
                session.pid,
                session.mode.as_str()
            );
            Ok(())
        }
        "list" => {
            let sessions = manager.list().map_err(|e| e.to_string())?;
            if sessions.is_empty() {
                println!("no live sessions");
            }
            for s in &sessions {
                println!(
                    "{}  pid={}  mode={}  name={}  cmd={}",
                    s.id,
                    s.pid,
                    s.mode.as_str(),
                    s.name,
                    s.command.join(" ")
                );
            }
            Ok(())
        }
        "kill" => {
            let id = rest.first().ok_or_else(|| "usage: anlr session kill <id>".to_string())?;
            if manager.kill(id).map_err(|e| e.to_string())? {
                println!("killed {}", id);
                Ok(())
            } else {
                Err(format!("no session with id '{}'", id))
            }
        }
        other => Err(format!("unknown session subcommand '{}'", other)),
    }
}

fn cmd_dns(args: &[String]) -> Result<(), String> {
    let mut rootfs: Option<PathBuf> = None;
    let mut servers: Vec<String> = network::default_dns();
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--rootfs" => {
                i += 1;
                rootfs = Some(PathBuf::from(
                    args.get(i).ok_or_else(|| "--rootfs needs a directory".to_string())?,
                ));
            }
            "--servers" => {
                i += 1;
                let raw = args.get(i).ok_or_else(|| "--servers needs a value".to_string())?;
                servers = raw
                    .split(',')
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .collect();
            }
            other => return Err(format!("unknown flag '{}'", other)),
        }
        i += 1;
    }
    let rootfs = rootfs.ok_or_else(|| "--rootfs <dir> is required".to_string())?;
    let written = network::write_resolv_conf_with(&rootfs, &servers).map_err(|e| e.to_string())?;
    println!(
        "wrote {} (nameservers: {})",
        written.display(),
        servers.join(", ")
    );
    Ok(())
}
