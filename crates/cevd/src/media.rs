use std::io::{BufRead, BufReader};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use cev_proto::wire::MediaCmd;
use serde::Serialize;

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct MediaSnapshot {
    pub volume_pct: u8,
    pub muted: bool,
    pub mic_muted: bool,
    pub status: String,
    pub title: String,
    pub artist: String,
    pub player: String,
}

impl Default for MediaSnapshot {
    fn default() -> Self {
        Self {
            volume_pct: 100,
            muted: false,
            mic_muted: false,
            status: "Stopped".into(),
            title: String::new(),
            artist: String::new(),
            player: String::new(),
        }
    }
}

#[derive(Debug, Clone, Default)]
struct PlayerMeta {
    player: String,
    status: String,
    title: String,
    artist: String,
}

fn parse_wpctl_volume(raw: &str) -> (u8, bool) {
    let muted = raw.contains("[MUTED]");
    let pct = raw
        .split_whitespace()
        .find_map(|tok| tok.parse::<f32>().ok())
        .map(|v| (v * 100.0).round().clamp(0.0, 150.0) as u8)
        .unwrap_or(100);
    (pct, muted)
}

fn query_audio_state() -> (u8, bool, bool) {
    let mut volume_pct = 100;
    let mut muted = false;
    let mut mic_muted = false;

    if let Ok(out) = Command::new("wpctl")
        .args(["get-volume", "@DEFAULT_AUDIO_SINK@"])
        .output()
    {
        if out.status.success() {
            let s = String::from_utf8_lossy(&out.stdout);
            (volume_pct, muted) = parse_wpctl_volume(&s);
        }
    }

    if let Ok(out) = Command::new("wpctl")
        .args(["get-volume", "@DEFAULT_AUDIO_SOURCE@"])
        .output()
    {
        if out.status.success() {
            let s = String::from_utf8_lossy(&out.stdout);
            mic_muted = s.contains("[MUTED]");
        }
    }

    (volume_pct, muted, mic_muted)
}

fn query_player_once() -> PlayerMeta {
    let mut meta = PlayerMeta {
        status: "Stopped".into(),
        ..Default::default()
    };
    if let Ok(out) = Command::new("playerctl").arg("status").output() {
        if out.status.success() {
            let st = String::from_utf8_lossy(&out.stdout).trim().to_string();
            if !st.is_empty() {
                meta.status = st;
            }
        }
    }
    if let Ok(out) = Command::new("playerctl")
        .args([
            "metadata",
            "--format",
            "{{playerName}}\t{{title}}\t{{artist}}",
        ])
        .output()
    {
        if out.status.success() {
            let line = String::from_utf8_lossy(&out.stdout);
            let mut parts = line.trim_end_matches(['\r', '\n']).splitn(3, '\t');
            meta.player = parts.next().unwrap_or("").trim().to_string();
            meta.title = parts.next().unwrap_or("").trim().to_string();
            meta.artist = parts.next().unwrap_or("").trim().to_string();
        }
    }
    meta
}

pub fn execute_media_control(cmd: MediaCmd, value: u8) {
    match cmd {
        MediaCmd::PlayPause => {
            let _ = Command::new("playerctl").arg("play-pause").status();
        }
        MediaCmd::Next => {
            let _ = Command::new("playerctl").arg("next").status();
        }
        MediaCmd::Prev => {
            let _ = Command::new("playerctl").arg("previous").status();
        }
        MediaCmd::MuteToggle => {
            let _ = Command::new("wpctl")
                .args(["set-mute", "@DEFAULT_AUDIO_SINK@", "toggle"])
                .status();
        }
        MediaCmd::MicMuteToggle => {
            let _ = Command::new("wpctl")
                .args(["set-mute", "@DEFAULT_AUDIO_SOURCE@", "toggle"])
                .status();
        }
        MediaCmd::SetVolume => {
            let pct = format!("{}%", value.min(150));
            let _ = Command::new("wpctl")
                .args(["set-volume", "-l", "1.5", "@DEFAULT_AUDIO_SINK@", &pct])
                .status();
        }
        MediaCmd::VolUp => {
            let _ = Command::new("wpctl")
                .args(["set-volume", "-l", "1.5", "@DEFAULT_AUDIO_SINK@", "5%+"])
                .status();
        }
        MediaCmd::VolDown => {
            let _ = Command::new("wpctl")
                .args(["set-volume", "-l", "1.5", "@DEFAULT_AUDIO_SINK@", "5%-"])
                .status();
        }
    }
}

fn wake_watcher(wake: &(Mutex<bool>, Condvar)) {
    let (lock, cvar) = wake;
    if let Ok(mut g) = lock.lock() {
        *g = true;
        cvar.notify_one();
    }
}

