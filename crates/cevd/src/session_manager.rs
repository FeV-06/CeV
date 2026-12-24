//! Lifecycle primitives for a CeV-owned remote session. Not connected to network requests.
use std::collections::BTreeMap;
use std::process::{Child, Command, Stdio};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionState {
    Starting,
    Running,
    Exited(Option<i32>),
}

pub struct SessionManager {
    sessions: BTreeMap<String, Child>,
}
impl SessionManager {
    pub fn new() -> Self {
        Self {
            sessions: BTreeMap::new(),
        }
    }
    pub fn start(&mut self, id: &str, command: &mut Command) -> Result<(), String> {
        if id.is_empty()
            || id.len() > 64
            || !id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        {
            return Err("invalid session ID".into());
        }
        if let Some(child) = self.sessions.get_mut(id) {
            match child.try_wait().map_err(|e| format!("poll session: {e}"))? {
                Some(_) => {
                    self.sessions.remove(id);
                }
                None => return Err("session ID already exists".into()),
            }
        }
        let child = command
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|e| format!("start session: {e}"))?;
        self.sessions.insert(id.to_owned(), child);
        Ok(())
    }
    pub fn state(&mut self, id: &str) -> Result<SessionState, String> {
        let child = self.sessions.get_mut(id).ok_or("unknown session")?;
        match child.try_wait().map_err(|e| format!("poll session: {e}"))? {
            Some(status) => Ok(SessionState::Exited(status.code())),
            None => Ok(SessionState::Running),
        }
    }
    pub fn end(&mut self, id: &str) -> Result<(), String> {
        let mut child = self.sessions.remove(id).ok_or("unknown session")?;
        if child
            .try_wait()
            .map_err(|e| format!("poll session: {e}"))?
            .is_none()
        {
            child
                .kill()
                .map_err(|e| format!("terminate session: {e}"))?;
        }
        child.wait().map_err(|e| format!("reap session: {e}"))?;
        Ok(())
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn lifecycle_rejects_invalid_and_duplicate_ids_and_reaps() {
        let mut m = SessionManager::new();
        assert!(
            m.start("../bad", &mut Command::new("/usr/bin/sleep"))
                .is_err()
        );
        m.start("test-1", Command::new("/usr/bin/sleep").arg("60"))
            .unwrap();
        assert_eq!(m.state("test-1").unwrap(), SessionState::Running);
        assert!(
            m.start("test-1", Command::new("/usr/bin/sleep").arg("60"))
                .is_err()
        );
        m.end("test-1").unwrap();
        assert!(m.state("test-1").is_err());
    }
}
