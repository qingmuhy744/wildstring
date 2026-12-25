use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};

use uuid::Uuid;
use ws_core::error::{ApiError, ApiResult};

fn secrets_dir(data_dir: &Path) -> PathBuf {
    data_dir.join("agent-secrets")
}

fn is_safe_ref(reference: &str) -> bool {
    !reference.is_empty()
        && !reference.contains('/')
        && !reference.contains('\\')
        && !reference.contains("..")
}

pub fn put_secret(data_dir: &Path, identity: &str, value: &str) -> ApiResult<String> {
    let dir = secrets_dir(data_dir);
    fs::create_dir_all(&dir).map_err(|_| ApiError::internal("agent_secret_unavailable"))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&dir, fs::Permissions::from_mode(0o700));
    }

    let safe_id: String = identity
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .collect();
    let reference = format!("{safe_id}-{}", Uuid::new_v4().simple());
    let tmp_path = dir.join(format!(".secret-{}", Uuid::new_v4().simple()));
    let final_path = dir.join(&reference);

    let write_res = (|| -> std::io::Result<()> {
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp_path)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = file.set_permissions(fs::Permissions::from_mode(0o600));
        }
        file.write_all(value.as_bytes())?;
        file.flush()?;
        file.sync_all()?;
        drop(file);
        fs::rename(&tmp_path, &final_path)?;
        Ok(())
    })();

    if write_res.is_err() {
        let _ = fs::remove_file(&tmp_path);
        return Err(ApiError::internal("agent_secret_unavailable"));
    }
    Ok(reference)
}

pub fn read_secret(data_dir: &Path, reference: Option<&str>) -> ApiResult<String> {
    let Some(reference) = reference else {
        return Ok(String::new());
    };
    if !is_safe_ref(reference) {
        return Ok(String::new());
    }
    let path = secrets_dir(data_dir).join(reference);
    fs::read_to_string(path).map_err(|_| ApiError::service_unavailable("agent_secret_unavailable"))
}

pub fn delete_secret(data_dir: &Path, reference: Option<&str>) {
    let Some(reference) = reference else {
        return;
    };
    if is_safe_ref(reference) {
        let _ = fs::remove_file(secrets_dir(data_dir).join(reference));
    }
}
