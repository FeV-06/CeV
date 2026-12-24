//! Bounded continuous JPEG capture for compositors incompatible with wf-recorder.
//! Retains only the latest real frame and stops after a viewer becomes idle.
use std::{
    io::Read,
    process::{Command, Stdio},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread::JoinHandle,
    time::{Duration, Instant},
};
pub struct VideoCapture {
    latest: Arc<Mutex<Option<Vec<u8>>>>,
    running: Arc<AtomicBool>,
    reader: Option<JoinHandle<()>>,
    last_request: Arc<Mutex<Instant>>,
    pub display: String,
}
impl VideoCapture {
    pub fn start(display: &str, runtime: &std::path::Path) -> Result<Self, String> {
        let latest = Arc::new(Mutex::new(None));
        let running = Arc::new(AtomicBool::new(true));
        let frames = latest.clone();
        let alive = running.clone();
        let name = display.to_owned();
        let path = runtime.to_owned();
        let last_request = Arc::new(Mutex::new(Instant::now()));
        let requested = last_request.clone();
        let reader = std::thread::spawn(move || {
            while alive.load(Ordering::Relaxed) {
                if requested
                    .lock()
                    .map(|t| t.elapsed() > Duration::from_secs(5))
                    .unwrap_or(true)
                {
                    break;
                }
                let started = Instant::now();
                let mut command = Command::new("timeout");
                command
                    .args(["3", "grim", "-s", "0.5", "-t", "jpeg", "-q", "75", "-"])
                    .env("WAYLAND_DISPLAY", &name)
                    .env("XDG_RUNTIME_DIR", &path)
                    .stdin(Stdio::null())
                    .stdout(Stdio::piped())
                    .stderr(Stdio::null());
                let result = (|| -> Result<Vec<u8>, String> {
                    let mut child = command.spawn().map_err(|e| e.to_string())?;
                    let mut bytes = Vec::new();
                    let read = child
                        .stdout
                        .take()
                        .ok_or("capture stdout missing")?
                        .take(2_000_001)
                        .read_to_end(&mut bytes);
                    if read.is_err() || bytes.len() > 2_000_000 {
                        let _ = child.kill();
                        let _ = child.wait();
                        return Err("capture exceeds limit".into());
                    }
                    let status = child.wait().map_err(|e| e.to_string())?;
                    if !status.success() || !bytes.starts_with(&[0xff, 0xd8]) {
                        return Err("capture unavailable".into());
                    }
                    Ok(bytes)
                })();
                match result {
                    Ok(frame) => {
                        if let Ok(mut latest) = frames.lock() {
                            *latest = Some(frame);
                        }
                    }
                    Err(_) => break,
                }
                let elapsed = started.elapsed();
                if elapsed < Duration::from_millis(100) {
                    std::thread::sleep(Duration::from_millis(100) - elapsed);
                }
            }
            alive.store(false, Ordering::Relaxed);
        });
        Ok(Self {
            latest,
            running,
            reader: Some(reader),
            last_request,
            display: display.into(),
        })
    }
    pub fn frame(&mut self) -> Result<Vec<u8>, String> {
        if let Ok(mut requested) = self.last_request.lock() {
            *requested = Instant::now();
        }
        let deadline = Instant::now() + Duration::from_secs(4);
        loop {
            if !self.running.load(Ordering::Relaxed) {
                return Err("continuous capture stopped or unsupported".into());
            }
            if let Some(frame) = self
                .latest
                .lock()
                .map_err(|_| "video frame poisoned")?
                .clone()
            {
                return Ok(frame);
            }
            if Instant::now() >= deadline {
                return Err("video capture frame timeout".into());
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}
impl Drop for VideoCapture {
    fn drop(&mut self) {
        self.running.store(false, Ordering::Relaxed);
        if let Some(reader) = self.reader.take() {
            let _ = reader.join();
        }
    }
}
