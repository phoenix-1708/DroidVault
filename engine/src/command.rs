use std::ffi::OsStr;
use std::io;
use std::path::Path;
use std::process::{Child, Command, Output, Stdio};
use std::sync::Mutex;
use std::sync::atomic::{AtomicU32, Ordering};
use std::time::{Duration, Instant};

pub const ZAPDOS: &str = "/data/adb/DroidVault/zapdos";
pub const TEMP_DIR: &str = "/data/local/tmp/droidvault_apps";
pub const TARGETS: &str = "/data/local/tmp/droidvault_targets.txt";
pub const CANCEL_FLAG: &str = "/data/local/tmp/droidvault_cancel";
pub const BUNDLE_JOURNAL: &str = "/data/adb/DroidVault/bund.pids";
/// In-flight restore placements (see `restore`). One line per app whose data
/// directory this process may have replaced: which tree was moved aside, and
/// which ownership fix is still owed. Cleared by the pass that applies it.
pub const RESTORE_JOURNAL: &str = "/data/adb/DroidVault/restore-journal.txt";

/// Serialises this process's journal updates.
///
/// Two packs running at once would otherwise interleave a `forget_children`
/// read-modify-write with another pipeline's `register_child` append, and the
/// rename that replaces the journal would drop the child that was just
/// registered — leaving `--kill-jobs` unable to reap it after a kill.
static JOURNAL_LOCK: Mutex<()> = Mutex::new(());

pub fn register_child(pid: u32, partial_output: Option<&str>) {
    use std::io::Write;
    let output = partial_output.unwrap_or("");
    let _guard = JOURNAL_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    if let Ok(mut journal) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(BUNDLE_JOURNAL)
    {
        let _ = writeln!(journal, "{pid}|{output}");
    }
}

/// The journal contents without lines whose PID is in `pids`.
///
/// Split out so the keep/drop rule is tested without the device's journal path.
fn retain_child_lines(contents: &str, pids: &[u32]) -> String {
    contents
        .lines()
        .filter(|line| {
            let pid = line.split('|').next().unwrap_or_default();
            !pids.iter().any(|candidate| candidate.to_string() == pid)
        })
        .collect::<Vec<_>>()
        .join("\n")
}

pub fn forget_children(pids: &[u32]) {
    let _guard = JOURNAL_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let Ok(contents) = std::fs::read_to_string(BUNDLE_JOURNAL) else {
        return;
    };
    let retained = retain_child_lines(&contents, pids);
    if retained.is_empty() {
        let _ = std::fs::remove_file(BUNDLE_JOURNAL);
    } else {
        // Rewrite through a temp file + rename. `--kill-jobs` runs as a
        // SEPARATE engine process and reads this journal to find in-flight
        // tar/zapdos PIDs; a plain truncating `fs::write` let it observe the
        // empty truncate window, so the orphan it exists to reap was missed.
        let temp = format!("{BUNDLE_JOURNAL}.new");
        if std::fs::write(&temp, format!("{retained}\n")).is_ok() {
            let _ = std::fs::rename(&temp, BUNDLE_JOURNAL);
        } else {
            let _ = std::fs::remove_file(&temp);
        }
    }
}

pub fn output<I, S>(program: &str, args: I) -> io::Result<Output>
where
    I: IntoIterator<Item = S>,
    S: AsRef<OsStr>,
{
    Command::new(program).args(args).output()
}

pub fn status<I, S>(program: &str, args: I) -> bool
where
    I: IntoIterator<Item = S>,
    S: AsRef<OsStr>,
{
    Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}

pub fn text<I, S>(program: &str, args: I) -> String
where
    I: IntoIterator<Item = S>,
    S: AsRef<OsStr>,
{
    output(program, args)
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default()
}

pub fn child<I, S>(program: &str, args: I) -> io::Result<Child>
where
    I: IntoIterator<Item = S>,
    S: AsRef<OsStr>,
{
    Command::new(program)
        .args(args)
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
}

pub fn shell_quote(value: &str) -> String {
    format!("'{}'", value.replace('\'', "'\\''"))
}