pub fn spawn_media_watcher(
    latest_json: Arc<Mutex<String>>,
    wake: Arc<(Mutex<bool>, Condvar)>,
    has_clients: Arc<AtomicBool>,
    on_update: Arc<dyn Fn(&str) + Send + Sync>,
) {
    let audio_dirty = Arc::new(AtomicBool::new(true));
    let pactl_alive = Arc::new(AtomicBool::new(false));
    let player_meta = Arc::new(Mutex::new(query_player_once()));
    let playerctl_alive = Arc::new(AtomicBool::new(false));

    // Event-driven PipeWire/PulseAudio sink/source watcher via `pactl subscribe`
    {
        let audio_dirty = audio_dirty.clone();
        let pactl_alive = pactl_alive.clone();
        let wake = wake.clone();
        std::thread::Builder::new()
            .name("cev-pactl-sub".into())
            .spawn(move || {
                loop {
                    let child = Command::new("pactl")
                        .arg("subscribe")
                        .stdout(Stdio::piped())
                        .stderr(Stdio::null())
                        .spawn();
                    let Ok(mut child) = child else {
                        pactl_alive.store(false, Ordering::Relaxed);
                        std::thread::sleep(Duration::from_secs(10));
                        continue;
                    };
                    pactl_alive.store(true, Ordering::Relaxed);
                    if let Some(stdout) = child.stdout.take() {
                        let reader = BufReader::new(stdout);
                        for line in reader.lines().map_while(Result::ok) {
                            if line.contains(" on sink ")
                                || line.contains(" on source ")
                                || line.contains(" on server ")
                            {
                                audio_dirty.store(true, Ordering::Relaxed);
                                wake_watcher(&wake);
                            }
                        }
                    }
                    pactl_alive.store(false, Ordering::Relaxed);
                    let _ = child.wait();
                    std::thread::sleep(Duration::from_secs(3));
                }
            })
            .ok();
    }

    // Event-driven MPRIS watcher via `playerctl --follow`
    {
        let player_meta = player_meta.clone();
        let playerctl_alive = playerctl_alive.clone();
        let wake = wake.clone();
        std::thread::Builder::new()
            .name("cev-playerctl-sub".into())
            .spawn(move || {
                loop {
                    let child = Command::new("playerctl")
                        .args([
                            "--follow",
                            "metadata",
                            "--format",
                            "{{playerName}}\t{{status}}\t{{title}}\t{{artist}}",
                        ])
                        .stdout(Stdio::piped())
                        .stderr(Stdio::null())
                        .spawn();
                    let Ok(mut child) = child else {
                        playerctl_alive.store(false, Ordering::Relaxed);
                        std::thread::sleep(Duration::from_secs(10));
                        continue;
                    };
                    playerctl_alive.store(true, Ordering::Relaxed);
                    if let Some(stdout) = child.stdout.take() {
                        let reader = BufReader::new(stdout);
                        for line in reader.lines().map_while(Result::ok) {
                            let mut parts = line.trim_end_matches(['\r', '\n']).splitn(4, '\t');
                            let player = parts.next().unwrap_or("").trim().to_string();
                            let status = parts.next().unwrap_or("Stopped").trim().to_string();
                            let title = parts.next().unwrap_or("").trim().to_string();
                            let artist = parts.next().unwrap_or("").trim().to_string();
                            if let Ok(mut g) = player_meta.lock() {
                                *g = PlayerMeta {
                                    player,
                                    status: if status.is_empty() {
                                        "Stopped".into()
                                    } else {
                                        status
                                    },
                                    title,
                                    artist,
                                };
                            }
                            wake_watcher(&wake);
                        }
                    }
                    playerctl_alive.store(false, Ordering::Relaxed);
                    let _ = child.wait();
                    std::thread::sleep(Duration::from_secs(3));
                }
            })
            .ok();
    }

    std::thread::Builder::new()
        .name("cev-media-watch".into())
        .spawn(move || {
            let mut cached_audio = query_audio_state();
            loop {
                let clients_connected = has_clients.load(Ordering::Relaxed);
                if clients_connected || latest_json.lock().map(|g| g.is_empty()).unwrap_or(true) {
                    if audio_dirty.swap(false, Ordering::Relaxed)
                        || !pactl_alive.load(Ordering::Relaxed)
                    {
                        cached_audio = query_audio_state();
                    }
                    if !playerctl_alive.load(Ordering::Relaxed) {
                        let m = query_player_once();
                        if let Ok(mut g) = player_meta.lock() {
                            *g = m;
                        }
                    }
                    let pm = player_meta.lock().map(|g| g.clone()).unwrap_or_default();
                    let snap = MediaSnapshot {
                        volume_pct: cached_audio.0,
                        muted: cached_audio.1,
                        mic_muted: cached_audio.2,
                        status: pm.status,
                        title: pm.title,
                        artist: pm.artist,
                        player: pm.player,
                    };
                    if let Ok(json) = serde_json::to_string(&snap) {
                        let changed = {
                            let mut g = latest_json.lock().unwrap();
                            if *g != json {
                                *g = json.clone();
                                true
                            } else {
                                false
                            }
                        };
                        if changed && clients_connected {
                            on_update(&json);
                        }
                    }
                }

                let (lock, cvar) = &*wake;
                let mut triggered = lock.lock().unwrap();
                if !*triggered {
                    let timeout = if !has_clients.load(Ordering::Relaxed) {
                        Duration::from_secs(30)
                    } else if pactl_alive.load(Ordering::Relaxed)
                        && playerctl_alive.load(Ordering::Relaxed)
                    {
                        Duration::from_secs(15)
                    } else {
                        Duration::from_secs(2)
                    };
                    let (guard, _) = cvar.wait_timeout(triggered, timeout).unwrap();
                    triggered = guard;
                }
                *triggered = false;
            }
        })
        .expect("spawn media watcher");
}
