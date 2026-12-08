//! Android storage bridge.
//!
//! The Debian guest should be able to see the user's Android files. In
//! rootless mode these are plain PRoot bind mounts (`-b host:guest`); in
//! rooted mode the same pairs are used with real `mount --bind`.
//!
//! Guest mount points live under `/mnt/android/` so they never collide
//! with paths inside the Debian rootfs itself.

/// Standard Android -> Debian bind pairs: `(host path, guest path)`.
///
/// * `/storage/emulated/0` is the primary shared storage (the user's
///   internal "SD card" — photos, downloads, documents). It is bridged to
///   `/mnt/android`, the main entry point inside Debian.
/// * `/sdcard` is Android's long-standing symlink to the same storage;
///   some apps and scripts hard-code it, so it is bridged separately to
///   `/mnt/android/sdcard`.
/// * `/storage` covers secondary / removable storage roots and is
///   bridged to `/mnt/android/storage`.
pub fn android_binds() -> Vec<(String, String)> {
    vec![
        (
            "/storage/emulated/0".to_string(),
            "/mnt/android".to_string(),
        ),
        ("/sdcard".to_string(), "/mnt/android/sdcard".to_string()),
        ("/storage".to_string(), "/mnt/android/storage".to_string()),
    ]
}
