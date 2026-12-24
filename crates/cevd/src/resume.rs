//! Detect suspend/resume without changing power state. BOOTTIME includes sleep;
//! MONOTONIC does not. Invalidate old transports once their offset changes.
use std::sync::{
    Arc,
    atomic::{AtomicU64, Ordering},
};
fn milliseconds(clock: libc::clockid_t) -> u64 {
    let mut ts = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    if unsafe { libc::clock_gettime(clock, &mut ts) } != 0 {
        return 0;
    }
    (ts.tv_sec as u64).saturating_mul(1000) + (ts.tv_nsec as u64) / 1_000_000
}
fn offset_changed(previous: u64, current: u64) -> bool {
    current.saturating_sub(previous) > 1500
}
#[cfg(test)]
mod tests {
    #[test]
    fn resume_offset_only_triggers_on_sleep_gap() {
        assert!(!super::offset_changed(100, 110));
        assert!(!super::offset_changed(100, 0));
        assert!(super::offset_changed(100, 2000));
    }
}
pub fn epoch() -> Arc<AtomicU64> {
    static EPOCH: std::sync::OnceLock<Arc<AtomicU64>> = std::sync::OnceLock::new();
    static OFFSET: std::sync::OnceLock<std::sync::Mutex<u64>> = std::sync::OnceLock::new();
    let epoch = EPOCH.get_or_init(|| Arc::new(AtomicU64::new(0))).clone();
    let current =
        milliseconds(libc::CLOCK_BOOTTIME).saturating_sub(milliseconds(libc::CLOCK_MONOTONIC));
    if let Ok(mut previous) = OFFSET.get_or_init(|| std::sync::Mutex::new(current)).lock() {
        if offset_changed(*previous, current) {
            epoch.fetch_add(1, Ordering::SeqCst);
        }
        *previous = current;
    }
    epoch
}
