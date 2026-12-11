#![cfg(unix)]

use std::fs;
use std::net::Ipv4Addr;
use std::os::unix::fs::PermissionsExt;
use std::process::Command;

use cast_core::{resolve_lan_interface, Config};
use tempfile::TempDir;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;

#[tokio::test(flavor = "multi_thread", worker_threads = 1)]
async fn pair_creates_and_updates_private_config() {
    let interface = resolve_lan_interface(None).unwrap();
    let tmp = TempDir::new().unwrap();
    let path = tmp.path().join("etc/wildstring-cast/config.toml");
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let server_url = format!("http://{}", listener.local_addr().unwrap());
    let health_server = tokio::spawn(async move {
        for _ in 0..2 {
            let (stream, _) = listener.accept().await.unwrap();
            let mut reader = BufReader::new(stream);
            let mut line = String::new();
            reader.read_line(&mut line).await.unwrap();
            assert_eq!(line, "GET /health/ready HTTP/1.1\r\n");
            loop {
                line.clear();
                assert_ne!(reader.read_line(&mut line).await.unwrap(), 0);
                if line == "\r\n" {
                    break;
                }
            }
            reader
                .get_mut()
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .await
                .unwrap();
        }
    });

    for (path_flag, token) in [
        ("--config", "fixture_cast_node_token_123"),
        ("--output", "fixture_cast_node_token_456"),
    ] {
        let output = Command::new(env!("CARGO_BIN_EXE_wildstring-cast"))
            .args([
                "pair",
                "--server",
                &server_url,
                "--token",
                token,
                "--name",
                "OpenWrt Living Room",
                "--interface",
                &interface.name,
                path_flag,
            ])
            .arg(&path)
            .output()
            .unwrap();
        let stdout = String::from_utf8_lossy(&output.stdout);
        let stderr = String::from_utf8_lossy(&output.stderr);
        assert!(output.status.success(), "{stderr}");
        assert!(stdout.contains("Server /health/ready verified."));
        assert!(!stdout.contains(token));
        assert!(!stderr.contains(token));

        let config = Config::load(&path).unwrap();
        assert_eq!(config.server_url, server_url);
        assert_eq!(config.token, token);
        assert_eq!(config.node_name, "OpenWrt Living Room");
        assert_eq!(config.interface.as_deref(), Some(interface.name.as_str()));
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );

        if path_flag == "--config" {
            fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
        }
    }

    health_server.await.unwrap();
}
