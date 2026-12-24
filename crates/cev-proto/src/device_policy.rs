//! Device-specific remote-desktop authorization policy.
//!
//! Device identifiers are authenticated public-key fingerprints, not names,
//! session IDs, or the legacy shared pre-shared key. This policy is not wired
//! to pairing or the network; integrations must authenticate device identity.

use std::collections::BTreeMap;

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct DeviceId(pub [u8; 32]);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Permissions {
    pub remote_desktop: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AuthorizationError {
    UnknownDevice,
    PermissionDenied,
}

#[derive(Default, Debug)]
pub struct DevicePolicy {
    devices: BTreeMap<DeviceId, Permissions>,
}

impl DevicePolicy {
    pub fn enroll(&mut self, id: DeviceId) -> bool {
        if self.devices.contains_key(&id) {
            return false;
        }
        self.devices.insert(
            id,
            Permissions {
                remote_desktop: true,
            },
        );
        true
    }

    pub fn grant_remote_desktop(&mut self, id: DeviceId) -> Result<(), AuthorizationError> {
        self.devices
            .get_mut(&id)
            .ok_or(AuthorizationError::UnknownDevice)?
            .remote_desktop = true;
        Ok(())
    }

    /// Revoke a grant without enrolling an unknown identity.
    pub fn revoke_remote_desktop(&mut self, id: DeviceId) -> Result<(), AuthorizationError> {
        self.devices
            .get_mut(&id)
            .ok_or(AuthorizationError::UnknownDevice)?
            .remote_desktop = false;
        Ok(())
    }

    pub fn revoke(&mut self, id: DeviceId) -> bool {
        self.devices.remove(&id).is_some()
    }

    pub fn authorize_remote_desktop(&self, id: DeviceId) -> Result<(), AuthorizationError> {
        match self.devices.get(&id) {
            None => Err(AuthorizationError::UnknownDevice),
            Some(permissions) if !permissions.remote_desktop => {
                Err(AuthorizationError::PermissionDenied)
            }
            Some(_) => Ok(()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_keys_have_stable_distinct_domain_separated_identities() {
        let a = crate::crypto::device_key_id(&[1; 32]);
        assert_eq!(a, crate::crypto::device_key_id(&[1; 32]));
        assert_ne!(a, crate::crypto::device_key_id(&[2; 32]));
        assert_ne!(a, [1; 32]);
    }

    #[test]
    fn pairing_includes_desktop_until_explicitly_restricted() {
        let mut p = DevicePolicy::default();
        let a = DeviceId([1; 32]);
        assert_eq!(
            p.authorize_remote_desktop(a),
            Err(AuthorizationError::UnknownDevice)
        );
        assert!(p.enroll(a));
        assert_eq!(p.authorize_remote_desktop(a), Ok(()));
        p.revoke_remote_desktop(a).unwrap();
        assert_eq!(
            p.authorize_remote_desktop(a),
            Err(AuthorizationError::PermissionDenied)
        );
        p.grant_remote_desktop(a).unwrap();
        assert!(!p.enroll(a));
        assert_eq!(p.authorize_remote_desktop(a), Ok(()));
    }

    #[test]
    fn revocation_is_per_device_and_reenrollment_is_new_consent() {
        let mut p = DevicePolicy::default();
        let a = DeviceId([1; 32]);
        let b = DeviceId([2; 32]);
        p.enroll(a);
        p.enroll(b);
        p.grant_remote_desktop(a).unwrap();
        p.grant_remote_desktop(b).unwrap();
        assert!(p.revoke(a));
        assert_eq!(
            p.authorize_remote_desktop(a),
            Err(AuthorizationError::UnknownDevice)
        );
        assert_eq!(p.authorize_remote_desktop(b), Ok(()));
        assert!(p.enroll(a));
        assert_eq!(p.authorize_remote_desktop(a), Ok(()));
        assert_eq!(
            p.grant_remote_desktop(DeviceId([3; 32])),
            Err(AuthorizationError::UnknownDevice)
        );
    }
}
