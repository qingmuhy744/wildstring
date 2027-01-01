#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod media;

use std::path::PathBuf;
use tauri::{
    App, AppHandle, Manager, RunEvent, Url, WebviewUrl, WebviewWindowBuilder, WindowEvent, Wry,
    async_runtime,
    menu::{MenuBuilder, MenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    webview::NewWindowResponse,
};
use url::Host;
use wildstring_desktop_core::{Command, Desktop, Theme};

fn main() {
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _, _| {
            show_main(app)
        }))
        // The default click handler also accepts mailto and tel. Route both paths below.
        .plugin(
            tauri_plugin_opener::Builder::new()
                .open_js_links_on_click(false)
                .build(),
        )
        .setup(|app| {
            if let Err(error) = setup(app) {
                let message = format!("撒野启动失败，无法初始化桌面服务或主窗口（{error}）");
                eprintln!("{message}");
                if let Ok(dir) = app.path().app_log_dir()
                    && std::fs::create_dir_all(&dir).is_ok()
                {
                    let _ = std::fs::write(dir.join("startup-error.log"), message);
                }
                app.handle().exit(1);
            }
            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event
                && let Some(desktop) = window.try_state::<Desktop>()
                && async_runtime::block_on(desktop.hide_on_close())
                && window.hide().is_ok()
            {
                api.prevent_close();
            }
        })
        .build(tauri::generate_context!())
        .unwrap_or_else(|error| {
            eprintln!("撒野启动失败，无法创建桌面应用（{error}）");
            std::process::exit(1);
        });
    app.run(|app, event| {
        #[cfg(target_os = "macos")]
        if let RunEvent::Reopen { .. } = event {
            show_main(app);
        }
        if let RunEvent::Exit = event {
            media::detach();
            if let Some(desktop) = app.try_state::<Desktop>() {
                async_runtime::block_on(desktop.shutdown());
            }
        }
    });
}

fn setup(app: &mut App) -> Result<(), Box<dyn std::error::Error>> {
    let web_dist = if tauri::is_dev() {
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../../frontend/web/dist")
    } else {
        app.path().resource_dir()?.join("web")
    };
    let data_dir = app.path().app_local_data_dir()?;
    // The Linux single-instance plugin allows startup when the session bus is down.
    #[cfg(target_os = "linux")]
    {
        std::fs::create_dir_all(&data_dir)?;
        let lock = std::fs::File::options()
            .create(true)
            .truncate(false)
            .write(true)
            .open(data_dir.join("desktop.lock"))?;
        match lock.try_lock() {
            Ok(()) => app.manage(lock),
            Err(std::fs::TryLockError::WouldBlock) => {
                eprintln!("撒野已在使用此桌面数据目录");
                app.handle().exit(0);
                return Ok(());
            }
            Err(std::fs::TryLockError::Error(error)) => return Err(error.into()),
        };
    }
    let desktop = async_runtime::block_on(Desktop::start(data_dir, web_dist))?;
    let launch = Url::parse(&desktop.launch_url())?;
    let port = launch.port();
    let mut config = app.config().app.windows[0].clone();
    config.url = WebviewUrl::External(launch);
    let toggle = if tray_host_available() {
        setup_tray(app, &desktop)
            .inspect_err(|e| eprintln!("系统托盘不可用（{e}）"))
            .ok()
    } else {
        None
    };
    if toggle.is_some() {
        async_runtime::block_on(desktop.set_tray_probe(tray_host_available));
    }
    let mut theme = desktop.theme();
    let window = WebviewWindowBuilder::from_config(app, &config)?
        .on_navigation(move |url| {
            if is_desktop_url(url, port) {
                return true;
            }
            open_external(url);
            false
        })
        .on_new_window(|url, _| {
            open_external(&url);
            NewWindowResponse::Deny
        })
        .build()?;
    media::connect(&window, &desktop, toggle);
    async_runtime::spawn(async move {
        while theme.changed().await.is_ok() {
            let native = match *theme.borrow_and_update() {
                Theme::Light => Some(tauri::Theme::Light),
                Theme::Dark => Some(tauri::Theme::Dark),
                Theme::System => None,
            };
            let main = window.clone();
            if window
                .run_on_main_thread(move || {
                    if let Err(error) = main.set_theme(native) {
                        eprintln!("无法同步窗口主题（{error}）");
                    }
                })
                .is_err()
            {
                break;
            }
        }
    });
    app.manage(desktop);
    Ok(())
}

fn is_desktop_url(url: &Url, port: Option<u16>) -> bool {
    url.scheme() == "http"
        && url.host_str() == Some("127.0.0.1")
        && url.port() == port
        && url.username().is_empty()
        && url.password().is_none()
}

