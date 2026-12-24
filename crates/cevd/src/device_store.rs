//! Persistent, fail-closed authorization registry. Not a network authentication mechanism.
use cev_proto::crypto::{decode_hex_32, encode_hex};
use serde::{Deserialize, Serialize};
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};

#[derive(Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Registry {
    pub version: u8,
    pub devices: Vec<Device>,
}
#[derive(Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Device {
    pub id: String,
    pub remote_desktop: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub credential: Option<String>,
}
pub struct RegistryLock(std::fs::File);
impl Drop for RegistryLock {
    fn drop(&mut self) {
        use std::os::fd::AsRawFd;
        unsafe {
            libc::flock(self.0.as_raw_fd(), libc::LOCK_UN);
        }
    }
}
pub fn lock(path: &Path) -> Result<RegistryLock, String> {
    use std::os::fd::AsRawFd;
    let parent = path.parent().ok_or("missing registry directory")?;
    fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(parent.join("devices.lock"))
        .map_err(|e| e.to_string())?;
    if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        return Err("device registry busy; retry".into());
    }
    Ok(RegistryLock(file))
}
impl Registry {
    pub fn load(path: &Path) -> Result<Self, String> {
        let metadata = match std::fs::symlink_metadata(path) {
            Ok(m) => Some(m),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
            Err(e) => return Err(format!("device registry metadata: {e}")),
        };
        if let Some(meta) = metadata {
            use std::os::unix::fs::MetadataExt;
            if !meta.file_type().is_file()
                || meta.uid() != unsafe { libc::getuid() }
                || meta.permissions().mode() & 0o077 != 0
            {
                return Err(
                    "device registry must be a private regular file owned by the daemon user"
                        .into(),
                );
            }
        }
        let bytes = match fs::read(path) {
            Ok(b) => b,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                return Ok(Self {
                    version: 2,
                    devices: vec![],
                });
            }
            Err(e) => return Err(format!("read device registry: {e}")),
        };
        if bytes.len() > 1024 * 1024 {
            return Err("device registry exceeds size limit".into());
        }
        let mut reg: Self =
            serde_json::from_slice(&bytes).map_err(|e| format!("invalid device registry: {e}"))?;
        if !matches!(reg.version, 1 | 2) {
            return Err("unsupported device registry version".into());
        }
        // v1 stored the old default (false) even for successfully paired phones.
        // Pairing is now consent. Only credential-backed records migrate; v2 denies persist.
        if reg.version == 1 {
            for d in &mut reg.devices {
                d.remote_desktop = d.credential.is_some();
            }
            reg.version = 2;
        }
        if reg.devices.len() > 128 {
            return Err("device registry full; revoke unused devices".into());
        }
        let mut ids = std::collections::HashSet::new();
        for d in &reg.devices {
            if let Some(value) = &d.credential {
                let credential = decode_hex_32(value).ok_or("invalid device credential")?;
                if encode_hex(&cev_proto::crypto::device_key_id(&credential)) != d.id {
                    return Err("credential does not match device identity".into());
                }
            }
            let key = decode_hex_32(&d.id).ok_or("invalid device ID")?;
            if encode_hex(&key) != d.id || !ids.insert(d.id.clone()) {
                return Err("noncanonical or duplicate device ID".into());
            }
        }
        Ok(reg)
    }
    pub fn authorize(&self, id: &[u8; 32]) -> bool {
        let id = encode_hex(id);
        self.devices
            .iter()
            .any(|d| d.id == id && d.credential.is_some() && d.remote_desktop)
    }
    pub fn set(&mut self, id: [u8; 32], grant: bool) -> Result<(), String> {
        let id = encode_hex(&id);
        if let Some(d) = self
            .devices
            .iter_mut()
            .find(|d| d.id == id && d.credential.is_some())
        {
            d.remote_desktop = grant;
            Ok(())
        } else {
            Err("device is not paired".into())
        }
    }
    pub fn enroll_credential(&mut self, key: [u8; 32]) -> Result<String, String> {
        if self.devices.len() >= 128 {
            return Err("device registry full".into());
        }
        let id = encode_hex(&cev_proto::crypto::device_key_id(&key));
        if self.devices.iter().any(|d| d.id == id) {
            return Err("duplicate device credential".into());
        }
        self.devices.push(Device {
            id: id.clone(),
            remote_desktop: true,
            credential: Some(encode_hex(&key)),
        });
        Ok(id)
    }
    pub fn revoke(&mut self, id: &[u8; 32]) {
        let id = encode_hex(id);
        self.devices.retain(|d| d.id != id);
    }
    pub fn save(&self, path: &Path) -> Result<(), String> {
        let parent = path.parent().ok_or("registry needs parent")?;
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
        let suffix = cev_proto::crypto::random_bytes::<16>().map_err(|e| format!("rng: {e:?}"))?;
        let tmp: PathBuf = parent.join(format!(".cev-devices-{}.tmp", encode_hex(&suffix)));
        let result = (|| {
            let mut f = OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(&tmp)
                .map_err(|e| e.to_string())?;
            f.set_permissions(fs::Permissions::from_mode(0o600))
                .map_err(|e| e.to_string())?;
            let data = serde_json::to_vec(self).map_err(|e| e.to_string())?;
            f.write_all(&data).map_err(|e| e.to_string())?;
            f.sync_all().map_err(|e| e.to_string())?;
            fs::rename(&tmp, path).map_err(|e| e.to_string())?;
            std::fs::File::open(parent)
                .and_then(|f| f.sync_all())
                .map_err(|e| e.to_string())?;
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_file(&tmp);
        }
        result
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn unique_credentials_are_bound_to_ids_and_paired_by_default() {
        let dir = std::env::temp_dir().join(format!(
            "cev-credential-{}",
            encode_hex(&cev_proto::crypto::random_bytes::<16>().unwrap())
        ));
        let path = dir.join("devices.json");
        let mut registry = Registry::load(&path).unwrap();
        let first = registry.enroll_credential([11; 32]).unwrap();
        let second = registry.enroll_credential([12; 32]).unwrap();
        assert_ne!(first, second);
        assert!(registry.enroll_credential([11; 32]).is_err());
        assert!(registry.authorize(&cev_proto::crypto::device_key_id(&[11; 32])));
        registry.save(&path).unwrap();
        assert!(Registry::load(&path).unwrap() == registry);
        registry.devices[0].id = second;
        registry.save(&path).unwrap();
        assert!(Registry::load(&path).is_err());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn persistence_revocation_and_fail_closed() {
        let dir = std::env::temp_dir().join(format!(
            "cev-registry-{}",
            encode_hex(&cev_proto::crypto::random_bytes::<16>().unwrap())
        ));
        let p = dir.join("devices.json");
        let mut r = Registry::load(&p).unwrap();
        assert!(!r.authorize(&[1; 32]));
        assert!(r.set([1; 32], true).is_err());
        let a = cev_proto::crypto::device_key_id(&[1; 32]);
        let b = cev_proto::crypto::device_key_id(&[2; 32]);
        r.enroll_credential([1; 32]).unwrap();
        r.enroll_credential([2; 32]).unwrap();
        r.version = 1;
        r.set(a, false).unwrap();
        r.save(&p).unwrap();
        let mut r = Registry::load(&p).unwrap();
        assert!(r.authorize(&a));
        r.set(a, false).unwrap();
        r.save(&p).unwrap();
        let mut r = Registry::load(&p).unwrap();
        assert!(!r.authorize(&a));
        r.set(a, true).unwrap();
        r.revoke(&a);
        r.save(&p).unwrap();
        let r = Registry::load(&p).unwrap();
        assert!(!r.authorize(&a));
        assert!(r.authorize(&b));
        assert_eq!(
            fs::metadata(&p).unwrap().permissions().mode() & 0o777,
            0o600
        );
        fs::write(&p, b"{\"version\":7,\"devices\":[]}").unwrap();
        assert!(Registry::load(&p).is_err());
        fs::remove_dir_all(dir).unwrap();
    }
}