pub fn valid_package(package: &str) -> bool {
    !package.is_empty()
        && !package.starts_with('.')
        && !package.contains("..")
        && package.contains('.')
        && package
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'.')
}

/// The explicit user cancel flag. Cheap enough to check on every poll iteration.
pub fn cancel_requested() -> bool {
    Path::new(CANCEL_FLAG).exists()
}

pub fn cancelled() -> bool {
    cancel_requested() || !status("pidof", ["com.phoenix.droidvault"])
}

/// How often polling loops re-ask whether the owning app is still alive.
///
/// The flag file is still read on every call, so a user cancel is immediate.
/// The process question is the expensive part (a `pidof` fork) and only needs
/// the same one-second resolution it had when loops slept for a second between
/// checks.
const OWNER_CHECK_EVERY: Duration = Duration::from_secs(1);

/// Cancellation watch for a polling loop that wakes often.
///
/// Polling tightly is what makes a finished pipeline seen promptly; spawning
/// `pidof` on every 25 ms wake would spend more CPU checking than working. The
/// first check still asks the process question so a loop that runs once behaves
/// exactly like [`cancelled`].
pub struct CancelWatch {
    last_owner_check: Option<Instant>,
}

/// Whether a caller that last asked the process question at `last` should ask
/// again at `now`. Split out so the cadence is pinned by a test without
/// spawning `pidof`.
fn owner_check_due(last: Option<Instant>, now: Instant) -> bool {
    last.is_none_or(|at| now.duration_since(at) >= OWNER_CHECK_EVERY)
}

impl CancelWatch {
    pub fn new() -> Self {
        Self {
            last_owner_check: None,
        }
    }

    pub fn check(&mut self) -> bool {
        if cancel_requested() {
            return true;
        }
        let now = Instant::now();
        if owner_check_due(self.last_owner_check, now) {
            self.last_owner_check = Some(now);
            return !status("pidof", ["com.phoenix.droidvault"]);
        }
        false
    }
}

impl Default for CancelWatch {
    fn default() -> Self {
        Self::new()
    }
}

/// How many [`checkpoint`] calls may pass before the process question is asked
/// again.
///
/// `cancelled()` spawns `pidof` — measured at ~15 ms on the reference device —
/// so asking it once PER FILE turns a walk over a few hundred entries into a few
/// hundred process spawns. That is what made a "quick" vault check of six files
/// take 120 ms, with over 100 ms of it in `pidof`; a real vault makes it seconds
/// of pure overhead. The flag file is still consulted on every call, so an
/// interactive cancel is immediate; only "the owning app is gone" is sampled.
const CANCEL_EVERY: u32 = 128;

static CHECKPOINTS: AtomicU32 = AtomicU32::new(0);

/// Cancellation check for a tight loop: cheap on every call, thorough
/// occasionally.
///
/// The first call always asks the process question, so a loop that runs a
/// handful of times (the common case for a small vault) behaves exactly like
/// `cancelled()`.
pub fn checkpoint() -> bool {
    if cancel_requested() {
        return true;
    }
    if CHECKPOINTS
        .fetch_add(1, Ordering::Relaxed)
        .is_multiple_of(CANCEL_EVERY)
    {
        return !status("pidof", ["com.phoenix.droidvault"]);
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn owner_check_is_due_immediately_and_then_once_a_second() {
        let now = Instant::now();
        assert!(owner_check_due(None, now));
        assert!(!owner_check_due(
            Some(now),
            now + Duration::from_millis(999)
        ));
        assert!(owner_check_due(Some(now), now + Duration::from_secs(1)));
    }

    #[test]
    fn forget_children_keeps_other_pids_and_their_partial_paths() {
        let journal = "101|/tmp/a.tmp\n202|/tmp/b.tmp\n303|\n";
        assert_eq!(retain_child_lines(journal, &[202]), "101|/tmp/a.tmp\n303|");
    }

    #[test]
    fn forget_children_only_matches_whole_pids() {
        // A substring match would let forgetting PID 10 drop PID 101's line.
        let journal = "10|/tmp/a.tmp\n101|/tmp/b.tmp\n";
        assert_eq!(retain_child_lines(journal, &[10]), "101|/tmp/b.tmp");
    }
}