fn is_external_url(url: &Url) -> bool {
    if !matches!(url.scheme(), "http" | "https")
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return false;
    }
    match url.host() {
        Some(Host::Domain(name)) => {
            let name = name.trim_end_matches('.');
            name != "localhost" && !name.ends_with(".localhost")
        }
        Some(Host::Ipv4(ip)) => !ip.is_loopback() && !ip.is_unspecified(),
        Some(Host::Ipv6(ip)) => {
            let ip = ip.to_canonical();
            !ip.is_loopback() && !ip.is_unspecified()
        }
        None => false,
    }
}

fn open_external(url: &Url) {
    if is_external_url(url)
        && let Err(error) = tauri_plugin_opener::open_url(url.as_str(), None::<&str>)
    {
        eprintln!("无法打开系统浏览器（{error}）");
    }
}

// AppIndicator can build successfully even on desktops without a tray host.
#[cfg(target_os = "linux")]
fn tray_host_available() -> bool {
    use dbus::blocking::{Connection, stdintf::org_freedesktop_dbus::Properties};
    const WATCHER: &str = "org.kde.StatusNotifierWatcher";
    Connection::new_session()
        .and_then(|bus| {
            bus.with_proxy(
                WATCHER,
                "/StatusNotifierWatcher",
                std::time::Duration::from_millis(250),
            )
            .get(WATCHER, "IsStatusNotifierHostRegistered")
        })
        .unwrap_or(false)
}

#[cfg(not(target_os = "linux"))]
fn tray_host_available() -> bool {
    true
}

fn show_main(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

fn setup_tray(app: &App, desktop: &Desktop) -> tauri::Result<MenuItem<Wry>> {
    let toggle = MenuItem::with_id(app, "toggle", "播放", true, None::<&str>)?;
    let menu = MenuBuilder::new(app)
        .text("show", "打开撒野")
        .separator()
        .text("previous", "上一首")
        .item(&toggle)
        .text("next", "下一首")
        .separator()
        .text("servers", "切换服务器…")
        .text("quit", "退出")
        .build()?;
    let commands = desktop.commands();
    let tray = TrayIconBuilder::new()
        .icon(tauri::include_image!("icons/32x32.png"))
        .tooltip("撒野 WildString")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_main(tray.app_handle());
            }
        })
        .on_menu_event(move |app, event| {
            let command = match event.id.as_ref() {
                "show" => return show_main(app),
                "previous" => Command::Previous,
                "toggle" => Command::PlayPause,
                "next" => Command::Next,
                "servers" => {
                    show_main(app);
                    Command::Servers
                }
                "quit" => return app.exit(0),
                _ => return,
            };
            let _ = commands.send(command);
        });
    // libappindicator loads its shared library lazily and panics if it is absent.
    #[cfg(target_os = "linux")]
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| tray.build(app)))
        .map_err(|_| std::io::Error::other("AppIndicator 初始化失败"))??;
    #[cfg(not(target_os = "linux"))]
    tray.build(app)?;
    Ok(toggle)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_http_links_outside_loopback_go_to_the_browser() {
        for link in ["https://example.org/a?b=1#c", "http://192.168.1.5:8010/"] {
            assert!(is_external_url(&Url::parse(link).unwrap()));
        }
        for link in [
            "http://127.0.0.1:42321/",
            "http://127.1:8080/",
            "https://127.0.0.2/",
            "http://localhost./",
            "http://a.localhost",
            "http://[::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://127.0.0.1:42321@external.invalid/",
            "file:///tmp/file",
            "javascript:alert(1)",
            "data:text/html,example",
            "mailto:x@example.org",
            "blob:https://example.org/test",
            "tel:123",
        ] {
            assert!(!is_external_url(&Url::parse(link).unwrap()), "{link}");
        }
    }

    #[test]
    fn only_the_current_loopback_http_server_can_navigate() {
        for path in ["/launch?nonce=example", "/", "/music#queue"] {
            let url = Url::parse(&format!("http://127.0.0.1:42321{path}")).unwrap();
            assert!(is_desktop_url(&url, Some(42321)));
        }
        for candidate in [
            "http://127.0.0.1:42322/",
            "http://127.0.0.1/",
            "http://localhost:42321/",
            "https://127.0.0.1:42321/",
            "http://127.0.0.1:42321@external.invalid/",
            "http://127.0.0.1.external.invalid:42321/",
            "blob:http://127.0.0.1:42321/example",
            "file:///index.html",
            "data:text/html,example",
        ] {
            assert!(
                !is_desktop_url(&Url::parse(candidate).unwrap(), Some(42321)),
                "{candidate}"
            );
        }
    }
}
