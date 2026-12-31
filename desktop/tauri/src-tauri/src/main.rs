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
use wildstring_desktop_core::{Command, Desktop};

fn main() {
    tauri::Builder::default()
        .setup(setup)
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .build(tauri::generate_context!())
        .expect("启动撒野失败")
        .run(|app, event| {
            #[cfg(target_os = "macos")]
            if let RunEvent::Reopen { .. } = event {
                show_main(app);
            }
            if let RunEvent::Exit = event {
                media::detach();
                async_runtime::block_on(app.state::<Desktop>().shutdown());
            }
        });
}

fn setup(app: &mut App) -> Result<(), Box<dyn std::error::Error>> {
    let web_dist = if tauri::is_dev() {
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../../frontend/web/dist")
    } else {
        app.path().resource_dir()?.join("web")
    };
    let desktop =
        async_runtime::block_on(Desktop::start(app.path().app_local_data_dir()?, web_dist))?;
    let launch = Url::parse(&desktop.launch_url())?;
    let port = launch.port();
    let mut config = app.config().app.windows[0].clone();
    config.url = WebviewUrl::External(launch);
    let window = WebviewWindowBuilder::from_config(app, &config)?
        .on_navigation(move |url| is_desktop_url(url, port))
        .on_new_window(|_, _| NewWindowResponse::Deny)
        .build()?;
    let toggle = setup_tray(app, &desktop)?;
    media::connect(&window, &desktop, toggle);
    app.manage(desktop);
    Ok(())
}

fn is_desktop_url(url: &Url, port: Option<u16>) -> bool {
    url.scheme() == "http" && url.host_str() == Some("127.0.0.1") && url.port() == port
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
    TrayIconBuilder::new()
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
        })
        .build(app)?;
    Ok(toggle)
}

#[cfg(test)]
mod tests {
    use super::*;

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
