use std::path::Path;
use tokio::process::Command;

pub async fn probe_chapters(path: &Path) -> anyhow::Result<serde_json::Value> {
    let output = Command::new("ffprobe")
        .args([
            "-v",
            "quiet",
            "-print_format",
            "json",
            "-show_chapters",
            "-show_format",
        ])
        .arg(path)
        .output()
        .await?;
    if !output.status.success() {
        anyhow::bail!(
            "ffprobe failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
    }
    Ok(serde_json::from_slice(&output.stdout)?)
}

pub async fn transcode_to_aac(source: &Path, dest: &Path, bitrate_kbps: u32) -> anyhow::Result<()> {
    if let Some(parent) = dest.parent() {
        tokio::fs::create_dir_all(parent).await?;
    }
    let tmp = dest.with_extension("tmp.m4a");
    let br = format!("{bitrate_kbps}k");
    let output = Command::new("ffmpeg")
        .args(["-nostdin", "-y", "-v", "error", "-i"])
        .arg(source)
        .args(["-vn", "-c:a", "aac", "-b:a", &br, "-movflags", "+faststart"])
        .arg(&tmp)
        .output()
        .await?;
    if !output.status.success() {
        let _ = tokio::fs::remove_file(&tmp).await;
        anyhow::bail!(
            "ffmpeg transcode failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
    }
    tokio::fs::rename(&tmp, dest).await?;
    Ok(())
}

pub async fn measure_loudness_lufs(path: &Path) -> anyhow::Result<Option<f64>> {
    let output = Command::new("ffmpeg")
        .args(["-nostdin", "-v", "info", "-i"])
        .arg(path)
        .args(["-filter:a", "ebur128=framelog=verbose", "-f", "null", "-"])
        .output()
        .await?;
    let stderr = String::from_utf8_lossy(&output.stderr);
    for line in stderr.lines().rev() {
        if let Some(idx) = line.find("I:") {
            let rest = line[idx + 2..].trim();
            if let Some(num) = rest.split_whitespace().next() {
                if let Ok(v) = num.parse::<f64>() {
                    return Ok(Some(v));
                }
            }
        }
    }
    Ok(None)
}

pub async fn fingerprint_audio(path: &Path) -> anyhow::Result<(i64, String)> {
    let output = Command::new("fpcalc")
        .args(["-json"])
        .arg(path)
        .output()
        .await?;
    if !output.status.success() {
        anyhow::bail!("fpcalc failed");
    }
    let v: serde_json::Value = serde_json::from_slice(&output.stdout)?;
    let dur = v["duration"].as_f64().unwrap_or(0.0).round() as i64;
    let fp = v["fingerprint"].as_str().unwrap_or_default().to_string();
    Ok((dur, fp))
}
