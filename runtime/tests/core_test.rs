//! Core tests for anlr-runtime: pure-logic behaviour that must hold on
//! any host (dev machine or phone).

use std::io;
use std::path::PathBuf;

use anlr_runtime::network::{default_dns, render_resolv_conf};
use anlr_runtime::proot::ProotPlan;
use anlr_runtime::rooted::{chroot_argv, detect_root_with};
use anlr_runtime::rootfs::{parse_manifest, verify, Rootfs};
use anlr_runtime::session::{decode_session, encode_session, Mode, Session};
use anlr_runtime::storage::android_binds;
use anlr_runtime::sysinfo::debian_arch;

#[test]
fn proot_argv_with_qemu_binds_and_env() {
    let mut plan = ProotPlan::new(PathBuf::from("/data/anlr/debian"));
    plan.qemu = Some("qemu-aarch64".to_string());
    // Binds with host paths that exist on any machine (argv() skips
    // binds whose host path is missing, e.g. Android paths on a host).
    plan.binds = vec![
        ("/tmp".to_string(), "/mnt/android".to_string()),
        ("/".to_string(), "/mnt/host-root".to_string()),
    ];
    let argv = plan.argv(&["/usr/bin/apt".to_string(), "update".to_string()]);

    assert_eq!(argv[0], "proot");
    // qemu comes right after proot.
    let q = argv.iter().position(|a| a == "-q").expect("missing -q");
    assert_eq!(argv[q + 1], "qemu-aarch64");
    // rootfs via -R.
    let r = argv.iter().position(|a| a == "-R").expect("missing -R");
    assert_eq!(argv[r + 1], "/data/anlr/debian");
    // workdir via -w.
    let w = argv.iter().position(|a| a == "-w").expect("missing -w");
    assert_eq!(argv[w + 1], "/root");
    // binds are present as host:guest pairs.
    assert!(argv.iter().any(|a| a == "/tmp:/mnt/android"));
    assert!(argv.iter().any(|a| a == "/:/mnt/host-root"));
    // env is applied through /usr/bin/env -i, before the command.
    let env_at = argv
        .iter()
        .position(|a| a == "/usr/bin/env")
        .expect("missing env");
    assert_eq!(argv[env_at + 1], "-i");
    assert!(argv.iter().any(|a| a == "HOME=/root"));
    let apt_at = argv
        .iter()
        .position(|a| a == "/usr/bin/apt")
        .expect("missing command");
    assert!(apt_at > env_at);
    assert_eq!(argv[apt_at + 1], "update");
}

#[test]
fn proot_argv_defaults_to_login_shell() {
    let plan = ProotPlan::new(PathBuf::from("/rootfs"));
    let argv = plan.argv(&[]);
    assert_eq!(argv[argv.len() - 2], "/bin/bash");
    assert_eq!(argv[argv.len() - 1], "-l");
    // No qemu on a native host.
    assert!(!argv.iter().any(|a| a == "-q"));
}

#[test]
fn resolv_conf_rendering() {
    let text = render_resolv_conf(&default_dns());
    assert!(text.contains("nameserver 1.1.1.1\n"));
    assert!(text.contains("nameserver 8.8.8.8\n"));
    let custom = render_resolv_conf(&["9.9.9.9".to_string()]);
    assert!(custom.contains("nameserver 9.9.9.9\n"));
    assert!(!custom.contains("1.1.1.1"));
    assert_eq!(default_dns().len(), 2);
}

#[test]
fn manifest_roundtrip() {
    let rootfs = Rootfs::new(
        "debian",
        PathBuf::from("/data/anlr/debian"),
        "arm64",
        "trixie",
    );
    let json = rootfs.to_manifest_json();
    let parsed = parse_manifest(&json).expect("manifest should parse");
    assert_eq!(parsed, rootfs);
}

