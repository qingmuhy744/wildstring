use std::path::{Component, Path, PathBuf};

use ws_core::{ApiError, ApiResult};

/// Resolve `relative` safely inside `root`, rejecting `..` escapes and absolute paths.
pub fn safe_join(root: &Path, relative: &str) -> ApiResult<PathBuf> {
    let rel = Path::new(relative);
    let mut cleaned = PathBuf::new();
    for comp in rel.components() {
        match comp {
            Component::Normal(c) => cleaned.push(c),
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(ApiError::forbidden("path_escape_denied"));
            }
        }
    }
    let joined = root.join(cleaned);
    Ok(joined)
}

pub fn sanitize_segment(name: &str) -> String {
    let s: String = name
        .chars()
        .map(|c| match c {
            '/' | '\\' | '\0' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            c if c.is_control() => '_',
            c => c,
        })
        .collect();
    let t = s.trim().trim_matches('.');
    if t.is_empty() {
        "untitled".to_string()
    } else {
        t.chars().take(120).collect()
    }
}

pub fn atomic_write(dest: &Path, bytes: &[u8]) -> std::io::Result<()> {
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let tmp = dest.with_extension(format!("tmp-{}", uuid::Uuid::new_v4()));
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(&tmp, dest)?;
    Ok(())
}

pub fn copy_or_hardlink(src: &Path, dst: &Path, hardlink: bool) -> std::io::Result<()> {
    if let Some(parent) = dst.parent() {
        std::fs::create_dir_all(parent)?;
    }
    if hardlink && std::fs::hard_link(src, dst).is_ok() {
        return Ok(());
    }
    let tmp = dst.with_extension(format!("tmp-{}", uuid::Uuid::new_v4()));
    std::fs::copy(src, &tmp)?;
    std::fs::rename(&tmp, dst)?;
    Ok(())
}

pub fn content_type_for_audio(format: &str) -> &'static str {
    match format.to_ascii_lowercase().as_str() {
        "mp3" => "audio/mpeg",
        "flac" => "audio/flac",
        "m4a" | "mp4" | "aac" => "audio/mp4",
        "ogg" => "audio/ogg",
        "opus" => "audio/opus",
        "wav" => "audio/wav",
        "aiff" | "aif" => "audio/aiff",
        _ => "application/octet-stream",
    }
}