#[test]
fn manifest_write_and_read_via_disk() {
    let dir = std::env::temp_dir().join(format!("anlr-manifest-test-{}", std::process::id()));
    let rootfs = Rootfs::new("debian", dir.clone(), "arm64", "bookworm");
    let manifest = rootfs.write_manifest().expect("write manifest");
    let read = anlr_runtime::rootfs::read_manifest(&manifest).expect("read manifest");
    assert_eq!(read, rootfs);
    rootfs.remove().expect("remove rootfs");
    assert!(!dir.exists());
}

#[test]
fn verify_reads_pretty_name() {
    let dir = std::env::temp_dir().join(format!("anlr-verify-test-{}", std::process::id()));
    let etc = dir.join("etc");
    std::fs::create_dir_all(&etc).unwrap();
    std::fs::write(
        etc.join("os-release"),
        "PRETTY_NAME=\"Debian GNU/Linux 13 (trixie)\"\nNAME=\"Debian GNU/Linux\"\n",
    )
    .unwrap();
    let pretty = verify(&dir).expect("verify should succeed");
    assert_eq!(pretty, "Debian GNU/Linux 13 (trixie)");
    std::fs::remove_dir_all(&dir).unwrap();
    // A directory without etc/os-release is not a rootfs.
    assert!(verify(&dir).is_err());
}

#[test]
fn session_json_roundtrip() {
    let session = Session {
        id: "1700000000-4242".to_string(),
        name: "main shell".to_string(),
        pid: 4242,
        mode: Mode::Rootless,
        command: vec![
            "proot".to_string(),
            "-R".to_string(),
            "/data/anlr/debian".to_string(),
            "/bin/bash".to_string(),
        ],
        started_unix: 1_700_000_000,
    };
    let line = encode_session(&session);
    assert!(!line.contains('\n'));
    let decoded = decode_session(&line).expect("session should decode");
    assert_eq!(decoded, session);

    let rooted = Session {
        mode: Mode::Rooted,
        ..session.clone()
    };
    let decoded = decode_session(&encode_session(&rooted)).expect("rooted session");
    assert_eq!(decoded.mode, Mode::Rooted);
}

#[test]
fn root_detection_with_fake_runner() {
    let as_root = |_: &[&str]| -> io::Result<String> {
        Ok("uid=0(root) gid=0(root) groups=0(root)".to_string())
    };
    assert!(detect_root_with(&as_root));

    let as_shell = |_: &[&str]| -> io::Result<String> {
        Ok("uid=10234(u0_a234) gid=10234(u0_a234)".to_string())
    };
    assert!(!detect_root_with(&as_shell));

    let failing = |_: &[&str]| -> io::Result<String> {
        Err(io::Error::new(io::ErrorKind::NotFound, "su not found"))
    };
    assert!(!detect_root_with(&failing));
}

#[test]
fn chroot_argv_shape() {
    let argv = chroot_argv(
        &PathBuf::from("/data/anlr/debian"),
        &["/usr/bin/id".to_string()],
    );
    assert_eq!(argv[0], "su");
    assert_eq!(argv[1], "-c");
    assert!(argv[2].contains("chroot /data/anlr/debian"));
    assert!(argv[2].contains("/usr/bin/id"));
    assert!(argv[2].contains("mount -t proc"));
}

#[test]
fn storage_binds_are_absolute_and_nonempty() {
    let binds = android_binds();
    assert!(!binds.is_empty());
    for (host, guest) in &binds {
        assert!(host.starts_with('/'), "host path not absolute: {}", host);
        assert!(guest.starts_with('/'), "guest path not absolute: {}", guest);
        assert!(
            guest.starts_with("/mnt/android"),
            "guest path outside bridge root: {}",
            guest
        );
    }
}

#[test]
fn arch_mapping() {
    assert_eq!(debian_arch("x86_64"), "amd64");
    assert_eq!(debian_arch("aarch64"), "arm64");
    assert_eq!(debian_arch("arm"), "armhf");
    assert_eq!(debian_arch("riscv64"), "riscv64");
    // The host mapping is always one of the values above.
    let host = anlr_runtime::sysinfo::host_arch();
    assert!(!host.is_empty());
}
